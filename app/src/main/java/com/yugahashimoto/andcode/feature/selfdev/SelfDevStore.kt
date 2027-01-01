package com.yugahashimoto.andcode.feature.selfdev

import android.content.Context
import com.almushrea.selfdev.agent.SelfDevelopmentAgent
import com.almushrea.selfdev.bridge.CoreSelfDevEngine
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.json.asObjectOrNull
import com.almushrea.selfdev.json.str
import com.almushrea.selfdev.model.FeaturePackage
import com.almushrea.selfdev.registry.FeatureRegistry
import com.almushrea.selfdev.runtime.DynamicRuntime
import com.almushrea.selfdev.workspace.DevWorkspace
import java.io.File

/**
 * Owns the engine instances for the app lifetime. Everything lives in app-private
 * storage (filesDir/selfdev): dynamic packages, the index, the confined workspace,
 * persisted feature state and the audit log. Nothing here needs any Android
 * permission beyond what the manifest already declares.
 */
class SelfDevStore(
    context: Context,
    private val isUnrestrictedEnabled: () -> Boolean = { true },
) {
    private val rootDir = File(context.filesDir, "selfdev")

    val registry: FeatureRegistry = FeatureRegistry(File(rootDir, "registry"))
    val workspace: DevWorkspace = DevWorkspace(File(rootDir, "workspace"))
    private val guestWorkspaceDir = File(context.filesDir, "runtime/workspace")
    private val hostPrimitives =
        AndroidHostPrimitives(
            context.applicationContext,
            workspace,
            DevWorkspace(guestWorkspaceDir),
        )
    val agent: SelfDevelopmentAgent =
        SelfDevelopmentAgent(registry, workspace, HttpAiProvider(context.applicationContext))

    /**
     * The bridge store the guest-agent MCP server drives (see SelfDevBridge in
     * :core-engine). Shared with the UI so agent-made and user-made changes go
     * through the same registry, workspace and audit trail.
     */
    val engine: CoreSelfDevEngine =
        CoreSelfDevEngine(
            registry,
            workspace,
            agent,
            hostPrimitives = hostPrimitives,
            isUnrestrictedEnabled = isUnrestrictedEnabled,
            guestWorkspaceDir = guestWorkspaceDir,
            sourceZipBytes = {
                runCatching {
                    context.assets.open("selfdev-source.zip").use { it.readBytes() }
                }.getOrNull()
            },
        )

    private val prefs = context.getSharedPreferences("selfdev_ai_provider", Context.MODE_PRIVATE)
    private val runtimes = mutableMapOf<String, DynamicRuntime>()

    init {
        // Boot-time integrity pass: corrupted packages are quarantined, never executed.
        registry.loadActivePackages(actor = "boot")
        runtimes.clear()
        seedBundledFeatures(context)
    }

    /** Re-verifies active packages from disk and prunes runtimes of deactivated features. */
    fun refreshActive(): Map<String, FeaturePackage> {
        val active = registry.loadActivePackages(actor = "ui-refresh")
        val validKeys = active.values.map { "${it.id}@${it.versionRaw}" }.toSet()
        runtimes.keys.retainAll(validKeys)
        return active
    }

    fun runtimeFor(pkg: FeaturePackage): DynamicRuntime {
        val key = "${pkg.id}@${pkg.versionRaw}"
        return runtimes.getOrPut(key) {
            DynamicRuntime(
                pkg = pkg,
                host = hostPrimitives,
                stateFile = registry.stateFileFor(pkg.id, pkg.versionRaw),
                onQuarantine = { featureId ->
                    registry.quarantine(featureId, actor = "runtime-faults")
                    runtimes.keys.filter { it.startsWith("$featureId@") }.forEach { runtimes.remove(it) }
                },
            )
        }
    }

    /** Installs + activates the bundled seed features (bundled assets) once. */
    private fun seedBundledFeatures(context: Context) {
        try {
            val names = context.assets.list("features") ?: return
            for (name in names.sorted()) {
                seedBundledFeature(context, name)
            }
        } catch (e: Exception) {
            registry.audit.append("boot", "seed.failed", e.message ?: e.javaClass.simpleName)
        }
    }

    /** Seeds one bundled feature file; skips invalid or already-known features. */
    private fun seedBundledFeature(
        context: Context,
        name: String,
    ) {
        val json = context.assets.open("features/$name").bufferedReader(Charsets.UTF_8).readText()
        val obj = MiniJson.parse(json).asObjectOrNull() ?: return
        val id = obj.str("id") ?: return
        if (registry.feature(id) != null) return
        val outcome = registry.installFromJson(json, actor = "seed")
        val pkg = outcome.pkg
        if (outcome.ok && pkg != null) {
            registry.activate(
                id,
                pkg.versionRaw,
                actor = "seed",
                approvedPermissions = pkg.permissions,
            )
        }
    }

    // ------------------------------------------------------- AI provider prefs

    fun aiEndpoint(): String = prefs.getString("endpoint", "") ?: ""

    fun aiModel(): String = prefs.getString("model", "") ?: ""

    fun aiKeyPresent(): Boolean = !prefs.getString("apiKey", "").isNullOrEmpty()

    fun saveAi(
        endpoint: String,
        apiKey: String,
        model: String,
    ) {
        prefs.edit()
            .putString("endpoint", endpoint.trim())
            .putString("apiKey", apiKey.trim())
            .putString("model", model.trim())
            .apply()
    }
}
