package com.yugahashimoto.andcode.feature.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.mtp.MtpObjectInfo
import com.almushrea.selfdev.mtp.MtpProtocol
import com.almushrea.selfdev.mtp.MtpTransferException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * MTP client (Phase 2.1): bulk-endpoint transport + file streaming around the
 * pure [MtpProtocol] in :core-engine (OpenSession → storage/handles/info →
 * streamed pull with size verification → streamed push → CloseSession).
 *
 * Failure handling: a failed pull deletes the partial local file and reports
 * how many bytes arrived; a failed push reports bytes sent. Transaction ids
 * are verified by the protocol layer.
 *
 * Attachment is owned by `UsbDriverManager`: [openOnSession] is called from
 * there; [closeMtp] only tears down MTP, while the `mtp_close` tool also
 * closes the underlying core session via [close].
 */
object MtpClient {
    private class MtpState(
        val coreSessionId: String,
        @Suppress("unused") val iface: UsbInterface,
        val bulkIn: UsbEndpoint,
        val bulkOut: UsbEndpoint,
        val protocol: MtpProtocol,
    )

    private val sessions = ConcurrentHashMap<String, MtpState>()

    /** Bulk-endpoint transport adapter for the pure protocol client. */
    private class BulkTransport(
        private val session: UsbSession,
        private val bulkIn: UsbEndpoint,
        private val bulkOut: UsbEndpoint,
    ) : com.almushrea.selfdev.mtp.MtpTransport {
        override fun write(data: ByteArray) {
            UsbCoreService.bulkWriteBytes(session, bulkOut, data, timeoutMs = 10_000)
        }

        override fun read(
            count: Int,
            timeoutMs: Int,
        ): ByteArray = UsbCoreService.bulkReadExactBytes(session, bulkIn, count, timeoutMs)
    }

    fun open(
        context: Context,
        selector: String,
    ): JsonValue {
        val session = UsbCoreService.openSessionBySelector(context, selector)
        val alreadyOpen = sessions.containsKey(session.id)
        openOnSession(session)
        return openResult(session.id, alreadyOpen)
    }

    /** Opens (or returns) the MTP session on an existing core session. */
    internal fun openOnSession(session: UsbSession) {
        if (sessions.containsKey(session.id)) return
        val (iface, bulkIn, bulkOut) = findMtpInterface(session)
        require(UsbCoreService.claimInterfaceInternal(session, iface, force = true)) {
            "could not claim MTP interface ${iface.id} — it may be claimed by another session"
        }
        val protocol = MtpProtocol(BulkTransport(session, bulkIn, bulkOut))
        try {
            protocol.open()
        } catch (e: Exception) {
            runCatching { session.connection.releaseInterface(iface) }
            session.claimedInterfaces.remove(iface.id)
            throw e
        }
        sessions[session.id] = MtpState(session.id, iface, bulkIn, bulkOut, protocol)
    }

    fun storage(sessionId: String): JsonValue {
        val ids = stateOrThrow(sessionId).protocol.storageIds()
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "count" to JsonNumber(ids.size.toString()),
                "storageIds" to JsonArray(ids.map { JsonNumber(it.toString()) }),
            ),
        )
    }

    fun listObjects(
        sessionId: String,
        storageId: Long,
    ): JsonValue {
        val handles = stateOrThrow(sessionId).protocol.objectHandles(storageId)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "storageId" to JsonNumber(storageId.toString()),
                "count" to JsonNumber(handles.size.toString()),
                "handles" to JsonArray(handles.map { JsonNumber(it.toString()) }),
            ),
        )
    }

    fun info(
        sessionId: String,
        handle: Long,
    ): JsonValue = infoJson(sessionId, stateOrThrow(sessionId).protocol.objectInfo(handle))

    fun pullObject(
        sessionId: String,
        handle: Long,
        localPath: String,
    ): JsonValue {
        require(localPath.isNotBlank()) { "localPath is required" }
        val state = stateOrThrow(sessionId)
        val target = File(localPath)
        target.parentFile?.mkdirs()
        // Best-effort expected size for verification; pull still works without it.
        val expectedSize =
            runCatching { state.protocol.objectInfo(handle) }
                .getOrNull()?.compressedSize
        var written = 0L
        try {
            FileOutputStream(target).use { out ->
                written =
                    state.protocol.pull(
                        handle = handle,
                        expectedSize = expectedSize,
                        timeoutMs = 30_000,
                    ) { chunk ->
                        out.write(chunk)
                    }
            }
        } catch (e: MtpTransferException) {
            runCatching { target.delete() }
            throw IllegalArgumentException(
                "${e.message} (partial file deleted; ${e.bytesTransferred} bytes had arrived)",
            )
        } catch (e: Exception) {
            runCatching { target.delete() }
            throw e
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "handle" to JsonNumber(handle.toString()),
                "localPath" to JsonString(localPath),
                "bytesWritten" to JsonNumber(written.toString()),
                "sizeVerified" to JsonBool(expectedSize != null),
            ),
        )
    }

    fun pushObject(
        sessionId: String,
        storageId: Long,
        sourceFile: File,
        deviceFilename: String?,
        parentHandle: Long,
        format: Int,
    ): JsonValue {
        val state = stateOrThrow(sessionId)
        require(sourceFile.isFile) { "source file not found: ${sourceFile.path}" }
        val size = sourceFile.length()
        val name = deviceFilename?.takeIf { it.isNotBlank() } ?: sourceFile.name
        val handle =
            try {
                FileInputStream(sourceFile).use { input ->
                    val buffer = ByteArray(65_536)
                    state.protocol.push(
                        storageId = storageId,
                        format = format,
                        size = size,
                        filename = name,
                        parentObject = parentHandle,
                        timeoutMs = 10_000,
                    ) {
                        val n = input.read(buffer)
                        if (n <= 0) null else buffer.copyOf(n)
                    }
                }
            } catch (e: MtpTransferException) {
                // Phase 2.2 (F6): best-effort DeleteObject of the partial
                // device-side object (handle carried on the exception) so a
                // failed push does not leave a corrupt file on the device.
                val partial = e.objectHandle
                var cleanupNote = "no device-side cleanup possible"
                if (partial != null) {
                    val deleted =
                        runCatching {
                            state.protocol.deleteObject(partial)
                            true
                        }.getOrDefault(false)
                    cleanupNote =
                        if (deleted) {
                            "partial device object 0x${partial.toString(16)} deleted"
                        } else {
                            "could NOT delete partial device object 0x${partial.toString(16)} " +
                                "(delete it manually; the protocol session may need reopening)"
                        }
                }
                throw IllegalArgumentException(
                    "${e.message} (${e.bytesTransferred} bytes sent; $cleanupNote)",
                )
            }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "handle" to JsonNumber(handle.toString()),
                "storageId" to JsonNumber(storageId.toString()),
                "filename" to JsonString(name),
                "bytesSent" to JsonNumber(size.toString()),
            ),
        )
    }

    /** Driver-detach path: CloseSession only; the core session stays open. */
    internal fun closeMtp(sessionId: String) {
        val state = sessions.remove(sessionId) ?: return
        runCatching { state.protocol.close() }
        val coreSession = runCatching { UsbCoreService.sessionOrThrow(sessionId) }.getOrNull()
        if (coreSession != null) {
            runCatching { coreSession.connection.releaseInterface(state.iface) }
            coreSession.claimedInterfaces.remove(state.iface.id)
        }
    }

    /** Called when the core session dies underneath us. */
    fun onCoreSessionClosed(sessionId: String) {
        sessions.remove(sessionId)
    }

    internal fun isOpen(sessionId: String): Boolean = sessions.containsKey(sessionId)

    private fun openResult(
        sessionId: String,
        alreadyOpen: Boolean,
    ): JsonObject {
        val coreSession = UsbCoreService.sessionOrThrow(sessionId)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "deviceName" to JsonString(coreSession.deviceName),
                "alreadyOpen" to JsonBool(alreadyOpen),
            ),
        )
    }

    private fun infoJson(
        sessionId: String,
        info: MtpObjectInfo,
    ): JsonObject =
        JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "storageId" to JsonNumber(info.storageId.toString()),
                "format" to JsonString("0x" + info.format.toString(16)),
                "compressedSize" to JsonNumber(info.compressedSize.toString()),
                "parentObject" to JsonNumber(info.parentObject.toString()),
                "filename" to JsonString(info.filename),
            ),
        )

    private fun stateOrThrow(sessionId: String): MtpState =
        requireNotNull(sessions[sessionId]) {
            "no MTP session for $sessionId — mtp_open first"
        }

    /** (Interface, bulk IN, bulk OUT) when [iface] is a usable MTP interface, else null. */
    private fun mtpTripleOf(iface: UsbInterface?): Triple<UsbInterface, UsbEndpoint, UsbEndpoint>? {
        if (iface == null || iface.interfaceClass != UsbConstants.USB_CLASS_STILL_IMAGE) {
            return null
        }
        val endpoints = (0 until iface.endpointCount).mapNotNull { iface.getEndpoint(it) }
        // Last matching endpoint wins, exactly as the original loop assigned
        // bulkIn/bulkOut on every match (no selection change in this pass).
        val bulkIn =
            endpoints.lastOrNull {
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                    it.direction == UsbConstants.USB_DIR_IN
            }
        val bulkOut =
            endpoints.lastOrNull {
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                    it.direction != UsbConstants.USB_DIR_IN
            }
        return if (bulkIn != null && bulkOut != null) Triple(iface, bulkIn, bulkOut) else null
    }

    private fun findMtpInterface(session: UsbSession): Triple<UsbInterface, UsbEndpoint, UsbEndpoint> {
        (0 until session.device.interfaceCount).firstNotNullOfOrNull { index ->
            mtpTripleOf(session.device.getInterface(index))
        }?.let { return it }
        throw IllegalArgumentException(
            "device ${session.deviceName} has no MTP/PTP interface " +
                "(class 6 with bulk IN/OUT) — is the device in MTP/PTP transfer mode?",
        )
    }
}
