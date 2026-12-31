package com.yugahashimoto.andcode.feature.selfdev

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.almushrea.selfdev.agent.PlanClassification
import com.almushrea.selfdev.model.FeaturePackage
import com.almushrea.selfdev.runtime.DynamicRuntime

/**
 * Self-Development management screen: dynamic features installed in this build of
 * AndCode (by the user here, or by a guest agent through the and-code-selfdev MCP
 * bridge), their activation/rollback state, the request studio, and the audit
 * trail. Text is English-only for now; the strings module can localize it later
 * like the rest of the app.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelfDevScreen(
    state: SelfDevUiState,
    runtimeFor: (FeaturePackage) -> DynamicRuntime,
    onBack: () -> Unit,
    onRequestChange: (String) -> Unit,
    onGeneratePlan: () -> Unit,
    onExecute: () -> Unit,
    onActivateExecuted: () -> Unit,
    onOpenFeature: (String?) -> Unit,
    onActivate: (String, String?) -> Unit,
    onRollback: (String) -> Unit,
    onDisable: (String) -> Unit,
    onToggleTools: (Boolean) -> Unit,
    onToggleUnrestricted: (Boolean) -> Unit,
    onPrepareSource: () -> Unit,
    onFeatureChanged: () -> Unit
) {
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(state.message) {
        state.message?.let { snackbarHostState.showSnackbar(it) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Self-Dev") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                "Dynamic features live inside this installed AndCode — they are generated, " +
                    "validated and activated at runtime with no APK reinstall, and every " +
                    "change is audited and reversible. Guest agents (OpenCode, Claude Code, " +
                    "Antigravity) can drive the same engine through the and-code-selfdev MCP tools.",
                style = MaterialTheme.typography.bodyMedium
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Guest agent tools (MCP bridge)", fontWeight = FontWeight.Bold)
                    Text(
                        "Allow OpenCode and other guest agents to install, activate, test, " +
                            "disable and roll back dynamic features.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Switch(checked = state.toolsEnabled, onCheckedChange = onToggleTools)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Full agent permissions (unrestricted tier)", fontWeight = FontWeight.Bold)
                    Text(
                        "Let guest agents use guest-workspace files, device info, USB " +
                            "enumeration and app launching from dynamic features. Off: " +
                            "features declaring those permissions are refused.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Switch(checked = state.unrestrictedEnabled, onCheckedChange = onToggleUnrestricted)
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(onClick = onPrepareSource, enabled = !state.busy) {
                    Text("Prepare AndCode source in agent workspace")
                }
                Text(
                    "Copies the app's source to /workspace/andcode-source so OpenCode can " +
                        "read and edit it. Source edits apply only after an APK rebuild + reinstall.",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            HorizontalDivider()
            Text("Dynamic features", style = MaterialTheme.typography.titleLarge)
            if (state.features.isEmpty()) {
                Text("No dynamic features yet. Describe one below, or ask your agent to create one.")
            }
            state.features.forEach { row ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(row.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "${row.id} • active: ${row.activeVersion ?: "—"} • " +
                                "latest: ${row.latestVersion ?: "—"} (${row.latestState})",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (row.activeVersion != null) {
                                Button(onClick = { onOpenFeature(row.id) }) { Text("Open") }
                            }
                            if (row.activeVersion == null) {
                                OutlinedButton(onClick = { onActivate(row.id, null) }) { Text("Activate latest") }
                            }
                            if (row.canRollback) {
                                OutlinedButton(onClick = { onRollback(row.id) }) { Text("Roll back") }
                            }
                            if (row.activeVersion != null) {
                                OutlinedButton(onClick = { onDisable(row.id) }) { Text("Disable") }
                            }
                        }
                    }
                }
            }

            val selectedPkg = state.selectedFeatureId?.let { state.activePackages[it] }
            if (selectedPkg != null) {
                HorizontalDivider()
                Text(selectedPkg.name, style = MaterialTheme.typography.titleLarge)
                Text(
                    "${selectedPkg.id}@${selectedPkg.versionRaw} • coreApi ${selectedPkg.coreApi.raw}",
                    style = MaterialTheme.typography.bodySmall
                )
                SelfDevFeatureView(
                    pkg = selectedPkg,
                    runtime = runtimeFor(selectedPkg),
                    refreshKey = state.renderTick,
                    onChanged = onFeatureChanged
                )
                OutlinedButton(onClick = { onOpenFeature(null) }) { Text("Close feature") }
            }

            HorizontalDivider()
            Text("Self-Development Studio", style = MaterialTheme.typography.titleLarge)
            Text(
                "Ask in Arabic or English, e.g. \"أضف مدير ملفات متقدماً مع البحث والفرز والنسخ والنقل\" " +
                    "or \"Update Quick Notes: change the title\". Generation is generic: any " +
                    "feature the engine DSL can express — not just templates. Requests that " +
                    "need new Android components or permissions are classified REQUIRES_APK."
            )
            OutlinedTextField(
                value = state.request,
                onValueChange = onRequestChange,
                label = { Text("Development request") },
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onGeneratePlan, enabled = !state.busy) { Text("Generate plan") }
                OutlinedButton(onClick = onExecute, enabled = !state.busy) {
                    Text("Install + validate + smoke test")
                }
                if (state.busy) {
                    CircularProgressIndicator()
                }
            }

            state.plan?.let { plan ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            if (plan.classification == PlanClassification.DYNAMIC) {
                                "Plan: DYNAMIC — no APK reinstall needed"
                            } else {
                                "Plan: REQUIRES NEW APK"
                            },
                            fontWeight = FontWeight.Bold
                        )
                        plan.reasons.forEach { Text("• $it") }
                        if (plan.generatedFeatureId != null) {
                            Text("Package: ${plan.generatedFeatureId}@${plan.generatedVersion}")
                        }
                        if (plan.requiredPermissions.isNotEmpty()) {
                            Text("Permissions to approve: ${plan.requiredPermissions.joinToString(", ")}")
                        }
                        if (plan.usedAiProvider) {
                            Text("Generated with your configured AI provider; output passed all validation gates.")
                        }
                        plan.notes.forEach { Text("Note: $it") }
                        plan.steps.forEachIndexed { i, s -> Text("${i + 1}. $s") }
                        if (plan.affectedFeatureIds.isNotEmpty()) {
                            Text("Affected features: ${plan.affectedFeatureIds.joinToString(", ")}")
                        }
                    }
                }
            }

            state.execution?.let { exec ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text("Execution", fontWeight = FontWeight.Bold)
                        Text("install ok=${exec.install?.ok} ${exec.install?.reason.orEmpty()}")
                        exec.install?.report?.let { r ->
                            Text("validation: ${r.checks.count { it.passed }}/${r.checks.size} checks passed")
                            r.errors.forEach { Text("  ERROR: $it") }
                            r.warnings.forEach { Text("  WARN: $it") }
                        }
                        exec.smokeNotes.forEach {
                            Text("smoke: $it", style = MaterialTheme.typography.bodySmall)
                        }
                        Text(if (exec.activated) "Activated ✓" else "Not activated yet.")
                        exec.activation?.let { Text("activation: $it") }
                        val plan = exec.plan
                        if (exec.install?.ok == true && !exec.activated &&
                            plan.generatedFeatureId != null && plan.generatedVersion != null
                        ) {
                            Button(onClick = onActivateExecuted) {
                                Text("Activate (approve listed permissions)")
                            }
                        }
                    }
                }
            }

            HorizontalDivider()
            Text("Audit log (latest first)", style = MaterialTheme.typography.titleMedium)
            if (state.auditTail.isEmpty()) {
                Text("No entries yet.", style = MaterialTheme.typography.bodySmall)
            }
            state.auditTail.forEach { entry ->
                Text(entry, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
