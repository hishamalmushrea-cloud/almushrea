package com.almushrea.selfdev.hid

/**
 * Minimal but real HID report-descriptor parser.
 *
 * Walks the HID item stream (short items, long items skipped correctly):
 * tracks the global Report Size /
 * Report Count / Report ID state and accumulates Main-item bit lengths
 * (Input / Output / Feature) per report id. That is exactly what report
 * validation needs: expected byte length per report, whether report ids are
 * used, and input/output/feature inventory.
 *
 * Deliberately tolerant: truncated trailing items stop parsing instead of
 * throwing — a malformed descriptor degrades to partial results (with the
 * counts gathered so far) rather than failing the whole inspection.
 * Pure JVM, unit-tested with synthetic keyboard/mouse descriptors.
 */
data class HidReportInfo(
    val reportId: Int,
    /** Data bits (excluding constant padding) per report kind. */
    val inputBits: Int = 0,
    val outputBits: Int = 0,
    val featureBits: Int = 0,
    /** Constant padding bits (null/data items with the Constant flag). */
    val inputConstantBits: Int = 0,
    val outputConstantBits: Int = 0,
    val featureConstantBits: Int = 0,
) {
    fun inputBytes(): Int = (inputBits + 7) / 8

    fun outputBytes(): Int = (outputBits + 7) / 8

    fun featureBytes(): Int = (featureBits + 7) / 8

    /** Wire length including report-id prefix byte, when ids are in use. */
    fun wireBytes(
        kind: String,
        usesReportIds: Boolean,
    ): Int {
        val bits =
            when (kind) {
                "input" -> inputBits + inputConstantBits
                "output" -> outputBits + outputConstantBits
                else -> featureBits + featureConstantBits
            }
        return (bits + 7) / 8 + if (usesReportIds) 1 else 0
    }
}

data class ParsedHidDescriptor(
    val reports: Map<Int, HidReportInfo>,
    val hasReportIds: Boolean,
    /** First usage page (e.g. 0x01 generic desktop) seen, if any. */
    val firstUsagePage: Int?,
    /** (usagePage, usage) of the first top-level Collection, if any. */
    val topLevelUsage: Pair<Int, Int>?,
) {
    fun report(reportId: Int): HidReportInfo? = reports[reportId]
}

fun parseHidReportDescriptor(bytes: ByteArray): ParsedHidDescriptor {
    var usagePage = 0
    var reportSize = 0
    var reportCount = 0
    var reportId = 0
    // Global-state stack for PUSH/POP (HID spec 6.2.2.7/6.2.2.8).
    val globalStack = ArrayDeque<List<Int>>()
    var hasReportIds = false
    var firstUsagePage: Int? = null
    var topLevelUsage: Pair<Int, Int>? = null
    var sawCollection = false
    var currentUsage: Int? = null

    val acc = mutableMapOf<Int, MutableList<Int>>() // reportId -> [in, out, feat, inConst, outConst, featConst]

    fun bucket(id: Int): MutableList<Int> = acc.getOrPut(id) { MutableList(6) { 0 } }

    var i = 0
    while (i < bytes.size) {
        val prefix = bytes[i].toInt() and 0xFF
        if (prefix == 0xFE) {
            // Long Item: u8 dataSize, u8 tag, then dataSize payload bytes (skipped).
            if (i + 2 >= bytes.size) break
            val dataSize = bytes[i + 1].toInt() and 0xFF
            if (i + 3 + dataSize > bytes.size) break
            i += 3 + dataSize
            continue
        }
        val sizeCode = prefix and 0x03
        val itemSize =
            when (sizeCode) {
                0 -> 0
                1 -> 1
                2 -> 2
                else -> 4
            }
        if (i + 1 + itemSize > bytes.size) break // truncated tail: keep partial results
        val type = (prefix shr 2) and 0x03
        val tag = (prefix shr 4) and 0x0F
        var value = 0
        for (b in 0 until itemSize) {
            value = value or ((bytes[i + 1 + b].toInt() and 0xFF) shl (8 * b))
        }
        val bits = reportSize * reportCount
        when (type) {
            1 ->
                when (tag) { // Global
                    0x4 ->
                        globalStack.addLast( // PUSH
                            listOf(usagePage, reportSize, reportCount, reportId),
                        )
                    0x5 -> { // POP
                        val saved =
                            if (globalStack.isNotEmpty()) {
                                globalStack.removeLast()
                            } else {
                                null
                            }
                        if (saved != null) {
                            usagePage = saved[0]
                            reportSize = saved[1]
                            reportCount = saved[2]
                            reportId = saved[3]
                        }
                    }
                    0x0 -> { // Usage Page
                        usagePage = value
                        if (firstUsagePage == null) firstUsagePage = value
                    }
                    0x7 -> reportSize = value
                    0x8 -> {
                        reportId = value
                        hasReportIds = true
                    }
                    0x9 -> reportCount = value
                }
            2 ->
                when (tag) { // Local
                    0x0 -> currentUsage = value // Usage
                }
            0 ->
                when (tag) { // Main
                    0x8 -> { // Input
                        val bucket = bucket(reportId)
                        if ((value and 0x01) != 0) bucket[3] += bits else bucket[0] += bits
                    }
                    0x9 -> { // Output
                        val bucket = bucket(reportId)
                        if ((value and 0x01) != 0) bucket[4] += bits else bucket[1] += bits
                    }
                    0xB -> { // Feature
                        val bucket = bucket(reportId)
                        if ((value and 0x01) != 0) bucket[5] += bits else bucket[2] += bits
                    }
                    0xA -> { // Collection
                        if (!sawCollection) {
                            sawCollection = true
                            topLevelUsage = usagePage to (currentUsage ?: 0)
                        }
                    }
                }
        }
        i += 1 + itemSize
    }

    val reports =
        acc.mapValues { (id, b) ->
            HidReportInfo(
                reportId = id,
                inputBits = b[0],
                outputBits = b[1],
                featureBits = b[2],
                inputConstantBits = b[3],
                outputConstantBits = b[4],
                featureConstantBits = b[5],
            )
        }
    return ParsedHidDescriptor(reports, hasReportIds, firstUsagePage, topLevelUsage)
}
