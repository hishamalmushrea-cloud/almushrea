package com.almushrea.selfdev.flipper

/**
 * Flipper Zero RPC subset session over a byte transport.
 *
 * Implements the real wire protocol (delimited `PB_Main` protobuf, command-id
 * matching, `has_next` streaming, `command_status` errors) for a bounded,
 * read-focused operation set: system ping, device info, protobuf version,
 * storage info/list/stat/read. Write-side storage operations are deliberately
 * NOT offered here yet.
 *
 * Transport contract: [read] blocks up to its timeout and returns 0..maxBytes
 * (empty = nothing arrived in that slice); [write] sends all bytes or throws.
 * The Android shell backs this with the attached CDC serial port.
 *
 * Pure JVM: unit tests drive this against a mock transport that emulates the
 * firmware handlers (same framing/codec) including fragmentation, streaming,
 * errors and silence (timeout). Those tests prove framing/session logic —
 * real-device compatibility still requires hardware.
 */
interface ByteTransport {
    fun write(data: ByteArray)

    /** Returns up to [maxBytes] bytes; empty if nothing arrived within [timeoutMs]. */
    fun read(
        maxBytes: Int,
        timeoutMs: Int,
    ): ByteArray
}

class FlipperRpcException(
    message: String,
    /** Flipper CommandStatus code when the device reported one, else null. */
    val statusCode: Int? = null,
) : IllegalArgumentException(message)

data class FlipperStorageEntry(
    val isDirectory: Boolean,
    val name: String,
    val size: Long,
    val md5sum: String?,
)

class FlipperRpcSession(
    private val transport: ByteTransport,
    private var nextCommandId: Int = 1,
) {
    private val decoder = DelimitedFrameDecoder()

    /** System ping: device echoes [data] back in PingResponse. Returns echoed bytes. */
    fun ping(
        data: ByteArray = byteArrayOf(0x2A),
        timeoutMs: Long = 5_000,
    ): ByteArray {
        val request = ProtoWire.bytesField(1, data)
        val responses =
            call(
                FlipperProto.CONTENT_SYSTEM_PING_REQUEST,
                request,
                timeoutMs,
            )
        val main =
            responses.firstOrNull {
                it.contentField == FlipperProto.CONTENT_SYSTEM_PING_RESPONSE
            } ?: throw FlipperRpcException("flipper ping: no ping response received")
        return parseBytesField(main.content, 1)
    }

    fun protobufVersion(timeoutMs: Long = 5_000): Pair<Int, Int> {
        val responses =
            call(
                FlipperProto.CONTENT_SYSTEM_PROTOBUF_VERSION_REQUEST,
                ByteArray(0),
                timeoutMs,
            )
        val main =
            responses.firstOrNull {
                it.contentField == FlipperProto.CONTENT_SYSTEM_PROTOBUF_VERSION_RESPONSE
            } ?: throw FlipperRpcException("flipper protobuf version: no response received")
        var major = 0
        var minor = 0
        val reader = ProtoReader(main.content)
        while (!reader.exhausted) {
            val (field, wire) = reader.readTag()
            when (field) {
                1 -> major = reader.readVarint().toInt()
                2 -> minor = reader.readVarint().toInt()
                else -> reader.skip(wire)
            }
        }
        return major to minor
    }

    /** Streamed key/value pairs until has_next=false. Later keys overwrite. */
    fun deviceInfo(timeoutMs: Long = 10_000): Map<String, String> {
        val responses =
            call(
                FlipperProto.CONTENT_SYSTEM_DEVICE_INFO_REQUEST,
                ByteArray(0),
                timeoutMs,
            )
        val result = linkedMapOf<String, String>()
        for (main in responses) {
            if (main.contentField != FlipperProto.CONTENT_SYSTEM_DEVICE_INFO_RESPONSE) {
                continue
            }
            var key: String? = null
            var value = ""
            val reader = ProtoReader(main.content)
            while (!reader.exhausted) {
                val (field, wire) = reader.readTag()
                when (field) {
                    1 -> key = reader.readString()
                    2 -> value = reader.readString()
                    else -> reader.skip(wire)
                }
            }
            if (key != null) result[key] = value
        }
        return result
    }

    /** Returns (totalSpace, freeSpace) for [path] ("/ext" or "/int"). */
    fun storageInfo(
        path: String,
        timeoutMs: Long = 5_000,
    ): Pair<Long, Long> {
        val request = ProtoWire.stringField(1, path)
        val responses =
            call(
                FlipperProto.CONTENT_STORAGE_INFO_REQUEST,
                request,
                timeoutMs,
            )
        val main =
            responses.firstOrNull {
                it.contentField == FlipperProto.CONTENT_STORAGE_INFO_RESPONSE
            } ?: throw FlipperRpcException("flipper storage info: no response received")
        var total = 0L
        var free = 0L
        val reader = ProtoReader(main.content)
        while (!reader.exhausted) {
            val (field, wire) = reader.readTag()
            when (field) {
                1 -> total = reader.readVarint()
                2 -> free = reader.readVarint()
                else -> reader.skip(wire)
            }
        }
        return total to free
    }

    /** Streamed directory listing until has_next=false. */
    fun storageList(
        path: String,
        timeoutMs: Long = 10_000,
    ): List<FlipperStorageEntry> {
        val request = ProtoWire.stringField(1, path)
        val responses =
            call(
                FlipperProto.CONTENT_STORAGE_LIST_REQUEST,
                request,
                timeoutMs,
            )
        val entries = mutableListOf<FlipperStorageEntry>()
        for (main in responses) {
            if (main.contentField != FlipperProto.CONTENT_STORAGE_LIST_RESPONSE) continue
            val reader = ProtoReader(main.content)
            while (!reader.exhausted) {
                val (field, wire) = reader.readTag()
                if (field == 1 && wire == ProtoWire.WIRE_LEN) {
                    entries += parseStorageFile(reader.readBytes())
                } else {
                    reader.skip(wire)
                }
            }
        }
        return entries
    }

    fun storageStat(
        path: String,
        timeoutMs: Long = 5_000,
    ): FlipperStorageEntry {
        val request = ProtoWire.stringField(1, path)
        val responses =
            call(
                FlipperProto.CONTENT_STORAGE_STAT_REQUEST,
                request,
                timeoutMs,
            )
        val main =
            responses.firstOrNull {
                it.contentField == FlipperProto.CONTENT_STORAGE_STAT_RESPONSE
            } ?: throw FlipperRpcException("flipper storage stat: no response received")
        val reader = ProtoReader(main.content)
        while (!reader.exhausted) {
            val (field, wire) = reader.readTag()
            if (field == 1 && wire == ProtoWire.WIRE_LEN) {
                return parseStorageFile(reader.readBytes())
            }
            reader.skip(wire)
        }
        throw FlipperRpcException("flipper storage stat: response without file")
    }

    /**
     * Streams a file's bytes to [sink] as ReadResponse chunks arrive.
     * Returns total bytes delivered. On error mid-stream the exception
     * propagates and [sink] keeps the partial data (caller cleans up).
     */
    fun storageRead(
        path: String,
        timeoutMs: Long = 30_000,
        sink: (ByteArray) -> Unit,
    ): Long {
        val request = ProtoWire.stringField(1, path)
        var total = 0L
        call(FlipperProto.CONTENT_STORAGE_READ_REQUEST, request, timeoutMs) { main ->
            if (main.contentField != FlipperProto.CONTENT_STORAGE_READ_RESPONSE) {
                return@call
            }
            val reader = ProtoReader(main.content)
            while (!reader.exhausted) {
                val (field, wire) = reader.readTag()
                if (field == 1 && wire == ProtoWire.WIRE_LEN) {
                    val fileBytes = reader.readBytes()
                    val data = parseFileData(fileBytes)
                    if (data.isNotEmpty()) {
                        sink(data)
                        total += data.size
                    }
                } else {
                    reader.skip(wire)
                }
            }
        }
        return total
    }

    /**
     * One request/response round-trip (possibly multi-message while
     * has_next=true). Unsolicited frames with other command ids are ignored.
     * Throws [FlipperRpcException] on timeout, device error status, or
     * malformed framing.
     *
     * @Synchronized (Phase 2.2): one session owns one byte stream; concurrent
     * calls would interleave frames and corrupt each other's framing. The
     * Android bridge serves tools from a thread pool, so serialization lives
     * here where every caller benefits.
     */
    @Synchronized
    fun call(
        contentField: Int,
        content: ByteArray,
        timeoutMs: Long,
        onMessage: (FlipperMain) -> Unit = {},
    ): List<FlipperMain> {
        val commandId = nextCommandId
        nextCommandId = if (nextCommandId == Int.MAX_VALUE) 1 else nextCommandId + 1
        val payload = FlipperProto.encodeMain(commandId, contentField, content)
        transport.write(ProtoWire.encodeDelimited(payload))
        val deadline = System.currentTimeMillis() + timeoutMs
        val collected = mutableListOf<FlipperMain>()
        var sawFinal = false
        var lastStatus: Int? = null
        while (!sawFinal) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw FlipperRpcException(
                    "flipper RPC timeout after ${timeoutMs}ms awaiting command " +
                        "$commandId (field $contentField)",
                )
            }
            val chunk = transport.read(8192, remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            if (chunk.isEmpty()) continue
            val frames =
                try {
                    decoder.feed(chunk)
                } catch (e: IllegalArgumentException) {
                    throw FlipperRpcException("flipper framing error: ${e.message}")
                }
            for (frame in frames) {
                val main =
                    try {
                        FlipperProto.decodeMain(frame)
                    } catch (e: IllegalArgumentException) {
                        throw FlipperRpcException("flipper protobuf decode error: ${e.message}")
                    }
                if (main.commandId != commandId) continue // unsolicited; ignore
                main.commandStatus?.let { lastStatus = it }
                collected += main
                onMessage(main)
                if (!main.hasNext) sawFinal = true
            }
        }
        lastStatus?.let { status ->
            if (status != 0) {
                throw FlipperRpcException(
                    "flipper command $commandId failed: " +
                        "${FlipperProto.statusName(status)} ($status)",
                    statusCode = status,
                )
            }
        }
        return collected
    }

    private fun parseBytesField(
        message: ByteArray,
        field: Int,
    ): ByteArray {
        val reader = ProtoReader(message)
        while (!reader.exhausted) {
            val (f, wire) = reader.readTag()
            if (f == field && wire == ProtoWire.WIRE_LEN) return reader.readBytes()
            reader.skip(wire)
        }
        return ByteArray(0)
    }

    private fun parseFileData(fileMessage: ByteArray): ByteArray = parseBytesField(fileMessage, 4)

    private fun parseStorageFile(fileMessage: ByteArray): FlipperStorageEntry {
        var isDir = false
        var name = ""
        var size = 0L
        var md5: String? = null
        val reader = ProtoReader(fileMessage)
        while (!reader.exhausted) {
            val (field, wire) = reader.readTag()
            when (field) {
                1 -> isDir = reader.readVarint() == 1L
                2 -> name = reader.readString()
                3 -> size = reader.readVarint()
                5 -> md5 = reader.readString()
                else -> reader.skip(wire)
            }
        }
        return FlipperStorageEntry(isDir, name, size, md5)
    }
}
