package com.almushrea.selfdev.env

import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.str
import com.almushrea.selfdev.json.toPlainString
import java.util.UUID

/**
 * Executes external-environment tools behind the user's switches.
 *
 * [EnvExecutor] is the Android shell's implementation (ADB/USB/network/SSH/Termux
 * against device APIs). This router owns policy, identically on every host:
 * master switch → per-capability switch → per-call confirmation for dangerous
 * tools → execution. Every decision and call is audit-logged via [audit].
 *
 * Responses use the bridge envelope `{ok:true,data}` / `{ok:false,error}` so the
 * guest proxy can surface both uniformly.
 */
interface EnvExecutor {
    fun execute(tool: String, args: Map<String, JsonValue>): JsonValue
}

class EnvRouter(
    private val executor: EnvExecutor,
    private val gate: ConfirmationGate,
    private val isMasterEnabled: () -> Boolean,
    private val isCapabilityEnabled: (EnvCapability) -> Boolean,
    private val onConfirmationNeeded: (tool: String, summary: String, requestId: String) -> Unit,
    private val audit: (event: String, detail: String) -> Unit = { _, _ -> },
    private val confirmationTimeoutMs: Long = CONFIRMATION_TIMEOUT_MS
) {

    fun handle(tool: String, args: Map<String, JsonValue>): JsonValue {
        val def = envToolByName(tool)
            ?: return errorJson("unknown tool: $tool")
        if (!isMasterEnabled()) {
            audit("env.refused.disabled", tool)
            return errorJson(
                "External Environment bridge is off. Enable it in AndCode → " +
                    "External Access, then retry."
            )
        }
        if (!isCapabilityEnabled(def.capability)) {
            audit("env.refused.capability", "$tool (${def.capability.displayName} capability off)")
            return errorJson(
                "${def.capability.displayName} access is disabled. Enable it in " +
                    "AndCode → External Access → ${def.capability.displayName}."
            )
        }
        if (def.dangerous) {
            val summary = summarize(tool, args)
            val requestId = UUID.randomUUID().toString()
            val approved = gate.awaitApproval(requestId, confirmationTimeoutMs) {
                onConfirmationNeeded(tool, summary, requestId)
            }
            audit(
                if (approved) "env.approved" else "env.denied",
                "$tool $summary"
            )
            if (!approved) {
                return errorJson(
                    "user did not approve $tool (denied or timed out); nothing was executed"
                )
            }
        }
        return try {
            val data = executor.execute(tool, args)
            audit("env.call", tool)
            JsonObject(mapOf("ok" to JsonBool(true), "data" to data))
        } catch (e: IllegalArgumentException) {
            errorJson(e.message ?: "invalid arguments for $tool")
        } catch (e: Exception) {
            errorJson("tool $tool failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** One-line human-readable summary of a call, for the approval prompt and audit. */
    fun summarize(tool: String, args: Map<String, JsonValue>): String {
        val interesting = listOf(
            "endpoint", "host", "port", "command", "path", "localPath", "remotePath",
            "mac", "package", "user", "ports", "type", "x", "y"
        )
        val parts = interesting.mapNotNull { key ->
            args[key]?.let { key to it.toPlainString() }
        }.filter { (_, v) -> v.isNotBlank() && v != "\"\"" }
        val body = parts.joinToString(" ") { (k, v) -> "$k=$v" }
        val text = if (body.isBlank()) tool else "$tool $body"
        return if (text.length > 220) text.take(220) + "…" else text
    }

    private fun errorJson(message: String): JsonObject =
        JsonObject(
            mapOf(
                "ok" to JsonBool(false),
                "error" to JsonString(message)
            )
        )

    companion object {
        /** Approval window: long enough to notice a notification and tap, short enough to fail closed. */
        const val CONFIRMATION_TIMEOUT_MS = 120_000L
    }
}

/** Convenience accessor used by executors to pull a required string argument. */
fun envRequired(args: Map<String, JsonValue>, key: String): String =
    args.str(key)?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("$key is required")

/** Optional string argument with a default. */
fun envOptional(args: Map<String, JsonValue>, key: String, default: String = ""): String =
    args.str(key) ?: default
