package com.almushrea.selfdev.mtp

import java.io.ByteArrayOutputStream

/** Byte transport for [MtpProtocol]; Android backs this with bulk endpoints. */
interface MtpTransport {
    fun write(data: ByteArray)

    /** Reads up to [count] bytes; may return fewer (short read) at stream end. */
    fun read(
        count: Int,
        timeoutMs: Int,
    ): ByteArray
}

/** Transfer failure carrying how many object bytes moved before the failure. */
class MtpTransferException(
    message: String,
    val bytesTransferred: Long = 0,
    val objectHandle: Long? = null,
) : IllegalArgumentException(message)

/**
 * Pure MTP/PTP session protocol: OpenSession, GetStorageIDs, GetObjectHandles,
 * GetObjectInfo, GetObject (streamed pull), SendObjectInfo+SendObject
 * (streamed push), CloseSession — with transaction-id verification on every
 * response and container framing handled by the codec.
 *
 * The Android shell (`MtpClient`) adapts bulk endpoints to [MtpTransport] and
 * owns files; everything protocol-shaped lives here so unit tests can drive
 * it against a mock responder (including mid-transfer aborts).
 *
 * Retry/resume honesty: MTP has no standard resume for a failed GetObject —
 * a failed pull restarts from byte 0 on the next call (partial local file is
 * the caller's to delete; the Android client deletes it). GetPartialObject
 * exists in PTP but is not implemented here.
 *
 * Phase 2.2 concurrency: every public operation is @Synchronized on this
 * instance. The transport + transaction-id counter are shared mutable
 * state; concurrent calls (the HTTP bridge serves tools on a thread pool)
 * would otherwise interleave containers and corrupt the session.
 */
class MtpProtocol(
    private val transport: MtpTransport,
    private val sessionId: Int = 1,
) {
    private var tid = 0

    @Synchronized
    fun open(timeoutMs: Int = 5_000) {
        transact(MtpOp.OPEN_SESSION, mtpU32Payload(sessionId), timeoutMs)
    }

    @Synchronized
    fun close(timeoutMs: Int = 2_000) {
        transact(MtpOp.CLOSE_SESSION, mtpU32Payload(sessionId), timeoutMs)
    }

    @Synchronized
    fun storageIds(timeoutMs: Int = 5_000): List<Long> = parseMtpU32List(dataPhase(MtpOp.GET_STORAGE_IDS, ByteArray(0), timeoutMs))

    @Synchronized
    fun objectHandles(
        storageId: Long,
        timeoutMs: Int = 10_000,
    ): List<Long> =
        parseMtpU32List(
            dataPhase(
                MtpOp.GET_OBJECT_HANDLES,
                mtpU32Payload(storageId.toInt(), 0, 0xFFFFFFFF.toInt()),
                timeoutMs,
            ),
        )

    @Synchronized
    fun objectInfo(
        handle: Long,
        timeoutMs: Int = 5_000,
    ): MtpObjectInfo =
        parseObjectInfo(
            dataPhase(MtpOp.GET_OBJECT_INFO, mtpU32Payload(handle.toInt()), timeoutMs),
        )

    /**
     * Streams an object to [sink] in DATA-chunk order. Returns total bytes.
     * When [expectedSize] is known (from a prior GetObjectInfo), the received
     * total is verified against it. Throws [MtpTransferException] on any
     * failure; [MtpTransferException.bytesTransferred] says how much arrived.
     */
    @Synchronized
    fun pull(
        handle: Long,
        expectedSize: Long? = null,
        timeoutMs: Int = 30_000,
        sink: (ByteArray) -> Unit,
    ): Long {
        val transactionId = ++tid
        transport.write(
            encodeMtpContainer(
                MtpContainerType.REQUEST,
                MtpOp.GET_OBJECT,
                transactionId,
                mtpU32Payload(handle.toInt()),
            ),
        )
        var total = 0L
        try {
            while (true) {
                val header = readHeader(timeoutMs)
                verifyTid(header, transactionId)
                when (header.type) {
                    MtpContainerType.DATA -> {
                        var left = header.payloadLength
                        while (left > 0) {
                            val chunk = transport.read(minOf(left, 65_536), timeoutMs)
                            if (chunk.isEmpty()) {
                                throw MtpTransferException(
                                    "MTP pull aborted: device stopped sending data " +
                                        "($total bytes received, $left bytes missing " +
                                        "from current container)",
                                    bytesTransferred = total,
                                )
                            }
                            sink(chunk)
                            total += chunk.size
                            left -= chunk.size
                        }
                    }
                    MtpContainerType.RESPONSE -> {
                        checkResponse(header)
                        break
                    }
                    else -> throw MtpTransferException(
                        "unexpected MTP container type ${header.type} during pull",
                        bytesTransferred = total,
                    )
                }
            }
        } catch (e: MtpTransferException) {
            throw e
        } catch (e: Exception) {
            throw MtpTransferException(
                "MTP pull failed after $total bytes: ${e.message}",
                bytesTransferred = total,
            )
        }
        if (expectedSize != null && total != expectedSize) {
            throw MtpTransferException(
                "MTP pull size mismatch: expected $expectedSize bytes, received $total",
                bytesTransferred = total,
            )
        }
        return total
    }

    /**
     * Sends one object: SendObjectInfo (dataset) → device assigns a handle,
     * then SendObject streams [source] chunks. [source] returns null at EOF.
     * Returns the device-assigned object handle.
     */
    @Synchronized
    fun push(
        storageId: Long,
        format: Int,
        size: Long,
        filename: String,
        parentObject: Long = 0,
        timeoutMs: Int = 10_000,
        source: () -> ByteArray?,
    ): Long {
        require(size >= 0) { "size must be >= 0" }
        val params = mtpU32Payload(storageId.toInt(), format) + mtpU64Params(size)
        val dataset = buildObjectInfo(storageId, format, size, filename, parentObject)
        // Phase 1: SendObjectInfo with dataset; response params carry the handle.
        val infoTid = ++tid
        transport.write(
            encodeMtpContainer(
                MtpContainerType.REQUEST,
                MtpOp.SEND_OBJECT_INFO,
                infoTid,
                params,
            ),
        )
        transport.write(
            encodeMtpContainer(MtpContainerType.DATA, MtpOp.SEND_OBJECT_INFO, infoTid, dataset),
        )
        val infoResponse = readResponse(infoTid, timeoutMs)
        val handle =
            parseResponseParams(infoResponse).firstOrNull()
                ?: throw MtpTransferException(
                    "SendObjectInfo response carried no object handle",
                )

        // Phase 2: SendObject streaming.
        val sendTid = ++tid
        transport.write(
            encodeMtpContainer(MtpContainerType.REQUEST, MtpOp.SEND_OBJECT, sendTid),
        )
        var sent = 0L
        var overflow = false
        try {
            while (true) {
                val chunk = source() ?: break
                if (chunk.isEmpty()) break
                if (sent + chunk.size > size) {
                    // Never send beyond the declared ObjectSize: stop here and
                    // fail below (the device would reject the extra bytes and
                    // the session would desync anyway).
                    overflow = true
                    break
                }
                transport.write(
                    encodeMtpContainer(
                        MtpContainerType.DATA,
                        MtpOp.SEND_OBJECT,
                        sendTid,
                        chunk,
                    ),
                )
                sent += chunk.size
            }
        } catch (e: Exception) {
            // Best-effort drain of the pending SendObject response so the
            // session stays in sync for the next operation (Phase 2.2). The
            // partial device-side object is the caller's to delete via the
            // handle carried on the exception.
            drainResponseBestEffort(sendTid, timeoutMs)
            throw MtpTransferException(
                "MTP push failed after $sent bytes: ${e.message}",
                bytesTransferred = sent,
                objectHandle = handle,
            )
        }
        if (overflow || sent != size) {
            drainResponseBestEffort(sendTid, timeoutMs)
            throw MtpTransferException(
                "MTP push size mismatch: declared $size bytes, source produced $sent" +
                    if (overflow) " (source exceeded declared size; excess not sent)" else "",
                bytesTransferred = sent,
                objectHandle = handle,
            )
        }
        val sendResponse = readResponse(sendTid, timeoutMs)
        try {
            checkResponse(sendResponse.header)
        } catch (e: Exception) {
            throw MtpTransferException(
                "MTP push rejected by device after $sent bytes: ${e.message}",
                bytesTransferred = sent,
                objectHandle = handle,
            )
        }
        return handle
    }

    /**
     * Deletes an object by handle (Phase 2.2 cleanup path for partial
     * device-side objects left by failed pushes). Best-effort at call sites:
     * wrap in runCatching when cleaning up after another failure.
     */
    @Synchronized
    fun deleteObject(
        handle: Long,
        timeoutMs: Int = 5_000,
    ) {
        transact(MtpOp.DELETE_OBJECT, mtpU32Payload(handle.toInt()), timeoutMs)
    }

    /**
     * Reads (and discards) the response for [tid] with a short cap, ignoring
     * every failure. Used after a failed push so an unread response container
     * cannot poison the next operation's header read (transaction mismatch).
     */
    private fun drainResponseBestEffort(
        tid: Int,
        timeoutMs: Int,
    ) {
        try {
            readResponse(tid, minOf(timeoutMs, 1_000))
        } catch (_: Exception) {
            // Device gone or already errored: nothing left to drain.
        }
    }

    // -- internals ----------------------------------------------------------

    private fun transact(
        op: Int,
        payload: ByteArray,
        timeoutMs: Int,
    ) {
        val transactionId = ++tid
        transport.write(
            encodeMtpContainer(MtpContainerType.REQUEST, op, transactionId, payload),
        )
        checkResponse(readResponse(transactionId, timeoutMs).header)
    }

    private fun dataPhase(
        op: Int,
        payload: ByteArray,
        timeoutMs: Int,
    ): ByteArray {
        val transactionId = ++tid
        transport.write(
            encodeMtpContainer(MtpContainerType.REQUEST, op, transactionId, payload),
        )
        val collected = ByteArrayOutputStream()
        while (true) {
            val header = readHeader(timeoutMs)
            verifyTid(header, transactionId)
            when (header.type) {
                MtpContainerType.DATA -> {
                    val data = readExact(header.payloadLength, timeoutMs)
                    if (data.size < header.payloadLength) {
                        throw IllegalArgumentException(
                            "short MTP data phase for op 0x${op.toString(16)}: " +
                                "${data.size}/${header.payloadLength} bytes",
                        )
                    }
                    collected.write(data)
                }
                MtpContainerType.RESPONSE -> {
                    checkResponse(header)
                    return collected.toByteArray()
                }
                else -> throw IllegalArgumentException(
                    "unexpected MTP container type ${header.type} for op 0x${op.toString(16)}",
                )
            }
        }
    }

    private data class HeaderWithParams(
        val header: MtpContainerHeader,
        val params: List<Long>,
    )

    private fun readResponse(
        expectedTid: Int,
        timeoutMs: Int,
    ): HeaderWithParams {
        // Iterative (Phase 2.2): some responders interleave empty DATA
        // containers before the RESPONSE; drain them in a loop instead of
        // unbounded recursion a flooding device could blow the stack with.
        while (true) {
            val header = readHeader(timeoutMs)
            verifyTid(header, expectedTid)
            if (header.type == MtpContainerType.DATA) {
                readExact(header.payloadLength, timeoutMs)
                continue
            }
            if (header.type != MtpContainerType.RESPONSE) {
                throw IllegalArgumentException(
                    "expected MTP response container, got type ${header.type}",
                )
            }
            val params =
                if (header.payloadLength > 0) {
                    parseMtpU32List(readExact(header.payloadLength, timeoutMs))
                } else {
                    emptyList()
                }
            return HeaderWithParams(header, params)
        }
    }

    private fun parseResponseParams(read: HeaderWithParams): List<Long> = read.params

    private fun readHeader(timeoutMs: Int): MtpContainerHeader {
        val bytes = readExact(MtpContainerHeader.HEADER_SIZE, timeoutMs)
        if (bytes.size < MtpContainerHeader.HEADER_SIZE) {
            throw IllegalArgumentException(
                "short MTP header (${bytes.size} bytes) — device may not be speaking MTP",
            )
        }
        return parseMtpHeader(bytes)
    }

    private fun readExact(
        count: Int,
        timeoutMs: Int,
    ): ByteArray {
        if (count <= 0) return ByteArray(0)
        val out = ByteArrayOutputStream()
        var remaining = count
        while (remaining > 0) {
            val chunk = transport.read(minOf(remaining, 65_536), timeoutMs)
            if (chunk.isEmpty()) break
            out.write(chunk)
            remaining -= chunk.size
        }
        return out.toByteArray()
    }

    private fun verifyTid(
        header: MtpContainerHeader,
        expectedTid: Int,
    ) {
        require(header.transactionId == expectedTid) {
            "MTP transaction mismatch: expected $expectedTid, got ${header.transactionId} " +
                "(op 0x${header.code.toString(16)})"
        }
    }

    private fun checkResponse(header: MtpContainerHeader) {
        if (header.type != MtpContainerType.RESPONSE) {
            throw IllegalArgumentException(
                "expected MTP response container, got type ${header.type}",
            )
        }
        if (header.code != MtpResponse.OK) {
            throw IllegalArgumentException(
                "MTP operation 0x${header.code.toString(16)} failed: " +
                    MtpResponse.name(header.code),
            )
        }
    }
}
