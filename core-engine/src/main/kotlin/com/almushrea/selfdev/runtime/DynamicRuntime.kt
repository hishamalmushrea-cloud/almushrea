package com.almushrea.selfdev.runtime

import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.json.asObjectOrNull
import com.almushrea.selfdev.json.toPlainString
import com.almushrea.selfdev.model.ActionSpec
import com.almushrea.selfdev.model.FeaturePackage
import java.io.File

/** Case-sensitivity-free null helper kept local to avoid a confusing name clash in idioms. */
private val JsonNullValue: JsonValue = com.almushrea.selfdev.json.JsonNull

/**
 * The only door from a dynamic feature to the host device. The Android shell implements
 * these primitives against its confined workspace; the runtime checks the feature's
 * granted permission before every call, so a feature cannot widen its own access.
 */
interface HostPrimitives {
    fun filesList(
        path: String,
        filter: String = "",
        sort: String = "asc",
    ): JsonValue

    fun filesRead(path: String): JsonValue

    fun filesWrite(
        path: String,
        content: String,
    ): JsonValue

    fun filesCopy(
        from: String,
        to: String,
    ): JsonValue

    fun filesMove(
        from: String,
        to: String,
    ): JsonValue

    fun filesDelete(path: String): JsonValue

    fun calcEval(expr: String): JsonValue

    // Unrestricted-tier primitives. Defaults delegate guest files to the confined
    // workspace and stub device APIs, so desktop/CLI hosts work unchanged; the
    // Android shell overrides these against the real guest workspace and device APIs.
    fun guestFilesList(
        path: String,
        filter: String = "",
        sort: String = "asc",
    ): JsonValue = filesList(path, filter, sort)

    fun guestFilesRead(path: String): JsonValue = filesRead(path)

    fun guestFilesWrite(
        path: String,
        content: String,
    ): JsonValue = filesWrite(path, content)

    fun guestFilesCopy(
        from: String,
        to: String,
    ): JsonValue = filesCopy(from, to)

    fun guestFilesMove(
        from: String,
        to: String,
    ): JsonValue = filesMove(from, to)

    fun guestFilesDelete(path: String): JsonValue = filesDelete(path)

    fun deviceInfo(): JsonValue =
        JsonObject(
            linkedMapOf<String, JsonValue>(
                "os.name" to JsonString(System.getProperty("os.name") ?: ""),
                "os.version" to JsonString(System.getProperty("os.version") ?: ""),
                "java.version" to JsonString(System.getProperty("java.version") ?: ""),
            ),
        )

    fun usbList(): JsonValue = JsonArray(emptyList())

    fun openApp(packageName: String): JsonValue =
        JsonObject(
            linkedMapOf<String, JsonValue>(
                "error" to JsonString("app.open is not available in this host"),
            ),
        )
}

sealed interface Effect {
    data class Toast(val text: String) : Effect

    data class Navigate(val screen: String) : Effect

    data class OpenUrl(val url: String) : Effect

    data class ToolOutput(val tool: String, val value: JsonValue) : Effect

    data class StateChanged(val key: String, val value: JsonValue) : Effect

    data class Fault(val message: String) : Effect
}

/**
 * Sandboxed interpreter for one active feature version.
 *
 * Safety properties (all covered by tests):
 *  - No reflection, no arbitrary code: only the allowlisted action kinds execute.
 *  - Every dispatch/tool invocation has a hard step budget and a host-call budget.
 *  - Host primitives are reachable only from a declared tool whose permission the
 *    feature was granted; UI clicks go tool-by-tool through the manifest.
 *  - Repeated faults (3) quarantine the runtime instance: it refuses further work
 *    until the user re-activates the feature.
 */
class DynamicRuntime(
    val pkg: FeaturePackage,
    private val host: HostPrimitives,
    private val stateFile: File? = null,
    private val onQuarantine: ((featureId: String) -> Unit)? = null,
) {
    val state: MutableMap<String, JsonValue> = LinkedHashMap(pkg.initialState)

    var faultCount: Int = 0
        private set
    var quarantined: Boolean = false
        private set
    var currentScreen: String = "main"
        private set

    init {
        if ("state.persist" in pkg.permissions) loadPersistedState()
    }

    private fun loadPersistedState() {
        val f = stateFile ?: return
        try {
            if (f.exists()) {
                val parsed = MiniJson.parse(f.readText(Charsets.UTF_8)).asObjectOrNull()
                if (parsed != null) state.putAll(parsed)
            }
        } catch (e: Exception) {
            // Corrupt persisted state must not crash the host: fall back to initialState.
            state.clear()
            state.putAll(pkg.initialState)
        }
    }

    private fun persistState() {
        if ("state.persist" !in pkg.permissions) return
        val f = stateFile ?: return
        try {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(MiniJson.stringify(JsonObject(LinkedHashMap(state))), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                tmp.copyTo(f, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            // Persistence is best-effort; in-memory state remains authoritative for this session.
        }
    }

    fun dispatch(
        actions: List<ActionSpec>,
        inputs: Map<String, String> = emptyMap(),
    ): List<Effect> {
        if (quarantined) return listOf(Effect.Fault("feature '${pkg.id}' is quarantined after repeated faults"))
        val exec = ExecContext(inputs = inputs)
        val effects = mutableListOf<Effect>()
        execute(actions, exec, effects, inTool = null)
        if (exec.mutated) persistState()
        return effects
    }

    /**
     * Invokes a declared tool (from UI via a "tool" action the runtime expands, or directly
     * from an agent/host). Returns the tool result: state["result"] if the script set it,
     * else the last host-primitive result, else null.
     */
    fun invokeTool(
        name: String,
        args: Map<String, String> = emptyMap(),
        inputs: Map<String, String> = emptyMap(),
    ): List<Effect> {
        if (quarantined) return listOf(Effect.Fault("feature '${pkg.id}' is quarantined after repeated faults"))
        val decl =
            pkg.toolByName(name)
                ?: return fault("unknown tool '$name'")
        if (decl.permission !in pkg.permissions) {
            return fault("tool '$name' requires permission '${decl.permission}' which is not granted to '${pkg.id}'")
        }
        val exec = ExecContext(inputs = inputs, invokeArgs = args)
        val effects = mutableListOf<Effect>()
        execute(decl.script, exec, effects, inTool = decl)
        if (exec.mutated) persistState()
        val result = if ("result" in state) state.getValue("result") else exec.lastHostResult ?: JsonNullValue
        effects.add(Effect.ToolOutput(name, result))
        return effects
    }

    private inner class ExecContext(
        val inputs: Map<String, String>,
        val invokeArgs: Map<String, String> = emptyMap(),
    ) {
        var steps = 0
        var hostCalls = 0
        var mutated = false
        var lastHostResult: JsonValue? = null
    }

    private fun fault(message: String): List<Effect> {
        faultCount++
        if (faultCount >= MAX_FAULTS && !quarantined) {
            quarantined = true
            onQuarantine?.invoke(pkg.id)
        }
        return listOf(Effect.Fault(message))
    }

    private fun noteFault(
        effects: MutableList<Effect>,
        message: String,
    ) {
        faultCount++
        effects.add(Effect.Fault(message))
        if (faultCount >= MAX_FAULTS && !quarantined) {
            quarantined = true
            onQuarantine?.invoke(pkg.id)
        }
    }

    private fun execute(
        actions: List<ActionSpec>,
        exec: ExecContext,
        effects: MutableList<Effect>,
        inTool: com.almushrea.selfdev.model.ToolDecl?,
    ) {
        for (action in actions) {
            if (quarantined) return
            exec.steps++
            if (exec.steps > MAX_STEPS) {
                noteFault(effects, "step budget exceeded ($MAX_STEPS) in '${pkg.id}'")
                return
            }
            when (action.kind) {
                "set" -> {
                    val key = action.argString("key")
                    if (key == null) {
                        noteFault(effects, "set without key")
                        continue
                    }
                    val v = resolve(action.args["value"], exec)
                    state[key] = v
                    exec.mutated = true
                    effects.add(Effect.StateChanged(key, v))
                }
                "append" -> {
                    val key = action.argString("key")
                    if (key == null) {
                        noteFault(effects, "append without key")
                        continue
                    }
                    val v = resolve(action.args["value"], exec)
                    val cur = state[key]
                    val next: JsonValue =
                        when (cur) {
                            null -> JsonArray(listOf(v))
                            is JsonArray -> JsonArray(cur.items + v)
                            is JsonString -> JsonString(cur.value + v.toPlainString())
                            else -> {
                                noteFault(effects, "append on non-collection state '$key'")
                                continue
                            }
                        }
                    state[key] = next
                    exec.mutated = true
                    effects.add(Effect.StateChanged(key, next))
                }
                "clear" -> {
                    val key = action.argString("key")
                    if (key == null) {
                        noteFault(effects, "clear without key")
                        continue
                    }
                    state.remove(key)
                    exec.mutated = true
                    effects.add(Effect.StateChanged(key, JsonNullValue))
                }
                "increment" -> {
                    val key = action.argString("key")
                    if (key == null) {
                        noteFault(effects, "increment without key")
                        continue
                    }
                    val by = (action.args["by"] as? JsonNumber)?.toDoubleOrNull() ?: 1.0
                    val cur = (state[key] as? JsonNumber)?.toDoubleOrNull() ?: 0.0
                    val nv = JsonNumber(formatNumber(cur + by))
                    state[key] = nv
                    exec.mutated = true
                    effects.add(Effect.StateChanged(key, nv))
                }
                "toast" -> {
                    val t = resolve(action.args["text"], exec).toPlainString()
                    effects.add(Effect.Toast(t))
                }
                "navigate" -> {
                    val s = action.argString("screen")
                    if (s == null) {
                        noteFault(effects, "navigate without screen")
                        continue
                    }
                    currentScreen = s
                    effects.add(Effect.Navigate(s))
                }
                "openUrl" -> {
                    val u = resolve(action.args["url"], exec).toPlainString()
                    if ("net.openUrl" !in pkg.permissions) {
                        noteFault(effects, "openUrl without net.openUrl permission")
                        continue
                    }
                    if (!u.startsWith("https://")) {
                        noteFault(effects, "openUrl blocked: only https:// is allowed")
                        continue
                    }
                    effects.add(Effect.OpenUrl(u))
                }
                "tool" -> {
                    val n = action.argString("name")
                    if (n == null) {
                        noteFault(effects, "tool without name")
                        continue
                    }
                    if (inTool != null) {
                        noteFault(effects, "tool scripts may not call other tools")
                        continue
                    }
                    val argObj = action.args["args"]?.asObjectOrNull() ?: emptyMap()
                    val resolvedArgs = argObj.entries.associate { (k, v) -> k to resolve(v, exec).toPlainString() }
                    val subEffects = invokeTool(n, resolvedArgs, exec.inputs)
                    effects.addAll(subEffects)
                }
                "host" -> {
                    if (inTool == null) {
                        noteFault(effects, "host action outside a tool script")
                        continue
                    }
                    val prim = action.argString("name")
                    if (prim == null) {
                        noteFault(effects, "host without name")
                        continue
                    }
                    // Defense in depth: primitive permission must equal the tool's declared permission.
                    if (com.almushrea.selfdev.model.HOST_PRIMITIVES[prim] != inTool.permission) {
                        noteFault(effects, "host primitive '$prim' exceeds tool '${inTool.name}' permission '${inTool.permission}'")
                        continue
                    }
                    exec.hostCalls++
                    if (exec.hostCalls > MAX_HOST_CALLS) {
                        noteFault(effects, "host-call budget exceeded")
                        return
                    }
                    val argObj = action.args["args"]?.asObjectOrNull() ?: emptyMap()
                    val into = action.argString("into")
                    val result =
                        try {
                            when (prim) {
                                "files.list" ->
                                    host.filesList(
                                        resolve(argObj["path"], exec).toPlainString(),
                                        resolve(argObj["filter"], exec).toPlainString(),
                                        resolve(argObj["sort"] ?: JsonString("asc"), exec).toPlainString(),
                                    )
                                "files.read" -> host.filesRead(resolve(argObj["path"], exec).toPlainString())
                                "files.write" ->
                                    host.filesWrite(
                                        resolve(argObj["path"], exec).toPlainString(),
                                        resolve(argObj["content"], exec).toPlainString(),
                                    )
                                "files.copy" ->
                                    host.filesCopy(
                                        resolve(argObj["from"], exec).toPlainString(),
                                        resolve(argObj["to"], exec).toPlainString(),
                                    )
                                "files.move" ->
                                    host.filesMove(
                                        resolve(argObj["from"], exec).toPlainString(),
                                        resolve(argObj["to"], exec).toPlainString(),
                                    )
                                "files.delete" -> host.filesDelete(resolve(argObj["path"], exec).toPlainString())
                                "calc.eval" -> host.calcEval(resolve(argObj["expr"], exec).toPlainString())
                                "guest.list" ->
                                    host.guestFilesList(
                                        resolve(argObj["path"], exec).toPlainString(),
                                        resolve(argObj["filter"], exec).toPlainString(),
                                        resolve(argObj["sort"] ?: JsonString("asc"), exec).toPlainString(),
                                    )
                                "guest.read" -> host.guestFilesRead(resolve(argObj["path"], exec).toPlainString())
                                "guest.write" ->
                                    host.guestFilesWrite(
                                        resolve(argObj["path"], exec).toPlainString(),
                                        resolve(argObj["content"], exec).toPlainString(),
                                    )
                                "guest.copy" ->
                                    host.guestFilesCopy(
                                        resolve(argObj["from"], exec).toPlainString(),
                                        resolve(argObj["to"], exec).toPlainString(),
                                    )
                                "guest.move" ->
                                    host.guestFilesMove(
                                        resolve(argObj["from"], exec).toPlainString(),
                                        resolve(argObj["to"], exec).toPlainString(),
                                    )
                                "guest.delete" -> host.guestFilesDelete(resolve(argObj["path"], exec).toPlainString())
                                "device.info" -> host.deviceInfo()
                                "usb.list" -> host.usbList()
                                "intent.openApp" -> host.openApp(resolve(argObj["package"], exec).toPlainString())
                                else -> {
                                    noteFault(effects, "unknown host primitive '$prim'")
                                    continue
                                }
                            }
                        } catch (e: Exception) {
                            noteFault(effects, "host primitive '$prim' failed: ${e.message}")
                            continue
                        }
                    exec.lastHostResult = result
                    if (into != null) {
                        state[into] = result
                        exec.mutated = true
                        effects.add(Effect.StateChanged(into, result))
                    }
                }
                else -> noteFault(effects, "unknown action kind '${action.kind}'")
            }
        }
    }

    private fun resolve(
        value: JsonValue?,
        exec: ExecContext,
    ): JsonValue {
        if (value == null) return JsonNullValue
        val obj = value.asObjectOrNull()
        if (obj != null && obj.size == 1) {
            when {
                obj.containsKey("\$state") -> {
                    val key = (obj["\$state"] ?: JsonNullValue).toPlainString()
                    return state[key] ?: JsonNullValue
                }
                obj.containsKey("\$input") -> {
                    val key = (obj["\$input"] ?: JsonNullValue).toPlainString()
                    // Hosts mirror text-field edits into state["input:<nodeId>"]; the explicit
                    // inputs map (one-shot dispatch parameters) takes precedence when present.
                    val mirrored = (state["input:$key"] as? JsonString)?.value
                    return JsonString(exec.inputs[key] ?: mirrored ?: "")
                }
                obj.containsKey("\$arg") -> {
                    val key = (obj["\$arg"] ?: JsonNullValue).toPlainString()
                    return JsonString(exec.invokeArgs[key] ?: "")
                }
            }
        }
        return when (value) {
            is JsonObject -> JsonObject(value.entries.mapValues { resolve(it.value, exec) })
            is JsonArray -> JsonArray(value.items.map { resolve(it, exec) })
            else -> value
        }
    }

    companion object {
        const val MAX_STEPS = 64
        const val MAX_HOST_CALLS = 16
        const val MAX_FAULTS = 3

        fun formatNumber(d: Double): String = if (d == d.toLong().toDouble() && d.isFinite()) d.toLong().toString() else d.toString()
    }
}

/**
 * Safe arithmetic evaluator for the calc.eval primitive: + - * / parentheses and unary
 * minus only. No identifiers, no functions, no evaluation of anything else — by
 * construction it cannot execute code. Division by zero and malformed input yield a
 * JsonString starting with "error:".
 */
object SafeCalc {
    fun evaluate(expr: String): JsonValue {
        return try {
            val p = Parser(expr)
            val v = p.parseExpr()
            p.skipWs()
            if (!p.atEnd()) return JsonString("error: trailing characters")
            JsonNumber(DynamicRuntime.formatNumber(v))
        } catch (e: CalcException) {
            JsonString("error: ${e.message}")
        }
    }

    private class CalcException(msg: String) : Exception(msg)

    private class Parser(private val s: String) {
        var pos = 0

        fun atEnd(): Boolean = pos >= s.length

        fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun parseExpr(): Double {
            var v = parseTerm()
            while (true) {
                skipWs()
                if (pos >= s.length) return v
                when (s[pos]) {
                    '+' -> {
                        pos++
                        v += parseTerm()
                    }
                    '-' -> {
                        pos++
                        v -= parseTerm()
                    }
                    else -> return v
                }
            }
        }

        private fun parseTerm(): Double {
            var v = parseFactor()
            while (true) {
                skipWs()
                if (pos >= s.length) return v
                when (s[pos]) {
                    '*' -> {
                        pos++
                        v *= parseFactor()
                    }
                    '/' -> {
                        pos++
                        val d = parseFactor()
                        if (d == 0.0) throw CalcException("division by zero")
                        v /= d
                    }
                    else -> return v
                }
            }
        }

        private fun parseFactor(): Double {
            skipWs()
            if (pos >= s.length) throw CalcException("unexpected end of expression")
            return when (s[pos]) {
                '-' -> {
                    pos++
                    -parseFactor()
                }
                '+' -> {
                    pos++
                    parseFactor()
                }
                '(' -> {
                    pos++
                    val v = parseExpr()
                    skipWs()
                    if (pos >= s.length || s[pos] != ')') throw CalcException("missing ')'")
                    pos++
                    v
                }
                else -> {
                    val start = pos
                    while (pos < s.length && (s[pos].isDigit() || s[pos] == '.')) pos++
                    if (start == pos) throw CalcException("unexpected character '${s[pos]}'")
                    s.substring(start, pos).toDoubleOrNull() ?: throw CalcException("bad number")
                }
            }
        }
    }
}
