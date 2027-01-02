package com.almushrea.selfdev

import com.almushrea.selfdev.agent.AiProvider
import com.almushrea.selfdev.agent.PlanClassification
import com.almushrea.selfdev.agent.SelfDevelopmentAgent
import com.almushrea.selfdev.agent.WorkspaceHostPrimitives
import com.almushrea.selfdev.bridge.CoreSelfDevEngine
import com.almushrea.selfdev.bridge.SelfDevBridge
import com.almushrea.selfdev.env.DriverAttachment
import com.almushrea.selfdev.env.DriverHandle
import com.almushrea.selfdev.env.DriverState
import com.almushrea.selfdev.env.ENV_TOOLS
import com.almushrea.selfdev.env.EndpointInfo
import com.almushrea.selfdev.env.EndpointKind
import com.almushrea.selfdev.env.EnvCapability
import com.almushrea.selfdev.env.EnvExecutor
import com.almushrea.selfdev.env.EnvRouter
import com.almushrea.selfdev.env.HostKeyDecision
import com.almushrea.selfdev.env.KnownSshHosts
import com.almushrea.selfdev.env.SessionDriverGuard
import com.almushrea.selfdev.env.SshFingerprints
import com.almushrea.selfdev.env.USB_CLASS_HID_VALUE
import com.almushrea.selfdev.env.UsbDriverRegistry
import com.almushrea.selfdev.env.UsbDriverStatus
import com.almushrea.selfdev.env.UsbDrivers
import com.almushrea.selfdev.env.UsbIdInfo
import com.almushrea.selfdev.env.UsbRxBuffer
import com.almushrea.selfdev.env.UsbSessionRef
import com.almushrea.selfdev.env.availableOperations
import com.almushrea.selfdev.env.envToolByName
import com.almushrea.selfdev.env.missingEndpointRequirements
import com.almushrea.selfdev.env.parseSerialParams
import com.almushrea.selfdev.env.rawClaimRefusal
import com.almushrea.selfdev.env.rawTransferRefusal
import com.almushrea.selfdev.env.sessionsToInvalidateOnDetach
import com.almushrea.selfdev.env.usbHexDecode
import com.almushrea.selfdev.env.usbHexEncode
import com.almushrea.selfdev.flipper.ByteTransport
import com.almushrea.selfdev.flipper.DelimitedFrameDecoder
import com.almushrea.selfdev.flipper.FlipperMain
import com.almushrea.selfdev.flipper.FlipperProto
import com.almushrea.selfdev.flipper.FlipperRpcException
import com.almushrea.selfdev.flipper.FlipperRpcSession
import com.almushrea.selfdev.flipper.ProtoReader
import com.almushrea.selfdev.flipper.ProtoWire
import com.almushrea.selfdev.hid.parseHidReportDescriptor
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.json.asObjectOrNull
import com.almushrea.selfdev.json.obj
import com.almushrea.selfdev.json.str
import com.almushrea.selfdev.model.ActionSpec
import com.almushrea.selfdev.model.FeaturePackage
import com.almushrea.selfdev.model.Semver
import com.almushrea.selfdev.model.UiNode
import com.almushrea.selfdev.model.parseActions
import com.almushrea.selfdev.model.parseManifest
import com.almushrea.selfdev.mtp.MtpContainerType
import com.almushrea.selfdev.mtp.MtpOp
import com.almushrea.selfdev.mtp.MtpProtocol
import com.almushrea.selfdev.mtp.MtpResponse
import com.almushrea.selfdev.mtp.MtpTransferException
import com.almushrea.selfdev.mtp.MtpTransport
import com.almushrea.selfdev.mtp.buildObjectInfo
import com.almushrea.selfdev.mtp.encodeMtpContainer
import com.almushrea.selfdev.mtp.mtpU32Payload
import com.almushrea.selfdev.mtp.parseMtpHeader
import com.almushrea.selfdev.mtp.parseMtpU32List
import com.almushrea.selfdev.mtp.parseObjectInfo
import com.almushrea.selfdev.mtp.putU32
import com.almushrea.selfdev.mtp.u32At
import com.almushrea.selfdev.nativestack.NativeStackStatus
import com.almushrea.selfdev.nativestack.NativeStacks
import com.almushrea.selfdev.nativestack.TxPolicy
import com.almushrea.selfdev.registry.FeatureRegistry
import com.almushrea.selfdev.registry.FeatureState
import com.almushrea.selfdev.runtime.DynamicRuntime
import com.almushrea.selfdev.runtime.Effect
import com.almushrea.selfdev.runtime.SafeCalc
import com.almushrea.selfdev.security.AuditLog
import com.almushrea.selfdev.security.Integrity
import com.almushrea.selfdev.termux.TermuxJobState
import com.almushrea.selfdev.termux.buildTermuxProbeCommand
import com.almushrea.selfdev.termux.buildTermuxWrapperScript
import com.almushrea.selfdev.termux.deriveTermuxJobState
import com.almushrea.selfdev.termux.parseTermuxToolProbe
import com.almushrea.selfdev.validation.FeatureValidator
import com.almushrea.selfdev.wifi.WifiBackendKind
import com.almushrea.selfdev.wifi.WifiBackends
import com.almushrea.selfdev.workspace.DevWorkspace
import com.almushrea.selfdev.workspace.WorkspaceException
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.nio.file.Files
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch

class MockFlipperTransport : ByteTransport {
    private val decoder = DelimitedFrameDecoder()
    val requestIds = mutableListOf<Int>()
    private var outbound = ByteArray(0)
    var sliceBytes = Int.MAX_VALUE
    var silent = false
    var junkFirst = false

    override fun write(data: ByteArray) {
        for (frame in decoder.feed(data)) {
            if (silent) continue
            val req = FlipperProto.decodeMain(frame)
            requestIds += req.commandId
            respond(req)
        }
    }

    override fun read(
        maxBytes: Int,
        timeoutMs: Int,
    ): ByteArray {
        if (outbound.isEmpty()) return ByteArray(0)
        val n = minOf(maxBytes, sliceBytes, outbound.size)
        val out = outbound.copyOf(n)
        outbound = outbound.copyOfRange(n, outbound.size)
        return out
    }

    private fun send(main: FlipperMain) {
        outbound +=
            ProtoWire.encodeDelimited(
                FlipperProto.encodeMain(
                    main.commandId,
                    main.contentField,
                    main.content,
                    main.commandStatus,
                    main.hasNext,
                ),
            )
    }

    private fun respond(req: FlipperMain) {
        if (junkFirst) {
            send(FlipperMain(req.commandId + 50, 0, false, 4, ByteArray(0)))
            junkFirst = false
        }
        when (req.contentField) {
            FlipperProto.CONTENT_SYSTEM_PING_REQUEST -> {
                val dataReader = com.almushrea.selfdev.flipper.ProtoReader(req.content)
                var data = ByteArray(0)
                while (!dataReader.exhausted) {
                    val (f, wire) = dataReader.readTag()
                    if (f == 1) data = dataReader.readBytes() else dataReader.skip(wire)
                }
                send(
                    FlipperMain(
                        req.commandId,
                        0,
                        false,
                        FlipperProto.CONTENT_SYSTEM_PING_RESPONSE,
                        ProtoWire.bytesField(1, data),
                    ),
                )
            }
            FlipperProto.CONTENT_SYSTEM_DEVICE_INFO_REQUEST -> {
                val pairs = listOf("model" to "Flipper Zero", "firmware" to "9.9")
                pairs.forEachIndexed { idx, (k, v) ->
                    send(
                        FlipperMain(
                            req.commandId,
                            0,
                            idx < pairs.size - 1,
                            FlipperProto.CONTENT_SYSTEM_DEVICE_INFO_RESPONSE,
                            ProtoWire.concat(
                                ProtoWire.stringField(1, k),
                                ProtoWire.stringField(2, v),
                            ),
                        ),
                    )
                }
            }
            FlipperProto.CONTENT_SYSTEM_PROTOBUF_VERSION_REQUEST -> {
                send(
                    FlipperMain(
                        req.commandId,
                        0,
                        false,
                        FlipperProto.CONTENT_SYSTEM_PROTOBUF_VERSION_RESPONSE,
                        ProtoWire.concat(
                            ProtoWire.varintField(1, 3),
                            ProtoWire.varintField(2, 7),
                        ),
                    ),
                )
            }
            FlipperProto.CONTENT_STORAGE_LIST_REQUEST -> {
                fun fileMsg(
                    name: String,
                    dir: Boolean,
                    size: Long,
                ): ByteArray =
                    ProtoWire.concat(
                        ProtoWire.varintField(1, if (dir) 1 else 0),
                        ProtoWire.stringField(2, name),
                        ProtoWire.varintField(3, size),
                    )
                send(
                    FlipperMain(
                        req.commandId,
                        0,
                        true,
                        FlipperProto.CONTENT_STORAGE_LIST_RESPONSE,
                        ProtoWire.bytesField(1, fileMsg("a.txt", false, 2)),
                    ),
                )
                send(
                    FlipperMain(
                        req.commandId,
                        0,
                        false,
                        FlipperProto.CONTENT_STORAGE_LIST_RESPONSE,
                        ProtoWire.bytesField(1, fileMsg("dir1", true, 0)),
                    ),
                )
            }
            FlipperProto.CONTENT_STORAGE_READ_REQUEST -> {
                fun readMsg(chunk: ByteArray): ByteArray =
                    ProtoWire.bytesField(
                        1,
                        ProtoWire.bytesField(4, chunk),
                    )
                send(
                    FlipperMain(
                        req.commandId,
                        0,
                        true,
                        FlipperProto.CONTENT_STORAGE_READ_RESPONSE,
                        readMsg("hel".toByteArray()),
                    ),
                )
                send(
                    FlipperMain(
                        req.commandId,
                        0,
                        false,
                        FlipperProto.CONTENT_STORAGE_READ_RESPONSE,
                        readMsg("lo!".toByteArray()),
                    ),
                )
            }
            else ->
                send(
                    FlipperMain(req.commandId, 3, false, 4, ByteArray(0)),
                )
        }
    }
}

private var passed = 0
private var failed = 0
private val failures = mutableListOf<String>()

private fun check(
    name: String,
    cond: Boolean,
    detail: String = "",
) {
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
    desc: String = "test feature",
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

private fun findNode(
    node: UiNode,
    type: String,
    text: String? = null,
): UiNode? {
    if (node.type == type && (text == null || node.text == text)) return node
    for (c in node.children) {
        val r = findNode(c, type, text)
        if (r != null) return r
    }
    return null
}

private fun actionsFromJson(jsonArrayText: String): List<ActionSpec> = parseActions(MiniJson.parse(jsonArrayText))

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
        try {
            MiniJson.parse("{bad json")
        } catch (e: Exception) {
            threw = true
        }
        check("malformed-rejected", threw)
        var threw2 = false
        try {
            MiniJson.parse("""{"a":1} trailing""")
        } catch (e: Exception) {
            threw2 = true
        }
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
        check(
            "unknown-permission-rejected",
            !repUnknown.valid &&
                repUnknown.errors.any {
                    it.contains("unknown permissions")
                },
            repUnknown.errors.joinToString(";"),
        )

        val httpUi = """{"type":"column","children":[{"type":"button","text":"go","onClick":[{"do":"openUrl","url":"http://example.com"}]}]}"""
        val httpPkg = parsePkg(pkgJson("linker", "1.0.0", "Linker", perms = listOf("ui.render", "net.openUrl"), ui = httpUi))
        val repHttp = FeatureValidator.validate(httpPkg)
        check("http-openurl-rejected", !repHttp.valid && repHttp.errors.any { it.contains("https") }, repHttp.errors.joinToString(";"))

        val good = pkgJson("notes-c", "1.0.0", "Notes C")
        val tampered = good.replace("\"Notes C\"", "\"Notes X\"")
        val repTamper = FeatureValidator.validate(parsePkg(tampered))
        check(
            "tampered-checksum-rejected",
            !repTamper.valid &&
                repTamper.errors.any {
                    it.contains("checksum")
                },
            repTamper.errors.joinToString(";"),
        )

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
        check(
            "survives-restart",
            registryRestarted.activeVersionOf("demo-page") == "1.0.0" &&
                registryRestarted.loadActivePackages()["demo-page"]?.ui?.children?.firstOrNull()?.text == "Version one",
        )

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
        check(
            "unapproved-permission-denied",
            denied is com.almushrea.selfdev.registry.OpOutcome.Failed &&
                denied.reason.contains("unapproved"),
            "$denied",
        )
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
        val badPkg =
            parsePkg(
                pkgJson(
                    "faulty",
                    "1.0.0",
                    "Faulty",
                    ui = """{"type":"column","children":[{"type":"button","text":"Boom","onClick":[{"do":"set","key":"x","value":"ran"},{"do":"bogus"}]}]}""",
                ),
            )
        val rtBad = DynamicRuntime(badPkg, host)
        val boom = findNode(badPkg.ui, "button", "Boom")!!
        repeat(3) { rtBad.dispatch(boom.onClick) }
        check("quarantined-after-3-faults", rtBad.quarantined, "faults=${rtBad.faultCount}")
        rtBad.state["x"] = JsonString("before")
        val afterFx = rtBad.dispatch(boom.onClick)
        check(
            "quarantined-refuses-work",
            afterFx.any { it is Effect.Fault && it.message.contains("quarantined") } &&
                rtBad.state["x"] == JsonString("before"),
            "$afterFx ${rtBad.state}",
        )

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
        try {
            ws.readText("../escape.txt")
        } catch (e: WorkspaceException) {
            esc++
        }
        try {
            ws.writeText("a/../../escape.txt", "x")
        } catch (e: WorkspaceException) {
            esc++
        }
        try {
            ws.delete("")
        } catch (e: WorkspaceException) {
            esc++
        }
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
        val fmExec =
            agent.execute(
                "أضف مدير ملفات متقدماً إلى AndCode، مع إمكانية البحث والفرز والنسخ والنقل.",
                actor = "test",
                autoActivate = true,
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
        check(
            "calc-agent-activated",
            calcExec.activated && calcExec.plan.intent == "calculator",
            "${calcExec.plan.intent} ${calcExec.activation}",
        )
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
        check(
            "modify-bumped-and-activated",
            modExec.activated && registry.activeVersionOf("notes-quick") == "1.1.0",
            "active=${registry.activeVersionOf("notes-quick")} outcome=${modExec.activation}",
        )

        // Arabic spelling variants (plain alefs, ة->ه) must still hit the same intents.
        check("arabic-plain-alef-fm", agent.plan("اضف مدير ملفات مع البحث والفرز والنسخ والنقل").intent == "file-manager")
        check("arabic-plain-alef-calc", agent.plan("اضف اله حاسبه بسيطه").intent == "calculator")
        check("arabic-diacritic-notes", agent.plan("أضف أداة ملاحظات\u064b سريعة").intent == "notes")

        // REQUIRES_APK classification — no package, no activation.
        val apkExec =
            agent.execute(
                "أضف صلاحية CAMERA جديدة وعدّل AndroidManifest.xml لإضافة Activity جديدة",
                actor = "test",
                autoActivate = true,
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
        check(
            "bad-ai-falls-back-local",
            badPlan.classification == PlanClassification.DYNAMIC &&
                !badPlan.usedAiProvider && badPlan.notes.any { it.contains("fell back") },
            "${badPlan.usedAiProvider} ${badPlan.notes}",
        )

        val localAgent = SelfDevelopmentAgent(reg2, ws2)
        val capturedCalc = localAgent.plan("calculator please").generatedPackageJson ?: error("no local calc pkg")
        val aiAgent = SelfDevelopmentAgent(reg2, ws2, AiProvider { _, _ -> capturedCalc })
        val aiPlan = aiAgent.plan("calculator please")
        check(
            "good-ai-output-used-after-gates",
            aiPlan.usedAiProvider && aiPlan.intent == "ai-generated",
            "${aiPlan.intent} ${aiPlan.usedAiProvider}",
        )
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
        val bridge =
            SelfDevBridge(
                File(tmpRoot, "bridge-guest-ws"),
                bEngine,
                isMutationEnabled = { mutEnabled },
                clock = { nowMs },
            )

        fun send(
            id: String,
            op: String,
            args: Map<String, JsonValue>,
            createdAtMs: Long = nowMs,
        ) {
            val pending = File(bridge.bridgeDir, "pending").apply { mkdirs() }
            File(pending, "$id.json").writeText(
                MiniJson.stringify(
                    JsonObject(
                        mapOf(
                            "op" to JsonString(op),
                            "args" to JsonObject(args),
                            "createdAtMs" to JsonNumber(createdAtMs.toString()),
                        ),
                    ),
                ),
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
        check(
            "bridge-validate-ok",
            respOk("r-validate") &&
                (respData("r-validate")?.get("valid") as? JsonBool)?.value == true,
            "${resp("r-validate")}",
        )

        // installPackage with a brand-new feature type authored by hand (not a template),
        // checksum deliberately omitted: the packager recomputes it.
        val pomoUi = """{"type":"column","children":[{"type":"text","text":"Pomodoro","props":{"bindState":"seconds"}},{"type":"button","text":"Start 25:00","onClick":[{"do":"increment","key":"seconds","by":1500},{"do":"toast","text":"Focus started"}]}]}"""
        val pomoTools = """[{"name":"files.list","description":"list engine workspace","permission":"files.list:workspace","script":[{"do":"host","name":"files.list","args":{"path":"","sort":"asc"},"into":"entries"},{"do":"set","key":"result","value":{"${'$'}state":"entries"}}]}]"""
        val pomoFull =
            pkgJson(
                "pomodoro-timer",
                "1.0.0",
                "Pomodoro Timer",
                perms = listOf("ui.render", "files.list:workspace", "state.persist"),
                ui = pomoUi,
                tools = pomoTools,
                initialState = """{"seconds":0,"entries":[]}""",
            )
        val pomoObj = MiniJson.parse(pomoFull).asObjectOrNull() ?: error("pomo parse")
        val pomoNoChecksum = MiniJson.stringify(JsonObject(pomoObj.filterKeys { it != "checksum" }))
        send(
            "r-install",
            "installPackage",
            mapOf("packageJson" to JsonString(pomoNoChecksum), "activate" to JsonBool(true)),
        )
        check(
            "bridge-install-agent-authored",
            respOk("r-install") &&
                (respData("r-install")?.get("activated") as? JsonBool)?.value == true,
            "${resp("r-install")}",
        )
        check("bridge-install-active", bRegistry.activeVersionOf("pomodoro-timer") == "1.0.0")

        // testFeature invokes the declared tool against the real engine workspace.
        bWs.writeText("notes.txt", "hello")
        send(
            "r-test",
            "testFeature",
            mapOf(
                "featureId" to JsonString("pomodoro-timer"),
                "toolName" to JsonString("files.list"),
                "toolArgs" to JsonObject(mapOf("path" to JsonString(""))),
            ),
        )
        val testOutputs = respData("r-test")?.obj("outputs")
        check(
            "bridge-test-tool",
            respOk("r-test") &&
                (testOutputs?.str("files.list") ?: "").contains("notes.txt"),
            "${resp("r-test")}",
        )

        // createFromRequest: NL -> local planner -> activated, all through the bridge.
        send(
            "r-create",
            "createFromRequest",
            mapOf(
                "request" to JsonString("اضف اله حاسبه بسيطه"),
                "autoActivate" to JsonBool(true),
            ),
        )
        check(
            "bridge-create-from-request",
            respOk("r-create") &&
                respData("r-create")?.str("classification") == "DYNAMIC" &&
                (respData("r-create")?.get("activated") as? JsonBool)?.value == true,
            "${resp("r-create")}",
        )

        // Update to v1.1.0 then roll back, both via bridge ops.
        val pomoV2 =
            pkgJson(
                "pomodoro-timer",
                "1.1.0",
                "Pomodoro Timer",
                perms = listOf("ui.render", "files.list:workspace", "state.persist"),
                ui = pomoUi,
                tools = pomoTools,
                initialState = """{"seconds":0,"entries":[]}""",
                desc = "v2",
            )
        send("r-install2", "installPackage", mapOf("packageJson" to JsonString(pomoV2), "activate" to JsonBool(true)))
        check("bridge-update-v2", respOk("r-install2") && bRegistry.activeVersionOf("pomodoro-timer") == "1.1.0")
        send("r-rollback", "rollbackFeature", mapOf("featureId" to JsonString("pomodoro-timer")))
        check(
            "bridge-rollback",
            respOk("r-rollback") && bRegistry.activeVersionOf("pomodoro-timer") == "1.0.0",
            "active=${bRegistry.activeVersionOf("pomodoro-timer")}",
        )

        // Expired requests are dropped, never executed late.
        val expiredJson = pkgJson("expired-feature", "1.0.0", "Expired")
        send(
            "r-expired",
            "installPackage",
            mapOf("packageJson" to JsonString(expiredJson), "activate" to JsonBool(true)),
            createdAtMs = nowMs - 200_000L,
        )
        check(
            "bridge-expired-dropped",
            !respOk("r-expired") &&
                (respError("r-expired") ?: "").contains("expired") &&
                bRegistry.feature("expired-feature") == null,
            "${resp("r-expired")}",
        )

        // Kill switch: mutations refused while disabled, reads still work.
        mutEnabled = false
        send("r-blocked", "installPackage", mapOf("packageJson" to JsonString(expiredJson)))
        check(
            "bridge-mutation-kill-switch",
            !respOk("r-blocked") &&
                (respError("r-blocked") ?: "").contains("disabled"),
            "${resp("r-blocked")}",
        )
        send("r-list", "listFeatures", emptyMap())
        check("bridge-list-while-disabled", respOk("r-list"), "${resp("r-list")}")
        mutEnabled = true

        // Malformed request file -> error response, bridge survives.
        val pendingDir = File(bridge.bridgeDir, "pending").apply { mkdirs() }
        File(pendingDir, "r-malformed.json").writeText("{oops")
        bridge.pollOnce()
        check(
            "bridge-malformed-handled",
            !respOk("r-malformed") &&
                (respError("r-malformed") ?: "").contains("Malformed"),
            "${resp("r-malformed")}",
        )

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
        val uEngine =
            CoreSelfDevEngine(
                uRegistry,
                uWs,
                uAgent,
                isUnrestrictedEnabled = { unrestricted },
            )
        val simpleUi = """{"type":"column","children":[{"type":"text","text":"Panel"}]}"""

        // A feature declaring unrestricted-tier tools (usb.list).
        val usbTools = """[{"name":"usb.list","description":"list usb devices","permission":"usb.list:devices","script":[{"do":"host","name":"usb.list","args":{},"into":"devices"},{"do":"set","key":"result","value":{"${'$'}state":"devices"}}]}]"""
        val usbFull =
            pkgJson(
                "usb-inspector",
                "1.0.0",
                "USB Inspector",
                perms = listOf("ui.render", "usb.list:devices", "state.persist"),
                ui = simpleUi,
                tools = usbTools,
                initialState = """{"devices":[]}""",
            )
        val okInstall = runCatching { uEngine.installPackage(usbFull, activate = true) }
        check(
            "unrestricted-install-when-on",
            okInstall.isSuccess &&
                uRegistry.activeVersionOf("usb-inspector") == "1.0.0",
            "$okInstall",
        )
        val usbOut = uEngine.testFeature("usb-inspector", "usb.list", emptyMap()).asObjectOrNull()?.obj("outputs")
        check("usb-list-tool-runs", (usbOut?.str("usb.list") ?: "").contains("[]"), "$usbOut")

        // Gate off: a v1.1.0 install is refused and v1.0.0 stays active.
        unrestricted = false
        val usbV2 =
            pkgJson(
                "usb-inspector",
                "1.1.0",
                "USB Inspector",
                perms = listOf("ui.render", "usb.list:devices", "state.persist"),
                ui = simpleUi,
                tools = usbTools,
                initialState = """{"devices":[]}""",
                desc = "v2",
            )
        val blocked = runCatching { uEngine.installPackage(usbV2, activate = true) }
        check(
            "unrestricted-gate-blocks",
            blocked.isFailure &&
                (blocked.exceptionOrNull()?.message ?: "").contains("unrestricted") &&
                uRegistry.activeVersionOf("usb-inspector") == "1.0.0",
            "$blocked",
        )
        unrestricted = true

        // device.info tool via the default host implementation (os.name present).
        val devToolsD = """[{"name":"device.info","description":"device info","permission":"device.info:read","script":[{"do":"host","name":"device.info","args":{},"into":"info"},{"do":"set","key":"result","value":{"${'$'}state":"info"}}]}]"""
        val devFull =
            pkgJson(
                "device-info-viewer",
                "1.0.0",
                "Device Info",
                perms = listOf("ui.render", "device.info:read", "state.persist"),
                ui = simpleUi,
                tools = devToolsD,
                initialState = """{"info":""}""",
            )
        uEngine.installPackage(devFull, activate = true)
        val devOut = uEngine.testFeature("device-info-viewer", "device.info", emptyMap()).asObjectOrNull()?.obj("outputs")
        check("device-info-tool-runs", (devOut?.str("device.info") ?: "").contains("os.name"), "$devOut")

        // guest.list via default host delegation lists the confined workspace contents.
        val guestTools = """[{"name":"guest.list","description":"list guest files","permission":"files.list:guest","script":[{"do":"host","name":"guest.list","args":{"path":"","sort":"asc"},"into":"entries"},{"do":"set","key":"result","value":{"${'$'}state":"entries"}}]}]"""
        val guestFull =
            pkgJson(
                "guest-browser",
                "1.0.0",
                "Guest Browser",
                perms = listOf("ui.render", "files.list:guest", "state.persist"),
                ui = simpleUi,
                tools = guestTools,
                initialState = """{"entries":[]}""",
            )
        uEngine.installPackage(guestFull, activate = true)
        val guestOut = uEngine.testFeature("guest-browser", "guest.list", mapOf("path" to "")).asObjectOrNull()?.obj("outputs")
        check("guest-list-tool-runs", (guestOut?.str("guest.list") ?: "").contains("engine-note.txt"), "$guestOut")

        // Source seeding without a guest dir is an explicit error, not a silent no-op.
        check(
            "prepare-source-unavailable-host",
            runCatching { uEngine.prepareSourceWorkspace() }.isFailure,
        )

        // Source seeding: zip with a traversal entry that must be skipped.
        val zipOut = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(zipOut).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("app/src/Main.kt"))
            z.write("package demo".toByteArray())
            z.closeEntry()
            z.putNextEntry(java.util.zip.ZipEntry("AGENTS.md"))
            z.write("# agents".toByteArray())
            z.closeEntry()
            z.putNextEntry(java.util.zip.ZipEntry("../evil.txt"))
            z.write("boom".toByteArray())
            z.closeEntry()
        }
        val guestDir = File(tmpRoot, "guest-ws-for-source")
        val srcEngine =
            CoreSelfDevEngine(
                uRegistry,
                uWs,
                uAgent,
                guestWorkspaceDir = guestDir,
                sourceZipBytes = { zipOut.toByteArray() },
            )
        val first = srcEngine.prepareSourceWorkspace().asObjectOrNull()
        check(
            "prepare-source-extracts",
            (first?.get("prepared") as? JsonBool)?.value == true &&
                (first?.get("files") as? JsonNumber)?.toLongOrNull() == 2L,
            "$first",
        )
        check(
            "prepare-source-content",
            File(guestDir, "andcode-source/app/src/Main.kt")
                .readText().contains("package demo"),
        )
        check(
            "prepare-source-zip-slip-blocked",
            !File(guestDir, "evil.txt").exists() && !File(tmpRoot, "evil.txt").exists(),
        )
        val second = srcEngine.prepareSourceWorkspace().asObjectOrNull()
        check(
            "prepare-source-idempotent",
            (second?.get("alreadyPrepared") as? JsonBool)?.value == true,
            "$second",
        )
    }

    // --------------------------------------------- External-environment router (autonomous)
    section("ExternalEnv: capability switches, autonomous execution, audit")
    run {
        val auditEvents = mutableListOf<String>()
        var master = true
        val caps =
            mutableMapOf<EnvCapability, Boolean>().apply {
                EnvCapability.entries.forEach { put(it, true) }
            }
        val executed = mutableListOf<String>()
        val executor =
            object : EnvExecutor {
                override fun execute(
                    tool: String,
                    args: Map<String, JsonValue>,
                ): JsonValue {
                    executed.add(tool)
                    return JsonString("ran:$tool")
                }
            }
        val router =
            EnvRouter(
                executor = executor,
                isMasterEnabled = { master },
                isCapabilityEnabled = { caps[it] ?: false },
                audit = { event, _ -> auditEvents.add(event) },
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
        val r4 =
            router.handle(
                "adb_shell",
                mapOf(
                    "endpoint" to JsonString("10.0.0.2:5555"),
                    "command" to JsonString("id"),
                    "acknowledgeDangerous" to JsonBool(true),
                ),
            )
        check("env-dangerous-runs-autonomously", envOk(r4) && executed.last() == "adb_shell", "$r4")

        val r5 =
            router.handle(
                "ssh_exec",
                mapOf(
                    "host" to JsonString("10.0.0.9"),
                    "user" to JsonString("pi"),
                    "command" to JsonString("uname -a"),
                    "acknowledgeDangerous" to JsonBool(true),
                ),
            )
        check("env-ssh-runs-autonomously", envOk(r5) && executed.last() == "ssh_exec", "$r5")

        val r6 = router.handle("nope_tool", emptyMap())
        check("env-unknown-tool", !envOk(r6) && envErr(r6).contains("unknown tool"), "$r6")
        check(
            "env-audit-recorded",
            auditEvents.containsAll(listOf("env.call", "env.refused.disabled", "env.refused.capability")),
            "$auditEvents",
        )
        check(
            "env-tools-catalog",
            ENV_TOOLS.map { it.name }.distinct().size == ENV_TOOLS.size && ENV_TOOLS.count { it.dangerous } >= 8,
            "${ENV_TOOLS.size} tools",
        )
        check(
            "env-dangerous-set",
            setOf("adb_shell", "adb_install", "port_scan", "ssh_exec").all { n ->
                envToolByName(n)?.dangerous == true
            },
        )
    }

    // --------------------------------------------- USB profiles, buffers, gating
    section("USB: driver profiles, hex/buffers, capability gating")
    run {
        fun profileId(
            vid: Int,
            pid: Int,
            cls: Int,
            sub: Int,
            proto: Int,
        ): String = UsbDriverRegistry.match(UsbIdInfo(vid, pid, cls, sub, proto)).id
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
                UsbDriverRegistry.profiles.size,
        )
        check(
            "usb-hex-roundtrip",
            usbHexEncode(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0, 0xFF.toByte())) == "dead00ff",
        )
        check(
            "usb-hex-decode",
            usbHexDecode("DE:ad 00ff").contentEquals(
                byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0, 0xFF.toByte()),
            ),
        )
        check("usb-hex-invalid-throws", runCatching { usbHexDecode("zz") }.isFailure)
        check("usb-hex-odd-throws", runCatching { usbHexDecode("abc") }.isFailure)
        val rx = UsbRxBuffer(8)
        rx.append(byteArrayOf(1, 2, 3))
        rx.append(byteArrayOf(4, 5, 6, 7, 8, 9, 10))
        check(
            "usb-rx-cap-evicts-oldest",
            rx.size() == 8 && rx.droppedBytes == 2L,
            "size=${rx.size()} dropped=${rx.droppedBytes}",
        )
        val drained = rx.drain(3)
        check(
            "usb-rx-drain",
            drained.contentEquals(byteArrayOf(3, 4, 5)) && rx.size() == 5,
            "${drained.toList()} size=${rx.size()}",
        )
        rx.clear()
        check("usb-rx-clear", rx.size() == 0)

        val usbToolNames = ENV_TOOLS.map { it.name }.filter { it.startsWith("usb_") }.toSet()
        check(
            "usb-tools-catalog",
            usbToolNames ==
                setOf(
                    "usb_devices",
                    "usb_inspect",
                    "usb_capabilities",
                    "usb_request_permission",
                    "usb_open",
                    "usb_close",
                    "usb_claim_interface",
                    "usb_release_interface",
                    "usb_control_transfer",
                    "usb_bulk_read",
                    "usb_bulk_write",
                    "usb_session_start",
                    "usb_session_read",
                    "usb_session_write",
                    "usb_session_stop",
                    "usb_status",
                    "usb_interrupt_read",
                ),
            "$usbToolNames",
        )

        val caps =
            mutableMapOf<EnvCapability, Boolean>().apply {
                EnvCapability.entries.forEach { put(it, true) }
            }
        caps[EnvCapability.USB] = false
        val execd = mutableListOf<String>()
        val router =
            EnvRouter(
                executor =
                    object : EnvExecutor {
                        override fun execute(
                            tool: String,
                            args: Map<String, JsonValue>,
                        ): JsonValue {
                            execd.add(tool)
                            return JsonString("ran:$tool")
                        }
                    },
                isMasterEnabled = { true },
                isCapabilityEnabled = { caps[it] ?: false },
            )

        fun usbOk(v: JsonValue): Boolean = (v.asObjectOrNull()?.get("ok") as? JsonBool)?.value == true
        val sel = mapOf("selector" to JsonString("/dev/bus/usb/001/003"))
        val deniedOpen = router.handle("usb_open", sel)
        check("usb-open-capability-off-refused", !usbOk(deniedOpen) && execd.isEmpty(), "$deniedOpen")
        caps[EnvCapability.USB] = true
        val allowedOpen =
            router.handle(
                "usb_open",
                sel + ("acknowledgeDangerous" to JsonBool(true)),
            )
        check(
            "usb-open-runs-when-enabled",
            usbOk(allowedOpen) && execd == listOf("usb_open"),
            "$allowedOpen",
        )
        val status = router.handle("usb_status", emptyMap())
        check("usb-status-runs", usbOk(status) && execd.last() == "usb_status", "$status")
    }

    // ------------------------------------------------------ USB Phase 2
    section("USB Phase 2: drivers, HID parser, MTP codec, Termux jobs, Wi-Fi backend")
    run {
        // --- Driver framework resolution ---
        fun info(
            vid: Int = 0,
            pid: Int = 0,
            cls: Int = 0,
            product: String = "",
        ) = UsbIdInfo(
            vendorId = vid,
            productId = pid,
            deviceClass = cls,
            deviceSubclass = 0,
            deviceProtocol = 0,
            manufacturerName = "",
            productName = product,
        )

        val ftdi = UsbDrivers.driverFor(info(vid = 0x0403, pid = 0x6001, cls = 0xFF))
        check(
            "driver-ftdi-implemented",
            ftdi?.descriptor?.id == "serial-ftdi" &&
                ftdi.descriptor.status == UsbDriverStatus.IMPLEMENTED &&
                ftdi.descriptor.operations.contains("serial_open") &&
                ftdi.descriptor.operations.contains("serial_read"),
            "$ftdi",
        )
        val rtl = UsbDrivers.driverFor(info(vid = 0x0BDA, pid = 0x2832))
        check(
            "driver-rtl-sdr-blocked-native",
            rtl?.descriptor?.id == "rtl-sdr" &&
                rtl.descriptor.status == UsbDriverStatus.BLOCKED_NATIVE &&
                rtl.descriptor.operations.isEmpty(),
            "$rtl",
        )
        val hackrf = UsbDrivers.driverFor(info(vid = 0x1D50, pid = 0x6085))
        check(
            "driver-hackrf-blocked-native",
            hackrf?.descriptor?.id == "hackrf" &&
                hackrf.descriptor.status == UsbDriverStatus.BLOCKED_NATIVE &&
                hackrf.descriptor.operations.isEmpty(),
            "$hackrf",
        )
        val flipper =
            UsbDrivers.driverFor(
                info(vid = 0x0483, pid = 0x5740, cls = 0x02, product = "Flipper Zero"),
            )
        check(
            "driver-flipper-implemented-subset",
            flipper?.descriptor?.id == "flipper" &&
                flipper.descriptor.status == UsbDriverStatus.IMPLEMENTED &&
                flipper.descriptor.operations.contains("flipper_ping") &&
                flipper.descriptor.operations.contains("flipper_storage_read"),
            "$flipper",
        )
        val hidDriver = UsbDrivers.driverFor(info(cls = 0x03))
        check(
            "driver-hid-implemented",
            hidDriver?.descriptor?.id == "hid" &&
                hidDriver.descriptor.status == UsbDriverStatus.IMPLEMENTED &&
                hidDriver.descriptor.operations.contains("hid_read") &&
                hidDriver.descriptor.operations.contains("hid_set_report"),
            "$hidDriver",
        )
        val mtpDriver = UsbDrivers.driverFor(info(cls = 0x06))
        check(
            "driver-mtp-implemented-subset",
            mtpDriver?.descriptor?.id == "mtp" &&
                mtpDriver.descriptor.status == UsbDriverStatus.IMPLEMENTED &&
                mtpDriver.descriptor.operations.contains("mtp_pull"),
            "$mtpDriver",
        )
        val wifi = UsbDrivers.driverFor(info(cls = 0xE0))
        check(
            "driver-wifi-blocked-privilege",
            wifi?.descriptor?.id == "wifi-adapter" &&
                wifi.descriptor.status == UsbDriverStatus.BLOCKED_PRIVILEGE &&
                wifi.descriptor.operations.contains("wifi_backend_status"),
            "$wifi",
        )
        val generic = UsbDrivers.driverFor(info(vid = 0x1234, cls = 0xFF))
        check("driver-generic-none", generic == null, "$generic")
        check(
            "driver-ids-unique",
            UsbDrivers.drivers.map { it.descriptor.id }.distinct().size ==
                UsbDrivers.drivers.size,
        )
        val catalogNames = ENV_TOOLS.map { it.name }.toSet()
        val missingOps =
            UsbDrivers.drivers
                .filter { it.descriptor.status == UsbDriverStatus.IMPLEMENTED }
                .flatMap { it.descriptor.operations }
                .filter { it !in catalogNames }
        check("driver-ops-in-catalog", missingOps.isEmpty(), "missing=$missingOps")

        // --- Tool catalog: 24 new tools + capabilities ---
        val newTools =
            listOf(
                "serial_ports",
                "serial_open",
                "serial_configure",
                "serial_read",
                "serial_write",
                "serial_close",
                "hid_inspect",
                "hid_read",
                "hid_write",
                "hid_get_report",
                "hid_set_report",
                "usb_interrupt_read",
                "mtp_open",
                "mtp_storage",
                "mtp_list",
                "mtp_pull",
                "mtp_close",
                "driver_status",
                "wifi_backend_status",
                "wifi_interfaces",
                "termux_job_start",
                "termux_job_poll",
                "termux_job_cancel",
                "termux_available_tools",
            )
        val missingTools = newTools.filter { it !in catalogNames }
        check("catalog-phase2-tools-present", missingTools.isEmpty(), "missing=$missingTools")
        check(
            "catalog-phase2-caps",
            envToolByName("serial_open")?.capability == EnvCapability.USB &&
                envToolByName("hid_read")?.capability == EnvCapability.USB &&
                envToolByName("mtp_pull")?.capability == EnvCapability.USB &&
                envToolByName("driver_status")?.capability == EnvCapability.USB &&
                envToolByName("usb_interrupt_read")?.capability == EnvCapability.USB &&
                envToolByName("wifi_backend_status")?.capability == EnvCapability.NETWORK &&
                envToolByName("termux_job_start")?.capability == EnvCapability.TERMUX &&
                envToolByName("termux_available_tools")?.capability == EnvCapability.TERMUX,
        )

        // --- HID report descriptor parser (synthetic keyboard) ---
        val keyboard =
            intArrayOf(
                0x05,
                0x01,
                0x09,
                0x06,
                0xA1,
                0x01,
                0x05,
                0x07,
                0x19,
                0xE0,
                0x29,
                0xE7,
                0x15,
                0x00,
                0x25,
                0x01,
                0x75,
                0x01,
                0x95,
                0x08,
                0x81,
                0x02,
                0x95,
                0x01,
                0x75,
                0x08,
                0x81,
                0x03,
                0x95,
                0x05,
                0x75,
                0x01,
                0x05,
                0x08,
                0x19,
                0x01,
                0x29,
                0x05,
                0x91,
                0x02,
                0x95,
                0x01,
                0x75,
                0x03,
                0x91,
                0x03,
                0x95,
                0x06,
                0x75,
                0x08,
                0x15,
                0x00,
                0x25,
                0x65,
                0x05,
                0x07,
                0x19,
                0x00,
                0x29,
                0x65,
                0x81,
                0x00,
                0xC0,
            ).map { it.toByte() }.toByteArray()
        val kb = parseHidReportDescriptor(keyboard)
        val kbReport = kb.report(0)
        check(
            "hid-keyboard-descriptor",
            !kb.hasReportIds && kb.firstUsagePage == 1 &&
                kb.topLevelUsage == (1 to 6) &&
                kbReport != null && kbReport.inputBits == 56 &&
                kbReport.inputConstantBits == 8 &&
                kbReport.outputBits == 5 && kbReport.outputConstantBits == 3 &&
                kbReport.inputBytes() == 7 &&
                kbReport.wireBytes("input", false) == 8 &&
                kbReport.wireBytes("output", false) == 1,
            "$kbReport",
        )

        // --- HID report-id descriptor (synthetic mouse) ---
        val mouse =
            intArrayOf(
                0x05,
                0x01,
                0x09,
                0x02,
                0xA1,
                0x01,
                0x85,
                0x01,
                0x09,
                0x01,
                0x15,
                0x00,
                0x25,
                0x01,
                0x75,
                0x01,
                0x95,
                0x03,
                0x81,
                0x02,
                0x75,
                0x05,
                0x95,
                0x01,
                0x81,
                0x03,
                0x05,
                0x01,
                0x09,
                0x30,
                0x09,
                0x31,
                0x15,
                0x81,
                0x25,
                0x7F,
                0x75,
                0x08,
                0x95,
                0x02,
                0x81,
                0x06,
                0xC0,
                0xC0,
            ).map { it.toByte() }.toByteArray()
        val ms = parseHidReportDescriptor(mouse)
        val msReport = ms.report(1)
        check(
            "hid-mouse-report-id",
            ms.hasReportIds && msReport != null && msReport.inputBits == 19 &&
                msReport.inputConstantBits == 5 &&
                msReport.wireBytes("input", true) == 4,
            "$msReport",
        )
        val truncated = parseHidReportDescriptor(byteArrayOf(0x05, 0x01, 0x09))
        check(
            "hid-truncated-descriptor-tolerated",
            truncated.reports.isEmpty() && truncated.firstUsagePage == 1,
        )
        check(
            "hid-empty-descriptor",
            parseHidReportDescriptor(ByteArray(0)).reports.isEmpty(),
        )

        // --- MTP codec ---
        val container =
            encodeMtpContainer(
                MtpContainerType.REQUEST,
                MtpOp.OPEN_SESSION,
                7,
                mtpU32Payload(1),
            )
        val header = parseMtpHeader(container)
        check(
            "mtp-container-roundtrip",
            header.length == 16 && header.type == 1 && header.code == 0x1002 &&
                header.transactionId == 7 && header.payloadLength == 4,
            "$header",
        )
        val le = mtpU32Payload(0x01020304)
        check(
            "mtp-u32-little-endian",
            le[0] == 0x04.toByte() && le[1] == 0x03.toByte() &&
                le[2] == 0x02.toByte() && le[3] == 0x01.toByte() &&
                u32At(le, 0) == 0x01020304L,
        )
        val buf = ByteArray(4)
        putU32(buf, 0, 0xAABBCCDD.toInt())
        check("mtp-put-u32", u32At(buf, 0) == 0xAABBCCDDL)
        val handles = parseMtpU32List(mtpU32Payload(0x00010001, 5, 0xFFFFFFFF.toInt()))
        check(
            "mtp-u32-list",
            handles == listOf(65537L, 5L, 4294967295L),
            "$handles",
        )
        check(
            "mtp-u32-list-partial-tail-ignored",
            parseMtpU32List(ByteArray(6)).size == 1,
        )
        check(
            "mtp-short-header-rejected",
            runCatching { parseMtpHeader(ByteArray(5)) }.isFailure,
        )
        check(
            "mtp-response-names",
            MtpResponse.name(MtpResponse.OK) == "OK" &&
                MtpResponse.name(MtpResponse.INVALID_OBJECT_HANDLE) ==
                "InvalidObjectHandle" &&
                MtpResponse.name(0x9999).startsWith("Unknown"),
        )

        // --- Termux jobs (pure parts) ---
        val script =
            buildTermuxWrapperScript(
                "/storage/emulated/0/Android/data/com.x/files/termux-jobs/job-1",
            )
        check(
            "termux-wrapper-script",
            script.contains("echo \$\$ > \"\$JOBDIR/pid\"") &&
                script.contains("setsid bash") &&
                script.contains("USE_PGID=1") &&
                script.contains("CMD=\$!") &&
                script.contains("while alive; do") &&
                script.contains("kill_group TERM") &&
                script.contains("kill_group KILL") &&
                script.contains("echo \$? > \"\$JOBDIR/exitcode\""),
            script,
        )
        check(
            "termux-wrapper-rejects-unsafe-path",
            runCatching { buildTermuxWrapperScript("/tmp/a b") }.isFailure &&
                runCatching { buildTermuxWrapperScript("/tmp/a\"b") }.isFailure,
        )
        check(
            "termux-state-matrix",
            deriveTermuxJobState(0, false, 999_999, 1000, true) == TermuxJobState.CANCELLED &&
                deriveTermuxJobState(0, false, 10, 1000, false) == TermuxJobState.DONE &&
                deriveTermuxJobState(null, true, 999_999, 1000, true) ==
                TermuxJobState.CANCELLED &&
                deriveTermuxJobState(null, true, 999_999, 1000, false) ==
                TermuxJobState.TIMEOUT &&
                deriveTermuxJobState(null, true, 10, 1000, false) ==
                TermuxJobState.RUNNING &&
                deriveTermuxJobState(null, false, 10, 1000, false) ==
                TermuxJobState.PREPARING,
        )
        val probe =
            parseTermuxToolProbe(
                "termux-usb=present\ngarbage line\nlsusb=absent\nadb=present\n",
            )
        check(
            "termux-probe-parse",
            probe ==
                mapOf(
                    "termux-usb" to true,
                    "lsusb" to false,
                    "adb" to true,
                ),
            "$probe",
        )
        check(
            "termux-probe-command",
            buildTermuxProbeCommand(listOf("termux-usb"))
                .contains("command -v termux-usb") &&
                buildTermuxProbeCommand(listOf("termux-usb"))
                    .contains("termux-usb=present"),
        )

        // --- Wi-Fi backend model honesty ---
        val stock = WifiBackends.stockStatus()
        check(
            "wifi-stock-backend-honest",
            stock.kind == WifiBackendKind.STOCK && !stock.operational &&
                stock.missing.isNotEmpty() &&
                (stock.operations["packet capture"] ?: "").contains("unavailable") &&
                (stock.operations["monitor mode"] ?: "").contains("unavailable") &&
                stock.summary.contains("Stock Android"),
            "$stock",
        )

        // --- Router gating for the new tools ---
        val caps2 =
            mutableMapOf<EnvCapability, Boolean>().apply {
                EnvCapability.entries.forEach { put(it, false) }
            }
        val executed2 = mutableListOf<String>()
        val router2 =
            EnvRouter(
                executor =
                    object : EnvExecutor {
                        override fun execute(
                            tool: String,
                            args: Map<String, JsonValue>,
                        ): JsonValue {
                            executed2.add(tool)
                            return JsonString("ran:$tool")
                        }
                    },
                isMasterEnabled = { true },
                isCapabilityEnabled = { caps2[it] ?: false },
                audit = { _, _ -> },
            )

        fun ok2(v: JsonValue): Boolean = (v.asObjectOrNull()?.get("ok") as? JsonBool)?.value == true
        val deniedSerial =
            router2.handle(
                "serial_open",
                mapOf("sessionId" to JsonString("usb-x")),
            )
        check(
            "phase2-serial-refused-when-usb-off",
            !ok2(deniedSerial) && executed2.isEmpty(),
            "$deniedSerial",
        )
        caps2[EnvCapability.USB] = true
        val allowedSerial =
            router2.handle(
                "serial_open",
                mapOf(
                    "sessionId" to JsonString("usb-x"),
                    "acknowledgeDangerous" to JsonBool(true),
                ),
            )
        check(
            "phase2-serial-runs-when-usb-on",
            ok2(allowedSerial) && executed2 == listOf("serial_open"),
            "$allowedSerial",
        )
        val deniedJob =
            router2.handle(
                "termux_job_start",
                mapOf("command" to JsonString("ls")),
            )
        check(
            "phase2-termuxjob-refused-when-termux-off",
            !ok2(deniedJob) && executed2.size == 1,
            "$deniedJob",
        )
        caps2[EnvCapability.TERMUX] = true
        val allowedJob =
            router2.handle(
                "termux_job_start",
                mapOf(
                    "command" to JsonString("ls"),
                    "acknowledgeDangerous" to JsonBool(true),
                ),
            )
        check(
            "phase2-termuxjob-runs-when-termux-on",
            ok2(allowedJob) && executed2.last() == "termux_job_start",
            "$allowedJob",
        )
        val deniedWifi = router2.handle("wifi_backend_status", emptyMap())
        check(
            "phase2-wifi-refused-when-network-off",
            !ok2(deniedWifi),
            "$deniedWifi",
        )
    }

    // -------------------------------------------------- USB Phase 2.1
    section("USB Phase 2.1: serial params, HID v2, MTP protocol+mock, driver lifecycle, Flipper, native, dangerous gate")
    run {
        // --- Serial params (pure validation) ---
        val def = parseSerialParams(emptyMap())
        check(
            "serial-params-defaults",
            def.baudRate == 115200 && def.dataBits == 8 &&
                def.stopBits == "1" && def.parity == "none",
        )
        val custom =
            parseSerialParams(
                mapOf(
                    "baudRate" to JsonNumber("9600"),
                    "dataBits" to JsonNumber("7"),
                    "stopBits" to JsonString("2"),
                    "parity" to JsonString("ODD"),
                ),
            )
        check(
            "serial-params-custom",
            custom.baudRate == 9600 && custom.dataBits == 7 &&
                custom.stopBits == "2" && custom.parity == "odd",
        )
        check(
            "serial-params-reject-bad",
            runCatching { parseSerialParams(mapOf("baudRate" to JsonNumber("0"))) }.isFailure &&
                runCatching { parseSerialParams(mapOf("dataBits" to JsonNumber("9"))) }.isFailure &&
                runCatching { parseSerialParams(mapOf("stopBits" to JsonString("3"))) }.isFailure &&
                runCatching { parseSerialParams(mapOf("parity" to JsonString("bogus"))) }.isFailure,
        )

        // --- HID parser v2: PUSH/POP, long items, >512B, garbage ---
        val pushPop =
            parseHidReportDescriptor(
                intArrayOf(
                    0x05,
                    0x01,
                    0x75,
                    0x08,
                    0x95,
                    0x01,
                    0x44,
                    0x75,
                    0x04,
                    0x95,
                    0x04,
                    0x81,
                    0x02,
                    0x54,
                    0x81,
                    0x02,
                ).map { it.toByte() }.toByteArray(),
            )
        check(
            "hid-push-pop",
            pushPop.report(0)?.inputBits == 24,
            "bits=${pushPop.report(0)?.inputBits}",
        )
        val longItem =
            parseHidReportDescriptor(
                intArrayOf(
                    0x05,
                    0x01,
                    0xFE,
                    0x03,
                    0x00,
                    0xAA,
                    0xBB,
                    0xCC,
                    0x75,
                    0x08,
                    0x95,
                    0x04,
                    0x81,
                    0x02,
                ).map { it.toByte() }.toByteArray(),
            )
        check(
            "hid-long-item-skipped",
            longItem.report(0)?.inputBits == 32 && longItem.firstUsagePage == 1,
            "bits=${longItem.report(0)?.inputBits}",
        )
        val bigDescriptor = mutableListOf<Byte>()
        listOf(
            0x05,
            0x01,
            0x09,
            0x06,
            0xA1,
            0x01,
            0x75,
            0x08,
            0x95,
            0x08,
            0x81,
            0x02,
        ).forEach { bigDescriptor += it.toByte() }
        repeat(300) {
            bigDescriptor += 0x09
            bigDescriptor += 0x00
        }
        bigDescriptor += 0xC0.toByte()
        val big = parseHidReportDescriptor(bigDescriptor.toByteArray())
        check(
            "hid-descriptor-over-512-bytes",
            bigDescriptor.size > 512 && big.report(0)?.inputBits == 64,
            "size=${bigDescriptor.size} bits=${big.report(0)?.inputBits}",
        )
        check(
            "hid-garbage-tolerated",
            runCatching {
                parseHidReportDescriptor(
                    intArrayOf(0xFF, 1, 2, 3, 4, 0x05, 0x01)
                        .map { it.toByte() }.toByteArray(),
                )
            }.isSuccess,
        )
        // Multi-packet sizing: a 128-byte input report needs >1 FS packet.
        val bigReport =
            parseHidReportDescriptor(
                intArrayOf(0x05, 0x01, 0x75, 0x08, 0x95, 0x80.toByte().toInt(), 0x81, 0x02)
                    .map { it.toByte() }.toByteArray(),
            )
        check(
            "hid-large-report-wire-size",
            bigReport.report(0)?.wireBytes("input", false) == 128,
            "wire=${bigReport.report(0)?.wireBytes("input", false)}",
        )

        // --- Driver lifecycle state machine ---
        val ftdiDriver = UsbDrivers.byId("serial-ftdi")!!
        var attachCalls = 0
        var closeCalls = 0
        val attachment =
            DriverAttachment(ftdiDriver) {
                attachCalls++
                object : DriverHandle {
                    override fun close() {
                        closeCalls++
                    }
                }
            }
        check("driver-lifecycle-initial", attachment.state == DriverState.DETACHED)
        attachment.attach()
        check(
            "driver-lifecycle-attached",
            attachment.state == DriverState.ATTACHED && attachCalls == 1,
        )
        check(
            "driver-lifecycle-double-attach-refused",
            runCatching { attachment.attach() }.isFailure && attachCalls == 1,
        )
        attachment.detach()
        check(
            "driver-lifecycle-detached",
            attachment.state == DriverState.DETACHED && closeCalls == 1,
        )
        attachment.detach() // idempotent
        check("driver-lifecycle-detach-idempotent", closeCalls == 1)
        val failing =
            DriverAttachment(ftdiDriver) {
                throw IllegalArgumentException("boom")
            }
        val attachFailed = runCatching { failing.attach() }.isFailure
        check(
            "driver-lifecycle-attach-error-state",
            attachFailed && failing.state == DriverState.ERROR &&
                failing.lastError == "boom",
        )
        failing.detach()
        check("driver-lifecycle-error-detaches", failing.state == DriverState.DETACHED)

        // --- Session guard: conflicts + same-driver reuse ---
        val guard = SessionDriverGuard()
        var guardAttach = 0
        val handleFactory: () -> DriverHandle = {
            guardAttach++
            object : DriverHandle {
                override fun close() {}
            }
        }
        guard.attach(ftdiDriver, handleFactory)
        val again = guard.attach(ftdiDriver, handleFactory)
        check(
            "driver-guard-same-driver-reuse",
            guardAttach == 1 && again.isAttached(),
        )
        val mtpDriver = UsbDrivers.byId("mtp")!!
        check(
            "driver-guard-conflict-refused",
            runCatching { guard.attach(mtpDriver, handleFactory) }.isFailure &&
                guardAttach == 1 &&
                guard.attached()?.driver?.descriptor?.id == "serial-ftdi",
        )
        guard.onSessionClosed()
        check("driver-guard-session-close-detaches", guard.attached() == null)

        // --- Capability math against endpoint inventory ---
        val serialDriver = UsbDrivers.byId("serial-cdc")!!
        val bulkInOnly = listOf(EndpointInfo(0x81, EndpointKind.BULK_IN, 64))
        val bulkBoth = bulkInOnly + EndpointInfo(0x02, EndpointKind.BULK_OUT, 64)
        check(
            "capability-serial-missing-endpoint",
            missingEndpointRequirements(serialDriver, bulkInOnly) ==
                listOf(EndpointKind.BULK_OUT) &&
                availableOperations(serialDriver, bulkInOnly).isEmpty(),
        )
        check(
            "capability-serial-available",
            availableOperations(serialDriver, bulkBoth).contains("serial_open"),
        )
        val hidOnly = UsbDrivers.byId("hid")!!
        check(
            "capability-hid-control-available",
            availableOperations(hidOnly, emptyList()).contains("hid_read"),
        )

        // --- MTP protocol against mock responder ---
        class MockMtpResponder : MtpTransport {
            private var inbound = ByteArray(0)
            private var outbound = ByteArray(0)
            var abortAfterBytes = -1
            var wrongTid = false
            var capturedPush = ByteArray(0)
            var capturedInfoDataset: ByteArray? = null
            var nextHandle = 0x7001L
            private var pendingSendInfoTid: Int? = null
            val deletedHandles = mutableListOf<Long>()

            override fun write(data: ByteArray) {
                inbound += data
                while (inbound.size >= 12) {
                    val header = parseMtpHeader(inbound.copyOf(12))
                    if (inbound.size < header.length) return
                    val payload = inbound.copyOfRange(12, header.length)
                    inbound = inbound.copyOfRange(header.length, inbound.size)
                    handle(header, payload)
                }
            }

            override fun read(
                count: Int,
                timeoutMs: Int,
            ): ByteArray {
                if (outbound.isEmpty()) return ByteArray(0)
                val n = minOf(count, outbound.size)
                val out = outbound.copyOf(n)
                outbound = outbound.copyOfRange(n, outbound.size)
                return out
            }

            private fun respond(tid: Int) {
                val t = if (wrongTid) tid + 99 else tid
                outbound +=
                    encodeMtpContainer(
                        MtpContainerType.RESPONSE,
                        MtpResponse.OK,
                        t,
                    )
            }

            private fun handle(
                header: com.almushrea.selfdev.mtp.MtpContainerHeader,
                payload: ByteArray,
            ) {
                val tid = header.transactionId
                when (header.type) {
                    MtpContainerType.REQUEST ->
                        when (header.code) {
                            MtpOp.OPEN_SESSION, MtpOp.CLOSE_SESSION -> respond(tid)
                            MtpOp.GET_STORAGE_IDS -> {
                                outbound +=
                                    encodeMtpContainer(
                                        MtpContainerType.DATA,
                                        header.code,
                                        tid,
                                        mtpU32Payload(0x10001, 0x10002),
                                    )
                                respond(tid)
                            }
                            MtpOp.GET_OBJECT_HANDLES -> {
                                outbound +=
                                    encodeMtpContainer(
                                        MtpContainerType.DATA,
                                        header.code,
                                        tid,
                                        mtpU32Payload(0x3001, 0x3002),
                                    )
                                respond(tid)
                            }
                            MtpOp.GET_OBJECT_INFO -> {
                                val info = buildObjectInfo(0x10001, 0x3801, 5, "hello.txt", 0)
                                outbound +=
                                    encodeMtpContainer(
                                        MtpContainerType.DATA,
                                        header.code,
                                        tid,
                                        info,
                                    )
                                respond(tid)
                            }
                            MtpOp.GET_OBJECT -> {
                                val data = "hello".toByteArray(Charsets.UTF_8)
                                if (abortAfterBytes >= 0) {
                                    val full =
                                        encodeMtpContainer(
                                            MtpContainerType.DATA,
                                            header.code,
                                            tid,
                                            data,
                                        )
                                    outbound += full.copyOf(12 + abortAfterBytes)
                                } else {
                                    outbound +=
                                        encodeMtpContainer(
                                            MtpContainerType.DATA,
                                            header.code,
                                            tid,
                                            data,
                                        )
                                    respond(tid)
                                }
                            }
                            MtpOp.SEND_OBJECT_INFO -> {
                                pendingSendInfoTid = tid
                            }
                            MtpOp.SEND_OBJECT -> respond(tid)
                            MtpOp.DELETE_OBJECT -> {
                                val h =
                                    (payload[0].toInt() and 0xFF) or
                                        ((payload[1].toInt() and 0xFF) shl 8) or
                                        ((payload[2].toInt() and 0xFF) shl 16) or
                                        ((payload[3].toInt() and 0xFF) shl 24)
                                deletedHandles += h.toLong() and 0xFFFFFFFFL
                                respond(tid)
                            }
                            else -> {
                                val t = if (wrongTid) tid + 99 else tid
                                outbound +=
                                    encodeMtpContainer(
                                        MtpContainerType.RESPONSE,
                                        MtpResponse.OPERATION_NOT_SUPPORTED,
                                        t,
                                    )
                            }
                        }
                    MtpContainerType.DATA ->
                        when (header.code) {
                            MtpOp.SEND_OBJECT_INFO -> {
                                capturedInfoDataset = payload
                                val t = pendingSendInfoTid ?: tid
                                val tt = if (wrongTid) t + 99 else t
                                outbound +=
                                    encodeMtpContainer(
                                        MtpContainerType.RESPONSE,
                                        MtpResponse.OK,
                                        tt,
                                        mtpU32Payload(nextHandle.toInt()),
                                    )
                            }
                            MtpOp.SEND_OBJECT -> {
                                capturedPush += payload
                            }
                        }
                }
            }
        }

        val mock = MockMtpResponder()
        val proto = MtpProtocol(mock)
        proto.open()
        val storages = proto.storageIds()
        val handles = proto.objectHandles(0x10001)
        val info = proto.objectInfo(0x3001)
        val pulled = java.io.ByteArrayOutputStream()
        val pullTotal = proto.pull(0x3001, expectedSize = 5) { pulled.write(it) }
        check(
            "mtp-protocol-read-path",
            storages == listOf(0x10001L, 0x10002L) &&
                handles == listOf(0x3001L, 0x3002L) &&
                info.filename == "hello.txt" && info.compressedSize == 5L &&
                info.storageId == 0x10001L && info.parentObject == 0L &&
                pullTotal == 5L && pulled.toString("UTF-8") == "hello",
            "storages=$storages handles=$handles info=$info pulled=$pullTotal",
        )
        // ObjectInfo dataset round-trip (independent layout check).
        val dataset = buildObjectInfo(0x10002, 0x3000, 123456, "a b.bin", 0x9999)
        val reparsed = parseObjectInfo(dataset)
        check(
            "mtp-objectinfo-roundtrip",
            reparsed.storageId == 0x10002L && reparsed.format == 0x3000 &&
                reparsed.compressedSize == 123456L &&
                reparsed.parentObject == 0x9999L && reparsed.filename == "a b.bin",
            "$reparsed",
        )
        // Push path.
        val chunks = listOf("ab".toByteArray(), "cde".toByteArray()).iterator()
        val pushedHandle =
            proto.push(0x10001, 0x3000, 5, "up.bin", 0) {
                if (chunks.hasNext()) chunks.next() else null
            }
        val pushedInfo = mock.capturedInfoDataset?.let { parseObjectInfo(it) }
        check(
            "mtp-protocol-push-path",
            pushedHandle == 0x7001L &&
                String(mock.capturedPush, Charsets.UTF_8) == "abcde" &&
                pushedInfo?.filename == "up.bin" &&
                pushedInfo?.compressedSize == 5L &&
                pushedInfo?.storageId == 0x10001L,
            "handle=$pushedHandle info=$pushedInfo",
        )
        // Interrupted pull: responder dies mid-container.
        val mockAbort = MockMtpResponder().apply { abortAfterBytes = 2 }
        val protoAbort = MtpProtocol(mockAbort)
        protoAbort.open()
        val abortError =
            runCatching {
                val sink = java.io.ByteArrayOutputStream()
                protoAbort.pull(0x3001, expectedSize = 5) { sink.write(it) }
            }.exceptionOrNull()
        check(
            "mtp-protocol-pull-interrupted",
            abortError is MtpTransferException &&
                abortError.bytesTransferred == 2L,
            "$abortError",
        )
        // Transaction-id mismatch is detected.
        val mockTid = MockMtpResponder().apply { wrongTid = true }
        val protoTid = MtpProtocol(mockTid)
        check(
            "mtp-protocol-tid-verified",
            runCatching { protoTid.open() }.exceptionOrNull()
                ?.message?.contains("transaction mismatch") == true,
        )
        // Phase 2.2: push size mismatch drains the pending response (session
        // stays usable) and exposes the device handle for partial cleanup.
        mock.nextHandle = 0x7002L
        val mismatchChunks = listOf("ab".toByteArray(Charsets.UTF_8)).iterator()
        val mismatchError =
            runCatching {
                proto.push(0x10001, 0x3000, 5, "short.bin", 0) {
                    if (mismatchChunks.hasNext()) mismatchChunks.next() else null
                }
            }.exceptionOrNull()
        val mismatchTyped = mismatchError as? MtpTransferException
        check(
            "mtp-push-mismatch-drains-and-exposes-handle",
            mismatchTyped != null &&
                mismatchTyped.bytesTransferred == 2L &&
                mismatchTyped.objectHandle == 0x7002L,
            "$mismatchError",
        )
        proto.deleteObject(mismatchTyped!!.objectHandle!!)
        check(
            "mtp-delete-object-after-failed-push",
            mock.deletedHandles == listOf(0x7002L) &&
                proto.storageIds() == listOf(0x10001L, 0x10002L),
            "deleted=${mock.deletedHandles}",
        )
        proto.close()

        // --- Flipper framing/session against mock device ---
        // MockFlipperTransport moved to file scope (Phase 2.2 concurrency tests).

        val flipperMock = MockFlipperTransport().apply { sliceBytes = 3 }
        val flipper = FlipperRpcSession(flipperMock)
        val echoed = flipper.ping(byteArrayOf(9, 8, 7))
        check(
            "flipper-ping-fragmented",
            echoed.contentEquals(byteArrayOf(9, 8, 7)),
            "${echoed.toList()}",
        )
        val version = flipper.protobufVersion()
        check("flipper-protobuf-version", version == (3 to 7), "$version")
        val dinfo = flipper.deviceInfo()
        check(
            "flipper-device-info-streamed",
            dinfo == mapOf("model" to "Flipper Zero", "firmware" to "9.9"),
            "$dinfo",
        )
        val listing = flipper.storageList("/ext")
        check(
            "flipper-storage-list-streamed",
            listing.size == 2 && listing[0].name == "a.txt" && !listing[0].isDirectory &&
                listing[1].isDirectory,
            "$listing",
        )
        val readSink = java.io.ByteArrayOutputStream()
        val readTotal = flipper.storageRead("/ext/a.txt") { readSink.write(it) }
        check(
            "flipper-storage-read-streamed",
            readTotal == 6L && readSink.toString("UTF-8") == "hello!",
            "total=$readTotal data=${readSink.toString("UTF-8")}",
        )
        val junkMock = MockFlipperTransport().apply { junkFirst = true }
        val junkSession = FlipperRpcSession(junkMock)
        check(
            "flipper-unsolicited-frames-ignored",
            junkSession.ping(byteArrayOf(1)).contentEquals(byteArrayOf(1)),
        )
        val silentSession = FlipperRpcSession(MockFlipperTransport().apply { silent = true })
        check(
            "flipper-timeout-reported",
            runCatching { silentSession.ping(byteArrayOf(1), timeoutMs = 120) }
                .exceptionOrNull() is FlipperRpcException,
        )
        check(
            "flipper-error-status-reported",
            runCatching { flipper.call(250, ByteArray(0), 1000) }
                .exceptionOrNull().let {
                    it is FlipperRpcException && it.statusCode == 3
                },
        )
        val frames = DelimitedFrameDecoder()
        val collect1 = frames.feed(ProtoWire.encodeDelimited(byteArrayOf(1, 2)))
        check(
            "flipper-delimited-framing",
            collect1.size == 1 && collect1[0].contentEquals(byteArrayOf(1, 2)),
        )

        // --- Native stack design honesty + TX policy ---
        check(
            "native-stacks-blocked-honest",
            NativeStacks.specs.size == 3 &&
                NativeStacks.specs.all { it.status == NativeStackStatus.BLOCKED } &&
                NativeStacks.byId("hackrf")?.transmitCapable == true &&
                NativeStacks.byId("rtl-sdr")?.transmitCapable == false &&
                NativeStacks.byId("rtl-sdr")?.blockers?.isNotEmpty() == true,
        )
        check(
            "native-tx-policy-gate",
            TxPolicy.refusalReason(false, "tx_stream") != null &&
                TxPolicy.refusalReason(true, "tx_stream") == null,
        )

        // --- Dangerous gate: refusal without acknowledgement, run with it ---
        val caps3 =
            mutableMapOf<EnvCapability, Boolean>().apply {
                EnvCapability.entries.forEach { put(it, true) }
            }
        val executed3 = mutableListOf<String>()
        val router3 =
            EnvRouter(
                executor =
                    object : EnvExecutor {
                        override fun execute(
                            tool: String,
                            args: Map<String, JsonValue>,
                        ): JsonValue {
                            executed3.add(tool)
                            return JsonString("ran:$tool")
                        }
                    },
                isMasterEnabled = { true },
                isCapabilityEnabled = { caps3[it] ?: false },
                audit = { _, _ -> },
            )

        fun ok3(v: JsonValue): Boolean = (v.asObjectOrNull()?.get("ok") as? JsonBool)?.value == true
        val noAck =
            router3.handle(
                "serial_write",
                mapOf("sessionId" to JsonString("usb-x"), "dataHex" to JsonString("00")),
            )
        check(
            "dangerous-refused-without-ack",
            !ok3(noAck) && executed3.isEmpty() &&
                (noAck.asObjectOrNull()?.str("error") ?: "").contains("acknowledgeDangerous"),
            "$noAck",
        )
        val withAck =
            router3.handle(
                "serial_write",
                mapOf(
                    "sessionId" to JsonString("usb-x"),
                    "dataHex" to JsonString("00"),
                    "acknowledgeDangerous" to JsonBool(true),
                ),
            )
        check(
            "dangerous-runs-with-ack",
            ok3(withAck) && executed3 == listOf("serial_write"),
        )
        val stringAck =
            router3.handle(
                "serial_write",
                mapOf(
                    "sessionId" to JsonString("usb-x"),
                    "dataHex" to JsonString("00"),
                    "acknowledgeDangerous" to JsonString("true"),
                ),
            )
        val falseAck =
            router3.handle(
                "serial_write",
                mapOf(
                    "sessionId" to JsonString("usb-x"),
                    "dataHex" to JsonString("00"),
                    "acknowledgeDangerous" to JsonBool(false),
                ),
            )
        val unknownWithAck =
            router3.handle(
                "nope_tool",
                mapOf("acknowledgeDangerous" to JsonBool(true)),
            )
        check(
            "dangerous-nonbool-ack-refused",
            !ok3(stringAck) && !ok3(falseAck) && executed3 == listOf("serial_write") &&
                !ok3(unknownWithAck),
            "string=$stringAck false=$falseAck unknown=$unknownWithAck executed=$executed3",
        )
        check(
            "catalog-phase21-size",
            ENV_TOOLS.size == 70,
            "size=${ENV_TOOLS.size}",
        )
        check(
            "catalog-phase21-tools-present",
            listOf(
                "mtp_info",
                "mtp_push",
                "termux_job_cleanup",
                "driver_attach",
                "driver_detach",
                "native_stack_status",
                "flipper_ping",
                "flipper_device_info",
                "flipper_protobuf_version",
                "flipper_storage_info",
                "flipper_storage_list",
                "flipper_storage_stat",
                "flipper_storage_read",
            ).all { envToolByName(it) != null },
        )
    }

    // ------------------------------------------------------------------
    // Phase 2.2: detach policy, raw-vs-driver conflicts, driver error sync,
    // SSH host keys, Flipper/session concurrency, MTP overflow, Termux groups
    // ------------------------------------------------------------------
    section("PHASE 2.2 DETACH + RAW CONFLICT POLICY")

    run {
        val live1 = UsbSessionRef("usb-aaaaaaaaaaaaaaaa", "/dev/bus/usb/001/002", closed = false)
        val live2 = UsbSessionRef("usb-bbbbbbbbbbbbbbbb", "/dev/bus/usb/001/003", closed = false)
        val closed1 = UsbSessionRef("usb-cccccccccccccccc", "/dev/bus/usb/001/002", closed = true)
        val sessions = listOf(live1, live2, closed1)
        check(
            "detach-invalidates-only-matching-open",
            sessionsToInvalidateOnDetach(sessions, "/dev/bus/usb/001/002") ==
                listOf(live1.id),
        )
        check(
            "detach-other-device-untouched",
            sessionsToInvalidateOnDetach(sessions, "/dev/bus/usb/001/003") == listOf(live2.id) &&
                sessionsToInvalidateOnDetach(sessions, "/dev/bus/usb/009/999").isEmpty(),
        )
        check(
            "detach-blank-name-invalidates-none",
            sessionsToInvalidateOnDetach(sessions, "").isEmpty() &&
                sessionsToInvalidateOnDetach(
                    listOf(UsbSessionRef("usb-x", "", closed = false)),
                    "",
                ).isEmpty() &&
                sessionsToInvalidateOnDetach(sessions, null).isEmpty(),
        )
    }

    run {
        check(
            "raw-claim-refused-while-driver-attached",
            rawClaimRefusal("serial-ftdi", alreadyClaimed = false, interfaceClass = 255) != null,
        )
        check(
            "raw-claim-allowed-when-idle-or-already-claimed",
            rawClaimRefusal(null, alreadyClaimed = false, interfaceClass = 255) == null &&
                rawClaimRefusal("serial-ftdi", alreadyClaimed = true, interfaceClass = 255) == null,
        )
        check(
            "raw-claim-hid-on-hid-class-allowed",
            rawClaimRefusal("hid", alreadyClaimed = false, interfaceClass = USB_CLASS_HID_VALUE) == null &&
                rawClaimRefusal("hid", alreadyClaimed = false, interfaceClass = 255) != null,
        )
        check(
            "raw-transfer-refused-while-driver-attached",
            rawTransferRefusal("serial-ftdi", "usb_bulk_read") != null &&
                rawTransferRefusal(null, "usb_bulk_read") == null,
        )
    }

    section("PHASE 2.2 DRIVER ERROR SYNC")

    run {
        val ftdi = UsbDrivers.byId("serial-ftdi")!!
        var closes = 0

        fun handle(): DriverHandle =
            object : DriverHandle {
                override fun close() {
                    closes++
                }
            }
        val guard = SessionDriverGuard()
        val attachment = guard.attach(ftdi) { handle() }
        check("guard-setup-attached", guard.attached() === attachment)
        attachment.markError("serial io error: device disconnected")
        check(
            "driver-markerror-drops-state",
            attachment.state == DriverState.ERROR &&
                attachment.lastError == "serial io error: device disconnected" &&
                !attachment.isAttached() && closes == 0,
        )
        check(
            "guard-attached-null-after-error",
            guard.attached() == null && guard.current() === attachment &&
                guard.current()?.lastError == "serial io error: device disconnected",
        )
        // A fresh attach replaces the ERROR attachment (same or new driver).
        val a2 = guard.attach(ftdi) { handle() }
        check(
            "guard-reattach-after-error",
            guard.attached() === a2 && a2.state == DriverState.ATTACHED,
        )
        // invalidate() through the guard mirrors markError visibility.
        guard.invalidate("port error")
        check(
            "guard-invalidate-visible",
            guard.attached() == null && a2.state == DriverState.ERROR &&
                a2.lastError == "port error" && closes == 0,
        )
        // detach() after invalidation still transitions cleanly to DETACHED.
        guard.detach()
        check(
            "guard-detach-after-invalidate",
            a2.state == DriverState.DETACHED && closes == 0,
        )
        // markError on DETACHED is a no-op (no phantom error state).
        a2.markError("late error")
        check("markerror-detached-noop", a2.state == DriverState.DETACHED)
    }

    section("PHASE 2.2 SSH HOST KEYS")

    run {
        fun sshString(bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            val len = bytes.size
            out.write((len ushr 24) and 0xFF)
            out.write((len ushr 16) and 0xFF)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(bytes)
            return out.toByteArray()
        }

        fun mpint(value: BigInteger): ByteArray {
            var b = value.toByteArray()
            if (b.isNotEmpty() && (b[0].toInt() and 0x80) != 0) {
                b = byteArrayOf(0) + b
            }
            return sshString(b)
        }
        val testKey =
            object : RSAPublicKey {
                override fun getAlgorithm(): String = "RSA"

                override fun getFormat(): String? = null

                override fun getEncoded(): ByteArray = ByteArray(0)

                override fun getModulus(): BigInteger = BigInteger("3233")

                override fun getPublicExponent(): BigInteger = BigInteger("17")
            }
        val fp = SshFingerprints.fingerprint(testKey)
        // Independent oracle: OpenSSH ssh-rsa blob hashed by hand. Note the
        // production fingerprint carries no "SHA256:" prefix (the prefix is
        // stripped by normalize()); the oracle must match that form.
        val blob = ByteArrayOutputStream()
        blob.write(sshString("ssh-rsa".toByteArray(Charsets.US_ASCII)))
        blob.write(mpint(BigInteger("17")))
        blob.write(mpint(BigInteger("3233")))
        val oracle =
            Base64.getEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(blob.toByteArray()),
            )
        check("ssh-fingerprint-openssh-format", fp == oracle, "fp=$fp oracle=$oracle")
        check(
            "ssh-fingerprint-shape",
            !fp.contains('=') && fp.length == 43,
            "fp=$fp",
        )
        check(
            "ssh-fingerprint-normalize",
            SshFingerprints.normalize("  SHA256:$fp==  ") == fp &&
                SshFingerprints.normalize(fp) == fp &&
                SshFingerprints.normalize("") == "",
        )
        check(
            "ssh-fingerprint-matches-safe",
            SshFingerprints.matches(fp, fp) &&
                SshFingerprints.matches("SHA256:$fp", fp) &&
                !SshFingerprints.matches(fp, oracle.dropLast(1) + "A") &&
                !SshFingerprints.matches("", fp),
        )

        var store: MutableMap<String, String> = mutableMapOf()
        check(
            "knownhosts-first-use",
            KnownSshHosts.decide(store, "Example.COM", 22, fp, null) == HostKeyDecision.FIRST_USE,
        )
        KnownSshHosts.recordAccepted(store, "example.com", 22, fp)
        check(
            "knownhosts-roundtrip-match",
            KnownSshHosts.decide(store, "EXAMPLE.com", 22, fp, null) == HostKeyDecision.KNOWN_MATCH &&
                KnownSshHosts.decide(store, "example.com", 22, "${fp}X", null) == HostKeyDecision.KNOWN_MISMATCH,
        )
        check(
            "knownhosts-port-distinct",
            KnownSshHosts.decide(store, "example.com", 2222, fp, null) == HostKeyDecision.FIRST_USE,
        )
        KnownSshHosts.recordAccepted(store, "example.com", 2222, fp)
        check(
            "knownhosts-per-port",
            KnownSshHosts.decide(store, "example.com", 2222, fp, null) == HostKeyDecision.KNOWN_MATCH,
        )
        val text = KnownSshHosts.format(store)
        val restored = KnownSshHosts.parse(text)
        check(
            "knownhosts-format-roundtrip",
            KnownSshHosts.decide(restored, "example.com", 22, fp, null) == HostKeyDecision.KNOWN_MATCH &&
                KnownSshHosts.decide(restored, "example.com", 2222, fp, null) == HostKeyDecision.KNOWN_MATCH,
        )
        check(
            "knownhosts-parse-skips-junk",
            KnownSshHosts.decide(
                KnownSshHosts.parse("garbage line\n# comment\n\nhost\t22\t$fp\n"),
                "host",
                22,
                fp,
                null,
            ) == HostKeyDecision.KNOWN_MATCH,
        )
        check(
            "knownhosts-blank-actual-is-mismatch",
            KnownSshHosts.decide(store, "example.com", 22, "", null) == HostKeyDecision.KNOWN_MISMATCH &&
                KnownSshHosts.decide(mutableMapOf(), "x", 22, "", null) == HostKeyDecision.FIRST_USE,
        )
        check(
            "knownhosts-explicit-expected",
            KnownSshHosts.decide(store, "h", 22, fp, fp) == HostKeyDecision.PINNED_MATCH &&
                KnownSshHosts.decide(store, "h", 22, fp, "SHA256:other") == HostKeyDecision.PINNED_MISMATCH,
        )
    }

    section("PHASE 2.2 FLIPPER + SESSION CONCURRENCY")

    run {
        // Two concurrent calls on one session over one transport: the
        // @Synchronized call() must serialize them (no interleaved frames,
        // distinct command ids, both complete).
        val transport = MockFlipperTransport()
        val session = FlipperRpcSession(transport)
        val latch = CountDownLatch(1)
        val results = ConcurrentLinkedQueue<String>()
        val errors = ConcurrentLinkedQueue<Throwable>()

        fun worker(tag: String) {
            Thread {
                try {
                    latch.await()
                    val msgs = session.call(5, ByteArray(0), 10_000)
                    val ok = msgs.any { it.commandId == msgs.first().commandId && it.hasNext == false }
                    results += if (ok) tag else "$tag-bad"
                } catch (t: Throwable) {
                    errors += t
                }
            }.apply { isDaemon = true }.start()
        }
        worker("a")
        worker("b")
        latch.countDown()
        val deadline = System.currentTimeMillis() + 15_000
        while (results.size + errors.size < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        check(
            "flipper-concurrent-calls-serialized",
            results.size == 2 && errors.isEmpty() &&
                transport.requestIds.size == 2,
            "results=$results errors=$errors ids=${transport.requestIds}",
        )
        // Command ids keep advancing (never reset to 0 mid-session).
        val ids = transport.requestIds
        check(
            "flipper-command-ids-advance",
            ids.size == 2 && ids[0] != 0 && ids[1] == ids[0] + 1,
            "ids=$ids",
        )
    }

    section("PHASE 2.2 MTP PUSH OVERFLOW")

    run {
        // Minimal responder: SendObjectInfo -> handle 0x7004; SendObject ->
        // OK; StorageIDs -> one id. A source producing MORE than the declared
        // size must be refused before the excess chunk is sent, the pending
        // response drained, and the session left usable.
        val responder =
            object : MtpTransport {
                private var inbound = ByteArray(0)
                private var outbound = ByteArray(0)
                var sendDataBytes = 0
                var lastSendTid = 0

                private fun resp(
                    tid: Int,
                    payload: ByteArray = ByteArray(0),
                ) {
                    outbound +=
                        encodeMtpContainer(
                            MtpContainerType.RESPONSE,
                            MtpResponse.OK,
                            tid,
                            payload,
                        )
                }

                override fun write(data: ByteArray) {
                    inbound += data
                    while (inbound.size >= 12) {
                        val header = parseMtpHeader(inbound.copyOf(12))
                        if (inbound.size < header.length) return
                        val tid = header.transactionId.toInt()
                        inbound = inbound.copyOfRange(header.length, inbound.size)
                        if (header.type == MtpContainerType.DATA) {
                            // Only count SendObject data bytes; never reply to DATA.
                            if (header.code == MtpOp.SEND_OBJECT) {
                                sendDataBytes += header.payloadLength
                            }
                        } else {
                            when (header.code) {
                                MtpOp.SEND_OBJECT_INFO -> resp(tid, mtpU32Payload(0x7004))
                                MtpOp.SEND_OBJECT -> {
                                    lastSendTid = tid
                                    resp(tid)
                                }
                                MtpOp.GET_STORAGE_IDS -> {
                                    outbound +=
                                        encodeMtpContainer(
                                            MtpContainerType.DATA,
                                            MtpOp.GET_STORAGE_IDS,
                                            tid,
                                            mtpU32Payload(0x10001),
                                        )
                                    resp(tid)
                                }
                                else -> resp(tid)
                            }
                        }
                    }
                }

                override fun read(
                    maxBytes: Int,
                    timeoutMs: Int,
                ): ByteArray {
                    if (outbound.isEmpty()) return ByteArray(0)
                    val n = minOf(maxBytes, outbound.size)
                    val out = outbound.copyOf(n)
                    outbound = outbound.copyOfRange(n, outbound.size)
                    return out
                }
            }
        val proto2 = MtpProtocol(responder)
        val chunks = listOf("abcdef".toByteArray(Charsets.UTF_8)).iterator()
        val overflowError =
            runCatching {
                proto2.push(0x10001, 0x3000, 4, "big.bin", 0) {
                    if (chunks.hasNext()) chunks.next() else null
                }
            }.exceptionOrNull()
        check(
            "mtp-push-overflow-refused",
            overflowError is MtpTransferException &&
                overflowError.objectHandle == 0x7004L &&
                responder.sendDataBytes == 0,
            "error=$overflowError sentData=${responder.sendDataBytes}",
        )
        check(
            "mtp-session-usable-after-overflow",
            proto2.storageIds().isNotEmpty(),
        )
    }

    section("PHASE 2.2 TERMUX PROCESS GROUPS")

    run {
        val groupScript = buildTermuxWrapperScript("/data/data/com.termux/files/home/job1")
        check(
            "termux-group-kill-structure",
            groupScript.contains("kill -0 -- -\$CMD") &&
                groupScript.contains("kill -\$1 -- -\$CMD") &&
                groupScript.contains("kill_group TERM") &&
                groupScript.contains("kill_group KILL") &&
                groupScript.contains("sleep 0.2") &&
                groupScript.indexOf("kill_group TERM") < groupScript.indexOf("kill_group KILL"),
        )
        check(
            "termux-wrapper-fallback-without-setsid",
            groupScript.contains("USE_PGID=0") &&
                groupScript.contains("else") &&
                groupScript.contains("kill -\$1 \$CMD"),
        )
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
