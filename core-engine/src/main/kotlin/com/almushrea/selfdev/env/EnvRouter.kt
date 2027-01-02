package com.almushrea.selfdev.env

import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.str
import com.almushrea.selfdev.json.toPlainString

/**
 * Executes external-environment tools behind the user's switches.
 *
 * [EnvExecutor] is the Android shell's implementation (ADB/USB/network/SSH/Termux
 * against device APIs). This router owns policy, identically on every host:
 * master switch → per-capability switch → execute. That is the whole gate, by
 * design: the user opts in per capability once (External Access screen), and the
 * guest agent then acts **autonomously** — no per-call confirmation prompt.
 * Every executed call and every refusal is audit-logged via [audit] with a
 * one-line summary, so activity stays reviewable after the fact; flipping a
 * switch off is the instant kill switch.
 *
 * Responses use the bridge envelope `{ok:true,data}` / `{ok:false,error}` so the
 * guest proxy can surface both uniformly.
 */
interface EnvExecutor {
    fun execute(
        tool: String,
        args: Map<String, JsonValue>,
    ): JsonValue
}

class EnvRouter(
    private val executor: EnvExecutor,
    private val isMasterEnabled: () -> Boolean,
    private val isCapabilityEnabled: (EnvCapability) -> Boolean,
    private val audit: (event: String, detail: String) -> Unit = { _, _ -> },
) {
    fun handle(
        tool: String,
        args: Map<String, JsonValue>,
    ): JsonValue {
        val def =
            envToolByName(tool)
                ?: return errorJson("unknown tool: $tool")
        if (!isMasterEnabled()) {
            audit("env.refused.disabled", tool)
            return errorJson(
                "External Environment bridge is off. Enable it in AndCode → " +
                    "External Access, then retry.",
            )
        }
        if (def.dangerous && !isDangerAcknowledged(args)) {
            audit("env.refused.dangerous", tool)
            return errorJson(
                "Tool $tool is flagged dangerous (it mutates state on another " +
                    "system). Retry with acknowledgeDangerous=true to confirm " +
                    "this is intended. This is an agent-side acknowledgement, " +
                    "not a user confirmation prompt.",
            )
        }
        if (!isCapabilityEnabled(def.capability)) {
            audit("env.refused.capability", "$tool (${def.capability.displayName} capability off)")
            return errorJson(
                "${def.capability.displayName} access is disabled. Enable it in " +
                    "AndCode → External Access → ${def.capability.displayName}.",
            )
        }
        return try {
            val data = executor.execute(tool, args)
            audit("env.call", summarize(tool, args))
            JsonObject(mapOf("ok" to JsonBool(true), "data" to data))
        } catch (e: IllegalArgumentException) {
            errorJson(e.message ?: "invalid arguments for $tool")
        } catch (e: Exception) {
            errorJson("tool $tool failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun isDangerAcknowledged(args: Map<String, JsonValue>): Boolean = (args["acknowledgeDangerous"] as? JsonBool)?.value == true

    /** One-line human-readable summary of a call, used for the audit log. */
    fun summarize(
        tool: String,
        args: Map<String, JsonValue>,
    ): String {
        val interesting =
            listOf(
                "endpoint",
                "host",
                "port",
                "command",
                "path",
                "localPath",
                "remotePath",
                "mac",
                "package",
                "user",
                "ports",
                "type",
                "x",
                "y",
            )
        val parts =
            interesting.mapNotNull { key ->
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
                "error" to JsonString(message),
            ),
        )
}

/** Convenience accessor used by executors to pull a required string argument. */
fun envRequired(
    args: Map<String, JsonValue>,
    key: String,
): String =
    args.str(key)?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("$key is required")

/** Optional string argument with a default. */
fun envOptional(
    args: Map<String, JsonValue>,
    key: String,
    default: String = "",
): String = args.str(key) ?: default
