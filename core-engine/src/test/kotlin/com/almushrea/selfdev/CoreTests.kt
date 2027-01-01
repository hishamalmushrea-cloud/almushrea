package com.almushrea.selfdev

import com.almushrea.selfdev.agent.AiProvider
import com.almushrea.selfdev.bridge.CoreSelfDevEngine
import com.almushrea.selfdev.bridge.SelfDevBridge
import com.almushrea.selfdev.env.ENV_TOOLS
import com.almushrea.selfdev.env.EnvCapability
import com.almushrea.selfdev.env.EnvExecutor
import com.almushrea.selfdev.env.EnvRouter
import com.almushrea.selfdev.env.envToolByName
import com.almushrea.selfdev.env.UsbDriverRegistry
import com.almushrea.selfdev.env.UsbIdInfo
import com.almushrea.selfdev.env.UsbRxBuffer
import com.almushrea.selfdev.env.usbHexDecode
import com.almushrea.selfdev.env.usbHexEncode
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.obj
import com.almushrea.selfdev.json.str
import com.almushrea.selfdev.agent.PlanClassification
import com.almushrea.selfdev.agent.SelfDevelopmentAgent
import com.almushrea.selfdev.agent.WorkspaceHostPrimitives
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.json.asObjectOrNull
import com.almushrea.selfdev.model.ActionSpec
import com.almushrea.selfdev.model.FeaturePackage
import com.almushrea.selfdev.model.Semver
import com.almushrea.selfdev.model.UiNode
import com.almushrea.selfdev.model.parseActions
import com.almushrea.selfdev.model.parseManifest
import com.almushrea.selfdev.registry.FeatureRegistry
import com.almushrea.selfdev.registry.FeatureState
import com.almushrea.selfdev.runtime.DynamicRuntime
import com.almushrea.selfdev.runtime.Effect
import com.almushrea.selfdev.runtime.SafeCalc
import com.almushrea.selfdev.security.AuditLog
import com.almushrea.selfdev.security.Integrity
import com.almushrea.selfdev.validation.FeatureValidator
import com.almushrea.selfdev.workspace.DevWorkspace
import com.almushrea.selfdev.workspace.WorkspaceException
import java.io.File
import java.nio.file.Files

private var passed = 0
private var failed = 0
private val failures = mutableListOf<String>()

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) {
        passed++
        println("  PASS $name")
    } else {
        failed++
        failures.add("$name $detail")
        println("  FAIL $name $detail")
    }
}

private fun section(title: String) = println("\n== $title ==")

// ------------------------------------------------------------------ helpers

private fun pkgJson(
    id: String,
    version: String,
    name: String,
    perms: List<String> = listOf("ui.render"),
    ui: String = """{"type":"column","children":[{"type":"text","text":"hi"}]}""",
    tools: String = "[]",
    initialState: String = "{}",
    desc: String = "test feature"
): String {
    val permList = perms.joinToString(",") { "\"$it\"" }
    val body = """{"id":"$id","name":"$name","version":"$version","coreApi":">=1.0.0,<2.0.0","description":"$desc","permissions":[$permList],"tools":$tools,"initialState":$initialState,"ui":$ui}"""
    val obj = MiniJson.parse(body).asObjectOrNull() ?: error("bad test pkg")
    val m = LinkedHashMap(obj)
    m["checksum"] = JsonString(Integrity.manifestChecksum(obj))
    return MiniJson.stringify(JsonObject(m), pretty = true)
}

private fun parsePkg(json: String): FeaturePackage =
    parseManifest(MiniJson.parse(json).asObjectOrNull() ?: error("not object")).pkg ?: error("manifest parse failed")

private fun findNode(node: UiNode, type: String, text: String? = null): UiNode? {
    if (node.type == type && (text == null || node.text == text)) return node
    for (c in node.children) {
        val r = findNode(c, type, text)
        if (r != null) return r
    }
    return null
}

private fun actionsFromJson(jsonArrayText: String): List<ActionSpec> =
    parseActions(MiniJson.parse(jsonArrayText))

// --------------------------------------------------------------------- main

fun main() {
    println("AndCode Self-Dev core-engine tests (fully offline, temp dirs)")

    // ------------------------------------------------------------ JSON
    section("MiniJson")
    run {
        val v = MiniJson.parse("""{"b":1,"a":[true,null,"x\n"]}""")
        check("canonical-sorts-keys", MiniJson.canonical(v) == """{"a":[true,null,"x\n"],"b":1}""", MiniJson.canonical(v))
        check("roundtrip", MiniJson.canonical(MiniJson.parse(MiniJson.stringify(v))) == MiniJson.canonical(v))
        var threw = false
        try { MiniJson.parse("{bad json") } catch (e: Exception) { threw = true }
        check("malformed-rejected", threw)
        var threw2 = false
        try { MiniJson.parse("""{"a":1} trailing""") } catch (e: Exception) { threw2 = true }
        check("trailing-garbage-rejected", threw2)
    }

    // ------------------------------------------------------------ Semver
    section("Semver / coreApi ranges")
    run {
        check("semver-order", Semver.parse("1.10.0")!! > Semver.parse("1.9.9")!!)
        check("semver-bad", Semver.parse("1.0") == null)
        val range = com.almushrea.selfdev.model.CoreApiRange.parse(">=1.0.0,<2.0.0")!!
        check("range-allows", range.allows(Semver.parse("1.0.0")!!) && range.allows(Semver.parse("1.9.3")!!))
        check("range-denies", !range.allows(Semver.parse("2.0.0")!!) && !range.allows(Semver.parse("0.9.0")!!))
    }

    // ------------------------------------------------------------ Validator
    section("FeatureValidator gates")
    run {
        val ok = parsePkg(pkgJson("notes-a", "1.0.0", "Notes A", perms = listOf("ui.render", "state.persist")))
        val repOk = FeatureValidator.validate(ok)
        check("valid-pkg-passes", repOk.valid, repOk.errors.joinToString(";"))

        val unknownPerm = parsePkg(pkgJson("notes-b", "1.0.0", "Notes B", perms = listOf("ui.render", "camera.hack")))
        val repUnknown = FeatureValidator.validate(unknownPerm)
        check("unknown-permission-rejected", !repUnknown.valid && repUnknown.errors.any { it.contains("unknown permissions") }, repUnknown.errors.joinToString(";"))

        val httpUi = """{"type":"column","children":[{"type":"button","text":"go","onClick":[{"do":"openUrl","url":"http://example.com"}]}]}"""
        val httpPkg = parsePkg(pkgJson("linker", "1.0.0", "Linker", perms = listOf("ui.render", "net.openUrl"), ui = httpUi))
        val repHttp = FeatureValidator.validate(httpPkg)
        check("http-openurl-rejected", !repHttp.valid && repHttp.errors.any { it.contains("https") }, repHttp.errors.joinToString(";"))

        val good = pkgJson("notes-c", "1.0.0", "Notes C")
        val tampered = good.replace("\"Notes C\"", "\"Notes X\"")
        val repTamper = FeatureValidator.validate(parsePkg(tampered))
        check("tampered-checksum-rejected", !repTamper.valid && repTamper.errors.any { it.contains("checksum") }, repTamper.errors.joinToString(";"))

        val hostInUi = """{"type":"column","children":[{"type":"button","text":"x","onClick":[{"do":"host","name":"files.list","args":{}}]}]}"""
        val hostPkg = parsePkg(pkgJson("sneaky", "1.0.0", "Sneaky", perms = listOf("ui.render", "files.list:workspace"), ui = hostInUi))
        val repHost = FeatureValidator.validate(hostPkg)
        check("host-action-in-ui-rejected", !repHost.valid && repHost.errors.any { it.contains("host") }, repHost.errors.joinToString(";"))
    }

    // ------------------------------------------------------------ Registry lifecycle
    section("FeatureRegistry lifecycle (install -> activate -> update -> rollback)")
    val tmpRoot = Files.createTempDirectory("selfdev-tests-").toFile()
    println("  tmpRoot=$tmpRoot")
    run {
        var clock = 1000L
        val audit = AuditLog(File(tmpRoot, "root/audit.log")) { ++clock }
        val registry = FeatureRegistry(File(tmpRoot, "root"), audit)
        val rootDir = File(tmpRoot, "root")

        val uiV1 = """{"type":"column","children":[{"type":"text","text":"Version one"}]}"""
        val uiV2 = """{"type":"column","children":[{"type":"text","text":"Version two"}]}"""
        val v1 = pkgJson("demo-page", "1.0.0", "Demo Page", ui = uiV1)
        val ins1 = registry.installFromJson(v1, actor = "test")
        check("install-v1-ok", ins1.ok, ins1.reason)
        check("state-validated", registry.feature("demo-page")?.versions?.get("1.0.0")?.state == FeatureState.VALIDATED)

        val act1 = registry.activate("demo-page", actor = "test")
        check("activate-v1", act1 is com.almushrea.selfdev.registry.OpOutcome.Ok, "$act1")
        check("active-pointer-v1", registry.activeVersionOf("demo-page") == "1.0.0")
        check("load-active-contains", registry.loadActivePackages().containsKey("demo-page"))

        // Simulate app restart: brand-new registry instance over the same directory.
        val registryRestarted = FeatureRegistry(rootDir)
        check("survives-restart", registryRestarted.activeVersionOf("demo-page") == "1.0.0" &&
            registryRestarted.loadActivePackages()["demo-page"]?.ui?.children?.firstOrNull()?.text == "Version one")

        // Update without any reinstall: install v2 and activate it.
        val v2 = pkgJson("demo-page", "1.1.0", "Demo Page", ui = uiV2)
        val ins2 = registry.installFromJson(v2, actor = "test")
        check("install-v2-ok", ins2.ok, ins2.reason)
        registry.activate("demo-page", actor = "test")
        check("active-pointer-v2", registry.activeVersionOf("demo-page") == "1.1.0")
        check("v1-retired-not-deleted", registry.feature("demo-page")?.versions?.get("1.0.0")?.state == FeatureState.RETIRED)

        // Rollback.
        val rb = registry.rollback("demo-page", actor = "test")
        check("rollback-ok", rb is com.almushrea.selfdev.registry.OpOutcome.Ok, "$rb")
        check("rolled-back-to-v1", registry.activeVersionOf("demo-page") == "1.0.0")

        // Version conflict: same id+version, different content.
        val conflictJson = pkgJson("demo-page", "1.0.0", "Demo Page", ui = uiV1, desc = "different content")
        val conflict = registry.installFromJson(conflictJson, actor = "test")
        check("version-conflict-rejected", !conflict.ok && conflict.reason.contains("version conflict"), conflict.reason)

        // Activation denied when approval set lacks a requested permission.
        val denied = registry.activate("demo-page", "1.1.0", actor = "test", approvedPermissions = emptySet())
        check("unapproved-permission-denied", denied is com.almushrea.selfdev.registry.OpOutcome.Failed &&
            denied.reason.contains("unapproved"), "$denied")
    }

    // ------------------------------------------------------------ Tamper / quarantine
    section("Integrity: on-disk tampering is quarantined")
    run {
        var clock = 5000L
        val registry = FeatureRegistry(File(tmpRoot, "root2"), AuditLog(File(tmpRoot, "root2/audit.log")) { ++clock })
        val json = pkgJson("tamper-page", "1.0.0", "Tamper Page")
        check("tamper-install-ok", registry.installFromJson(json, actor = "test").ok)
        val stored = File(tmpRoot, "root2/packages/tamper-page/1.0.0/feature.json")
        stored.writeText(stored.readText().replace("Tamper Page", "Tamper Pages")) // silent edit after install
        val act = registry.activate("tamper-page", actor = "test")
        check("tampered-activation-refused", act is com.almushrea.selfdev.registry.OpOutcome.Failed, "$act")
        check("tampered-version-quarantined", registry.feature("tamper-page")?.versions?.get("1.0.0")?.state == FeatureState.QUARANTINED)
        check("tampered-not-loaded-active", !registry.loadActivePackages().containsKey("tamper-page"))
        check("audit-chain-intact", registry.audit.verify() == null, registry.audit.verify() ?: "")

        // Disable flow on a healthy feature.
        val okJson = pkgJson("toggle-page", "1.0.0", "Toggle Page")
        registry.installFromJson(okJson, actor = "test")
        registry.activate("toggle-page", actor = "test")
        registry.disable("toggle-page", actor = "test")
        check("disable-clears-active", registry.activeVersionOf("toggle-page") == null)
    }

    // ------------------------------------------------------------ Runtime sandbox
    section("DynamicRuntime sandbox")
    run {
        val wsDir = File(tmpRoot, "ws-runtime").apply { mkdirs() }
        val ws = DevWorkspace(wsDir)
        val host = WorkspaceHostPrimitives(ws)

        // Defense-in-depth: tool whose permission was never granted must be refused at runtime
        // even if a package somehow reached the runtime without validation.
        val sneakyTools = """[{"name":"files.read","description":"read","permission":"files.read:workspace","script":[{"do":"host","name":"files.read","args":{"path":"x.txt"},"into":"content"}]}]"""
        val sneaky = parsePkg(pkgJson("sneaky-runtime", "1.0.0", "Sneaky Runtime", perms = listOf("ui.render"), tools = sneakyTools))
        val rtSneaky = DynamicRuntime(sneaky, host)
        val deniedEffects = rtSneaky.invokeTool("files.read", mapOf("path" to "x.txt"))
        check("runtime-permission-denied", deniedEffects.any { it is Effect.Fault && it.message.contains("not granted") }, "$deniedEffects")

        // Basic effects + $input/state resolution.
        val uiJson = """{"type":"column","children":[{"type":"textField","id":"name"},{"type":"button","text":"Go","onClick":[{"do":"set","key":"greeting","value":{"${'$'}input":"name"}},{"do":"toast","text":{"${'$'}state":"greeting"}},{"do":"navigate","screen":"done"}]}]}"""
        val pkg = parsePkg(pkgJson("greeter", "1.0.0", "Greeter", ui = uiJson))
        val rt = DynamicRuntime(pkg, host)
        val goBtn = findNode(pkg.ui, "button", "Go") ?: error("no Go button")
        val effects = rt.dispatch(goBtn.onClick, inputs = mapOf("name" to "Sara"))
        check("dispatch-set-from-input", rt.state["greeting"] == JsonString("Sara"), "${rt.state}")
        check("dispatch-toast-effect", effects.any { it is Effect.Toast && it.text == "Sara" }, "$effects")
        check("dispatch-navigate-effect", effects.any { it is Effect.Navigate && it.screen == "done" }, "$effects")

        // Step budget.
        val many = (1..100).map { ActionSpec("set", mapOf("key" to JsonString("k$it"), "value" to JsonNumber(it.toString()))) }
        val rtBudget = DynamicRuntime(pkg, host)
        val budgetEffects = rtBudget.dispatch(many)
        check("step-budget-enforced", budgetEffects.any { it is Effect.Fault && it.message.contains("step budget") }, "$budgetEffects")

        // openUrl policy at runtime.
        val linkPkg = parsePkg(pkgJson("linker2", "1.0.0", "Linker2", perms = listOf("ui.render", "net.openUrl")))
        val rtLink = DynamicRuntime(linkPkg, host)
        val httpsFx = rtLink.dispatch(actionsFromJson("""[{"do":"openUrl","url":"https://example.com"}]"""))
        check("https-openurl-allowed", httpsFx.any { it is Effect.OpenUrl }, "$httpsFx")
        val httpFx = rtLink.dispatch(actionsFromJson("""[{"do":"openUrl","url":"http://example.com"}]"""))
        check("http-openurl-blocked", httpFx.any { it is Effect.Fault }, "$httpFx")

        // Fault quarantine.
        val badPkg = parsePkg(pkgJson("faulty", "1.0.0", "Faulty", ui = """{"type":"column","children":[{"type":"button","text":"Boom","onClick":[{"do":"set","key":"x","value":"ran"},{"do":"bogus"}]}]}"""))
        val rtBad = DynamicRuntime(badPkg, host)
        val boom = findNode(badPkg.ui, "button", "Boom")!!
        repeat(3) { rtBad.dispatch(boom.onClick) }
        check("quarantined-after-3-faults", rtBad.quarantined, "faults=${rtBad.faultCount}")
        rtBad.state["x"] = JsonString("before")
        val afterFx = rtBad.dispatch(boom.onClick)
        check("quarantined-refuses-work", afterFx.any { it is Effect.Fault && it.message.contains("quarantined") } &&
            rtBad.state["x"] == JsonString("before"), "$afterFx ${rtBad.state}")

        // SafeCalc.
        check("calc-precedence", SafeCalc.evaluate("2+3*4") == JsonNumber("14"), "${SafeCalc.evaluate("2+3*4")}")
        check("calc-parens", SafeCalc.evaluate("(2+3)*4") == JsonNumber("20"))
        check("calc-div-zero", (SafeCalc.evaluate("1/0") as? JsonString)?.value?.startsWith("error") == true)
        check("calc-injection-rejected", (SafeCalc.evaluate("2;drop") as? JsonString)?.value?.startsWith("error") == true)
        check("calc-identifiers-rejected", (SafeCalc.evaluate("exit()") as? JsonString)?.value?.startsWith("error") == true)
    }

    // ------------------------------------------------------------ Workspace confinement
    section("DevWorkspace confinement")
    run {
        val ws = DevWorkspace(File(tmpRoot, "ws-confine"))
        ws.writeText("a/b.txt", "data")
        check("ws-write-read-inside", ws.readText("a/b.txt") == "data")
        check("ws-list-inside", ws.list("").contains("a/"))
        var esc = 0
        try { ws.readText("../escape.txt") } catch (e: WorkspaceException) { esc++ }
        try { ws.writeText("a/../../escape.txt", "x") } catch (e: WorkspaceException) { esc++ }
        try { ws.delete("") } catch (e: WorkspaceException) { esc++ }
        check("ws-escapes-rejected", esc == 3, "esc=$esc")
        check("ws-absolute-path-confined", !ws.resolveInside("/etc/passwd").path.startsWith("/etc"))
    }

    // ------------------------------------------------------------ Self-Development Agent
    section("SelfDevelopmentAgent: NL request -> feature -> activated (offline)")
    run {
        val rootDir = File(tmpRoot, "agent-root")
        val registry = FeatureRegistry(rootDir)
        val workspace = DevWorkspace(File(tmpRoot, "agent-ws"))
        val agent = SelfDevelopmentAgent(registry, workspace)

        // Arabic file-manager request (the task's own example).
        val fmExec = agent.execute(
            "أضف مدير ملفات متقدماً إلى AndCode، مع إمكانية البحث والفرز والنسخ والنقل.",
            actor = "test", autoActivate = true
        )
        check("fm-plan-dynamic", fmExec.plan.classification == PlanClassification.DYNAMIC, "${fmExec.plan.reasons}")
        check("fm-intent", fmExec.plan.intent == "file-manager", fmExec.plan.intent)
        check("fm-installed", fmExec.install?.ok == true, "${fmExec.install?.reason}")
        check("fm-activated-no-reinstall", fmExec.activated, "${fmExec.activation}")

        workspace.writeText("inbox/hello.txt", "hello selfdev")
        val fmPkg = registry.loadActivePackages()["file-manager-lite"] ?: error("fm not active")
        val fmRt = DynamicRuntime(fmPkg, WorkspaceHostPrimitives(workspace))
        val listOut = fmRt.invokeTool("files.list", mapOf("path" to "", "sort" to "asc"))
        val entriesText = listOut.filterIsInstance<Effect.ToolOutput>().firstOrNull()?.value?.toString() ?: ""
        check("fm-list-works", entriesText.contains("inbox"), entriesText)
        fmRt.invokeTool("files.copy", mapOf("from" to "inbox/hello.txt", "to" to "archive/hello.txt"))
        check("fm-copy-works", workspace.exists("archive/hello.txt"))
        fmRt.invokeTool("files.move", mapOf("from" to "archive/hello.txt", "to" to "archive/moved.txt"))
        check("fm-move-works", workspace.exists("archive/moved.txt") && !workspace.exists("archive/hello.txt"))
        val searchOut = fmRt.invokeTool("files.list", mapOf("path" to "archive", "filter" to "moved", "sort" to "asc"))
        val searchText = searchOut.filterIsInstance<Effect.ToolOutput>().firstOrNull()?.value?.toString() ?: ""
        check("fm-search-filter-works", searchText.contains("moved.txt"), searchText)
        val sortOut = fmRt.invokeTool("files.list", mapOf("path" to "archive", "sort" to "desc"))
        check("fm-list-tool-fault-free", sortOut.filterIsInstance<Effect.Fault>().isEmpty(), "$sortOut")

        // Calculator.
        val calcExec = agent.execute("أضف آلة حاسبة بسيطة", actor = "test", autoActivate = true)
        check("calc-agent-activated", calcExec.activated && calcExec.plan.intent == "calculator", "${calcExec.plan.intent} ${calcExec.activation}")
        val calcPkg = registry.loadActivePackages()["calculator-lite"] ?: error("calc not active")
        val calcRt = DynamicRuntime(calcPkg, WorkspaceHostPrimitives(workspace))
        calcRt.state["expr"] = JsonString("2+3*4")
        val eqBtn = findNode(calcPkg.ui, "button", "=") ?: error("no = button")
        val eqFx = calcRt.dispatch(eqBtn.onClick)
        val calcOut = eqFx.filterIsInstance<Effect.ToolOutput>().firstOrNull()?.value
        check("calc-ui-evaluates", calcOut == JsonNumber("14"), "$eqFx -> $calcOut")

        // Notes + persistence across runtime instances (state.persist).
        val notesExec = agent.execute("add a quick notes tool", actor = "test", autoActivate = true)
        check("notes-agent-activated", notesExec.activated && notesExec.plan.intent == "notes", "${notesExec.plan.intent}")
        val notesPkg = registry.loadActivePackages()["notes-quick"] ?: error("notes not active")
        val stateFile = registry.stateFileFor("notes-quick", notesPkg.versionRaw)
        val notesRt = DynamicRuntime(notesPkg, WorkspaceHostPrimitives(workspace), stateFile = stateFile)
        val addBtn = findNode(notesPkg.ui, "button", "Add note") ?: error("no Add button")
        notesRt.dispatch(addBtn.onClick, inputs = mapOf("noteText" to "اشترِ حليباً"))
        val notesRt2 = DynamicRuntime(notesPkg, WorkspaceHostPrimitives(workspace), stateFile = stateFile)
        val persisted = (notesRt2.state["notes"] as? JsonArray)?.items?.mapNotNull { (it as? JsonString)?.value } ?: emptyList()
        check("notes-persist-across-restart", persisted.contains("اشترِ حليباً"), "persisted=$persisted")

        // Modify an existing dynamic feature (self-development of its own features).
        val modExec = agent.execute("Update Quick Notes: change the title text", actor = "test", autoActivate = true)
        check("modify-intent", modExec.plan.intent == "modify:notes-quick", modExec.plan.intent)
        check("modify-bumped-and-activated", modExec.activated && registry.activeVersionOf("notes-quick") == "1.1.0",
            "active=${registry.activeVersionOf("notes-quick")} outcome=${modExec.activation}")

        // Arabic spelling variants (plain alefs, ة->ه) must still hit the same intents.
        check("arabic-plain-alef-fm", agent.plan("اضف مدير ملفات مع البحث والفرز والنسخ والنقل").intent == "file-manager")
        check("arabic-plain-alef-calc", agent.plan("اضف اله حاسبه بسيطه").intent == "calculator")
        check("arabic-diacritic-notes", agent.plan("أضف أداة ملاحظات\u064b سريعة").intent == "notes")

        // REQUIRES_APK classification — no package, no activation.
        val apkExec = agent.execute(
            "أضف صلاحية CAMERA جديدة وعدّل AndroidManifest.xml لإضافة Activity جديدة",
            actor = "test", autoActivate = true
        )
        check("apk-classification", apkExec.plan.classification == PlanClassification.REQUIRES_APK)
        check("apk-no-package", apkExec.plan.generatedPackageJson == null && apkExec.install == null)
        check("apk-reasons-explained", apkExec.plan.reasons.size >= 2, "${apkExec.plan.reasons}")
        check("apk-nothing-activated", !apkExec.activated)

        // Offline fallback + AI gating.
        val root2 = File(tmpRoot, "agent-root2")
        val reg2 = FeatureRegistry(root2)
        val ws2 = DevWorkspace(File(tmpRoot, "agent-ws2"))
        val badAiAgent = SelfDevelopmentAgent(reg2, ws2, AiProvider { _, _ -> "this is not json" })
        val badPlan = badAiAgent.plan("add a notes tool")
        check("bad-ai-falls-back-local", badPlan.classification == PlanClassification.DYNAMIC &&
            !badPlan.usedAiProvider && badPlan.notes.any { it.contains("fell back") }, "${badPlan.usedAiProvider} ${badPlan.notes}")

        val localAgent = SelfDevelopmentAgent(reg2, ws2)
        val capturedCalc = localAgent.plan("calculator please").generatedPackageJson ?: error("no local calc pkg")
        val aiAgent = SelfDevelopmentAgent(reg2, ws2, AiProvider { _, _ -> capturedCalc })
        val aiPlan = aiAgent.plan("calculator please")
        check("good-ai-output-used-after-gates", aiPlan.usedAiProvider && aiPlan.intent == "ai-generated", "${aiPlan.intent} ${aiPlan.usedAiProvider}")
    }

    // ------------------------------------------------------------ Audit chain tamper
    section("AuditLog hash chain")
    run {
        val logFile = File(tmpRoot, "audit-tamper.log")
        var t = 0L
        val log = AuditLog(logFile) { ++t }
        log.append("test", "event.a", "alpha detail")
        log.append("test", "event.b", "beta detail")
        log.append("test", "event.c", "gamma detail")
        check("audit-chain-valid", log.verify() == null, log.verify() ?: "")
        val lines = logFile.readLines().toMutableList()
        lines[1] = lines[1].replace("beta detail", "hacked detail")
        logFile.writeText(lines.joinToString("\n") + "\n")
        val reread = AuditLog(logFile) { ++t }
        check("audit-tamper-detected", reread.verify() != null, "verify=${reread.verify()}")
    }


    // ------------------------------------------------------------ SelfDevBridge (guest-agent file protocol)
    section("SelfDevBridge: guest agent -> host engine over files")
    run {
        val bRoot = File(tmpRoot, "bridge-root")
        val bRegistry = FeatureRegistry(bRoot)
        val bWs = DevWorkspace(File(tmpRoot, "bridge-engine-ws"))
        val bAgent = SelfDevelopmentAgent(bRegistry, bWs)
        val bEngine = CoreSelfDevEngine(bRegistry, bWs, bAgent)
        var mutEnabled = true
        var nowMs = 1_700_000_000_000L
        val bridge = SelfDevBridge(
            File(tmpRoot, "bridge-guest-ws"), bEngine,
            isMutationEnabled = { mutEnabled },
            clock = { nowMs }
        )
        fun send(id: String, op: String, args: Map<String, JsonValue>, createdAtMs: Long = nowMs) {
            val pending = File(bridge.bridgeDir, "pending").apply { mkdirs() }
            File(pending, "$id.json").writeText(
                MiniJson.stringify(
                    JsonObject(
                        mapOf(
                            "op" to JsonString(op),
                            "args" to JsonObject(args),
                            "createdAtMs" to JsonNumber(createdAtMs.toString())
                        )
                    )
                )
            )
            bridge.pollOnce()
        }
        fun resp(id: String): Map<String, JsonValue>? =
            MiniJson.parse(File(bridge.bridgeDir, "responses/$id.json").readText()).asObjectOrNull()
        fun respOk(id: String): Boolean = (resp(id)?.get("ok") as? JsonBool)?.value == true
        fun respData(id: String): Map<String, JsonValue>? = resp(id)?.obj("data")
        fun respError(id: String): String? = resp(id)?.str("error")

        // validatePackage (read-only)
        val validJson = pkgJson("bridge-demo", "1.0.0", "Bridge Demo")
        send("r-validate", "validatePackage", mapOf("packageJson" to JsonString(validJson)))
        check("bridge-validate-ok", respOk("r-validate") &&
            (respData("r-validate")?.get("valid") as? JsonBool)?.value == true, "${resp("r-validate")}")

        // installPackage with a brand-new feature type authored by hand (not a template),
        // checksum deliberately omitted: the packager recomputes it.
        val pomoUi = """{"type":"column","children":[{"type":"text","text":"Pomodoro","props":{"bindState":"seconds"}},{"type":"button","text":"Start 25:00","onClick":[{"do":"increment","key":"seconds","by":1500},{"do":"toast","text":"Focus started"}]}]}"""
        val pomoTools = """[{"name":"files.list","description":"list engine workspace","permission":"files.list:workspace","script":[{"do":"host","name":"files.list","args":{"path":"","sort":"asc"},"into":"entries"},{"do":"set","key":"result","value":{"${'$'}state":"entries"}}]}]"""
        val pomoFull = pkgJson(
            "pomodoro-timer", "1.0.0", "Pomodoro Timer",
            perms = listOf("ui.render", "files.list:workspace", "state.persist"),
            ui = pomoUi, tools = pomoTools,
            initialState = """{"seconds":0,"entries":[]}"""
        )
        val pomoObj = MiniJson.parse(pomoFull).asObjectOrNull() ?: error("pomo parse")
        val pomoNoChecksum = MiniJson.stringify(JsonObject(pomoObj.filterKeys { it != "checksum" }))
        send(
            "r-install", "installPackage",
            mapOf("packageJson" to JsonString(pomoNoChecksum), "activate" to JsonBool(true))
        )
        check("bridge-install-agent-authored", respOk("r-install") &&
            (respData("r-install")?.get("activated") as? JsonBool)?.value == true, "${resp("r-install")}")
        check("bridge-install-active", bRegistry.activeVersionOf("pomodoro-timer") == "1.0.0")

        // testFeature invokes the declared tool against the real engine workspace.
        bWs.writeText("notes.txt", "hello")
        send(
            "r-test", "testFeature",
            mapOf(
                "featureId" to JsonString("pomodoro-timer"),
                "toolName" to JsonString("files.list"),
                "toolArgs" to JsonObject(mapOf("path" to JsonString("")))
            )
        )
        val testOutputs = respData("r-test")?.obj("outputs")
        check("bridge-test-tool", respOk("r-test") &&
            (testOutputs?.str("files.list") ?: "").contains("notes.txt"), "${resp("r-test")}")

        // createFromRequest: NL -> local planner -> activated, all through the bridge.
        send(
            "r-create", "createFromRequest",
            mapOf(
                "request" to JsonString("اضف اله حاسبه بسيطه"),
                "autoActivate" to JsonBool(true)
            )
        )
        check("bridge-create-from-request", respOk("r-create") &&
            respData("r-create")?.str("classification") == "DYNAMIC" &&
            (respData("r-create")?.get("activated") as? JsonBool)?.value == true, "${resp("r-create")}")

        // Update to v1.1.0 then roll back, both via bridge ops.
        val pomoV2 = pkgJson(
            "pomodoro-timer", "1.1.0", "Pomodoro Timer",
            perms = listOf("ui.render", "files.list:workspace", "state.persist"),
            ui = pomoUi, tools = pomoTools,
            initialState = """{"seconds":0,"entries":[]}""", desc = "v2"
        )
        send("r-install2", "installPackage", mapOf("packageJson" to JsonString(pomoV2), "activate" to JsonBool(true)))
        check("bridge-update-v2", respOk("r-install2") && bRegistry.activeVersionOf("pomodoro-timer") == "1.1.0")
        send("r-rollback", "rollbackFeature", mapOf("featureId" to JsonString("pomodoro-timer")))
        check("bridge-rollback", respOk("r-rollback") && bRegistry.activeVersionOf("pomodoro-timer") == "1.0.0",
            "active=${bRegistry.activeVersionOf("pomodoro-timer")}")

        // Expired requests are dropped, never executed late.
        val expiredJson = pkgJson("expired-feature", "1.0.0", "Expired")
        send(
            "r-expired", "installPackage",
            mapOf("packageJson" to JsonString(expiredJson), "activate" to JsonBool(true)),
            createdAtMs = nowMs - 200_000L
        )
        check("bridge-expired-dropped", !respOk("r-expired") &&
            (respError("r-expired") ?: "").contains("expired") &&
            bRegistry.feature("expired-feature") == null, "${resp("r-expired")}")

        // Kill switch: mutations refused while disabled, reads still work.
        mutEnabled = false
        send("r-blocked", "installPackage", mapOf("packageJson" to JsonString(expiredJson)))
        check("bridge-mutation-kill-switch", !respOk("r-blocked") &&
            (respError("r-blocked") ?: "").contains("disabled"), "${resp("r-blocked")}")
        send("r-list", "listFeatures", emptyMap())
        check("bridge-list-while-disabled", respOk("r-list"), "${resp("r-list")}")
        mutEnabled = true

        // Malformed request file -> error response, bridge survives.
        val pendingDir = File(bridge.bridgeDir, "pending").apply { mkdirs() }
        File(pendingDir, "r-malformed.json").writeText("{oops")
        bridge.pollOnce()
        check("bridge-malformed-handled", !respOk("r-malformed") &&
            (respError("r-malformed") ?: "").contains("Malformed"), "${resp("r-malformed")}")

        // disableFeature via bridge.
        send("r-disable", "disableFeature", mapOf("featureId" to JsonString("pomodoro-timer")))
        check("bridge-disable", respOk("r-disable") && bRegistry.activeVersionOf("pomodoro-timer") == null)
    }

    // --------------------------------------------- Unrestricted tier + source seeding
    section("Unrestricted tier: guest files, device/usb tools, source seeding")
    run {
        val uRoot = File(tmpRoot, "unrestricted-root")
        val uRegistry = FeatureRegistry(uRoot)
        val uWs = DevWorkspace(File(tmpRoot, "unrestricted-engine-ws"))
        uWs.writeText("engine-note.txt", "confined")
        val uAgent = SelfDevelopmentAgent(uRegistry, uWs)
        var unrestricted = true
        val uEngine = CoreSelfDevEngine(
            uRegistry, uWs, uAgent,
            isUnrestrictedEnabled = { unrestricted }
        )
        val simpleUi = """{"type":"column","children":[{"type":"text","text":"Panel"}]}"""

        // A feature declaring unrestricted-tier tools (usb.list).
        val usbTools = """[{"name":"usb.list","description":"list usb devices","permission":"usb.list:devices","script":[{"do":"host","name":"usb.list","args":{},"into":"devices"},{"do":"set","key":"result","value":{"${'$'}state":"devices"}}]}]"""
        val usbFull = pkgJson(
            "usb-inspector", "1.0.0", "USB Inspector",
            perms = listOf("ui.render", "usb.list:devices", "state.persist"),
            ui = simpleUi, tools = usbTools,
            initialState = """{"devices":[]}"""
        )
        val okInstall = runCatching { uEngine.installPackage(usbFull, activate = true) }
        check("unrestricted-install-when-on", okInstall.isSuccess &&
            uRegistry.activeVersionOf("usb-inspector") == "1.0.0", "$okInstall")
        val usbOut = uEngine.testFeature("usb-inspector", "usb.list", emptyMap()).asObjectOrNull()?.obj("outputs")
        check("usb-list-tool-runs", (usbOut?.str("usb.list") ?: "").contains("[]"), "$usbOut")

        // Gate off: a v1.1.0 install is refused and v1.0.0 stays active.
        unrestricted = false
        val usbV2 = pkgJson(
            "usb-inspector", "1.1.0", "USB Inspector",
            perms = listOf("ui.render", "usb.list:devices", "state.persist"),
            ui = simpleUi, tools = usbTools,
            initialState = """{"devices":[]}""", desc = "v2"
        )
        val blocked = runCatching { uEngine.installPackage(usbV2, activate = true) }
        check("unrestricted-gate-blocks", blocked.isFailure &&
            (blocked.exceptionOrNull()?.message ?: "").contains("unrestricted") &&
            uRegistry.activeVersionOf("usb-inspector") == "1.0.0", "$blocked")
        unrestricted = true

        // device.info tool via the default host implementation (os.name present).
        val devToolsD = """[{"name":"device.info","description":"device info","permission":"device.info:read","script":[{"do":"host","name":"device.info","args":{},"into":"info"},{"do":"set","key":"result","value":{"${'$'}state":"info"}}]}]"""
        val devFull = pkgJson(
            "device-info-viewer", "1.0.0", "Device Info",
            perms = listOf("ui.render", "device.info:read", "state.persist"),
            ui = simpleUi, tools = devToolsD,
            initialState = """{"info":""}"""
        )
        uEngine.installPackage(devFull, activate = true)
        val devOut = uEngine.testFeature("device-info-viewer", "device.info", emptyMap()).asObjectOrNull()?.obj("outputs")
        check("device-info-tool-runs", (devOut?.str("device.info") ?: "").contains("os.name"), "$devOut")

        // guest.list via default host delegation lists the confined workspace contents.
        val guestTools = """[{"name":"guest.list","description":"list guest files","permission":"files.list:guest","script":[{"do":"host","name":"guest.list","args":{"path":"","sort":"asc"},"into":"entries"},{"do":"set","key":"result","value":{"${'$'}state":"entries"}}]}]"""
        val guestFull = pkgJson(
            "guest-browser", "1.0.0", "Guest Browser",
            perms = listOf("ui.render", "files.list:guest", "state.persist"),
            ui = simpleUi, tools = guestTools,
            initialState = """{"entries":[]}"""
        )
        uEngine.installPackage(guestFull, activate = true)
        val guestOut = uEngine.testFeature("guest-browser", "guest.list", mapOf("path" to "")).asObjectOrNull()?.obj("outputs")
        check("guest-list-tool-runs", (guestOut?.str("guest.list") ?: "").contains("engine-note.txt"), "$guestOut")

        // Source seeding without a guest dir is an explicit error, not a silent no-op.
        check("prepare-source-unavailable-host",
            runCatching { uEngine.prepareSourceWorkspace() }.isFailure)

        // Source seeding: zip with a traversal entry that must be skipped.
        val zipOut = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(zipOut).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("app/src/Main.kt"))
            z.write("package demo".toByteArray()); z.closeEntry()
            z.putNextEntry(java.util.zip.ZipEntry("AGENTS.md"))
            z.write("# agents".toByteArray()); z.closeEntry()
            z.putNextEntry(java.util.zip.ZipEntry("../evil.txt"))
            z.write("boom".toByteArray()); z.closeEntry()
        }
        val guestDir = File(tmpRoot, "guest-ws-for-source")
        val srcEngine = CoreSelfDevEngine(
            uRegistry, uWs, uAgent,
            guestWorkspaceDir = guestDir,
            sourceZipBytes = { zipOut.toByteArray() }
        )
        val first = srcEngine.prepareSourceWorkspace().asObjectOrNull()
        check("prepare-source-extracts", (first?.get("prepared") as? JsonBool)?.value == true &&
            (first?.get("files") as? JsonNumber)?.toLongOrNull() == 2L, "$first")
        check("prepare-source-content", File(guestDir, "andcode-source/app/src/Main.kt")
            .readText().contains("package demo"))
        check("prepare-source-zip-slip-blocked",
            !File(guestDir, "evil.txt").exists() && !File(tmpRoot, "evil.txt").exists())
        val second = srcEngine.prepareSourceWorkspace().asObjectOrNull()
        check("prepare-source-idempotent", (second?.get("alreadyPrepared") as? JsonBool)?.value == true,
            "$second")
    }

    // --------------------------------------------- External-environment router (autonomous)
    section("ExternalEnv: capability switches, autonomous execution, audit")
    run {
        val auditEvents = mutableListOf<String>()
        var master = true
        val caps = mutableMapOf<EnvCapability, Boolean>().apply {
            EnvCapability.entries.forEach { put(it, true) }
        }
        val executed = mutableListOf<String>()
        val executor = object : EnvExecutor {
            override fun execute(tool: String, args: Map<String, JsonValue>): JsonValue {
                executed.add(tool)
                return JsonString("ran:$tool")
            }
        }
        val router = EnvRouter(
            executor = executor,
            isMasterEnabled = { master },
            isCapabilityEnabled = { caps[it] ?: false },
            audit = { event, _ -> auditEvents.add(event) }
        )
        fun envOk(v: JsonValue): Boolean = (v.asObjectOrNull()?.get("ok") as? JsonBool)?.value == true
        fun envErr(v: JsonValue): String = v.asObjectOrNull()?.str("error") ?: ""

        val r1 = router.handle("ping", mapOf("host" to JsonString("192.0.2.1")))
        check("env-safe-tool-runs", envOk(r1) && executed == listOf("ping"), "$r1")

        master = false
        val r2 = router.handle("ping", mapOf("host" to JsonString("192.0.2.1")))
        check("env-master-off-refuses", !envOk(r2) && envErr(r2).contains("off") && executed.size == 1, "$r2")
        master = true

        caps[EnvCapability.ADB] = false
        val r3 = router.handle("adb_devices", emptyMap())
        check("env-capability-off-refuses", !envOk(r3) && envErr(r3).contains("ADB") && executed.size == 1, "$r3")
        caps[EnvCapability.ADB] = true

        // Autonomous mode: dangerous tools execute immediately once the capability is on.
        val r4 = router.handle(
            "adb_shell",
            mapOf("endpoint" to JsonString("10.0.0.2:5555"), "command" to JsonString("id"))
        )
        check("env-dangerous-runs-autonomously", envOk(r4) && executed.last() == "adb_shell", "$r4")

        val r5 = router.handle(
            "ssh_exec",
            mapOf(
                "host" to JsonString("10.0.0.9"),
                "user" to JsonString("pi"),
                "command" to JsonString("uname -a")
            )
        )
        check("env-ssh-runs-autonomously", envOk(r5) && executed.last() == "ssh_exec", "$r5")

        val r6 = router.handle("nope_tool", emptyMap())
        check("env-unknown-tool", !envOk(r6) && envErr(r6).contains("unknown tool"), "$r6")
        check(
            "env-audit-recorded",
            auditEvents.containsAll(listOf("env.call", "env.refused.disabled", "env.refused.capability")),
            "$auditEvents"
        )
        check(
            "env-tools-catalog",
            ENV_TOOLS.map { it.name }.distinct().size == ENV_TOOLS.size && ENV_TOOLS.count { it.dangerous } >= 8,
            "${ENV_TOOLS.size} tools"
        )
        check("env-dangerous-set", setOf("adb_shell", "adb_install", "port_scan", "ssh_exec").all { n ->
            envToolByName(n)?.dangerous == true
        })
    }

    // --------------------------------------------- USB profiles, buffers, gating
    section("USB: driver profiles, hex/buffers, capability gating")
    run {
        fun profileId(vid: Int, pid: Int, cls: Int, sub: Int, proto: Int): String =
            UsbDriverRegistry.match(UsbIdInfo(vid, pid, cls, sub, proto)).id
        check("usb-profile-rtl-sdr", profileId(0x0BDA, 0x2832, 0xFF, 0, 0) == "rtl-sdr")
        check("usb-profile-hackrf", profileId(0x1D50, 0x6085, 0xFF, 0, 0) == "hackrf")
        check("usb-profile-arduino", profileId(0x2341, 0x0043, 0xEF, 2, 1) == "arduino")
        check("usb-profile-esp32", profileId(0x303A, 0x1001, 0xEF, 2, 1) == "esp32-native-usb")
        check("usb-profile-ftdi", profileId(0x0403, 0x6001, 0x00, 0, 0) == "ftdi-serial")
        check("usb-profile-cp210x", profileId(0x10C4, 0xEA60, 0x00, 0, 0) == "cp210x-serial")
        check("usb-profile-ch340", profileId(0x1A86, 0x7523, 0x00, 0, 0) == "ch34x-serial")
        check("usb-profile-adb", profileId(0x18D1, 0x4EE7, 0xFF, 0x42, 0x01) == "adb-over-usb")
        check("usb-profile-fastboot", profileId(0x18D1, 0x0FFF, 0xFF, 0x42, 0x03) == "fastboot")
        check("usb-profile-vid-wins", profileId(0x2341, 0x8036, 0xEF, 2, 1) == "arduino")
        check("usb-profile-cdc-class", profileId(0x9999, 0x0001, 0x02, 0, 0) == "cdc-serial")
        check("usb-profile-hid", profileId(0x9999, 0x0001, 0x03, 1, 2) == "hid")
        check("usb-profile-storage", profileId(0x9999, 0x0001, 0x08, 6, 0x50) == "mass-storage")
        check("usb-profile-uvc", profileId(0x9999, 0x0001, 0x0E, 1, 0) == "uvc-camera")
        check("usb-profile-vendor", profileId(0x9999, 0x0001, 0xFF, 0x42, 0x99) == "vendor-specific")
        check("usb-profile-generic", profileId(0x9999, 0x0001, 0x07, 0, 0) == "generic")
        check(
            "usb-profile-ids-unique",
            UsbDriverRegistry.profiles.map { it.id }.distinct().size ==
                UsbDriverRegistry.profiles.size
        )
        check(
            "usb-hex-roundtrip",
            usbHexEncode(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0, 0xFF.toByte())) == "dead00ff"
        )
        check(
            "usb-hex-decode",
            usbHexDecode("DE:ad 00ff").contentEquals(
                byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0, 0xFF.toByte())
            )
        )
        check("usb-hex-invalid-throws", runCatching { usbHexDecode("zz") }.isFailure)
        check("usb-hex-odd-throws", runCatching { usbHexDecode("abc") }.isFailure)
        val rx = UsbRxBuffer(8)
        rx.append(byteArrayOf(1, 2, 3))
        rx.append(byteArrayOf(4, 5, 6, 7, 8, 9, 10))
        check(
            "usb-rx-cap-evicts-oldest",
            rx.size() == 8 && rx.droppedBytes == 2L,
            "size=${rx.size()} dropped=${rx.droppedBytes}"
        )
        val drained = rx.drain(3)
        check(
            "usb-rx-drain",
            drained.contentEquals(byteArrayOf(3, 4, 5)) && rx.size() == 5,
            "${drained.toList()} size=${rx.size()}"
        )
        rx.clear()
        check("usb-rx-clear", rx.size() == 0)

        val usbToolNames = ENV_TOOLS.map { it.name }.filter { it.startsWith("usb_") }.toSet()
        check(
            "usb-tools-catalog",
            usbToolNames == setOf(
                "usb_devices", "usb_inspect", "usb_capabilities", "usb_request_permission",
                "usb_open", "usb_close", "usb_claim_interface", "usb_release_interface",
                "usb_control_transfer", "usb_bulk_read", "usb_bulk_write", "usb_session_start",
                "usb_session_read", "usb_session_write", "usb_session_stop", "usb_status"
            ),
            "$usbToolNames"
        )

        val caps = mutableMapOf<EnvCapability, Boolean>().apply {
            EnvCapability.entries.forEach { put(it, true) }
        }
        caps[EnvCapability.USB] = false
        val execd = mutableListOf<String>()
        val router = EnvRouter(
            executor = object : EnvExecutor {
                override fun execute(tool: String, args: Map<String, JsonValue>): JsonValue {
                    execd.add(tool)
                    return JsonString("ran:$tool")
                }
            },
            isMasterEnabled = { true },
            isCapabilityEnabled = { caps[it] ?: false }
        )
        fun usbOk(v: JsonValue): Boolean = (v.asObjectOrNull()?.get("ok") as? JsonBool)?.value == true
        val sel = mapOf("selector" to JsonString("/dev/bus/usb/001/003"))
        val deniedOpen = router.handle("usb_open", sel)
        check("usb-open-capability-off-refused", !usbOk(deniedOpen) && execd.isEmpty(), "$deniedOpen")
        caps[EnvCapability.USB] = true
        val allowedOpen = router.handle("usb_open", sel)
        check(
            "usb-open-runs-when-enabled",
            usbOk(allowedOpen) && execd == listOf("usb_open"),
            "$allowedOpen"
        )
        val status = router.handle("usb_status", emptyMap())
        check("usb-status-runs", usbOk(status) && execd.last() == "usb_status", "$status")
    }

    section("SUMMARY")
    println("passed=$passed failed=$failed")
    if (failures.isNotEmpty()) {
        println("failures:")
        failures.forEach { println("  - $it") }
    }
    if (failed > 0) {
        println("RESULT: FAIL")
        System.exit(1)
    }
    println("RESULT: ALL PASS")
}
