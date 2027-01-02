package com.yugahashimoto.andcode.feature.usb

import com.almushrea.selfdev.env.usbHexDecode
import com.almushrea.selfdev.env.usbHexEncode
import com.almushrea.selfdev.flipper.ByteTransport
import com.almushrea.selfdev.flipper.FlipperRpcSession
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Flipper Zero RPC over the session's open CDC serial port.
 *
 * The pure session/framing logic lives in :core-engine (`flipper/`); this
 * object adapts it to the attached usb-serial port (writes go through
 * [SerialPortManager.writeBytes], reads drain its receive buffer). Every
 * call requires the port open (serial_open or driver_attach with the
 * flipper driver) — errors say so explicitly instead of failing obscurely.
 */
object FlipperManager {
    /**
     * One cached RPC session per core USB session (Phase 2.2, F3): a fresh
     * session per call reset command ids and its frame decoder could be
     * poisoned by bytes left over from an aborted call. The cached session
     * is serialized internally (@Synchronized call in :core-engine) and
     * evicted on any error or when the core session closes.
     */
    private val sessions = ConcurrentHashMap<String, FlipperRpcSession>()

    fun onSessionClosed(sessionId: String) {
        sessions.remove(sessionId)
    }

    private fun requirePort(sessionId: String) {
        if (!SerialPortManager.isPortOpen(sessionId)) {
            throw IllegalArgumentException(
                "no serial port open on session $sessionId — open the Flipper's " +
                    "CDC port first (driver_attach with driverId=flipper, or serial_open)",
            )
        }
    }

    private fun rpcSession(sessionId: String): FlipperRpcSession {
        requirePort(sessionId)
        return sessions.getOrPut(sessionId) {
            val transport =
                object : ByteTransport {
                    override fun write(data: ByteArray) {
                        SerialPortManager.writeBytes(sessionId, data, timeoutMs = 10_000)
                    }

                    override fun read(
                        maxBytes: Int,
                        timeoutMs: Int,
                    ): ByteArray = SerialPortManager.readBytesBlocking(sessionId, maxBytes, timeoutMs)
                }
            FlipperRpcSession(transport)
        }
    }

    /** Runs [block] on the cached session; any failure evicts it (framing may be poisoned). */
    private inline fun <T> withSession(
        sessionId: String,
        block: (FlipperRpcSession) -> T,
    ): T {
        try {
            return block(rpcSession(sessionId))
        } catch (e: Exception) {
            sessions.remove(sessionId)
            throw e
        }
    }

    fun ping(
        sessionId: String,
        dataHex: String?,
        timeoutMs: Long,
    ): JsonValue {
        val data =
            dataHex?.takeIf { it.isNotBlank() }?.let { usbHexDecode(it) }
                ?: byteArrayOf(0x2A)
        val echoed = withSession(sessionId) { it.ping(data, timeoutMs) }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "sentHex" to JsonString(usbHexEncode(data)),
                "echoedHex" to JsonString(usbHexEncode(echoed)),
                "echoMatches" to JsonBool(echoed.contentEquals(data)),
            ),
        )
    }

    fun deviceInfo(
        sessionId: String,
        timeoutMs: Long,
    ): JsonValue {
        val info = withSession(sessionId) { it.deviceInfo(timeoutMs) }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "info" to
                    JsonObject(
                        info.entries.associate { (k, v) -> k to JsonString(v) },
                    ),
            ),
        )
    }

    fun protobufVersion(
        sessionId: String,
        timeoutMs: Long,
    ): JsonValue {
        val (major, minor) = withSession(sessionId) { it.protobufVersion(timeoutMs) }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "major" to JsonNumber(major.toString()),
                "minor" to JsonNumber(minor.toString()),
            ),
        )
    }

    fun storageInfo(
        sessionId: String,
        path: String,
        timeoutMs: Long,
    ): JsonValue {
        val (total, free) = withSession(sessionId) { it.storageInfo(path, timeoutMs) }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "path" to JsonString(path),
                "totalSpace" to JsonNumber(total.toString()),
                "freeSpace" to JsonNumber(free.toString()),
            ),
        )
    }

    fun storageList(
        sessionId: String,
        path: String,
        timeoutMs: Long,
    ): JsonValue {
        val entries = withSession(sessionId) { it.storageList(path, timeoutMs) }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "path" to JsonString(path),
                "count" to JsonNumber(entries.size.toString()),
                "entries" to
                    JsonArray(
                        entries.map { entry ->
                            JsonObject(
                                linkedMapOf<String, JsonValue>(
                                    "name" to JsonString(entry.name),
                                    "isDirectory" to JsonBool(entry.isDirectory),
                                    "size" to JsonNumber(entry.size.toString()),
                                    "md5sum" to JsonString(entry.md5sum ?: ""),
                                ),
                            )
                        },
                    ),
            ),
        )
    }

    fun storageStat(
        sessionId: String,
        path: String,
        timeoutMs: Long,
    ): JsonValue {
        val entry = withSession(sessionId) { it.storageStat(path, timeoutMs) }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "path" to JsonString(path),
                "name" to JsonString(entry.name),
                "isDirectory" to JsonBool(entry.isDirectory),
                "size" to JsonNumber(entry.size.toString()),
                "md5sum" to JsonString(entry.md5sum ?: ""),
            ),
        )
    }

    fun storageRead(
        sessionId: String,
        path: String,
        localPath: String,
        timeoutMs: Long,
    ): JsonValue {
        val target = File(localPath)
        target.parentFile?.mkdirs()
        var written = 0L
        try {
            FileOutputStream(target).use { out ->
                written =
                    withSession(sessionId) { rpc ->
                        rpc.storageRead(path, timeoutMs) { chunk ->
                            out.write(chunk)
                        }
                    }
            }
        } catch (e: Exception) {
            runCatching { target.delete() }
            throw IllegalArgumentException(
                "flipper storage read failed (${e.message}); partial file deleted",
            )
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "path" to JsonString(path),
                "localPath" to JsonString(localPath),
                "bytesWritten" to JsonNumber(written.toString()),
            ),
        )
    }
}
