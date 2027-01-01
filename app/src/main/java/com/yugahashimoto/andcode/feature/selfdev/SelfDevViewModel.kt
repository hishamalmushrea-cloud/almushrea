package com.yugahashimoto.andcode.feature.selfdev

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.almushrea.selfdev.agent.AgentExecution
import com.almushrea.selfdev.agent.DevelopmentPlan
import com.almushrea.selfdev.agent.PlanClassification
import com.almushrea.selfdev.json.toPlainString
import com.almushrea.selfdev.model.FeaturePackage
import com.almushrea.selfdev.registry.FeatureState
import com.almushrea.selfdev.registry.OpOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One installed dynamic feature as shown in the Self-Dev screen's list. */
data class SelfDevFeatureRow(
    val id: String,
    val name: String,
    val activeVersion: String?,
    val latestVersion: String?,
    val latestState: FeatureState?,
    val canRollback: Boolean,
)

/**
 * UI state for the Self-Dev screen. Agent-made changes (via the and-code-selfdev
 * MCP bridge) land in the same registry this state reads, so a refresh after any
 * bridge operation shows exactly what the guest agent did.
 */
data class SelfDevUiState(
    val features: List<SelfDevFeatureRow> = emptyList(),
    val activePackages: Map<String, FeaturePackage> = emptyMap(),
    val auditTail: List<String> = emptyList(),
    val toolsEnabled: Boolean = true,
    val unrestrictedEnabled: Boolean = true,
    val request: String = "",
    val plan: DevelopmentPlan? = null,
    val execution: AgentExecution? = null,
    val selectedFeatureId: String? = null,
    /** Bumped on every snapshot so StateFlow always emits after engine changes. */
    val renderTick: Int = 0,
    val busy: Boolean = false,
    val message: String? = null,
)

/**
 * Drives the Self-Dev screen against [SelfDevStore]'s engine. All registry and
 * file work runs on IO; the bridge loop does the same work from the application
 * scope when a guest agent asks, and both sides audit into the same log.
 */
class SelfDevViewModel(
    private val store: SelfDevStore,
    private val isToolsEnabled: () -> Boolean,
    private val setToolsEnabledPref: (Boolean) -> Unit,
    private val isUnrestrictedEnabled: () -> Boolean = { true },
    private val setUnrestrictedEnabledPref: (Boolean) -> Unit = {},
) : ViewModel() {
    private val _state =
        MutableStateFlow(
            SelfDevUiState(
                toolsEnabled = isToolsEnabled(),
                unrestrictedEnabled = isUnrestrictedEnabled(),
            ),
        )
    val state: StateFlow<SelfDevUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) { snapshot() }
            _state.update { current ->
                current.copy(
                    features = snapshot.rows,
                    activePackages = snapshot.active,
                    auditTail = snapshot.audit,
                    toolsEnabled = isToolsEnabled(),
                    unrestrictedEnabled = isUnrestrictedEnabled(),
                    renderTick = current.renderTick + 1,
                )
            }
        }
    }

    private data class Snapshot(
        val rows: List<SelfDevFeatureRow>,
        val active: Map<String, FeaturePackage>,
        val audit: List<String>,
    )

    private fun snapshot(): Snapshot {
        val active = store.refreshActive()
        val rows =
            store.registry.features().map { rec ->
                val latest = rec.sortedVersions().firstOrNull()
                val name =
                    latest?.let { v ->
                        store.registry.loadAndVerify(rec.id, v.versionRaw).first?.name
                    } ?: rec.id
                SelfDevFeatureRow(
                    id = rec.id,
                    name = name,
                    activeVersion = rec.activeVersion,
                    latestVersion = latest?.versionRaw,
                    latestState = latest?.state,
                    canRollback = rec.versions.values.any { it.state == FeatureState.RETIRED },
                )
            }
        val audit =
            store.registry.audit.readAll().takeLast(25).reversed()
                .map { "#${it.seq} [${it.actor}] ${it.event} — ${it.detail}" }
        return Snapshot(rows, active, audit)
    }

    fun select(featureId: String?) {
        _state.update { it.copy(selectedFeatureId = featureId) }
    }

    fun setRequest(request: String) {
        _state.update { it.copy(request = request) }
    }

    fun setToolsEnabled(enabled: Boolean) {
        setToolsEnabledPref(enabled)
        _state.update {
            it.copy(
                toolsEnabled = enabled,
                message = if (enabled) "Guest agent tools enabled" else "Guest agent tools disabled",
            )
        }
    }

    fun setUnrestrictedEnabled(enabled: Boolean) {
        setUnrestrictedEnabledPref(enabled)
        _state.update {
            it.copy(
                unrestrictedEnabled = enabled,
                message =
                    if (enabled) {
                        "Full agent permissions enabled"
                    } else {
                        "Full agent permissions disabled — unrestricted features are refused"
                    },
            )
        }
    }

    /** Seeds the AndCode source copy into the guest workspace (IO; can take a few seconds). */
    fun prepareSource() {
        runBusy {
            val result = withContext(Dispatchers.IO) { store.engine.prepareSourceWorkspace() }
            _state.update { it.copy(message = "Source workspace: ${result.toPlainString()}") }
        }
    }

    fun generatePlan() {
        val request = _state.value.request
        runBusy {
            val plan = withContext(Dispatchers.IO) { store.agent.plan(request) }
            _state.update { it.copy(plan = plan, execution = null) }
        }
    }

    /** Development → staging → validation → smoke test. Activation stays a separate tap. */
    fun executeRequest() {
        val request = _state.value.request
        runBusy {
            val exec =
                withContext(Dispatchers.IO) {
                    store.agent.execute(request, actor = "ui-studio", autoActivate = false)
                }
            _state.update { it.copy(plan = exec.plan, execution = exec) }
            refreshInternal()
        }
    }

    fun activateExecuted() {
        val exec = _state.value.execution ?: return
        val plan = exec.plan
        val featureId = plan.generatedFeatureId ?: return
        val version = plan.generatedVersion ?: return
        runBusy {
            val outcome =
                withContext(Dispatchers.IO) {
                    store.registry.activate(
                        featureId,
                        version,
                        actor = "ui-studio",
                        approvedPermissions = plan.requiredPermissions.toSet(),
                    )
                }
            _state.update {
                it.copy(
                    execution =
                        exec.copy(
                            activated = outcome is OpOutcome.Ok,
                            activation = outcome,
                        ),
                    message = outcome.toString(),
                )
            }
            refreshInternal()
        }
    }

    fun activate(
        featureId: String,
        version: String?,
    ) {
        runBusy {
            val outcome =
                withContext(Dispatchers.IO) {
                    val (pkg, _) =
                        store.registry.loadAndVerify(
                            featureId,
                            version ?: store.registry.feature(featureId)?.sortedVersions()?.firstOrNull()?.versionRaw.orEmpty(),
                        )
                    store.registry.activate(
                        featureId,
                        version,
                        actor = "ui",
                        approvedPermissions = pkg?.permissions,
                    )
                }
            _state.update { it.copy(message = outcome.toString()) }
            refreshInternal()
        }
    }

    fun rollback(featureId: String) {
        runBusy {
            val outcome = withContext(Dispatchers.IO) { store.registry.rollback(featureId, actor = "ui") }
            _state.update { it.copy(message = outcome.toString()) }
            refreshInternal()
        }
    }

    fun disable(featureId: String) {
        runBusy {
            val outcome = withContext(Dispatchers.IO) { store.registry.disable(featureId, actor = "ui") }
            _state.update { it.copy(message = outcome.toString()) }
            refreshInternal()
        }
    }

    /** Called by the feature renderer after an action mutates runtime state. */
    fun onFeatureChanged() {
        refresh()
    }

    private suspend fun refreshInternal() {
        val snapshot = withContext(Dispatchers.IO) { snapshot() }
        _state.update {
            it.copy(
                features = snapshot.rows,
                activePackages = snapshot.active,
                auditTail = snapshot.audit,
                toolsEnabled = isToolsEnabled(),
                unrestrictedEnabled = isUnrestrictedEnabled(),
                renderTick = it.renderTick + 1,
            )
        }
    }

    private fun runBusy(block: suspend () -> Unit) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null) }
            try {
                block()
            } catch (e: Exception) {
                _state.update { it.copy(message = "Error: ${e.message}") }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    companion object {
        fun DevelopmentPlan.isDynamic(): Boolean = classification == PlanClassification.DYNAMIC
    }
}
