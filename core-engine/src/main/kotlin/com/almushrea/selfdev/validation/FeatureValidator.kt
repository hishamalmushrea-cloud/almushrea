package com.almushrea.selfdev.validation

import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNull
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.model.ACTION_KINDS
import com.almushrea.selfdev.model.ActionSpec
import com.almushrea.selfdev.model.CoreInfo
import com.almushrea.selfdev.model.FeaturePackage
import com.almushrea.selfdev.model.PermissionCatalog
import com.almushrea.selfdev.model.Semver
import com.almushrea.selfdev.model.UI_NODE_PROPS
import com.almushrea.selfdev.model.UI_NODE_TYPES
import com.almushrea.selfdev.model.UiNode
import com.almushrea.selfdev.security.Integrity

data class CheckResult(val name: String, val passed: Boolean, val detail: String = "")

data class ValidationReport(
    val featureId: String,
    val version: String,
    val checks: List<CheckResult>,
    val errors: List<String>,
    val warnings: List<String>,
) {
    val valid: Boolean get() = errors.isEmpty()

    fun summary(): String =
        buildString {
            append(if (valid) "VALID" else "INVALID")
            append(" $featureId@$version — ${checks.count { it.passed }}/${checks.size} checks passed")
            errors.forEach { append("\n  ERROR: $it") }
            warnings.forEach { append("\n  WARN: $it") }
        }
}

/**
 * Static validation gate every dynamic package must pass before it can be staged,
 * and again (checksum + compatibility) before activation. Pure and side-effect free,
 * so the same code runs on-device and in desktop tests.
 */
object FeatureValidator {
    private val ID_RE = Regex("^[a-z][a-z0-9-]{2,63}$")
    private val NAME_RE = Regex("^[a-zA-Z][a-zA-Z0-9._-]{1,63}$")
    private val KEY_RE = Regex("^[A-Za-z][A-Za-z0-9_.:-]{0,63}$")

    const val MAX_UI_DEPTH = 12
    const val MAX_UI_NODES = 200
    const val MAX_ACTIONS_TOTAL = 2000
    const val MAX_TEXT_LEN = 500

    fun validate(
        pkg: FeaturePackage,
        coreVersion: Semver = Semver.parse(CoreInfo.CORE_API_VERSION)!!,
        approvedPermissions: Set<String>? = null,
    ): ValidationReport {
        val checks = mutableListOf<CheckResult>()
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        fun check(
            name: String,
            cond: Boolean,
            detail: String = "",
        ) {
            checks.add(CheckResult(name, cond, detail))
            if (!cond && detail.isNotBlank()) errors.add("$name: $detail")
        }

        fun warn(
            cond: Boolean,
            msg: String,
        ) {
            if (!cond) warnings.add(msg)
        }

        // Identity & versioning
        check("feature-id-format", ID_RE.matches(pkg.id), "'${pkg.id}' must match ^[a-z][a-z0-9-]{2,63}\$")
        check("name-present", pkg.name.isNotBlank() && pkg.name.length <= 80, "name missing or too long")
        check(
            "core-api-compat",
            pkg.coreApi.allows(coreVersion),
            "requires coreApi '${pkg.coreApi.raw}', host provides ${CoreInfo.CORE_API_VERSION}",
        )
        val checksumDeclared = pkg.checksum
        check("checksum-present", !checksumDeclared.isNullOrBlank(), "manifest has no checksum field")
        if (!checksumDeclared.isNullOrBlank() && pkg.rawObject != null) {
            check(
                "checksum-verifies",
                Integrity.verify(pkg),
                "manifest content does not match its sha256 checksum (tampered or repackaged without re-signing)",
            )
        }

        // Permissions: closed catalog, no unknowns, tools consistent with grants.
        val unknownPerms = pkg.permissions.filter { !PermissionCatalog.isKnown(it) }
        check("permissions-known", unknownPerms.isEmpty(), "unknown permissions: ${unknownPerms.joinToString(", ")}")
        if (approvedPermissions != null) {
            val escalated = pkg.permissions - approvedPermissions
            check(
                "permissions-approved",
                escalated.isEmpty(),
                "requests unapproved permissions: ${escalated.joinToString(", ")}",
            )
        }
        val toolPerms = pkg.tools.map { it.permission }.toSet()
        val toolPermProblems = pkg.tools.filter { !PermissionCatalog.isKnown(it.permission) }.map { it.name }
        check("tool-permissions-known", toolPermProblems.isEmpty(), "tools with unknown permission: ${toolPermProblems.joinToString(", ")}")
        val ungranted = pkg.tools.filter { it.permission !in pkg.permissions }.map { "${it.name}(${it.permission})" }
        check(
            "tool-permissions-granted",
            ungranted.isEmpty(),
            "tools whose permission is not granted to the feature: ${ungranted.joinToString(", ")}",
        )
        warn(
            pkg.permissions.none { it == "files.write:workspace" } || pkg.tools.any { it.permission == "files.write:workspace" },
            "grants files.write:workspace but no tool uses it",
        )

        // Tools
        val dupTools = pkg.tools.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
        check("tool-names-unique", dupTools.isEmpty(), "duplicate tools: ${dupTools.joinToString(", ")}")
        val badToolNames = pkg.tools.filter { !NAME_RE.matches(it.name) }.map { it.name }
        check("tool-names-format", badToolNames.isEmpty(), "bad tool names: ${badToolNames.joinToString(", ")}")

        // Initial state
        val badStateKeys = pkg.initialState.keys.filter { !KEY_RE.matches(it) }
        check("state-keys-format", badStateKeys.isEmpty(), "bad state keys: ${badStateKeys.joinToString(", ")}")
        val badStateValues = pkg.initialState.entries.filter { !isStorableValue(it.value) }.map { it.key }
        check(
            "state-values-storable",
            badStateValues.isEmpty(),
            "state values must be scalars or flat scalar arrays: ${badStateValues.joinToString(", ")}",
        )

        // UI tree + actions (recursive)
        val counter = intArrayOf(0, 0) // nodes, actions
        val uiErrors = mutableListOf<String>()
        validateNode(pkg.ui, 1, counter, pkg, uiErrors)
        check("ui-tree-valid", uiErrors.isEmpty(), uiErrors.take(5).joinToString("; "))
        check("ui-size-bounded", counter[0] <= MAX_UI_NODES, "${counter[0]} nodes > $MAX_UI_NODES")
        check("actions-bounded", counter[1] <= MAX_ACTIONS_TOTAL, "${counter[1]} actions > $MAX_ACTIONS_TOTAL")

        // Tool scripts themselves must obey the same action rules.
        val scriptErrors = mutableListOf<String>()
        counter[1] = 0
        pkg.tools.forEach { tool ->
            tool.script.forEach { a -> validateAction(a, pkg, "tool '${tool.name}'", scriptErrors, counter, inTool = tool) }
        }
        check("tool-scripts-valid", scriptErrors.isEmpty(), scriptErrors.take(5).joinToString("; "))
        check("tool-scripts-bounded", counter[1] <= MAX_ACTIONS_TOTAL, "tool scripts exceed action budget")

        return ValidationReport(pkg.id, pkg.versionRaw, checks, errors, warnings)
    }

    private fun isStorableValue(v: JsonValue): Boolean =
        when (v) {
            is JsonNull, is JsonBool, is JsonNumber -> true
            is JsonString -> v.value.length <= MAX_TEXT_LEN
            is JsonArray ->
                v.items.size <= 500 &&
                    v.items.all { it is JsonString || it is JsonNumber || it is JsonBool || it is JsonNull }
            else -> false
        }

    private fun validateNode(
        node: UiNode,
        depth: Int,
        counter: IntArray,
        pkg: FeaturePackage,
        errors: MutableList<String>,
    ) {
        counter[0]++
        if (depth > MAX_UI_DEPTH) {
            errors.add("ui depth > $MAX_UI_DEPTH at '${node.type}'")
            return
        }
        if (counter[0] > MAX_UI_NODES) {
            errors.add("ui node count > $MAX_UI_NODES")
            return
        }
        if (node.type !in UI_NODE_TYPES) {
            errors.add("unknown ui node type '${node.type}'")
            return
        }
        val allowedProps = UI_NODE_PROPS[node.type] ?: emptySet()
        val badProps = node.props.keys - allowedProps
        if (badProps.isNotEmpty()) errors.add("${node.type} node has disallowed props: ${badProps.joinToString(", ")}")
        if (node.id != null && !KEY_RE.matches(node.id)) errors.add("bad node id '${node.id}'")
        if (node.text != null && node.text.length > MAX_TEXT_LEN) errors.add("${node.type} text exceeds $MAX_TEXT_LEN chars")
        node.onClick.forEach { a -> validateAction(a, pkg, "${node.type}#${node.id ?: "?"}", errors, counter) }
        node.children.forEach { validateNode(it, depth + 1, counter, pkg, errors) }
    }

    private fun validateAction(
        a: ActionSpec,
        pkg: FeaturePackage,
        where: String,
        errors: MutableList<String>,
        counter: IntArray,
        inTool: com.almushrea.selfdev.model.ToolDecl? = null,
    ) {
        counter[1]++
        if (a.kind == "__invalid__") {
            errors.add("$where: malformed action (missing 'do')")
            return
        }
        if (a.kind !in ACTION_KINDS) {
            errors.add("$where: unknown action kind '${a.kind}'")
            return
        }
        if (a.kind == "host") {
            if (inTool == null) {
                errors.add("$where: 'host' actions are only allowed inside a declared tool script")
                return
            }
            val prim = a.argString("name")
            val primPerm = com.almushrea.selfdev.model.HOST_PRIMITIVES[prim]
            if (prim == null || primPerm == null) {
                errors.add("$where: unknown host primitive '$prim'")
            } else if (primPerm != inTool.permission) {
                errors.add(
                    "$where: host primitive '$prim' needs permission '$primPerm' but tool '${inTool.name}' declares '${inTool.permission}'",
                )
            }
            return
        }
        if (a.kind == "tool" && inTool != null) {
            errors.add("$where: tool scripts may not call other tools (recursion is forbidden)")
            return
        }
        when (a.kind) {
            "set", "append", "clear", "increment" -> {
                val key = a.argString("key")
                if (key == null || !KEY_RE.matches(key)) errors.add("$where: '${a.kind}' needs a valid 'key', got '$key'")
            }
            "navigate" -> {
                val s = a.argString("screen")
                if (s == null || !KEY_RE.matches(s)) errors.add("$where: 'navigate' needs a valid 'screen', got '$s'")
            }
            "toast" -> {
                val t = a.argString("text")
                if (t == null) {
                    errors.add("$where: 'toast' needs 'text'")
                } else if (t.length > MAX_TEXT_LEN) {
                    errors.add("$where: toast text too long")
                }
            }
            "openUrl" -> {
                val u = a.argString("url")
                if (u == null || !u.startsWith("https://")) errors.add("$where: 'openUrl' requires an https:// URL, got '$u'")
                if ("net.openUrl" !in pkg.permissions) errors.add("$where: 'openUrl' requires the net.openUrl permission")
            }
            "tool" -> {
                val n = a.argString("name")
                if (n == null || pkg.toolByName(n) == null) errors.add("$where: 'tool' references undeclared tool '$n'")
            }
        }
    }
}
