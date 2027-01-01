package com.yugahashimoto.andcode.feature.usb

import com.almushrea.selfdev.env.DriverHandle
import com.almushrea.selfdev.env.DriverState
import com.almushrea.selfdev.env.SessionDriverGuard
import com.almushrea.selfdev.env.UsbDriverStatus
import com.almushrea.selfdev.env.UsbDrivers
import com.almushrea.selfdev.env.UsbIdInfo
import com.almushrea.selfdev.env.availableOperations
import com.almushrea.selfdev.env.missingEndpointRequirements
import com.almushrea.selfdev.env.parseSerialParams
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNull
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import java.util.concurrent.ConcurrentHashMap

/**
 * Executable driver framework enforcement (Phase 2.1): one driver attached
 * per core USB session, real attach/detach actions, conflict refusal, and
 * capability reporting against the device's actual endpoints.
 *
 * Wiring: serial_open/mtp_open/driver_attach all land here; detach (or core
 * session close) runs the handle's close — port close for serial/flipper,
 * CloseSession for MTP, cache drop for HID. Drivers whose descriptor status
 * is not IMPLEMENTED refuse attachment with their honest blocker text.
 */
object UsbDriverManager {
    private val guards = ConcurrentHashMap<String, SessionDriverGuard>()

    private fun guardFor(sessionId: String): SessionDriverGuard = guards.getOrPut(sessionId) { SessionDriverGuard() }

    // -- attach entry points -------------------------------------------------

    fun attachSerial(
        sessionId: String,
        params: Map<String, JsonValue>,
    ): JsonValue {
        val session = UsbCoreService.sessionOrThrow(sessionId)
        val driver =
            requireNotNull(resolveDriver(session)) {
                "no driver resolved for this device — see driver_status"
            }
        return attachSerialAs(sessionId, driver, params)
    }

    fun attachMtp(sessionId: String): JsonValue {
        val session = UsbCoreService.sessionOrThrow(sessionId)
        val driver =
            checkNotNull(UsbDrivers.byId("mtp")) {
                "mtp driver registration missing"
            }
        val attachment =
            guardFor(sessionId).attach(driver) {
                MtpClient.openOnSession(session)
                MtpHandle(sessionId)
            }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "driverId" to JsonString(driver.descriptor.id),
                "state" to JsonString(attachment.state.name),
                "attachment" to attachmentJson(attachment),
            ),
        )
    }

    /** Lightweight HID attachment: validates the descriptor is reachable. */
    fun attachHid(
        sessionId: String,
        interfaceId: Int,
    ): JsonValue {
        val session = UsbCoreService.sessionOrThrow(sessionId)
        val driver =
            checkNotNull(UsbDrivers.byId("hid")) {
                "hid driver registration missing"
            }
        // Validate first so attach fails honestly on non-HID devices.
        HidManager.inspect(sessionId, interfaceId)
        val attachment =
            guardFor(sessionId).attach(driver) {
                HidHandle(sessionId)
            }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "driverId" to JsonString(driver.descriptor.id),
                "interfaceId" to JsonNumber(interfaceId.toString()),
                "state" to JsonString(attachment.state.name),
                "attachment" to attachmentJson(attachment),
            ),
        )
    }

    /** Generic attach used by driver_attach: resolves by id or device profile. */
    fun attach(
        sessionId: String,
        driverId: String?,
        params: Map<String, JsonValue>,
    ): JsonValue {
        val session = UsbCoreService.sessionOrThrow(sessionId)
        val driver =
            driverId?.let { UsbDrivers.byId(it) }
                ?: resolveDriver(session)
                ?: throw IllegalArgumentException(
                    "no driver resolved for this device — see driver_status",
                )
        return when (driver.descriptor.id) {
            "mtp" -> attachMtp(sessionId)
            "hid" ->
                attachHid(
                    sessionId,
                    (params["interfaceId"] as? JsonNumber)?.raw?.toIntOrNull() ?: 0,
                )
            "flipper" -> attachSerialAs(sessionId, driver, params)
            else -> {
                if (driver.descriptor.id.startsWith("serial-")) {
                    attachSerialAs(sessionId, driver, params)
                } else {
                    val status = driver.descriptor.status
                    throw IllegalArgumentException(
                        "driver ${driver.descriptor.id} cannot attach: status=$status. " +
                            driver.descriptor.notes,
                    )
                }
            }
        }
    }

    private fun attachSerialAs(
        sessionId: String,
        driver: com.almushrea.selfdev.env.UsbProtocolDriver,
        params: Map<String, JsonValue>,
    ): JsonValue {
        val session = UsbCoreService.sessionOrThrow(sessionId)
        if (driver.descriptor.status != UsbDriverStatus.IMPLEMENTED) {
            throw IllegalArgumentException(
                "driver ${driver.descriptor.id} cannot attach: status=" +
                    "${driver.descriptor.status}. ${driver.descriptor.notes}",
            )
        }
        val lines = parseSerialParams(params)
        val attachment =
            guardFor(sessionId).attach(driver) {
                val port = SerialPortManager.openPort(session, lines)
                SerialHandle(sessionId, port)
            }
        val info = SerialPortManager.portInfo(sessionId)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "driverId" to JsonString(driver.descriptor.id),
                "state" to JsonString(attachment.state.name),
                "attachment" to attachmentJson(attachment),
                "usbDriver" to JsonString(info?.first ?: ""),
                "portNumber" to JsonNumber((info?.second ?: -1).toString()),
                "parameters" to SerialPortManager.appliedParamsJson(lines),
            ),
        )
    }

    fun detach(sessionId: String): JsonValue {
        val guard = guards[sessionId]
        val detached = guard?.detach()
        // Fallbacks for paths that opened resources without the guard (none
        // today, but keep detach total): close any stray port/MTP state.
        if (detached == null) {
            SerialPortManager.closePort(sessionId)
            MtpClient.closeMtp(sessionId)
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "detachedDriverId" to JsonString(detached?.driver?.descriptor?.id ?: ""),
                "state" to JsonString("DETACHED"),
            ),
        )
    }

    // -- status / capability discovery ---------------------------------------

    fun attachedDriverId(sessionId: String): String? = guards[sessionId]?.attached()?.driver?.descriptor?.id

    internal fun attachmentInfo(sessionId: String?): JsonValue {
        if (sessionId == null) return JsonNull
        val guard = guards[sessionId]
        val attachment = guard?.attached()
        if (attachment == null) {
            // Surface a terminal ERROR (e.g. serial IO failure invalidated
            // the attachment) instead of a misleading DETACHED.
            val errored = guard?.current()
            return if (errored != null && errored.state == DriverState.ERROR) {
                JsonObject(
                    linkedMapOf<String, JsonValue>(
                        "attached" to JsonBool(false),
                        "driverId" to JsonString(errored.driver.descriptor.id),
                        "state" to JsonString("ERROR"),
                        "lastError" to (errored.lastError?.let { JsonString(it) } ?: JsonNull),
                    ),
                )
            } else {
                JsonObject(
                    linkedMapOf<String, JsonValue>(
                        "attached" to JsonBool(false),
                        "driverId" to JsonNull,
                        "state" to JsonString("DETACHED"),
                    ),
                )
            }
        }
        return attachmentJson(attachment)
    }

    /** Capability block for driver_status: ops filtered by real endpoints. */
    internal fun capabilityBlock(
        session: UsbSession?,
        driver: com.almushrea.selfdev.env.UsbProtocolDriver?,
    ): JsonObject {
        if (driver == null) {
            return JsonObject(
                linkedMapOf<String, JsonValue>(
                    "availableOperations" to JsonArray(emptyList()),
                    "missingEndpoints" to JsonArray(emptyList()),
                    "attachment" to attachmentInfo(session?.id),
                ),
            )
        }
        val endpoints = session?.let { UsbCoreService.endpointInfos(it) } ?: emptyList()
        val missing = missingEndpointRequirements(driver, endpoints)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "availableOperations" to
                    JsonArray(
                        availableOperations(driver, endpoints).map { JsonString(it) },
                    ),
                "missingEndpoints" to JsonArray(missing.map { JsonString(it.name) }),
                "attachment" to attachmentInfo(session?.id),
            ),
        )
    }

    fun onSessionClosed(sessionId: String) {
        guards.remove(sessionId)?.onSessionClosed()
    }

    /**
     * Phase 2.2: marks the session's live attachment ERROR after an
     * out-of-band resource failure (serial IO error). The guard stops
     * reporting the driver attached, driver_status shows the error, and a
     * fresh attach replaces it — without closing the (already dead) handle
     * twice.
     */
    fun invalidate(
        sessionId: String,
        message: String,
    ) {
        guards[sessionId]?.invalidate(message)
    }

    // -- internals -------------------------------------------------------------

    private fun resolveDriver(session: UsbSession) =
        UsbDrivers.driverFor(
            UsbIdInfo(
                vendorId = session.device.vendorId,
                productId = session.device.productId,
                deviceClass = session.device.deviceClass,
                deviceSubclass = session.device.deviceSubclass,
                deviceProtocol = session.device.deviceProtocol,
                manufacturerName = session.device.manufacturerName ?: "",
                productName = session.device.productName ?: "",
            ),
        )

    private fun attachmentJson(attachment: com.almushrea.selfdev.env.DriverAttachment): JsonObject =
        JsonObject(
            linkedMapOf<String, JsonValue>(
                "attached" to JsonBool(attachment.isAttached()),
                "driverId" to JsonString(attachment.driver.descriptor.id),
                "state" to JsonString(attachment.state.name),
                "lastError" to (attachment.lastError?.let { JsonString(it) } ?: JsonNull),
            ),
        )

    private class SerialHandle(
        private val sessionId: String,
        val port: SerialPortManager.AttachedPort,
    ) : DriverHandle {
        override fun close() = SerialPortManager.closePort(sessionId)
    }

    private class MtpHandle(private val sessionId: String) : DriverHandle {
        override fun close() = MtpClient.closeMtp(sessionId)
    }

    private class HidHandle(private val sessionId: String) : DriverHandle {
        override fun close() = HidManager.onSessionClosed(sessionId)
    }
}
