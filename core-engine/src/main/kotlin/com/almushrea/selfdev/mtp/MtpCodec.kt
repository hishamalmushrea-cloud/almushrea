package com.almushrea.selfdev.mtp

import java.io.ByteArrayOutputStream

/**
 * MTP/PTP wire codec (pure): container framing and the operation/response
 * codes the Android MTP client uses. Container layout (all little-endian):
 * u32 totalLength (incl. 12-byte header) | u16 type | u16 code |
 * u32 transactionId | payload…
 *
 * Keeping the codec pure means framing bugs surface in desktop unit tests
 * instead of on a cable. The Android transport (bulk endpoints, session
 * state, file streaming) lives in `feature/usb/MtpClient.kt`.
 */
object MtpContainerType {
    const val REQUEST = 1
    const val DATA = 2
    const val RESPONSE = 3
}

object MtpOp {
    const val GET_DEVICE_INFO = 0x1001
    const val OPEN_SESSION = 0x1002
    const val CLOSE_SESSION = 0x1003
    const val GET_STORAGE_IDS = 0x1004
    const val GET_STORAGE_INFO = 0x1005
    const val GET_NUM_OBJECTS = 0x1006
    const val GET_OBJECT_HANDLES = 0x1007
    const val GET_OBJECT_INFO = 0x1008
    const val GET_OBJECT = 0x1009
    const val DELETE_OBJECT = 0x100B
    const val SEND_OBJECT_INFO = 0x100C
    const val SEND_OBJECT = 0x100D
}

object MtpResponse {
    const val OK = 0x2001
    const val GENERAL_ERROR = 0x2002
    const val SESSION_NOT_OPEN = 0x2003
    const val INVALID_TRANSACTION_ID = 0x2004
    const val OPERATION_NOT_SUPPORTED = 0x2005
    const val PARAMETER_NOT_SUPPORTED = 0x2006
    const val INCOMPLETE_TRANSFER = 0x2007
    const val INVALID_STORAGE_ID = 0x2008
    const val INVALID_OBJECT_HANDLE = 0x2009
    const val DEVICE_BUSY = 0x2010

    fun name(code: Int): String =
        when (code) {
            OK -> "OK"
            GENERAL_ERROR -> "GeneralError"
            SESSION_NOT_OPEN -> "SessionNotOpen"
            INVALID_TRANSACTION_ID -> "InvalidTransactionId"
            OPERATION_NOT_SUPPORTED -> "OperationNotSupported"
            PARAMETER_NOT_SUPPORTED -> "ParameterNotSupported"
            INCOMPLETE_TRANSFER -> "IncompleteTransfer"
            INVALID_STORAGE_ID -> "InvalidStorageId"
            INVALID_OBJECT_HANDLE -> "InvalidObjectHandle"
            DEVICE_BUSY -> "DeviceBusy"
            else -> "Unknown(0x%04x)".format(code)
        }
}

data class MtpContainerHeader(
    val length: Int,
    val type: Int,
    val code: Int,
    val transactionId: Int,
) {
    val payloadLength: Int get() = (length - HEADER_SIZE).coerceAtLeast(0)

    companion object {
        const val HEADER_SIZE = 12
    }
}

fun encodeMtpContainer(
    type: Int,
    code: Int,
    transactionId: Int,
    payload: ByteArray = ByteArray(0),
): ByteArray {
    val total = MtpContainerHeader.HEADER_SIZE + payload.size
    val out = ByteArray(total)
    putU32(out, 0, total)
    putU16(out, 4, type)
    putU16(out, 6, code)
    putU32(out, 8, transactionId)
    payload.copyInto(out, MtpContainerHeader.HEADER_SIZE)
    return out
}

fun parseMtpHeader(header: ByteArray): MtpContainerHeader {
    require(header.size >= MtpContainerHeader.HEADER_SIZE) {
        "MTP header needs ${MtpContainerHeader.HEADER_SIZE} bytes, got ${header.size}"
    }
    return MtpContainerHeader(
        length = u32At(header, 0).toInt(),
        type = u16At(header, 4),
        code = u16At(header, 6),
        transactionId = u32At(header, 8).toInt(),
    )
}

/** u32 little-endian parameter payload (session ids, storage ids, handles). */
fun mtpU32Payload(vararg values: Int): ByteArray {
    val out = ByteArray(values.size * 4)
    values.forEachIndexed { index, value -> putU32(out, index * 4, value) }
    return out
}

/** Parses a u32-array payload (GetStorageIDs / GetObjectHandles), ignoring a partial tail. */
fun parseMtpU32List(payload: ByteArray): List<Long> {
    val count = payload.size / 4
    return (0 until count).map { u32At(payload, it * 4) }
}

fun u16At(
    bytes: ByteArray,
    offset: Int,
): Int = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

fun u32At(
    bytes: ByteArray,
    offset: Int,
): Long =
    (bytes[offset].toLong() and 0xFF) or
        ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
        ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
        ((bytes[offset + 3].toLong() and 0xFF) shl 24)

/** Two u32 parameters encoding a u64 (little-endian halves), as PTP requires. */
fun mtpU64Params(value: Long): ByteArray =
    mtpU32Payload(
        (value and 0xFFFFFFFFL).toInt(),
        ((value ushr 32) and 0xFFFFFFFFL).toInt(),
    )

/**
 * ObjectInfo dataset (PTP layout, as in libmtp `ptp_unpack_OI`): u32 StorageID
 * @0, u16 ObjectFormat @4, u16 ProtectionStatus @6, u32 ObjectSize @8,
 * u16 ThumbFormat @12, u32 ThumbSize @14, u32 pix fields @18..37,
 * u32 ParentObject @38, u16 AssociationType @42, u32 AssociationDesc @44,
 * u32 SequenceNumber @48, then PTP strings: u8 char-count (incl. NUL) +
 * UTF-16LE chars. Filename first, then CaptureDate, then Keywords.
 * ([compressedSize] is 32-bit in this standard layout; >4 GiB objects are
 * out of scope for this subset.)
 */
data class MtpObjectInfo(
    val storageId: Long,
    val format: Int,
    val compressedSize: Long,
    val parentObject: Long,
    val filename: String,
) {
    companion object {
        const val FORMAT_UNDEFINED = 0x3000
        const val OFFSET_PARENT = 38
        const val OFFSET_FILENAME_COUNT = 52
        const val OFFSET_FILENAME = 53
        const val MAX_U32_SIZE = 0xFFFFFFFFL
    }
}

fun parseObjectInfo(bytes: ByteArray): MtpObjectInfo {
    require(bytes.size >= MtpObjectInfo.OFFSET_FILENAME) {
        "ObjectInfo dataset too small: ${bytes.size} bytes"
    }
    return MtpObjectInfo(
        storageId = u32At(bytes, 0),
        format = u16At(bytes, 4),
        compressedSize = u32At(bytes, 8),
        parentObject = u32At(bytes, MtpObjectInfo.OFFSET_PARENT),
        filename = readPtpString(bytes, MtpObjectInfo.OFFSET_FILENAME_COUNT),
    )
}

/** Reads a PTP string (u8 char count incl. terminating NUL, then UTF-16LE). */
fun readPtpString(
    bytes: ByteArray,
    countOffset: Int,
): String {
    if (countOffset >= bytes.size) return ""
    val charCount = bytes[countOffset].toInt() and 0xFF
    val out = ByteArrayOutputStream()
    for (i in 0 until charCount) {
        val at = countOffset + 1 + i * 2
        if (at + 1 >= bytes.size) break
        val lo = bytes[at].toInt() and 0xFF
        val hi = bytes[at + 1].toInt() and 0xFF
        if (lo == 0 && hi == 0) break
        out.write(lo)
        out.write(hi)
    }
    return String(out.toByteArray(), Charsets.UTF_16LE)
}

fun buildObjectInfo(
    storageId: Long,
    format: Int,
    compressedSize: Long,
    filename: String,
    parentObject: Long = 0,
): ByteArray {
    require(compressedSize in 0..MtpObjectInfo.MAX_U32_SIZE) {
        "object size $compressedSize exceeds standard ObjectInfo 32-bit field"
    }
    require(filename.length < 255) { "filename too long for PTP string" }
    val namePart = ptpStringBytes(filename)
    val emptyString = byteArrayOf(1, 0, 0) // count=1 (NUL char only)
    val out =
        ByteArray(
            MtpObjectInfo.OFFSET_FILENAME_COUNT + namePart.size + emptyString.size * 2,
        )
    putU32(out, 0, storageId.toInt())
    putU16(out, 4, format)
    putU32(out, 8, compressedSize.toInt())
    putU32(out, MtpObjectInfo.OFFSET_PARENT, parentObject.toInt())
    namePart.copyInto(out, MtpObjectInfo.OFFSET_FILENAME_COUNT)
    return out
}

/** PTP string encoding: u8 char count (incl. NUL) + UTF-16LE chars + NUL. */
fun ptpStringBytes(value: String): ByteArray {
    val body = value.toByteArray(Charsets.UTF_16LE)
    val out = ByteArrayOutputStream()
    out.write(value.length + 1)
    out.write(body)
    out.write(0)
    out.write(0)
    return out.toByteArray()
}

fun putU16(
    out: ByteArray,
    offset: Int,
    value: Int,
) {
    out[offset] = (value and 0xFF).toByte()
    out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
}

fun putU32(
    out: ByteArray,
    offset: Int,
    value: Int,
) {
    out[offset] = (value and 0xFF).toByte()
    out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    out[offset + 2] = ((value ushr 16) and 0xFF).toByte()
    out[offset + 3] = ((value ushr 24) and 0xFF).toByte()
}
