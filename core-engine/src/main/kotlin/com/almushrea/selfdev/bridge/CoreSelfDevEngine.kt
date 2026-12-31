package com.almushrea.selfdev.bridge

import com.almushrea.selfdev.agent.SelfDevelopmentAgent
import com.almushrea.selfdev.agent.WorkspaceHostPrimitives
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNull
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.json.asObjectOrNull
import com.almushrea.selfdev.json.toPlainString
import com.almushrea.selfdev.model.parseManifest
import com.almushrea.selfdev.registry.FeatureRegistry
import com.almushrea.selfdev.registry.OpOutcome
import com.almushrea.selfdev.runtime.DynamicRuntime
import com.almushrea.selfdev.runtime.Effect
import com.almushrea.selfdev.runtime.HostPrimitives
import com.almushrea.selfdev.security.Integrity
import com.almushrea.selfdev.validation.FeatureValidator
import com.almushrea.selfdev.workspace.DevWorkspace

/**
 * Default [SelfDevBridgeStore] implementation over the engine: the same registry,
 * dev workspace and self-development agent the in-app UI uses. The Android shell
 * (upstream glue and the foundation app alike) constructs one instance and shares
 * it between the bridge loop and the screens, so agent-driven and user-driven
 * changes go through identical gates, stores and audit trail.
 */
class CoreSelfDevEngine(
    private val registry: FeatureRegistry,
    private val workspace: DevWorkspace,
    private val agent: SelfDevelopmentAgent,
    private val hostPrimitives: HostPrimitives = WorkspaceHostPrimitives(workspace)
) : SelfDevBridgeStore {

    override fun listFeatures(): JsonValue {
        val items = registry.features().map { rec ->
            JsonObject(
                linkedMapOf<String, JsonValue>(
                    "id" to JsonString(rec.id),
                    "activeVersion" to (rec.activeVersion?.let { JsonString(it) } ?: JsonNull),
                    "versions" to JsonArray(
                        rec.sortedVersions().map { v ->
                            JsonObject(
                                linkedMapOf(
                                    "version" to JsonString(v.versionRaw),
                                    "state" to JsonString(v.state.name),
                                    "checksum" to JsonString(v.checksum)
                                )
                            )
                        }
                    )
                )
            )
        }
        return JsonArray(items)
    }

    override fun getFeature(featureId: String): JsonValue {
        val rec = registry.feature(featureId)
            ?: throw IllegalArgumentException("unknown feature: $featureId")
        val latest = rec.sortedVersions().firstOrNull()
            ?: throw IllegalArgumentException("feature $featureId has no versions")
        val (pkg, err) = registry.loadAndVerify(featureId, latest.versionRaw)
        if (pkg == null) throw IllegalArgumentException("latest version of $featureId is unreadable: $err")
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "id" to JsonString(pkg.id),
                "name" to JsonString(pkg.name),
                "version" to JsonString(pkg.versionRaw),
                "description" to JsonString(pkg.description),
                "activeVersion" to (rec.activeVersion?.let { JsonString(it) } ?: JsonNull),
                "permissions" to JsonArray(pkg.permissions.sorted().map { JsonString(it) }),
                "tools" to JsonArray(
                    pkg.tools.map { t ->
                        JsonObject(
                            linkedMapOf(
                                "name" to JsonString(t.name),
                                "description" to JsonString(t.description),
                                "permission" to JsonString(t.permission)
                            )
                        )
                    }
                ),
                "manifestJson" to JsonString(
                    MiniJson.stringify(JsonObject(pkg.rawObject ?: emptyMap()), pretty = true)
                )
            )
        )
    }

    override fun validatePackage(packageJson: String): JsonValue {
        val packaged = packageJsonText(packageJson)
        val obj = MiniJson.parse(packaged).asObjectOrNull()
            ?: throw IllegalArgumentException("packageJson is not a JSON object")
        val parsed = parseManifest(obj)
        val pkg = parsed.pkg
            ?: return JsonObject(
                linkedMapOf<String, JsonValue>(
                    "valid" to JsonBool(false),
                    "errors" to JsonArray(parsed.errors.map { JsonString(it) }),
                    "warnings" to JsonArray(parsed.warnings.map { JsonString(it) }),
                    "packagedJson" to JsonString(packaged)
                )
            )
        val report = FeatureValidator.validate(pkg)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "valid" to JsonBool(report.valid),
                "featureId" to JsonString(report.featureId),
                "version" to JsonString(report.version),
                "checksPassed" to JsonNumber(report.checks.count { it.passed }.toString()),
                "checksTotal" to JsonNumber(report.checks.size.toString()),
                "errors" to JsonArray(report.errors.map { JsonString(it) }),
                "warnings" to JsonArray(report.warnings.map { JsonString(it) }),
                "packagedJson" to JsonString(packaged)
            )
        )
    }

    override fun installPackage(packageJson: String, activate: Boolean): JsonValue {
        val packaged = packageJsonText(packageJson)
        val outcome = registry.installFromJson(packaged, actor = ACTOR)
        val pkg = outcome.pkg
            ?: throw IllegalArgumentException("install rejected: ${outcome.reason}")
        if (!outcome.ok) {
            val detail = outcome.report?.errors?.joinToString("; ")
                ?.ifBlank { outcome.reason } ?: outcome.reason
            throw IllegalArgumentException("install rejected for ${pkg.id}@${pkg.versionRaw}: $detail")
        }
        var activated = false
        if (activate) {
            val act = registry.activate(
                pkg.id, pkg.versionRaw, actor = ACTOR,
                approvedPermissions = pkg.permissions
            )
            if (act is OpOutcome.Failed) {
                throw IllegalArgumentException("installed but activation failed: ${act.reason}")
            }
            activated = true
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "featureId" to JsonString(pkg.id),
                "version" to JsonString(pkg.versionRaw),
                "checksum" to JsonString(pkg.checksum ?: ""),
                "activated" to JsonBool(activated),
                "alreadyInstalled" to JsonBool(outcome.alreadyInstalled)
            )
        )
    }

    override fun createFromRequest(request: String, autoActivate: Boolean): JsonValue {
        val exec = agent.execute(request, actor = ACTOR, autoActivate = autoActivate)
        val plan = exec.plan
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "classification" to JsonString(plan.classification.name),
                "intent" to JsonString(plan.intent),
                "reasons" to JsonArray(plan.reasons.map { JsonString(it) }),
                "steps" to JsonArray(plan.steps.map { JsonString(it) }),
                "featureId" to (plan.generatedFeatureId?.let { JsonString(it) } ?: JsonNull),
                "version" to (plan.generatedVersion?.let { JsonString(it) } ?: JsonNull),
                "requiredPermissions" to JsonArray(plan.requiredPermissions.map { JsonString(it) }),
                "usedAiProvider" to JsonBool(plan.usedAiProvider),
                "installOk" to JsonBool(exec.install?.ok ?: false),
                "installReason" to JsonString(exec.install?.reason ?: ""),
                "smokeNotes" to JsonArray(exec.smokeNotes.map { JsonString(it) }),
                "activated" to JsonBool(exec.activated),
                "activation" to JsonString(exec.activation?.toString() ?: "")
            )
        )
    }

    override fun activateFeature(featureId: String, version: String?): JsonValue {
        val rec = registry.feature(featureId)
            ?: throw IllegalArgumentException("unknown feature: $featureId")
        val target = version ?: rec.sortedVersions().firstOrNull()?.versionRaw
            ?: throw IllegalArgumentException("feature $featureId has no versions")
        val (pkg, err) = registry.loadAndVerify(featureId, target)
        if (pkg == null) throw IllegalArgumentException(err)
        val outcome = registry.activate(
            featureId, target, actor = ACTOR,
            approvedPermissions = pkg.permissions
        )
        if (outcome is OpOutcome.Failed) throw IllegalArgumentException(outcome.reason)
        return JsonObject(
            linkedMapOf(
                "featureId" to JsonString(featureId),
                "version" to JsonString(target),
                "activated" to JsonBool(true)
            )
        )
    }

    override fun disableFeature(featureId: String): JsonValue {
        val outcome = registry.disable(featureId, actor = ACTOR)
        if (outcome is OpOutcome.Failed) throw IllegalArgumentException(outcome.reason)
        return JsonObject(mapOf("featureId" to JsonString(featureId), "disabled" to JsonBool(true)))
    }

    override fun rollbackFeature(featureId: String): JsonValue {
        val outcome = registry.rollback(featureId, actor = ACTOR)
        if (outcome is OpOutcome.Failed) throw IllegalArgumentException(outcome.reason)
        return JsonObject(
            linkedMapOf(
                "featureId" to JsonString(featureId),
                "activeVersion" to (registry.activeVersionOf(featureId)?.let { JsonString(it) } ?: JsonNull),
                "rolledBack" to JsonBool(true)
            )
        )
    }

    override fun testFeature(featureId: String, toolName: String?, args: Map<String, String>): JsonValue {
        val rec = registry.feature(featureId)
            ?: throw IllegalArgumentException("unknown feature: $featureId")
        val activeVersion = rec.activeVersion
            ?: throw IllegalArgumentException("feature $featureId is not active")
        val (pkg, err) = registry.loadAndVerify(featureId, activeVersion)
        if (pkg == null) throw IllegalArgumentException("active version unreadable: $err")
        val runtime = DynamicRuntime(
            pkg, hostPrimitives,
            stateFile = registry.stateFileFor(featureId, activeVersion)
        )
        val faults = mutableListOf<String>()
        val outputs = linkedMapOf<String, JsonValue>()
        val toolsToTest: List<String> = if (toolName != null) {
            if (pkg.toolByName(toolName) == null) {
                throw IllegalArgumentException("feature $featureId declares no tool '$toolName'")
            }
            listOf(toolName)
        } else {
            pkg.tools.map { it.name }
        }
        for (name in toolsToTest) {
            val effectiveArgs = if (args.isNotEmpty()) args else benignArgs(pkg.toolByName(name)?.permission)
            val effects = runtime.invokeTool(name, effectiveArgs)
            effects.filterIsInstance<Effect.Fault>().forEach { faults.add("${name}: ${it.message}") }
            effects.filterIsInstance<Effect.ToolOutput>().firstOrNull()?.let {
                outputs[name] = it.value
            }
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "featureId" to JsonString(featureId),
                "version" to JsonString(activeVersion),
                "faults" to JsonArray(faults.map { JsonString(it) }),
                "passed" to JsonBool(faults.isEmpty()),
                "outputs" to JsonObject(outputs.mapValues { (_, v) -> JsonString(v.toPlainString()) })
            )
        )
    }

    override fun auditTail(limit: Int): JsonValue {
        val n = limit.coerceIn(1, 200)
        val entries = registry.audit.readAll().takeLast(n).map { e ->
            JsonObject(
                linkedMapOf<String, JsonValue>(
                    "seq" to JsonNumber(e.seq.toString()),
                    "ts" to JsonNumber(e.ts.toString()),
                    "actor" to JsonString(e.actor),
                    "event" to JsonString(e.event),
                    "detail" to JsonString(e.detail)
                )
            )
        }
        return JsonArray(entries)
    }

    private fun benignArgs(permission: String?): Map<String, String> =
        if (permission == "calc.eval") {
            mapOf("expr" to "1+1")
        } else {
            mapOf("path" to "", "from" to "", "to" to "", "filter" to "", "sort" to "asc")
        }

    /**
     * The packager owns the checksum: whatever JSON the caller supplies (an agent
     * authoring feature.json by hand, an AI provider, a template), any existing
     * checksum is stripped and recomputed over the canonical manifest. Tampering
     * after this point is still detected at install, activation and boot.
     */
    private fun packageJsonText(raw: String): String {
        val obj = try {
            MiniJson.parse(raw).asObjectOrNull()
        } catch (e: Exception) {
            throw IllegalArgumentException("packageJson is not valid JSON: ${e.message}")
        } ?: throw IllegalArgumentException("packageJson is not a JSON object")
        val stripped = LinkedHashMap(obj).apply { remove("checksum") }
        stripped["checksum"] = JsonString(Integrity.manifestChecksum(stripped))
        return MiniJson.stringify(JsonObject(stripped), pretty = true)
    }

    companion object {
        const val ACTOR = "guest-agent"
    }
}
