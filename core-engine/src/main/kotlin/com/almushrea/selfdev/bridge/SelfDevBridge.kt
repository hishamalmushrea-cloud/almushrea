package com.almushrea.selfdev.bridge

import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.json.asObjectOrNull
import com.almushrea.selfdev.json.bool
import com.almushrea.selfdev.json.obj
import com.almushrea.selfdev.json.str
import java.io.File

/**
 * The store port behind [SelfDevBridge]: every operation a guest agent (OpenCode,
 * Claude Code, Antigravity — anything that can speak MCP or write files in the
 * workspace) may ask the host to perform on the dynamic-feature engine.
 * Implementations throw [IllegalArgumentException] with a human-readable message
 * for expected failures; the bridge turns those into error responses.
 */
interface SelfDevBridgeStore {
    fun listFeatures(): JsonValue

    fun getFeature(featureId: String): JsonValue

    fun validatePackage(packageJson: String): JsonValue

    fun installPackage(
        packageJson: String,
        activate: Boolean,
    ): JsonValue

    fun createFromRequest(
        request: String,
        autoActivate: Boolean,
    ): JsonValue

    fun activateFeature(
        featureId: String,
        version: String?,
    ): JsonValue

    fun disableFeature(featureId: String): JsonValue

    fun rollbackFeature(featureId: String): JsonValue

    fun testFeature(
        featureId: String,
        toolName: String?,
        args: Map<String, String>,
    ): JsonValue

    fun auditTail(limit: Int): JsonValue

    fun prepareSourceWorkspace(): JsonValue
}

/**
 * Request/response file bridge between a guest agent and the host app's
 * [SelfDevBridgeStore], mirroring upstream AndCode's ScheduleBridge pattern:
 *
 * - The guest MCP server (or any agent with file tools) writes a request to
 *   `<workspace>/.and-code/selfdev-bridge/pending/<id>.json`:
 *   `{"op": "installPackage", "args": {"packageJson": "…", "activate": true}, "createdAtMs": …}`
 * - The host polls, executes, deletes the request FIRST (so a crash can never re-run a
 *   mutation), then writes `responses/<id>.json`:
 *   `{"ok": true, "data": …, "at": …}` or `{"ok": false, "error": "…", "at": …}`
 * - Requests older than [REQUEST_EXPIRES_AFTER_MILLIS] are dropped unanswered-and-error,
 *   not executed late: the caller has already timed out and been told it failed.
 *
 * [isMutationEnabled] is the user's kill switch for guest-initiated changes: when off,
 * read-only operations (list/get/validate/audit) still work, every mutation is refused.
 * This class is pure JVM (java.io + MiniJson only) so it unit-tests on desktop exactly
 * as it runs inside the Android app.
 */
class SelfDevBridge(
    workspaceDir: File,
    private val store: SelfDevBridgeStore,
    private val isMutationEnabled: () -> Boolean = { true },
    private val pollIntervalMillis: Long = POLL_INTERVAL_MILLIS,
    private val staleAfterMillis: Long = STALE_AFTER_MILLIS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    val bridgeDir: File = File(workspaceDir, BRIDGE_RELATIVE_PATH)

    /**
     * Blocking poll loop; [active] reports whether a guest could be talking right now
     * (app foreground or agent work in flight). The Android shell launches this on an
     * IO dispatcher and feeds it from its foreground/work flows.
     */
    fun runWhile(active: () -> Boolean) {
        while (true) {
            try {
                if (active()) pollOnce()
            } catch (e: Exception) {
                // A single bad request or IO hiccup must never kill the bridge.
            }
            try {
                Thread.sleep(pollIntervalMillis)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    /** Handles every currently pending request and prunes stale files. One-shot, testable. */
    fun pollOnce() {
        if (!bridgeDir.isDirectory) return
        val pendingDir = File(bridgeDir, "pending")
        val responsesDir = File(bridgeDir, "responses")
        val now = clock()
        val files =
            pendingDir.listFiles().orEmpty()
                .filter { it.extension == "json" }
                .sortedBy { it.name }
        for (file in files) handlePending(file, responsesDir, now)
        pruneStale(pendingDir, now)
        pruneStale(responsesDir, now)
    }

    private fun handlePending(
        file: File,
        responsesDir: File,
        now: Long,
    ) {
        val requestId = file.nameWithoutExtension
        val request =
            try {
                MiniJson.parse(file.readText(Charsets.UTF_8)).asObjectOrNull()
            } catch (e: Exception) {
                null
            }
        if (request == null) {
            file.delete()
            writeResponse(responsesDir, requestId, errorResponse("Malformed request"), now)
            return
        }
        val createdAtMs = (request["createdAtMs"] as? JsonNumber)?.toLongOrNull() ?: 0L
        if (createdAtMs > 0L && now - createdAtMs > REQUEST_EXPIRES_AFTER_MILLIS) {
            file.delete()
            writeResponse(
                responsesDir,
                requestId,
                errorResponse("Request expired before the app could handle it"),
                now,
            )
            return
        }
        val response =
            try {
                execute(request)
            } catch (e: IllegalArgumentException) {
                errorResponse(e.message ?: "invalid request")
            } catch (e: Exception) {
                errorResponse(e.message ?: e.javaClass.simpleName)
            }
        // Delete before replying: a crash here must never re-run a mutation.
        file.delete()
        writeResponse(responsesDir, requestId, response, now)
    }

    private fun execute(request: Map<String, JsonValue>): JsonObject {
        val op = request.str("op") ?: throw IllegalArgumentException("missing op")
        val args = request.obj("args") ?: emptyMap()
        if (op in MUTATING_OPS && !isMutationEnabled()) {
            throw IllegalArgumentException(
                "Self-Dev agent tools are disabled (toggle them in AndCode Settings → Self-Dev)",
            )
        }
        val data: JsonValue =
            when (op) {
                "listFeatures" -> store.listFeatures()
                "getFeature" -> store.getFeature(required(args, "featureId"))
                "validatePackage" -> store.validatePackage(required(args, "packageJson"))
                "installPackage" ->
                    store.installPackage(
                        required(args, "packageJson"),
                        args.bool("activate", false),
                    )
                "createFromRequest" ->
                    store.createFromRequest(
                        required(args, "request"),
                        args.bool("autoActivate", false),
                    )
                "activateFeature" ->
                    store.activateFeature(
                        required(args, "featureId"),
                        args.str("version"),
                    )
                "disableFeature" -> store.disableFeature(required(args, "featureId"))
                "rollbackFeature" -> store.rollbackFeature(required(args, "featureId"))
                "testFeature" ->
                    store.testFeature(
                        required(args, "featureId"),
                        args.str("toolName"),
                        stringArgs(args.obj("toolArgs")),
                    )
                "auditTail" -> store.auditTail((args["limit"] as? JsonNumber)?.toLongOrNull()?.toInt() ?: 25)
                "prepareSourceWorkspace" -> store.prepareSourceWorkspace()
                else -> throw IllegalArgumentException("unknown operation: $op")
            }
        return JsonObject(mapOf("ok" to JsonBool(true), "data" to data))
    }

    private fun required(
        args: Map<String, JsonValue>,
        key: String,
    ): String =
        args.str(key)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("$key is required")

    private fun stringArgs(obj: Map<String, JsonValue>?): Map<String, String> =
        (obj ?: emptyMap()).entries.associate { (k, v) ->
            k to
                when (v) {
                    is JsonString -> v.value
                    is JsonNumber -> v.raw
                    is JsonBool -> v.value.toString()
                    else -> MiniJson.canonical(v)
                }
        }

    private fun errorResponse(message: String): JsonObject = JsonObject(mapOf("ok" to JsonBool(false), "error" to JsonString(message)))

    private fun writeResponse(
        responsesDir: File,
        requestId: String,
        payload: JsonObject,
        now: Long,
    ) {
        responsesDir.mkdirs()
        val withAt = LinkedHashMap(payload.entries).apply { put("at", JsonNumber(now.toString())) }
        val target = File(responsesDir, "$requestId.json")
        val tmp = File(responsesDir, "$requestId.json.tmp")
        tmp.writeText(MiniJson.stringify(JsonObject(withAt)), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun pruneStale(
        dir: File,
        now: Long,
    ) {
        val files =
            dir.listFiles().orEmpty().filter {
                it.name.endsWith(".json") || it.name.endsWith(".json.tmp")
            }
        for (file in files) {
            if (now - file.lastModified() > staleAfterMillis) file.delete()
        }
    }

    companion object {
        /** Path under the workspace (guest-visible at /workspace) where the MCP server writes. */
        const val BRIDGE_RELATIVE_PATH = ".and-code/selfdev-bridge"
        const val POLL_INTERVAL_MILLIS = 800L
        const val STALE_AFTER_MILLIS = 15 * 60_000L

        /** Just past the guest server's 90 s reply timeout (andcode-selfdev-mcp.py). */
        const val REQUEST_EXPIRES_AFTER_MILLIS = 95_000L

        val MUTATING_OPS: Set<String> =
            setOf(
                "installPackage",
                "createFromRequest",
                "activateFeature",
                "disableFeature",
                "rollbackFeature",
                "testFeature",
                "prepareSourceWorkspace",
            )
    }
}
