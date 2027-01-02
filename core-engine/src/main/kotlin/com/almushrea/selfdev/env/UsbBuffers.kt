package com.almushrea.selfdev.env

/*
 * Byte helpers for the USB raw layer: hex encoding for MCP arguments/results
 * and a capped, thread-safe receive buffer for streaming sessions.
 *
 * Pure JVM so buffer semantics (cap eviction, drain) unit-test on desktop,
 * exactly as the Android session reader uses them on device.
 */

/** Lowercase hex, no separators (e.g. `deadbeef`). */
fun usbHexEncode(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val digits = "0123456789abcdef"
    val out = StringBuilder(bytes.size * 2)
    for (b in bytes) {
        val v = b.toInt() and 0xFF
        out.append(digits[v ushr 4])
        out.append(digits[v and 0x0F])
    }
    return out.toString()
}

/**
 * Parses hex written by an agent: optional `0x` prefix, whitespace and `:`
 * separators tolerated. Throws [IllegalArgumentException] on odd length or
 * non-hex characters — bad input must never silently become wrong bytes sent
 * to a device.
 */
fun usbHexDecode(hex: String): ByteArray {
    val cleaned =
        hex.trim().removePrefix("0x").removePrefix("0X")
            .filter { !it.isWhitespace() && it != ':' }
    if (cleaned.length % 2 != 0) {
        throw IllegalArgumentException("hex string has odd length (${cleaned.length} chars)")
    }
    val out = ByteArray(cleaned.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(cleaned[i * 2], 16)
        val lo = Character.digit(cleaned[i * 2 + 1], 16)
        if (hi < 0 || lo < 0) {
            throw IllegalArgumentException("invalid hex character in: ${hex.take(64)}")
        }
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

/**
 * Capped FIFO receive buffer for a streaming USB session.
 *
 * Appended bytes beyond capacity evict the OLDEST bytes (the newest data is
 * what a logging/analysis consumer wants; [droppedBytes] keeps the loss
 * honest). [drain] removes and returns up to `maxBytes` from the front.
 * All operations are synchronized — the Android reader thread appends while
 * MCP handler threads drain.
 */
class UsbRxBuffer(private val capacityBytes: Int = DEFAULT_CAPACITY) {
    init {
        require(capacityBytes > 0) { "capacityBytes must be positive" }
    }

    private val lock = Any()
    private var data = ByteArray(0)

    @Volatile
    var droppedBytes: Long = 0
        private set

    fun append(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        synchronized(lock) {
            val merged = data + bytes
            if (merged.size > capacityBytes) {
                val overflow = merged.size - capacityBytes
                droppedBytes += overflow.toLong()
                data = merged.copyOfRange(overflow, merged.size)
            } else {
                data = merged
            }
        }
    }

    /** Removes and returns up to [maxBytes] from the front (default: everything). */
    fun drain(maxBytes: Int = Int.MAX_VALUE): ByteArray =
        synchronized(lock) {
            val n = minOf(maxBytes, data.size)
            val out = data.copyOfRange(0, n)
            data = data.copyOfRange(n, data.size)
            out
        }

    fun size(): Int = synchronized(lock) { data.size }

    fun clear() {
        synchronized(lock) { data = ByteArray(0) }
    }

    companion object {
        const val DEFAULT_CAPACITY = 1_048_576 // 1 MiB per session
    }
}
