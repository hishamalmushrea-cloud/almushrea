package com.almushrea.selfdev.env

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.PublicKey
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/**
 * Pure SSH host-key fingerprinting + trust-on-first-use (TOFU) policy
 * (Phase 2.2). The Android shell owns the sshj client and the known-hosts
 * file; this object owns fingerprint formats and the accept/reject decision
 * so unknown/changed-host handling is unit-testable without a network.
 */
object SshFingerprints {
    /**
     * SHA256 fingerprint, OpenSSH style (base64, unpadded) for RSA keys —
     * byte-compatible with `ssh-keygen` / `SHA256:` host fingerprints. For
     * other key types the SHA256 of the encoded public key is used; it is
     * not the OpenSSH blob format but is stable, which is all TOFU matching
     * against our own stored values (and values learned from a first call)
     * requires. An externally supplied OpenSSH fingerprint for a non-RSA
     * host will simply not match — callers learn the fingerprint from the
     * first connection's result and pin it thereafter.
     */
    fun fingerprint(key: PublicKey): String {
        if (key is RSAPublicKey) return rsaFingerprint(key)
        val digest = MessageDigest.getInstance("SHA-256").digest(key.encoded ?: ByteArray(0))
        return Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    fun rsaFingerprint(key: RSAPublicKey): String {
        val out = ByteArrayOutputStream()

        fun writeString(value: ByteArray) {
            out.write((value.size ushr 24) and 0xFF)
            out.write((value.size ushr 16) and 0xFF)
            out.write((value.size ushr 8) and 0xFF)
            out.write(value.size and 0xFF)
            out.write(value)
        }
        writeString("ssh-rsa".toByteArray(Charsets.US_ASCII))
        writeString(key.publicExponent.toByteArray())
        writeString(key.modulus.toByteArray())
        val digest = MessageDigest.getInstance("SHA-256").digest(out.toByteArray())
        return Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    fun normalize(value: String): String = value.trim().removePrefix("SHA256:").trimEnd('=')

    fun matches(
        actual: String,
        expected: String,
    ): Boolean =
        MessageDigest.isEqual(
            normalize(actual).toByteArray(Charsets.US_ASCII),
            normalize(expected).toByteArray(Charsets.US_ASCII),
        )
}

enum class HostKeyDecision {
    /** Caller supplied an expected fingerprint and it matched. */
    PINNED_MATCH,

    /** Caller supplied an expected fingerprint and it did NOT match. */
    PINNED_MISMATCH,

    /** Stored known-host fingerprint matches (TOFU continuity). */
    KNOWN_MATCH,

    /** Stored known-host fingerprint differs — possible MITM or reinstalled host. */
    KNOWN_MISMATCH,

    /** No stored fingerprint yet: accept and remember (trust on first use). */
    FIRST_USE,
}

/**
 * Known-hosts store format: one `host<TAB>port<TAB>fingerprint` line per
 * entry. Host comparison is case-insensitive. The Android shell persists
 * this text in app-private storage; parsing/decisions live here.
 */
object KnownSshHosts {
    fun key(
        host: String,
        port: Int,
    ): String = host.trim().lowercase() + ":" + port

    fun parse(text: String): MutableMap<String, String> {
        val out = mutableMapOf<String, String>()
        for (raw in text.lineSequence()) {
            val parts = raw.split('\t')
            if (parts.size != 3) continue
            val host = parts[0].trim()
            val port = parts[1].trim().toIntOrNull() ?: continue
            val fingerprint = parts[2].trim()
            if (host.isEmpty() || fingerprint.isEmpty()) continue
            out[key(host, port)] = SshFingerprints.normalize(fingerprint)
        }
        return out
    }

    fun format(store: Map<String, String>): String =
        store.entries.sortedBy { it.key }.joinToString("\n") { (k, fingerprint) ->
            val sep = k.lastIndexOf(':')
            if (sep < 0) k else k.substring(0, sep) + "\t" + k.substring(sep + 1) + "\t" + fingerprint
        } + if (store.isEmpty()) "" else "\n"

    fun decide(
        stored: Map<String, String>,
        host: String,
        port: Int,
        actualFingerprint: String,
        expectedFingerprint: String?,
    ): HostKeyDecision {
        if (expectedFingerprint != null) {
            return if (SshFingerprints.matches(actualFingerprint, expectedFingerprint)) {
                HostKeyDecision.PINNED_MATCH
            } else {
                HostKeyDecision.PINNED_MISMATCH
            }
        }
        val known = stored[key(host, port)] ?: return HostKeyDecision.FIRST_USE
        return if (SshFingerprints.matches(actualFingerprint, known)) {
            HostKeyDecision.KNOWN_MATCH
        } else {
            HostKeyDecision.KNOWN_MISMATCH
        }
    }

    /** Records an accepted fingerprint (first use or a matching pin) for later calls. */
    fun recordAccepted(
        stored: MutableMap<String, String>,
        host: String,
        port: Int,
        actualFingerprint: String,
    ): MutableMap<String, String> {
        stored[key(host, port)] = SshFingerprints.normalize(actualFingerprint)
        return stored
    }
}
