package com.almushrea.selfdev.security

import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.json.str
import com.almushrea.selfdev.model.FeaturePackage
import java.io.File
import java.security.MessageDigest

object Sha256 {
    fun hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun hex(text: String): String = hex(text.toByteArray(Charsets.UTF_8))
}

object Integrity {
    /**
     * Checksum of a manifest: sha256 over the canonical JSON (sorted keys) of the manifest
     * object with the "checksum" field itself removed. Deterministic across hosts/locales.
     */
    fun manifestChecksum(manifestObject: Map<String, JsonValue>): String {
        val stripped = JsonObject(manifestObject.filterKeys { it != "checksum" })
        return Sha256.hex(MiniJson.canonical(stripped))
    }

    fun checksumOf(pkg: FeaturePackage): String? = pkg.rawObject?.let { manifestChecksum(it) }

    fun verify(pkg: FeaturePackage): Boolean {
        val declared = pkg.checksum ?: return false
        val computed = checksumOf(pkg) ?: return false
        return declared.equals(computed, ignoreCase = true)
    }
}

data class AuditEntry(
    val seq: Long,
    val ts: Long,
    val actor: String,
    val event: String,
    val detail: String,
    val prev: String,
    val hash: String,
)

/**
 * Append-only, hash-chained audit log (one JSON object per line).
 *
 * Tampering with any historical line breaks the chain at that point, which [verify]
 * reports. This is tamper-evidence, not tamper-proofing: the host app owns the file,
 * but any silent edit of history is detectable.
 */
class AuditLog(
    private val file: File,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private var lastHash: String = genesisHash()
    private var nextSeq: Long = 1

    init {
        file.parentFile?.mkdirs()
        val existing = readAll()
        if (existing.isNotEmpty()) {
            val last = existing.last()
            lastHash = last.hash
            nextSeq = last.seq + 1
        }
    }

    @Synchronized
    fun append(
        actor: String,
        event: String,
        detail: String,
    ): AuditEntry {
        val entry =
            AuditEntry(
                seq = nextSeq,
                ts = now(),
                actor = actor,
                event = event,
                detail = detail,
                prev = lastHash,
                hash = "",
            )
        val hashed = entry.copy(hash = entryHash(entry))
        file.appendText(MiniJson.stringify(entryToJson(hashed)) + "\n", Charsets.UTF_8)
        lastHash = hashed.hash
        nextSeq++
        return hashed
    }

    fun readAll(): List<AuditEntry> {
        if (!file.exists()) return emptyList()
        val out = mutableListOf<AuditEntry>()
        file.readLines(Charsets.UTF_8).forEachIndexed { i, line ->
            if (line.isBlank()) return@forEachIndexed
            val parsed =
                try {
                    parseEntry(MiniJson.parse(line))
                } catch (e: Exception) {
                    throw IllegalStateException("audit log line ${i + 1} is corrupt: ${e.message}", e)
                }
            out.add(parsed)
        }
        return out
    }

    /** Returns null when the chain is intact, otherwise a human-readable break description. */
    fun verify(): String? {
        val entries = readAll()
        var prev = genesisHash()
        for ((idx, e) in entries.withIndex()) {
            if (e.seq != (idx + 1).toLong()) return "sequence gap at entry ${idx + 1}: seq=${e.seq}"
            if (e.prev != prev) return "chain break at entry ${idx + 1} (seq=${e.seq}): prev does not match previous hash"
            if (entryHash(e) != e.hash) return "hash mismatch at entry ${idx + 1} (seq=${e.seq}): content was altered after being logged"
            prev = e.hash
        }
        return null
    }

    private fun entryHash(e: AuditEntry): String =
        Sha256.hex(listOf(e.seq.toString(), e.ts.toString(), e.actor, e.event, e.detail, e.prev).joinToString("|"))

    private fun genesisHash(): String = Sha256.hex("andcode-selfdev-audit-genesis-v1")

    private fun entryToJson(e: AuditEntry): JsonObject =
        JsonObject(
            linkedMapOf(
                "seq" to com.almushrea.selfdev.json.JsonNumber(e.seq.toString()),
                "ts" to com.almushrea.selfdev.json.JsonNumber(e.ts.toString()),
                "actor" to JsonString(e.actor),
                "event" to JsonString(e.event),
                "detail" to JsonString(e.detail),
                "prev" to JsonString(e.prev),
                "hash" to JsonString(e.hash),
            ),
        )

    private fun parseEntry(v: JsonValue): AuditEntry {
        val o = v.objEntries()
        return AuditEntry(
            seq =
                (o["seq"] as? com.almushrea.selfdev.json.JsonNumber)?.toLongOrNull()
                    ?: throw IllegalStateException("missing seq"),
            ts = (o["ts"] as? com.almushrea.selfdev.json.JsonNumber)?.toLongOrNull() ?: 0L,
            actor = o.str("actor") ?: "",
            event = o.str("event") ?: "",
            detail = o.str("detail") ?: "",
            prev = o.str("prev") ?: "",
            hash = o.str("hash") ?: "",
        )
    }

    private fun JsonValue.objEntries(): Map<String, JsonValue> =
        (this as? JsonObject)?.entries ?: throw IllegalStateException("audit line is not an object")
}
