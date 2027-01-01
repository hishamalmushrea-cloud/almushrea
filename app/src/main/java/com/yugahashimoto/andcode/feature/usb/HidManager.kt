package com.yugahashimoto.andcode.feature.usb

import com.almushrea.selfdev.env.usbHexEncode
import com.almushrea.selfdev.hid.parseHidReportDescriptor
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNull
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import java.util.concurrent.ConcurrentHashMap

/**
 * USB HID protocol handler (Phase 2.3) on top of a claimed core session.
 *
 * Report sizes come from the real descriptor: the HID report descriptor is
 * fetched with GET_DESCRIPTOR(Report) over the control endpoint, parsed by
 * the pure-JVM parser in :core-engine, cached per session+interface, and used
 * to validate report lengths and compute expected sizes. Reads use one-shot
 * interrupt transfers (no background reader — sessions are for bulk streams);
 * Input/Output/Feature reports ride either the interrupt endpoints or
 * GET/SET_REPORT control transfers per the HID spec.
 */
object HidManager {
    private const val INITIAL_DESCRIPTOR_BYTES = 4096
    private const val MAX_DESCRIPTOR_BYTES = 16384

    private data class DescriptorCache(
        val parsed: com.almushrea.selfdev.hid.ParsedHidDescriptor,
        val rawHex: String,
        /** True when the device filled our largest request exactly (may be longer). */
        val possiblyTruncated: Boolean,
    )

    private val cache = ConcurrentHashMap<String, DescriptorCache>()

    fun onSessionClosed(sessionId: String) {
        cache.keys.filter { it.startsWith("$sessionId:") }.forEach { cache.remove(it) }
    }

    /**
     * Phase 2.2 (F7): HID tools bind to the driver framework. While another
     * driver (serial/MTP/Flipper) owns the session, HID traffic is refused —
     * it would fight that driver for the device. With the hid driver
     * attached, or with no driver attached at all (explicit claim via
     * usb_claim_interface, the documented free-use path), HID tools proceed.
     * Claims themselves are refused by the rawClaimRefusal gate while a
     * non-HID driver is attached, so this is defense in depth.
     */
    private fun requireHidAccess(
        sessionId: String,
        tool: String,
    ) {
        val attached = UsbDriverManager.attachedDriverId(sessionId)
        if (attached != null && attached != "hid") {
            throw IllegalArgumentException(
                "$tool refused while driver $attached is attached to this session — " +
                    "driver_detach first, or driver_attach with driverId=hid",
            )
        }
    }

    fun inspect(
        sessionId: String,
        interfaceId: Int,
    ): JsonValue {
        requireHidAccess(sessionId, "inspect")
        val session = UsbCoreService.sessionOrThrow(sessionId)
        val iface =
            session.device.getInterface(interfaceId)
                ?: throw IllegalArgumentException("interface $interfaceId not found on device")
        val parsed = descriptorFor(sessionId, session, iface.id)
        return descriptorJson(parsed)
    }

    fun read(
        sessionId: String,
        interfaceId: Int,
        timeoutMs: Int,
    ): JsonValue {
        requireHidAccess(sessionId, "hid_read")
        val session = UsbCoreService.sessionOrThrow(sessionId)
        val iface = claimedInterface(session, interfaceId)
        val endpoint =
            requireNotNull(
                iface.findEndpoint(
                    android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_INT,
                    android.hardware.usb.UsbConstants.USB_DIR_IN,
                ),
            ) {
                "interface $interfaceId has no interrupt-IN endpoint"
            }
        val parsed = descriptorFor(sessionId, session, interfaceId)
        val maxBytes = endpoint.maxPacketSize.coerceAtLeast(1)
        // Multi-packet reports: when the descriptor says the input report is
        // larger than one interrupt packet, accumulate packets until complete.
        val expected = expectedInputWireBytes(parsed.parsed)
        val data =
            if (expected != null && expected > maxBytes) {
                readReportAccumulated(session, endpoint, expected, maxBytes, timeoutMs)
            } else {
                UsbCoreService.interruptReadOnce(
                    session,
                    endpoint,
                    expected ?: maxBytes,
                    timeoutMs,
                )
            }
        val fields =
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "interfaceId" to JsonNumber(interfaceId.toString()),
                "dataHex" to JsonString(usbHexEncode(data)),
                "byteCount" to JsonNumber(data.size.toString()),
            )
        if (parsed.parsed.hasReportIds && data.isNotEmpty()) {
            fields["reportId"] = JsonNumber((data[0].toInt() and 0xFF).toString())
        }
        return JsonObject(fields)
    }

    fun write(
        sessionId: String,
        interfaceId: Int,
        data: ByteArray,
        timeoutMs: Int,
    ): JsonValue {
        requireHidAccess(sessionId, "hid_write")
        val session = UsbCoreService.sessionOrThrow(sessionId)
        val iface = claimedInterface(session, interfaceId)
        val endpoint =
            requireNotNull(
                iface.findEndpoint(
                    android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_INT,
                    android.hardware.usb.UsbConstants.USB_DIR_OUT,
                ),
            ) {
                "interface $interfaceId has no interrupt-OUT endpoint; use hid_set_report"
            }
        val parsed = descriptorFor(sessionId, session, interfaceId)
        validateAgainstDescriptor(parsed, "output", data)
        val n =
            session.connection.bulkTransfer(
                endpoint,
                data,
                data.size,
                timeoutMs.coerceIn(1, 60_000),
            )
        require(n >= 0) { "interrupt OUT write failed ($n)" }
        session.txTotalBytes += n.toLong()
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "interfaceId" to JsonNumber(interfaceId.toString()),
                "bytesWritten" to JsonNumber(n.toString()),
            ),
        )
    }

    fun getReport(
        sessionId: String,
        interfaceId: Int,
        reportType: Int,
        reportId: Int,
        length: Int,
        timeoutMs: Int,
    ): JsonValue {
        requireHidAccess(sessionId, "hid_get_report")
        val session = UsbCoreService.sessionOrThrow(sessionId)
        claimedInterface(session, interfaceId)
        val data =
            UsbCoreService.controlTransferBytes(
                session,
                requestType = 0xA1, // Device-to-Host, Class, Interface
                request = 0x01, // GET_REPORT
                value = (reportType shl 8) or reportId,
                index = interfaceId,
                data = null,
                length = length,
                timeoutMs = timeoutMs,
            )
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "interfaceId" to JsonNumber(interfaceId.toString()),
                "reportType" to JsonNumber(reportType.toString()),
                "reportId" to JsonNumber(reportId.toString()),
                "dataHex" to JsonString(usbHexEncode(data)),
                "byteCount" to JsonNumber(data.size.toString()),
            ),
        )
    }

    fun setReport(
        sessionId: String,
        interfaceId: Int,
        reportType: Int,
        reportId: Int,
        data: ByteArray,
        timeoutMs: Int,
    ): JsonValue {
        require(reportType == 2 || reportType == 3) {
            "SET_REPORT supports output(2)/feature(3) only; got $reportType"
        }
        requireHidAccess(sessionId, "hid_set_report")
        val session = UsbCoreService.sessionOrThrow(sessionId)
        claimedInterface(session, interfaceId)
        val parsed = descriptorFor(sessionId, session, interfaceId)
        validateAgainstDescriptor(parsed, if (reportType == 2) "output" else "feature", data)
        UsbCoreService.controlTransferBytes(
            session,
            requestType = 0x21, // Host-to-Device, Class, Interface
            request = 0x09, // SET_REPORT
            value = (reportType shl 8) or reportId,
            index = interfaceId,
            data = data,
            length = 0,
            timeoutMs = timeoutMs,
        )
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "interfaceId" to JsonNumber(interfaceId.toString()),
                "reportType" to JsonNumber(reportType.toString()),
                "reportId" to JsonNumber(reportId.toString()),
                "bytesWritten" to JsonNumber(data.size.toString()),
            ),
        )
    }

    /** Convenience: a helper to find an endpoint by the Android constants. */
    private fun android.hardware.usb.UsbInterface.findEndpoint(
        transferType: Int,
        direction: Int,
    ): android.hardware.usb.UsbEndpoint? =
        (0 until endpointCount).firstNotNullOfOrNull { index ->
            getEndpoint(index)?.takeIf { ep ->
                ep.type == transferType && ep.direction == direction
            }
        }

    private fun claimedInterface(
        session: UsbSession,
        interfaceId: Int,
    ): android.hardware.usb.UsbInterface {
        val iface =
            requireNotNull(session.device.getInterface(interfaceId)) {
                "interface $interfaceId not found on device"
            }
        require(session.claimedInterfaces.containsKey(interfaceId)) {
            "interface $interfaceId is not claimed on this session — usb_claim_interface first"
        }
        return iface
    }

    /**
     * Fetches the full report descriptor: requests a generous buffer first;
     * if the device fills it exactly, retries with a larger one and flags
     * `possiblyTruncated` when even that fills (surfaced in hid_inspect
     * instead of silently caching a partial descriptor as complete).
     */
    private fun descriptorFor(
        sessionId: String,
        session: UsbSession,
        interfaceId: Int,
    ): DescriptorCache {
        val key = "$sessionId:$interfaceId"
        cache[key]?.let { return it }

        fun fetch(length: Int): ByteArray =
            UsbCoreService.controlTransferBytes(
                session,
                requestType = 0x81, // Device-to-Host, Standard, Interface
                request = 0x06, // GET_DESCRIPTOR
                value = (0x22 shl 8), // Report descriptor type
                index = interfaceId,
                data = null,
                length = length,
                timeoutMs = 5_000,
            )
        var raw = fetch(INITIAL_DESCRIPTOR_BYTES)
        var possiblyTruncated = raw.size == INITIAL_DESCRIPTOR_BYTES
        if (possiblyTruncated) {
            raw = fetch(MAX_DESCRIPTOR_BYTES)
            possiblyTruncated = raw.size == MAX_DESCRIPTOR_BYTES
        }
        val parsed = parseHidReportDescriptor(raw)
        val cached = DescriptorCache(parsed, usbHexEncode(raw), possiblyTruncated)
        cache[key] = cached
        return cached
    }

    private fun expectedInputWireBytes(parsed: com.almushrea.selfdev.hid.ParsedHidDescriptor): Int? =
        parsed.reports.values
            .map { it.wireBytes("input", parsed.hasReportIds) }
            .filter { it > 0 }
            .maxOrNull()

    /**
     * Accumulates interrupt packets until [expected] bytes arrive. A timeout
     * after at least one packet returns the partial report (device shorter
     * than its descriptor) rather than failing the whole read.
     */
    private fun readReportAccumulated(
        session: UsbSession,
        endpoint: android.hardware.usb.UsbEndpoint,
        expected: Int,
        packetSize: Int,
        timeoutMs: Int,
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var failed = false
        while (out.size() < expected && !failed) {
            val chunk =
                try {
                    UsbCoreService.interruptReadOnce(
                        session,
                        endpoint,
                        minOf(packetSize, expected - out.size()),
                        timeoutMs,
                    )
                } catch (e: IllegalArgumentException) {
                    // A failure before the first byte is a real error; after at
                    // least one packet, a timeout yields the partial report.
                    if (out.size() == 0) throw e
                    null
                }
            if (chunk == null || chunk.isEmpty()) {
                failed = true
            } else {
                out.write(chunk)
            }
        }
        return out.toByteArray()
    }

    private fun validateAgainstDescriptor(
        cache: DescriptorCache,
        kind: String,
        data: ByteArray,
    ) {
        val parsed = cache.parsed
        if (parsed.reports.isEmpty()) return // Unknown shape: don't block the transfer.
        val reportId =
            if (parsed.hasReportIds && data.isNotEmpty()) {
                data[0].toInt() and 0xFF
            } else {
                0
            }
        val info =
            parsed.reports[reportId] ?: parsed.reports.values.firstOrNull()
                ?: return
        val expected = info.wireBytes(kind, parsed.hasReportIds)
        val actual = data.size
        if (kind == "feature" && expected == 0) return
        require(actual == expected) {
            "HID $kind report length mismatch: descriptor expects $expected bytes " +
                "(reportId=$reportId), got $actual"
        }
    }

    private fun descriptorJson(cache: DescriptorCache): JsonObject {
        val parsed = cache.parsed
        val reports =
            parsed.reports.values.map { info ->
                JsonObject(
                    linkedMapOf<String, JsonValue>(
                        "reportId" to JsonNumber(info.reportId.toString()),
                        "inputBytes" to JsonNumber(info.inputBytes().toString()),
                        "outputBytes" to JsonNumber(info.outputBytes().toString()),
                        "featureBytes" to JsonNumber(info.featureBytes().toString()),
                        "wireInputBytes" to
                            JsonNumber(
                                info.wireBytes("input", parsed.hasReportIds).toString(),
                            ),
                        "wireOutputBytes" to
                            JsonNumber(
                                info.wireBytes("output", parsed.hasReportIds).toString(),
                            ),
                        "wireFeatureBytes" to
                            JsonNumber(
                                info.wireBytes("feature", parsed.hasReportIds).toString(),
                            ),
                    ),
                )
            }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "descriptorHex" to JsonString(cache.rawHex),
                "descriptorBytes" to JsonNumber((cache.rawHex.length / 2).toString()),
                "hasReportIds" to JsonBool(parsed.hasReportIds),
                "firstUsagePage" to (
                    parsed.firstUsagePage?.let {
                        JsonNumber(it.toString())
                    } ?: JsonNull
                ),
                "topLevelUsagePage" to (
                    parsed.topLevelUsage?.first?.let {
                        JsonNumber(it.toString())
                    } ?: JsonNull
                ),
                "topLevelUsage" to (
                    parsed.topLevelUsage?.second?.let {
                        JsonNumber(it.toString())
                    } ?: JsonNull
                ),
                "possiblyTruncated" to JsonBool(cache.possiblyTruncated),
                "reports" to JsonArray(reports),
            ),
        )
    }
}
