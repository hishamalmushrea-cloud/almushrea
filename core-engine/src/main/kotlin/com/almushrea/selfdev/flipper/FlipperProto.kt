package com.almushrea.selfdev.flipper

import java.io.ByteArrayOutputStream

/**
 * Minimal protobuf wire codec + Flipper "Main" message model.
 *
 * Scope is deliberately narrow: only what the implemented Flipper RPC subset
 * needs (varint + length-delimited fields, delimited framing). This is NOT a
 * general protobuf library and does not pretend to be one.
 *
 * Wire facts (from flipperzero-firmware `applications/services/rpc/rpc.c`
 * and flipperzero-protobuf `flipper.proto`/`system.proto`/`storage.proto`):
 * messages are nanopb `PB_Main` encoded with PB_ENCODE_DELIMITED — i.e. a
 * varint byte-length prefix followed by the protobuf payload. Main fields:
 * 1 command_id (uint32), 2 command_status (enum), 3 has_next (bool), and a
 * oneof content (4 empty, 5/6 system ping req/resp, 7/8 storage list,
 * 9/10 storage read, 11 storage write, 19 stop_session, 24/25 storage stat,
 * 28/29 storage info, 32/33 system device info, 39/40 protobuf version,
 * 44/45 power info, ...).
 */
object ProtoWire {
    const val WIRE_VARINT = 0
    const val WIRE_LEN = 2

    fun encodeVarint(
        out: ByteArrayOutputStream,
        value: Long,
    ) {
        var v = value
        while (true) {
            val bits = (v and 0x7F).toInt()
            v = v ushr 7
            if (v == 0L) {
                out.write(bits)
                return
            }
            out.write(bits or 0x80)
        }
    }

    fun encodeTag(
        out: ByteArrayOutputStream,
        field: Int,
        wireType: Int,
    ) {
        encodeVarint(out, ((field shl 3) or wireType).toLong())
    }

    fun varintField(
        field: Int,
        value: Long,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        encodeTag(out, field, WIRE_VARINT)
        encodeVarint(out, value)
        return out.toByteArray()
    }

    fun bytesField(
        field: Int,
        bytes: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        encodeTag(out, field, WIRE_LEN)
        encodeVarint(out, bytes.size.toLong())
        out.write(bytes)
        return out.toByteArray()
    }

    fun stringField(
        field: Int,
        value: String,
    ): ByteArray = bytesField(field, value.toByteArray(Charsets.UTF_8))

    fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    fun encodeDelimited(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        encodeVarint(out, payload.size.toLong())
        out.write(payload)
        return out.toByteArray()
    }
}

/** Cursor reader over one protobuf message. Throws on malformed input. */
class ProtoReader(private val bytes: ByteArray) {
    var pos: Int = 0
        private set

    val exhausted: Boolean get() = pos >= bytes.size

    fun readVarint(): Long {
        var result = 0L
        var shift = 0
        while (pos < bytes.size) {
            val b = bytes[pos].toInt() and 0xFF
            pos++
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
            if (shift >= 64) throw IllegalArgumentException("protobuf varint too long")
        }
        throw IllegalArgumentException("truncated protobuf varint")
    }

    /** Returns (fieldNumber, wireType). */
    fun readTag(): Pair<Int, Int> {
        val tag = readVarint()
        val field = (tag shr 3).toInt()
        val wire = (tag and 0x7).toInt()
        require(field > 0) { "invalid protobuf field number 0" }
        return field to wire
    }

    fun readBytes(): ByteArray {
        val len = readVarint()
        require(len in 0..MAX_FIELD_BYTES) { "protobuf field too large: $len" }
        require(pos + len <= bytes.size) { "truncated protobuf length-delimited field" }
        val out = bytes.copyOfRange(pos, pos + len.toInt())
        pos += len.toInt()
        return out
    }

    fun readString(): String = String(readBytes(), Charsets.UTF_8)

    fun skip(wireType: Int) {
        when (wireType) {
            ProtoWire.WIRE_VARINT -> readVarint()
            ProtoWire.WIRE_LEN -> readBytes()
            1 -> {
                require(pos + 8 <= bytes.size) { "truncated 64-bit field" }
                pos += 8
            }
            5 -> {
                require(pos + 4 <= bytes.size) { "truncated 32-bit field" }
                pos += 4
            }
            else -> throw IllegalArgumentException("unsupported protobuf wire type $wireType")
        }
    }

    companion object {
        const val MAX_FIELD_BYTES = 16 * 1024 * 1024
    }
}

/** Decoded PB_Main envelope. [content] is the raw oneof payload bytes. */
data class FlipperMain(
    val commandId: Int,
    val commandStatus: Int?,
    val hasNext: Boolean,
    val contentField: Int,
    val content: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FlipperMain) return false
        return commandId == other.commandId && commandStatus == other.commandStatus &&
            hasNext == other.hasNext && contentField == other.contentField &&
            content.contentEquals(other.content)
    }

    override fun hashCode(): Int {
        var r = commandId
        r = 31 * r + (commandStatus ?: 0)
        r = 31 * r + hasNext.hashCode()
        r = 31 * r + contentField
        r = 31 * r + content.contentHashCode()
        return r
    }
}

object FlipperProto {
    const val FIELD_COMMAND_ID = 1
    const val FIELD_COMMAND_STATUS = 2
    const val FIELD_HAS_NEXT = 3

    const val CONTENT_EMPTY = 4
    const val CONTENT_SYSTEM_PING_REQUEST = 5
    const val CONTENT_SYSTEM_PING_RESPONSE = 6
    const val CONTENT_STORAGE_LIST_REQUEST = 7
    const val CONTENT_STORAGE_LIST_RESPONSE = 8
    const val CONTENT_STORAGE_READ_REQUEST = 9
    const val CONTENT_STORAGE_READ_RESPONSE = 10
    const val CONTENT_STORAGE_WRITE_REQUEST = 11
    const val CONTENT_STOP_SESSION = 19
    const val CONTENT_STORAGE_STAT_REQUEST = 24
    const val CONTENT_STORAGE_STAT_RESPONSE = 25
    const val CONTENT_STORAGE_INFO_REQUEST = 28
    const val CONTENT_STORAGE_INFO_RESPONSE = 29
    const val CONTENT_SYSTEM_DEVICE_INFO_REQUEST = 32
    const val CONTENT_SYSTEM_DEVICE_INFO_RESPONSE = 33
    const val CONTENT_SYSTEM_PROTOBUF_VERSION_REQUEST = 39
    const val CONTENT_SYSTEM_PROTOBUF_VERSION_RESPONSE = 40

    /** Encodes a Main message (without delimited framing). */
    fun encodeMain(
        commandId: Int,
        contentField: Int,
        content: ByteArray,
        commandStatus: Int? = null,
        hasNext: Boolean = false,
    ): ByteArray {
        val parts = mutableListOf<ByteArray>()
        parts += ProtoWire.varintField(FIELD_COMMAND_ID, commandId.toLong())
        if (commandStatus != null) {
            parts += ProtoWire.varintField(FIELD_COMMAND_STATUS, commandStatus.toLong())
        }
        if (hasNext) {
            parts += ProtoWire.varintField(FIELD_HAS_NEXT, 1)
        }
        parts += ProtoWire.bytesField(contentField, content)
        return ProtoWire.concat(*parts.toTypedArray())
    }

    fun decodeMain(payload: ByteArray): FlipperMain {
        val reader = ProtoReader(payload)
        var commandId = 0
        var status: Int? = null
        var hasNext = false
        var contentField = 0
        var content = ByteArray(0)
        while (!reader.exhausted) {
            val (field, wire) = reader.readTag()
            when (field) {
                FIELD_COMMAND_ID -> {
                    require(wire == ProtoWire.WIRE_VARINT) { "command_id wire type" }
                    commandId = reader.readVarint().toInt()
                }
                FIELD_COMMAND_STATUS -> {
                    require(wire == ProtoWire.WIRE_VARINT) { "command_status wire type" }
                    status = reader.readVarint().toInt()
                }
                FIELD_HAS_NEXT -> {
                    require(wire == ProtoWire.WIRE_VARINT) { "has_next wire type" }
                    hasNext = reader.readVarint() != 0L
                }
                else -> {
                    if (wire == ProtoWire.WIRE_LEN) {
                        contentField = field
                        content = reader.readBytes()
                    } else {
                        reader.skip(wire)
                    }
                }
            }
        }
        return FlipperMain(commandId, status, hasNext, contentField, content)
    }

    fun statusName(code: Int): String =
        when (code) {
            0 -> "OK"
            1 -> "ERROR"
            2 -> "ERROR_DECODE"
            3 -> "ERROR_NOT_IMPLEMENTED"
            4 -> "ERROR_BUSY"
            5 -> "ERROR_STORAGE_NOT_READY"
            6 -> "ERROR_STORAGE_EXIST"
            7 -> "ERROR_STORAGE_NOT_EXIST"
            8 -> "ERROR_STORAGE_INVALID_PARAMETER"
            9 -> "ERROR_STORAGE_DENIED"
            10 -> "ERROR_STORAGE_INVALID_NAME"
            11 -> "ERROR_STORAGE_INTERNAL"
            12 -> "ERROR_STORAGE_NOT_IMPLEMENTED"
            13 -> "ERROR_STORAGE_ALREADY_OPEN"
            14 -> "ERROR_CONTINUOUS_COMMAND_INTERRUPTED"
            15 -> "ERROR_INVALID_PARAMETERS"
            16 -> "ERROR_APP_CANT_START"
            17 -> "ERROR_APP_SYSTEM_LOCKED"
            18 -> "ERROR_STORAGE_DIR_NOT_EMPTY"
            21 -> "ERROR_APP_NOT_RUNNING"
            22 -> "ERROR_APP_CMD_ERROR"
            58 -> "ERROR_GPIO_MODE_INCORRECT"
            59 -> "ERROR_GPIO_UNKNOWN_PIN_MODE"
            else -> "UNKNOWN($code)"
        }
}

/**
 * Streaming delimited-protobuf frame decoder: accepts arbitrary chunk splits
 * (1-byte dribbles, coalesced frames) and yields complete payloads.
 * Oversize/invalid length prefixes throw — delimited framing has no magic
 * resync marker (the firmware likewise latches a decode error), so callers
 * should treat a throw as "session dead, reconnect".
 */
class DelimitedFrameDecoder {
    private var buffer = ByteArray(0)

    fun feed(chunk: ByteArray): List<ByteArray> {
        if (chunk.isNotEmpty()) buffer += chunk
        val frames = mutableListOf<ByteArray>()
        while (true) {
            val header = tryReadVarint(buffer) ?: break
            val (length, headerBytes) = header
            require(length in 0..MAX_FRAME_BYTES) {
                "flipper delimited frame too large: $length bytes"
            }
            if (buffer.size < headerBytes + length) break
            frames += buffer.copyOfRange(headerBytes, headerBytes + length.toInt())
            buffer = buffer.copyOfRange(headerBytes + length.toInt(), buffer.size)
        }
        return frames
    }

    private fun tryReadVarint(bytes: ByteArray): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        for (i in bytes.indices) {
            val b = bytes[i].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return result to (i + 1)
            shift += 7
            if (shift >= 64) throw IllegalArgumentException("flipper frame length varint too long")
        }
        return null
    }

    companion object {
        const val MAX_FRAME_BYTES = 1_048_576
    }
}
