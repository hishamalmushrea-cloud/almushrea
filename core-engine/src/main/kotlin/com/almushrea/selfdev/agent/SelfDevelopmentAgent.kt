package com.almushrea.selfdev.agent

import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.json.asObjectOrNull
import com.almushrea.selfdev.model.CoreInfo
import com.almushrea.selfdev.model.FeaturePackage
import com.almushrea.selfdev.model.PermissionCatalog
import com.almushrea.selfdev.registry.FeatureRegistry
import com.almushrea.selfdev.registry.InstallOutcome
import com.almushrea.selfdev.registry.OpOutcome
import com.almushrea.selfdev.runtime.DynamicRuntime
import com.almushrea.selfdev.runtime.HostPrimitives
import com.almushrea.selfdev.runtime.SafeCalc
import com.almushrea.selfdev.security.Integrity
import com.almushrea.selfdev.validation.FeatureValidator
import com.almushrea.selfdev.workspace.DevWorkspace
import com.almushrea.selfdev.workspace.WorkspaceException

/**
 * Optional AI provider (user-configured, e.g. an OpenAI-compatible endpoint the host app
 * talks to). Returns manifest JSON text, or null when unavailable/offline. Everything it
 * returns goes through the exact same parser, checksum and validator gates as locally
 * generated packages — a provider can never bypass validation.
 */
fun interface AiProvider {
    fun generateManifestJson(
        request: String,
        contextSummary: String,
    ): String?
}

enum class PlanClassification { DYNAMIC, REQUIRES_APK }

data class DevelopmentPlan(
    val request: String,
    val classification: PlanClassification,
    val reasons: List<String>,
    val steps: List<String>,
    val affectedFeatureIds: List<String>,
    val intent: String,
    val requiredPermissions: List<String>,
    val generatedPackageJson: String? = null,
    val generatedFeatureId: String? = null,
    val generatedVersion: String? = null,
    val usedAiProvider: Boolean = false,
    val notes: List<String> = emptyList(),
)

data class AgentExecution(
    val plan: DevelopmentPlan,
    val install: InstallOutcome? = null,
    val smokeNotes: List<String> = emptyList(),
    val activated: Boolean = false,
    val activation: OpOutcome? = null,
)

/**
 * Reference [HostPrimitives] implementation over a confined [DevWorkspace]. The Android
 * shell implements the same contract against its own workspace; semantics (path
 * confinement, filter/sort, safe calc) are identical by construction.
 */
class WorkspaceHostPrimitives(private val workspace: DevWorkspace) : HostPrimitives {
    override fun filesList(
        path: String,
        filter: String,
        sort: String,
    ): JsonValue {
        return try {
            var entries = workspace.list(path)
            if (filter.isNotBlank()) entries = entries.filter { it.contains(filter, ignoreCase = true) }
            if (sort.equals("desc", ignoreCase = true)) entries = entries.reversed()
            JsonArray(entries.map { JsonString(it) })
        } catch (e: WorkspaceException) {
            JsonString("error: ${e.message}")
        }
    }

    override fun filesRead(path: String): JsonValue =
        try {
            JsonString(workspace.readText(path))
        } catch (e: WorkspaceException) {
            JsonString("error: ${e.message}")
        }

    override fun filesWrite(
        path: String,
        content: String,
    ): JsonValue =
        try {
            workspace.writeText(path, content)
            JsonBool(true)
        } catch (e: WorkspaceException) {
            JsonString("error: ${e.message}")
        }

    override fun filesCopy(
        from: String,
        to: String,
    ): JsonValue =
        try {
            val content = workspace.readText(from)
            workspace.writeText(to, content)
            JsonBool(true)
        } catch (e: WorkspaceException) {
            JsonString("error: ${e.message}")
        }

    override fun filesMove(
        from: String,
        to: String,
    ): JsonValue =
        try {
            val src = workspace.resolveInside(from)
            val dst = workspace.resolveInside(to)
            if (src.canonicalPath == dst.canonicalPath) {
                JsonString("error: source and destination are the same path")
            } else {
                dst.parentFile?.mkdirs()
                val ok =
                    src.renameTo(dst) ||
                        run {
                            src.copyTo(dst, overwrite = true)
                            src.delete()
                            true
                        }
                JsonBool(ok)
            }
        } catch (e: WorkspaceException) {
            JsonString("error: ${e.message}")
        }

    override fun filesDelete(path: String): JsonValue =
        try {
            workspace.delete(path)
            JsonBool(true)
        } catch (e: WorkspaceException) {
            JsonString("error: ${e.message}")
        }

    override fun calcEval(expr: String): JsonValue = SafeCalc.evaluate(expr)
}

/**
 * The Self-Development Agent: natural-language request -> classified plan -> (when the
 * change is expressible inside the dynamic engine) a generated, checksummed feature
 * package -> staged in the isolated dev workspace -> installed/validated by the
 * registry -> smoke-tested -> activated only on explicit confirmation.
 *
 * It never pretends an APK-level change is dynamic: requests that touch the manifest,
 * new Android components/permissions, native libraries, Gradle dependencies or core
 * Kotlin are classified REQUIRES_APK with human-readable reasons and produce no package.
 * It works fully offline via its local planner when no [AiProvider] is configured.
 */
class SelfDevelopmentAgent(
    private val registry: FeatureRegistry,
    private val workspace: DevWorkspace,
    private val aiProvider: AiProvider? = null,
) {
    fun plan(request: String): DevelopmentPlan {
        val text = request.trim()
        // Arabic requests arrive with many equivalent spellings (آ/أ/إ/ا, ة/ه, harakat).
        // Normalize before any keyword matching so intent detection is spelling-insensitive.
        val normalized = normalizeArabic(text)
        val apkReasons = classifyRequiresApk(normalized)
        if (apkReasons.isNotEmpty()) {
            registry.audit.append("selfdev-agent", "agent.plan.requiresApk", apkReasons.joinToString("; "))
            return DevelopmentPlan(
                request = text,
                classification = PlanClassification.REQUIRES_APK,
                reasons = apkReasons,
                steps =
                    listOf(
                        "Analyzed the request against the dynamic-engine capability boundary.",
                        "This change needs native/core modifications that cannot be loaded without reinstalling the APK.",
                        "Make the change in the Android project (Manifest/permissions/components/dependencies/core Kotlin), rebuild the foundation APK once, then dynamic updates apply again.",
                    ),
                affectedFeatureIds = affectedIds(text),
                intent = "requires-apk",
                requiredPermissions = emptyList(),
            )
        }

        val notes = mutableListOf<String>()
        var usedAi = false
        var packageJson: String? = null
        var intent = detectIntent(normalized)

        val aiProviderLocal = aiProvider
        if (aiProviderLocal != null) {
            val aiJson = runCatching { aiProviderLocal.generateManifestJson(text, contextSummary()) }.getOrNull()
            if (!aiJson.isNullOrBlank()) {
                val packaged = packageAiOutput(aiJson)
                if (packaged != null) {
                    packageJson = packaged
                    usedAi = true
                    intent = "ai-generated"
                } else {
                    notes.add("AI provider output failed parsing/checksum/validation gates; fell back to the local planner.")
                }
            } else {
                notes.add("AI provider unavailable (offline or not configured); used the local planner.")
            }
        }
        if (packageJson == null) {
            packageJson = generateLocalPackage(normalized, intent)
        }

        val parsedObj = MiniJson.parse(packageJson).asObjectOrNull()
        val pkgId = (parsedObj?.get("id") as? JsonString)?.value
        val pkgVer = (parsedObj?.get("version") as? JsonString)?.value
        val perms = (
            (parsedObj?.get("permissions") as? JsonArray)?.items
                ?.mapNotNull { (it as? JsonString)?.value } ?: emptyList()
        )

        registry.audit.append("selfdev-agent", "agent.plan.dynamic", "intent=$intent feature=$pkgId@$pkgVer usedAi=$usedAi")
        return DevelopmentPlan(
            request = text,
            classification = PlanClassification.DYNAMIC,
            reasons = listOf("Expressible entirely inside the Dynamic Feature Engine (declarative UI + allowlisted actions/tools)."),
            steps =
                listOf(
                    "Parsed the request and detected intent: $intent.",
                    "Generated feature package $pkgId@$pkgVer with sha256 checksum.",
                    "Requested permissions (require user approval): ${perms.joinToString(", ").ifEmpty { "none" }}.",
                    "Next: write to the isolated dev workspace, pass validation, smoke-test tools, then activate atomically.",
                ),
            affectedFeatureIds = (listOfNotNull(pkgId) + affectedIds(text)).distinct(),
            intent = intent,
            requiredPermissions = perms,
            generatedPackageJson = packageJson,
            generatedFeatureId = pkgId,
            generatedVersion = pkgVer,
            usedAiProvider = usedAi,
            notes = notes,
        )
    }

    /**
     * Full cycle: plan -> stage in dev workspace -> registry install (validation gate)
     * -> smoke test -> activate when [autoActivate] (the UI's explicit "Activate" tap).
     */
    fun execute(
        request: String,
        actor: String = "user",
        autoActivate: Boolean = false,
        approvedPermissions: Set<String>? = null,
    ): AgentExecution {
        val plan = plan(request)
        if (plan.classification == PlanClassification.REQUIRES_APK || plan.generatedPackageJson == null) {
            return AgentExecution(plan)
        }
        val id = plan.generatedFeatureId ?: return AgentExecution(plan)
        val version = plan.generatedVersion ?: return AgentExecution(plan)

        // 1) Stage in the isolated dev workspace — never directly over live packages.
        val stagedRel = "staging/$id-$version/feature.json"
        workspace.writeText(stagedRel, plan.generatedPackageJson)
        registry.audit.append(actor, "agent.staged", "$id@$version at workspace/$stagedRel")

        // 2) Install through the registry: parse + checksum + validation gates apply.
        val install = registry.installFromJson(workspace.readText(stagedRel), actor = actor)
        if (!install.ok || install.pkg == null) {
            registry.audit.append(actor, "agent.install.failed", "$id@$version: ${install.reason}")
            return AgentExecution(plan, install = install)
        }

        // 3) Smoke test in staging: run every declared tool once with benign args.
        val smokeNotes = smokeTest(install.pkg)

        // 4) Activation is a separate, explicit step (user confirmation in the UI).
        var activated = false
        var activation: OpOutcome? = null
        if (autoActivate) {
            activation =
                registry.activate(
                    id,
                    version,
                    actor = actor,
                    approvedPermissions = approvedPermissions ?: plan.requiredPermissions.toSet(),
                )
            activated = activation is OpOutcome.Ok
        }
        registry.audit.append(actor, "agent.execute.done", "$id@$version activated=$activated smoke=$smokeNotes")
        return AgentExecution(plan, install, smokeNotes, activated, activation)
    }

    /**
     * Arabic-insensitive matching form: strips harakat/diacritics, folds alef variants
     * (آ أ إ ٱ -> ا), ى -> ي, and ة -> ه. Applied to both requests and patterns' keywords
     * so "آلة حاسبة", "اله حاسبه" and "الة حاسبةٌ" all match the same intents.
     */
    private fun normalizeArabic(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when {
                ch in '\u064B'..'\u065F' || ch == '\u0670' -> Unit // harakat: skip
                ch == 'آ' || ch == 'أ' || ch == 'إ' || ch == 'ٱ' -> sb.append('ا')
                ch == 'ى' -> sb.append('ي')
                ch == 'ة' -> sb.append('ه')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    // ------------------------------------------------------------ classification

    private val apkPatterns: List<Pair<Regex, String>> =
        listOf(
            Regex(
                "(?i)androidmanifest|manifest\\.xml|المانيفست",
            ) to "It changes AndroidManifest.xml, which only the APK's merged manifest can express.",
            Regex(
                "(?i)android\\.permission|صلاحيه جديده|صلاحيه اضافيه|اضافه صلاحيه|new permission|add(ed)? (a )?(new )?permission|طلب إذن جديد",
            ) to "It needs a new Android permission — permissions are declared in the manifest at build time.",
            Regex(
                "(?i)(new|add|create|انشاء|اضافه|اضف)[^.]{0,40}(activity|service|broadcast ?receiver|content ?provider)",
            ) to "It adds a new Android component (Activity/Service/Receiver/Provider), which must be declared in the manifest.",
            Regex(
                "(?i)\\b(activity|service|receiver|provider)\\b[^.]{0,30}(class|component|كلاس|مكون)",
            ) to "It adds a native Android component class — that is compiled Kotlin in the APK, not a dynamic feature.",
            Regex(
                "(?i)\\.so\\b|native library|jni|ndk|مكتبه اصليه|مكتبه native",
            ) to "It needs a native (.so/JNI) library, which must be packaged into the APK.",
            Regex(
                "(?i)build\\.gradle|gradle\\b|اضافه مكتبه|تبعيه جديده|new dependenc|add(ed)? (a )?(new )?(dependency|library|sdk)",
            ) to "It adds a Gradle dependency/library — dependencies are resolved at APK build time.",
            Regex(
                "(?i)(edit|modify|change|rewrite|تعديل|تغيير)[^.]{0,40}(core engine|core kotlin|core code|النواة)",
            ) to "It edits core Kotlin code. The core is intentionally stable; dynamic features must use the host API instead.",
            Regex(
                "(?i)(Kotlin|Compose) (class|file|code)[^.]{0,30}(in|to) (the )?(core|app|project)",
            ) to "It asks for compiled Kotlin/Compose changes in the app core, which ship only via a rebuilt APK.",
        )

    private fun classifyRequiresApk(text: String): List<String> =
        apkPatterns.mapNotNull { (re, reason) -> if (re.containsMatchIn(text)) reason else null }

    private fun detectIntent(text: String): String {
        val lower = text.lowercase()
        val mentionsExisting =
            registry.features().firstOrNull { rec ->
                lower.contains(rec.id.lowercase()) || rec.sortedVersions().firstOrNull()?.let { v ->
                    // Match on the feature's display name via its stored package if loadable.
                    val (pkg, _) = registry.loadAndVerify(rec.id, v.versionRaw)
                    pkg != null && lower.contains(pkg.name.lowercase())
                } == true
            }
        val modifyWords = listOf("update", "modify", "change", "upgrade", "تعديل", "تحديث", "غيّر", "غير", "حدّث", "طوّر")
        if (mentionsExisting != null && modifyWords.any { lower.contains(it) }) return "modify:${mentionsExisting.id}"

        return when {
            listOf("file manager", "مدير ملفات", "مستكشف ملفات", "file browser", "إدارة ملفات").any { lower.contains(it) } -> "file-manager"
            listOf("calculator", "حاسبه", "اله حاسبه").any { lower.contains(it) } -> "calculator"
            listOf("note", "ملاحظه", "ملاحظات", "مذكره", "تدوين").any { lower.contains(it) } -> "notes"
            else -> "custom-page"
        }
    }

    private fun affectedIds(text: String): List<String> {
        val lower = text.lowercase()
        return registry.features().map { it.id }.filter { lower.contains(it.lowercase()) }
    }

    private fun contextSummary(): String {
        val feats =
            registry.features().joinToString("; ") { rec ->
                "${rec.id} [${rec.sortedVersions().joinToString(",") { "${it.versionRaw}:${it.state}" }}] active=${rec.activeVersion}"
            }
        return "coreApi=${CoreInfo.CORE_API_VERSION}; permissions=${PermissionCatalog.ALL.keys.joinToString(",")}; features=$feats"
    }

    // -------------------------------------------------------------- AI packaging

    /**
     * Packages raw AI output: must parse, must be a valid manifest, and is re-checksummed
     * here (the packager owns the checksum). Returns null on any failure so the caller
     * falls back to the local planner — AI output never reaches the registry ungated.
     */
    private fun packageAiOutput(aiJson: String): String? {
        val obj = runCatching { MiniJson.parse(aiJson).asObjectOrNull() }.getOrNull() ?: return null
        if ((obj["requiresApk"] as? com.almushrea.selfdev.json.JsonBool)?.value == true) return null
        val withoutChecksum = LinkedHashMap(obj).apply { remove("checksum") }
        val checksum = Integrity.manifestChecksum(withoutChecksum)
        val packagedObj = LinkedHashMap(withoutChecksum).apply { put("checksum", JsonString(checksum)) }
        val probe = com.almushrea.selfdev.model.parseManifest(packagedObj).pkg ?: return null
        if (!FeatureValidator.validate(probe).valid) return null
        return MiniJson.stringify(JsonObject(packagedObj), pretty = true)
    }

    // ------------------------------------------------------------ local planner

    private fun generateLocalPackage(
        request: String,
        intent: String,
    ): String =
        when {
            intent == "file-manager" -> fileManagerPackage()
            intent == "calculator" -> calculatorPackage()
            intent == "notes" -> notesPackage()
            intent.startsWith("modify:") -> modifiedPackage(request, intent.removePrefix("modify:"))
            else -> customPagePackage(request)
        }

    private fun nextVersion(
        id: String,
        bump: String,
    ): String {
        val existing = registry.feature(id)?.sortedVersions()?.firstOrNull()?.version
        return when {
            existing == null -> "1.0.0"
            bump == "minor" -> existing.bumpMinor().toString()
            else -> existing.bumpPatch().toString()
        }
    }

    private fun finishPackage(obj: LinkedHashMap<String, JsonValue>): String {
        obj.remove("checksum")
        val checksum = Integrity.manifestChecksum(obj)
        obj["checksum"] = JsonString(checksum)
        return MiniJson.stringify(JsonObject(obj), pretty = true)
    }

    private fun ref(
        kind: String,
        key: String,
    ) = JsonObject(mapOf(kind to JsonString(key)))

    private fun stateRef(key: String) = ref("\$state", key)

    private fun inputRef(id: String) = ref("\$input", id)

    private fun argRef(name: String) = ref("\$arg", name)

    private fun action(
        kind: String,
        vararg pairs: Pair<String, JsonValue>,
    ): JsonObject =
        JsonObject(
            LinkedHashMap<String, JsonValue>().apply {
                put("do", JsonString(kind))
                pairs.forEach { (k, v) -> put(k, v) }
            },
        )

    private fun node(
        type: String,
        text: String? = null,
        id: String? = null,
        props: Map<String, JsonValue> = emptyMap(),
        onClick: List<JsonValue> = emptyList(),
        children: List<JsonValue> = emptyList(),
    ): JsonObject =
        JsonObject(
            LinkedHashMap<String, JsonValue>().apply {
                put("type", JsonString(type))
                if (id != null) put("id", JsonString(id))
                if (text != null) put("text", JsonString(text))
                if (props.isNotEmpty()) put("props", JsonObject(props))
                if (onClick.isNotEmpty()) put("onClick", JsonArray(onClick))
                if (children.isNotEmpty()) put("children", JsonArray(children))
            },
        )

    private fun toolCall(
        name: String,
        args: Map<String, JsonValue> = emptyMap(),
    ) = action("tool", "name" to JsonString(name), "args" to JsonObject(args))

    private fun s(v: String) = JsonString(v)

    private fun hostTool(
        name: String,
        description: String,
        permission: String,
        script: List<JsonValue>,
    ) = JsonObject(
        linkedMapOf(
            "name" to s(name),
            "description" to s(description),
            "permission" to s(permission),
            "script" to JsonArray(script),
        ),
    )

    private fun fileManagerPackage(): String {
        val id = "file-manager-lite"
        val version = nextVersion(id, "minor")
        val ui =
            node(
                "column",
                children =
                    listOf(
                        node(
                            "text",
                            text = "File Manager Lite",
                            props = mapOf("size" to s("title"), "bold" to com.almushrea.selfdev.json.JsonBool(true)),
                        ),
                        node("text", text = "Search, sort, copy, move, read and delete — confined to the app workspace."),
                        node("searchField", id = "query", props = mapOf("hint" to s("Filter by name..."))),
                        node(
                            "row",
                            children =
                                listOf(
                                    node(
                                        "button",
                                        text = "List",
                                        onClick = listOf(toolCall("files.list", mapOf("path" to s(""), "sort" to s("asc")))),
                                    ),
                                    node(
                                        "button",
                                        text = "Search",
                                        onClick = listOf(toolCall("files.list", mapOf("path" to s(""), "filter" to inputRef("query")))),
                                    ),
                                    node(
                                        "button",
                                        text = "Sort ↓",
                                        onClick = listOf(toolCall("files.list", mapOf("path" to s(""), "sort" to s("desc")))),
                                    ),
                                ),
                        ),
                        node(
                            "list",
                            id = "entriesList",
                            props = mapOf("itemsState" to s("entries"), "emptyText" to s("No files yet — tap List.")),
                        ),
                        node("divider"),
                        node("textField", id = "from", props = mapOf("hint" to s("From (e.g. inbox/hello.txt)"))),
                        node("textField", id = "to", props = mapOf("hint" to s("To (e.g. archive/hello.txt)"))),
                        node(
                            "row",
                            children =
                                listOf(
                                    node(
                                        "button",
                                        text = "Copy",
                                        onClick = listOf(toolCall("files.copy", mapOf("from" to inputRef("from"), "to" to inputRef("to")))),
                                    ),
                                    node(
                                        "button",
                                        text = "Move",
                                        onClick = listOf(toolCall("files.move", mapOf("from" to inputRef("from"), "to" to inputRef("to")))),
                                    ),
                                    node(
                                        "button",
                                        text = "Delete",
                                        onClick = listOf(toolCall("files.delete", mapOf("path" to inputRef("from")))),
                                    ),
                                ),
                        ),
                        node("textField", id = "readPath", props = mapOf("hint" to s("Path to read"))),
                        node("button", text = "Read", onClick = listOf(toolCall("files.read", mapOf("path" to inputRef("readPath"))))),
                        node("text", props = mapOf("bindState" to s("fileContent"))),
                    ),
            )
        val obj =
            LinkedHashMap<String, JsonValue>().apply {
                put("id", s(id))
                put("name", s("File Manager Lite"))
                put("version", s(version))
                put("coreApi", s(">=1.0.0,<2.0.0"))
                put(
                    "description",
                    s("Advanced file manager: list, search/filter, sort, copy, move, delete and read files inside the confined workspace."),
                )
                put(
                    "permissions",
                    JsonArray(
                        listOf(
                            "ui.render",
                            "files.list:workspace",
                            "files.read:workspace",
                            "files.write:workspace",
                            "state.persist",
                        ).map {
                            s(it)
                        },
                    ),
                )
                put(
                    "tools",
                    JsonArray(
                        listOf(
                            hostTool(
                                "files.list",
                                "List workspace files (path, filter, sort=asc|desc) into state 'entries'",
                                "files.list:workspace",
                                listOf(
                                    action(
                                        "host",
                                        "name" to s("files.list"),
                                        "args" to
                                            JsonObject(
                                                mapOf("path" to argRef("path"), "filter" to argRef("filter"), "sort" to argRef("sort")),
                                            ),
                                        "into" to s("entries"),
                                    ),
                                    action("set", "key" to s("result"), "value" to stateRef("entries")),
                                ),
                            ),
                            hostTool(
                                "files.read",
                                "Read a workspace file into state 'fileContent'",
                                "files.read:workspace",
                                listOf(
                                    action(
                                        "host",
                                        "name" to s("files.read"),
                                        "args" to JsonObject(mapOf("path" to argRef("path"))),
                                        "into" to s("fileContent"),
                                    ),
                                    action("set", "key" to s("result"), "value" to stateRef("fileContent")),
                                ),
                            ),
                            hostTool(
                                "files.copy",
                                "Copy a workspace file (from -> to)",
                                "files.write:workspace",
                                listOf(
                                    action(
                                        "host",
                                        "name" to s("files.copy"),
                                        "args" to JsonObject(mapOf("from" to argRef("from"), "to" to argRef("to"))),
                                        "into" to s("copyResult"),
                                    ),
                                    action("set", "key" to s("result"), "value" to stateRef("copyResult")),
                                ),
                            ),
                            hostTool(
                                "files.move",
                                "Move/rename a workspace file (from -> to)",
                                "files.write:workspace",
                                listOf(
                                    action(
                                        "host",
                                        "name" to s("files.move"),
                                        "args" to JsonObject(mapOf("from" to argRef("from"), "to" to argRef("to"))),
                                        "into" to s("moveResult"),
                                    ),
                                    action("set", "key" to s("result"), "value" to stateRef("moveResult")),
                                ),
                            ),
                            hostTool(
                                "files.delete",
                                "Delete a workspace file by path",
                                "files.write:workspace",
                                listOf(
                                    action(
                                        "host",
                                        "name" to s("files.delete"),
                                        "args" to JsonObject(mapOf("path" to argRef("path"))),
                                        "into" to s("deleteResult"),
                                    ),
                                    action("set", "key" to s("result"), "value" to stateRef("deleteResult")),
                                ),
                            ),
                        ),
                    ),
                )
                put(
                    "initialState",
                    JsonObject(
                        mapOf(
                            "entries" to JsonArray(emptyList()),
                            "fileContent" to s(""),
                            "copyResult" to s(""),
                            "moveResult" to s(""),
                            "deleteResult" to s(""),
                        ),
                    ),
                )
                put("ui", ui)
            }
        return finishPackage(obj)
    }

    private fun notesPackage(): String {
        val id = "notes-quick"
        val version = nextVersion(id, "minor")
        val ui =
            node(
                "column",
                children =
                    listOf(
                        node(
                            "text",
                            text = "Quick Notes",
                            props = mapOf("size" to s("title"), "bold" to com.almushrea.selfdev.json.JsonBool(true)),
                        ),
                        node("textField", id = "noteText", props = mapOf("hint" to s("Write a note..."))),
                        node(
                            "row",
                            children =
                                listOf(
                                    node(
                                        "button",
                                        text = "Add note",
                                        onClick =
                                            listOf(
                                                action("append", "key" to s("notes"), "value" to inputRef("noteText")),
                                                action("set", "key" to s("input:noteText"), "value" to s("")),
                                                action("toast", "text" to s("Note added")),
                                            ),
                                    ),
                                    node(
                                        "button",
                                        text = "Clear all",
                                        onClick =
                                            listOf(
                                                action("clear", "key" to s("notes")),
                                                action("toast", "text" to s("Notes cleared")),
                                            ),
                                    ),
                                ),
                        ),
                        node("list", id = "notesList", props = mapOf("itemsState" to s("notes"), "emptyText" to s("No notes yet."))),
                    ),
            )
        val obj =
            LinkedHashMap<String, JsonValue>().apply {
                put("id", s(id))
                put("name", s("Quick Notes"))
                put("version", s(version))
                put("coreApi", s(">=1.0.0,<2.0.0"))
                put("description", s("Capture and list short notes. State persists on disk between restarts."))
                put("permissions", JsonArray(listOf("ui.render", "state.persist").map { s(it) }))
                put("tools", JsonArray(emptyList()))
                put("initialState", JsonObject(mapOf("notes" to JsonArray(emptyList()), "input:noteText" to s(""))))
                put("ui", ui)
            }
        return finishPackage(obj)
    }

    private fun calculatorPackage(): String {
        val id = "calculator-lite"
        val version = nextVersion(id, "minor")

        fun digitBtn(
            label: String,
            expr: String,
        ) = node(
            "button",
            text = label,
            onClick = listOf(action("append", "key" to s("expr"), "value" to s(expr))),
        )
        val rows =
            listOf(
                listOf("7" to "7", "8" to "8", "9" to "9", "/" to "/"),
                listOf("4" to "4", "5" to "5", "6" to "6", "*" to "*"),
                listOf("1" to "1", "2" to "2", "3" to "3", "-" to "-"),
                listOf("0" to "0", "." to ".", "(" to "(", ")" to ")"),
                listOf("+" to "+"),
            )
        val children =
            mutableListOf<JsonValue>(
                node("text", text = "Calculator", props = mapOf("size" to s("title"), "bold" to com.almushrea.selfdev.json.JsonBool(true))),
                node("text", id = "exprDisplay", props = mapOf("bindState" to s("expr"))),
                node(
                    "text",
                    id = "resultDisplay",
                    props = mapOf("bindState" to s("display"), "bold" to com.almushrea.selfdev.json.JsonBool(true)),
                ),
            )
        rows.forEach { row ->
            children.add(node("row", children = row.map { (label, expr) -> digitBtn(label, expr) }))
        }
        children.add(
            node(
                "row",
                children =
                    listOf(
                        node(
                            "button",
                            text = "=",
                            onClick =
                                listOf(
                                    toolCall("calc.evaluate", mapOf("expr" to stateRef("expr"))),
                                ),
                        ),
                        node(
                            "button",
                            text = "Clear",
                            onClick =
                                listOf(
                                    action("set", "key" to s("expr"), "value" to s("")),
                                    action("set", "key" to s("display"), "value" to s("0")),
                                ),
                        ),
                    ),
            ),
        )
        val obj =
            LinkedHashMap<String, JsonValue>().apply {
                put("id", s(id))
                put("name", s("Calculator Lite"))
                put("version", s(version))
                put("coreApi", s(">=1.0.0,<2.0.0"))
                put("description", s("Safe arithmetic calculator (+ − × ÷, parentheses) via the calc.eval host primitive."))
                put("permissions", JsonArray(listOf("ui.render", "calc.eval", "state.persist").map { s(it) }))
                put(
                    "tools",
                    JsonArray(
                        listOf(
                            hostTool(
                                "calc.evaluate",
                                "Evaluate an arithmetic expression (expr) into state 'display'",
                                "calc.eval",
                                listOf(
                                    action(
                                        "host",
                                        "name" to s("calc.eval"),
                                        "args" to JsonObject(mapOf("expr" to argRef("expr"))),
                                        "into" to s("display"),
                                    ),
                                    action("set", "key" to s("result"), "value" to stateRef("display")),
                                ),
                            ),
                        ),
                    ),
                )
                put("initialState", JsonObject(mapOf("expr" to s(""), "display" to s("0"))))
                put("ui", node("column", children = children))
            }
        return finishPackage(obj)
    }

    private fun customPagePackage(request: String): String {
        val slug = slugify(request)
        val id = "custom-$slug"
        val version = nextVersion(id, "patch")
        val title = request.trim().replace(Regex("\\s+"), " ").take(60)
        val obj =
            LinkedHashMap<String, JsonValue>().apply {
                put("id", s(id))
                put("name", s("Custom: $title"))
                put("version", s(version))
                put("coreApi", s(">=1.0.0,<2.0.0"))
                put("description", s("Generated page from your request: $title"))
                put("permissions", JsonArray(listOf(s("ui.render"))))
                put("tools", JsonArray(emptyList()))
                put("initialState", JsonObject(mapOf("title" to s(title))))
                put(
                    "ui",
                    node(
                        "column",
                        children =
                            listOf(
                                node(
                                    "text",
                                    text = title,
                                    props = mapOf("size" to s("title"), "bold" to com.almushrea.selfdev.json.JsonBool(true)),
                                ),
                                node(
                                    "text",
                                    text = "Generated by the Self-Development Agent inside the installed app — no APK reinstall was needed.",
                                ),
                                node("button", text = "Done", onClick = listOf(action("toast", "text" to s("Done")))),
                            ),
                    ),
                )
            }
        return finishPackage(obj)
    }

    private fun modifiedPackage(
        request: String,
        featureId: String,
    ): String {
        val record =
            registry.feature(featureId)
                ?: return customPagePackage(request)
        val latest =
            record.sortedVersions().firstOrNull()
                ?: return customPagePackage(request)
        val loadedPkg =
            registry.loadAndVerify(featureId, latest.versionRaw).first
                ?: return customPagePackage(request)
        val pkg = loadedPkg
        val raw = pkg.rawObject ?: return customPagePackage(request)
        val copy = deepCopyMutable(JsonObject(raw)) as JsonObject
        val m = LinkedHashMap(copy.entries)
        val newVersion = pkg.version.bumpMinor().toString()
        m["version"] = s(newVersion)
        val snippet = request.trim().replace(Regex("\\s+"), " ").take(80)
        m["description"] = s("${pkg.description} Updated per request: $snippet")
        m["ui"] = retitleFirstText(copy.entries["ui"] ?: return customPagePackage(request), "Updated in v$newVersion: $snippet")
        m.remove("checksum")
        val checksum = Integrity.manifestChecksum(m)
        m["checksum"] = s(checksum)
        return MiniJson.stringify(JsonObject(m), pretty = true)
    }

    private fun retitleFirstText(
        node: JsonValue,
        newText: String,
    ): JsonValue {
        val obj = node.asObjectOrNull() ?: return node
        val m = LinkedHashMap(obj)
        if (m.containsKey("text")) {
            m["text"] = s(newText)
            return JsonObject(m)
        }
        val children = (m["children"] as? JsonArray)?.items
        if (children != null) {
            var replaced = false
            val newChildren =
                children.map { child ->
                    if (replaced) {
                        child
                    } else {
                        val r = retitleFirstText(child, newText)
                        if (r != child) replaced = true
                        r
                    }
                }
            if (replaced) {
                m["children"] = JsonArray(newChildren)
                return JsonObject(m)
            }
        }
        return node
    }

    private fun deepCopyMutable(v: JsonValue): JsonValue =
        when (v) {
            is JsonObject -> JsonObject(v.entries.mapValues { deepCopyMutable(it.value) })
            is JsonArray -> JsonArray(v.items.map { deepCopyMutable(it) })
            else -> v
        }

    private fun slugify(request: String): String {
        val words =
            request.lowercase()
                .replace(Regex("[^a-z0-9\\s-]"), " ")
                .split(Regex("\\s+"))
                .filter { it.isNotBlank() }
                .take(4)
        val slug = words.joinToString("-").trim('-').take(40).trim('-')
        if (slug.isNotBlank()) return slug
        val fallback = "[a-z0-9]".toRegex().findAll(request).count()
        return "page-${(fallback * 31 + request.length) % 10000}"
    }

    // ------------------------------------------------------------------ smoke

    private fun smokeTest(pkg: FeaturePackage): List<String> {
        val notes = mutableListOf<String>()
        val runtime = DynamicRuntime(pkg, WorkspaceHostPrimitives(workspace))
        notes.add("runtime instantiated; initial state keys=${pkg.initialState.keys.joinToString(",")}")
        for (tool in pkg.tools) {
            val benign =
                when (tool.permission) {
                    "calc.eval" -> mapOf("expr" to "1+1")
                    else -> mapOf("path" to "", "from" to "", "to" to "", "filter" to "", "sort" to "asc")
                }
            val effects = runtime.invokeTool(tool.name, benign)
            val faults = effects.filterIsInstance<com.almushrea.selfdev.runtime.Effect.Fault>()
            val out = effects.filterIsInstance<com.almushrea.selfdev.runtime.Effect.ToolOutput>().firstOrNull()
            notes.add(
                if (faults.isEmpty()) {
                    "tool '${tool.name}' ok -> ${out?.value ?: "?"}".take(160)
                } else {
                    "tool '${tool.name}' fault: ${faults.joinToString("; ") { it.message }}"
                },
            )
        }
        return notes
    }
}
