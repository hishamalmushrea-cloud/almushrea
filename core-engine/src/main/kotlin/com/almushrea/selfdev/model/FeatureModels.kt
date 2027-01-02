package com.almushrea.selfdev.model

import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.asObjectOrNull

/** Version of the host API that dynamic features are written against. */
object CoreInfo {
    const val CORE_API_VERSION = "1.0.0"
    const val ENGINE_NAME = "AndCode Dynamic Feature Engine"
}

// ------------------------------------------------------------------ Semver

data class Semver(val major: Int, val minor: Int, val patch: Int) : Comparable<Semver> {
    override fun compareTo(other: Semver): Int = compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    fun bumpPatch(): Semver = copy(patch = patch + 1)

    fun bumpMinor(): Semver = Semver(major, minor + 1, 0)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        fun parse(raw: String): Semver? {
            val parts = raw.trim().removePrefix("v").split(".")
            if (parts.size != 3) return null
            val nums = parts.map { it.toIntOrNull() ?: return null }
            if (nums.any { it < 0 }) return null
            return Semver(nums[0], nums[1], nums[2])
        }
    }
}

/** A comma-separated core-API constraint such as ">=1.0.0,<2.0.0". */
data class CoreApiRange(val raw: String, val comparators: List<Pair<String, Semver>>) {
    fun allows(version: Semver): Boolean =
        comparators.all { (op, target) ->
            val c = version.compareTo(target)
            when (op) {
                ">=" -> c >= 0
                ">" -> c > 0
                "<=" -> c <= 0
                "<" -> c < 0
                "==", "=" -> c == 0
                else -> false
            }
        }

    companion object {
        fun parse(raw: String): CoreApiRange? {
            val parts = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) return null
            val ops = listOf(">=", "<=", "==", ">", "<", "=")
            val parsed = mutableListOf<Pair<String, Semver>>()
            for (p in parts) {
                val op = ops.firstOrNull { p.startsWith(it) } ?: return null
                val v = Semver.parse(p.removePrefix(op).trim()) ?: return null
                parsed.add(op to v)
            }
            return CoreApiRange(raw, parsed)
        }
    }
}

// -------------------------------------------------------------- Permissions

/**
 * The closed permission catalog. A dynamic feature can never obtain a capability that is
 * not listed here, and the validator rejects unknown strings outright. This is the sandbox
 * boundary: features reach the host OS only through tools whose permission they declare
 * AND that the user approved when the package was activated.
 */
object PermissionCatalog {
    val ALL: Map<String, String> =
        linkedMapOf(
            "ui.render" to "Render declarative UI inside the app (always granted, no host access)",
            "files.list:workspace" to "List files inside the feature workspace only",
            "files.read:workspace" to "Read files inside the feature workspace only",
            "files.write:workspace" to "Create/overwrite files inside the feature workspace only",
            "state.persist" to "Persist feature state on disk between restarts",
            "calc.eval" to "Evaluate arithmetic with the built-in safe evaluator",
            "net.openUrl" to "Ask the host to open an https URL in the browser (host allowlist applies)",
            "files.list:guest" to "List files in the guest workspace (/workspace) — unrestricted tier",
            "files.read:guest" to "Read files in the guest workspace (/workspace) — unrestricted tier",
            "files.write:guest" to "Create/overwrite/copy/move/delete inside the guest workspace (/workspace) — unrestricted tier",
            "device.info:read" to "Read device information (model, Android version, battery, storage) — unrestricted tier",
            "usb.list:devices" to "Enumerate attached USB devices (information only, no device control) — unrestricted tier",
            "app.open:launch" to "Ask the host to launch another installed app by package name — unrestricted tier",
        )

    fun isKnown(permission: String): Boolean = permission in ALL

    fun describe(permission: String): String = ALL[permission] ?: "UNKNOWN permission"
}

// ------------------------------------------------------------- UI spec tree

val UI_NODE_TYPES =
    setOf(
        "column",
        "row",
        "text",
        "button",
        "textField",
        "searchField",
        "list",
        "card",
        "divider",
        "chip",
        "icon",
    )

/** Allowlisted prop keys per node type; anything else is rejected by the validator. */
val UI_NODE_PROPS: Map<String, Set<String>> =
    mapOf(
        "column" to setOf("spacing"),
        "row" to setOf("spacing"),
        "text" to setOf("size", "bold", "colorRole", "bindState"),
        "button" to setOf("variant"),
        "textField" to setOf("hint", "initialFromState"),
        "searchField" to setOf("hint"),
        "list" to setOf("itemsState", "emptyText"),
        "card" to setOf(),
        "divider" to setOf(),
        "chip" to setOf(),
        "icon" to setOf("name"),
    )

data class UiNode(
    val type: String,
    val id: String? = null,
    val text: String? = null,
    val props: Map<String, JsonValue> = emptyMap(),
    val onClick: List<ActionSpec> = emptyList(),
    val children: List<UiNode> = emptyList(),
)

// ------------------------------------------------------------ Action specs

val ACTION_KINDS = setOf("set", "append", "clear", "toast", "navigate", "tool", "openUrl", "increment", "host")

/**
 * Host primitives a tool script may call. Each primitive is bound 1:1 to a permission, so a
 * tool declared with permission P can only ever reach the single host capability P unlocks.
 * UI actions may never call host primitives directly — they must go through a declared tool,
 * which makes every device capability visible in the manifest for user approval.
 */
val HOST_PRIMITIVES: Map<String, String> =
    mapOf(
        "files.list" to "files.list:workspace",
        "files.read" to "files.read:workspace",
        "files.write" to "files.write:workspace",
        "files.copy" to "files.write:workspace",
        "files.move" to "files.write:workspace",
        "files.delete" to "files.write:workspace",
        "calc.eval" to "calc.eval",
        // Unrestricted tier: guest-workspace files and device-level reads/actions. These map
        // 1:1 to permissions above; features declaring them only install/activate while the
        // user's "Full agent permissions" toggle is on (see UNRESTRICTED_PERMISSIONS).
        "guest.list" to "files.list:guest",
        "guest.read" to "files.read:guest",
        "guest.write" to "files.write:guest",
        "guest.copy" to "files.write:guest",
        "guest.move" to "files.write:guest",
        "guest.delete" to "files.write:guest",
        "device.info" to "device.info:read",
        "usb.list" to "usb.list:devices",
        "intent.openApp" to "app.open:launch",
    )

/**
 * Permissions beyond the confined engine sandbox. A feature declaring any of these is
 * refused install/activation by the bridge engine while the user's Full-permissions
 * toggle is off. The in-app UI may still activate such a package (the user is present
 * and tapping), which is the explicit consent path. Note the guest agent already has
 * shell access to /workspace; this tier matters for *features* reaching device APIs
 * (USB enumeration, launching apps, device info) that PRoot cannot see at all.
 */
val UNRESTRICTED_PERMISSIONS: Set<String> =
    setOf(
        "files.list:guest",
        "files.read:guest",
        "files.write:guest",
        "device.info:read",
        "usb.list:devices",
        "app.open:launch",
    )

/**
 * One declarative action. [args] holds kind-specific fields:
 * set{key,value} append{key,value} clear{key} increment{key,by}
 * toast{text} navigate{screen} openUrl{url} tool{name,args:{...}}
 * Values may be literals or references {"$state":"key"} / {"$input":"nodeId"}.
 */
data class ActionSpec(val kind: String, val args: Map<String, JsonValue>) {
    fun argString(key: String): String? = (args[key] as? com.almushrea.selfdev.json.JsonString)?.value
}

data class ToolDecl(
    val name: String,
    val description: String,
    val permission: String,
    /** Ordered steps executed by the sandboxed runtime when an agent (or UI) calls this tool. */
    val script: List<ActionSpec> = emptyList(),
)

// ------------------------------------------------------------ Feature package

data class FeaturePackage(
    val id: String,
    val name: String,
    val version: Semver,
    val versionRaw: String,
    val coreApi: CoreApiRange,
    val description: String,
    val permissions: Set<String>,
    val tools: List<ToolDecl>,
    val initialState: Map<String, JsonValue>,
    val ui: UiNode,
    /** sha256 of the canonical manifest without this field; null only before packaging. */
    val checksum: String? = null,
    /** The exact JSON object this package was parsed from (for checksum recomputation). */
    val rawObject: Map<String, JsonValue>? = null,
) {
    fun toolByName(name: String): ToolDecl? = tools.firstOrNull { it.name == name }
}

/** Parses actions from a JSON array; malformed entries become a kind="__invalid__" marker
 *  so the validator can report them instead of the parser throwing away context. */
fun parseActions(value: JsonValue?): List<ActionSpec> {
    val items = (value as? com.almushrea.selfdev.json.JsonArray)?.items ?: return emptyList()
    return items.map { item ->
        val o = item.asObjectOrNull()
        val kind = (o?.get("do") as? com.almushrea.selfdev.json.JsonString)?.value
        if (o == null || kind == null) {
            ActionSpec("__invalid__", emptyMap())
        } else {
            ActionSpec(kind, o.filterKeys { it != "do" })
        }
    }
}

fun parseUiNode(value: JsonValue?): UiNode? {
    val o = value.asObjectOrNull() ?: return null
    val type = (o["type"] as? com.almushrea.selfdev.json.JsonString)?.value ?: return null
    val props = (o["props"] as? JsonObject)?.entries ?: emptyMap()
    val children =
        (o["children"] as? com.almushrea.selfdev.json.JsonArray)?.items
            ?.mapNotNull { parseUiNode(it) } ?: emptyList()
    return UiNode(
        type = type,
        id = (o["id"] as? com.almushrea.selfdev.json.JsonString)?.value,
        text = (o["text"] as? com.almushrea.selfdev.json.JsonString)?.value,
        props = props,
        onClick = parseActions(o["onClick"]),
        children = children,
    )
}

/** Result of manifest parsing: either a typed package plus non-fatal warnings, or fatal errors. */
data class ManifestParse(val pkg: FeaturePackage?, val errors: List<String>, val warnings: List<String>)

fun parseManifest(root: Map<String, JsonValue>): ManifestParse {
    val errors = mutableListOf<String>()
    val warnings = mutableListOf<String>()

    fun reqStr(key: String): String? {
        val v = (root[key] as? com.almushrea.selfdev.json.JsonString)?.value
        if (v.isNullOrBlank()) errors.add("manifest: missing or empty '$key'")
        return v
    }

    val id = reqStr("id")
    val name = reqStr("name")
    val versionRaw = reqStr("version")
    val coreApiRaw = reqStr("coreApi") ?: ">=${CoreInfo.CORE_API_VERSION}"
    val description = (root["description"] as? com.almushrea.selfdev.json.JsonString)?.value ?: ""

    val version = versionRaw?.let { Semver.parse(it) }
    if (versionRaw != null && version == null) errors.add("manifest: version '$versionRaw' is not MAJOR.MINOR.PATCH")
    val coreApi = CoreApiRange.parse(coreApiRaw)
    if (coreApi == null) errors.add("manifest: coreApi '$coreApiRaw' is not a valid range (e.g. \">=1.0.0,<2.0.0\")")

    val permissions =
        (
            (root["permissions"] as? com.almushrea.selfdev.json.JsonArray)?.items
                ?.mapNotNull { (it as? com.almushrea.selfdev.json.JsonString)?.value }
                ?: emptyList()
        ).toSet()

    val tools = mutableListOf<ToolDecl>()
    val toolItems = (root["tools"] as? com.almushrea.selfdev.json.JsonArray)?.items ?: emptyList()
    for (item in toolItems) {
        val o = item.asObjectOrNull() ?: continue
        val tName = (o["name"] as? com.almushrea.selfdev.json.JsonString)?.value
        val tPerm = (o["permission"] as? com.almushrea.selfdev.json.JsonString)?.value
        val tDesc = (o["description"] as? com.almushrea.selfdev.json.JsonString)?.value ?: ""
        if (tName.isNullOrBlank() || tPerm.isNullOrBlank()) {
            errors.add("manifest: a tool is missing 'name' or 'permission'")
            continue
        }
        tools.add(ToolDecl(tName, tDesc, tPerm, parseActions(o["script"])))
    }

    val initialState = (root["initialState"] as? JsonObject)?.entries ?: emptyMap()
    val ui = parseUiNode(root["ui"])
    if (ui == null) errors.add("manifest: missing or malformed 'ui' tree")

    val checksum = (root["checksum"] as? com.almushrea.selfdev.json.JsonString)?.value

    if (errors.isNotEmpty() || id == null || name == null || version == null || coreApi == null || ui == null) {
        return ManifestParse(null, errors, warnings)
    }
    return ManifestParse(
        FeaturePackage(id, name, version, versionRaw, coreApi, description, permissions, tools, initialState, ui, checksum, root),
        errors,
        warnings,
    )
}
