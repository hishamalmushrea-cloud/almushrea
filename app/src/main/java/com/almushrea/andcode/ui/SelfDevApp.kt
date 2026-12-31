package com.almushrea.andcode.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.almushrea.andcode.host.SelfDevStore
import com.almushrea.selfdev.agent.AgentExecution
import com.almushrea.selfdev.agent.DevelopmentPlan
import com.almushrea.selfdev.agent.PlanClassification
import com.almushrea.selfdev.model.CoreInfo
import com.almushrea.selfdev.model.FeaturePackage
import com.almushrea.selfdev.registry.FeatureState
import com.almushrea.selfdev.registry.OpOutcome

private enum class Screen { HOME, FEATURE, STUDIO }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelfDevApp(store: SelfDevStore) {
    var screen by remember { mutableStateOf(Screen.HOME) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    val active: Map<String, FeaturePackage> = remember(tick) { store.refreshActive() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("AndCode Self-Dev") },
                actions = {
                    TextButton(onClick = { screen = Screen.HOME }) { Text("Features") }
                    TextButton(onClick = { screen = Screen.STUDIO }) { Text("Self-Dev Studio") }
                }
            )
        }
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (screen) {
                Screen.HOME -> HomeScreen(
                    store = store,
                    onOpen = { id -> selectedId = id; screen = Screen.FEATURE },
                    onStudio = { screen = Screen.STUDIO },
                    onChanged = { tick++ }
                )
                Screen.FEATURE -> {
                    val pkg = active[selectedId]
                    if (pkg == null) {
                        Text(
                            "This feature is no longer active (disabled, rolled back, or quarantined).",
                            modifier = Modifier.padding(16.dp)
                        )
                    } else {
                        FeatureScreen(
                            store = store, pkg = pkg, refreshKey = tick,
                            onChanged = { tick++ },
                            onBack = { screen = Screen.HOME }
                        )
                    }
                }
                Screen.STUDIO -> StudioScreen(store = store, onChanged = { tick++ })
            }
        }
    }
}

@Composable
private fun HomeScreen(
    store: SelfDevStore,
    onOpen: (String) -> Unit,
    onStudio: () -> Unit,
    onChanged: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Dynamic features", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Engine coreApi ${CoreInfo.CORE_API_VERSION}. Features below were generated and " +
                "updated inside this installed app — no APK reinstall. Disable/rollback are " +
                "instant, integrity-checked and recorded in the audit log."
        )
        Button(onClick = onStudio, modifier = Modifier.fillMaxWidth()) {
            Text("Open Self-Dev Studio and create a feature")
        }

        val records = store.registry.features()
        if (records.isEmpty()) {
            Text("No dynamic features yet.")
        }
        records.forEach { rec ->
            val latest = rec.sortedVersions().firstOrNull()
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(rec.id, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("active: ${rec.activeVersion ?: "—"}  •  latest: ${latest?.versionRaw ?: "—"} (${latest?.state})")
                    rec.sortedVersions().forEach { v ->
                        Text("  v${v.versionRaw} — ${v.state}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (latest?.state == FeatureState.REJECTED) {
                        latest.validationErrors.forEach { err ->
                            Text("  rejected: $err", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (rec.activeVersion != null) {
                            Button(onClick = { onOpen(rec.id) }) { Text("Open") }
                        }
                        if (rec.versions.values.any { it.state == FeatureState.RETIRED }) {
                            OutlinedButton(onClick = {
                                store.registry.rollback(rec.id, actor = "ui"); onChanged()
                            }) { Text("Roll back") }
                        }
                        if (rec.activeVersion != null) {
                            OutlinedButton(onClick = {
                                store.registry.disable(rec.id, actor = "ui"); onChanged()
                            }) { Text("Disable") }
                        }
                        // Re-activating the latest version is how an updated package goes live.
                        val canActivate = rec.activeVersion == null &&
                            rec.sortedVersions().any {
                                it.state == FeatureState.VALIDATED ||
                                    it.state == FeatureState.DISABLED ||
                                    it.state == FeatureState.RETIRED
                            }
                        if (canActivate) {
                            OutlinedButton(onClick = {
                                val target = rec.sortedVersions().firstOrNull {
                                    it.state == FeatureState.VALIDATED ||
                                        it.state == FeatureState.DISABLED ||
                                        it.state == FeatureState.RETIRED
                                }
                                if (target != null) {
                                    val (pkg, _) = store.registry.loadAndVerify(rec.id, target.versionRaw)
                                    store.registry.activate(
                                        rec.id, target.versionRaw, actor = "ui",
                                        approvedPermissions = pkg?.permissions
                                    )
                                    onChanged()
                                }
                            }) { Text("Activate latest") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FeatureScreen(
    store: SelfDevStore,
    pkg: FeaturePackage,
    refreshKey: Int,
    onChanged: () -> Unit,
    onBack: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onBack) { Text("← Features") }
            OutlinedButton(onClick = {
                store.registry.disable(pkg.id, actor = "ui"); onChanged(); onBack()
            }) { Text("Disable") }
            OutlinedButton(onClick = {
                store.registry.rollback(pkg.id, actor = "ui"); onChanged(); onBack()
            }) { Text("Roll back") }
        }
        Text(pkg.name, style = MaterialTheme.typography.headlineSmall)
        Text(
            "${pkg.id}@${pkg.versionRaw} • coreApi ${pkg.coreApi.raw} • " +
                "sha256 ${pkg.checksum?.take(12)}…",
            style = MaterialTheme.typography.bodySmall
        )
        if (pkg.description.isNotBlank()) Text(pkg.description)
        HorizontalDivider()
        DynamicFeatureView(
            pkg = pkg,
            runtime = store.runtimeFor(pkg),
            refreshKey = refreshKey,
            onChanged = onChanged
        )
    }
}

@Composable
private fun StudioScreen(store: SelfDevStore, onChanged: () -> Unit) {
    val context = LocalContext.current
    var request by remember { mutableStateOf("") }
    var plan by remember { mutableStateOf<DevelopmentPlan?>(null) }
    var exec by remember { mutableStateOf<AgentExecution?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var auditTick by remember { mutableIntStateOf(0) }

    var aiEndpoint by remember { mutableStateOf(store.aiEndpoint()) }
    var aiModel by remember { mutableStateOf(store.aiModel()) }
    var aiKey by remember { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Self-Development Agent", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Describe a feature or an update in Arabic or English, e.g. " +
                "\"أضف مدير ملفات متقدماً مع البحث والفرز والنسخ والنقل\" or " +
                "\"Update Quick Notes: change the title\". The agent plans, classifies " +
                "(dynamic vs needs-new-APK), generates a checksummed package, validates " +
                "and smoke-tests it — activation is your explicit tap below."
        )
        OutlinedTextField(
            value = request,
            onValueChange = { request = it },
            label = { Text("Development request") },
            modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                errorText = null
                try {
                    plan = store.agent.plan(request)
                    exec = null
                } catch (e: Exception) {
                    errorText = e.message ?: "planning failed"
                }
            }) { Text("Generate plan") }
            OutlinedButton(onClick = {
                errorText = null
                try {
                    val e = store.agent.execute(request, actor = "ui-studio", autoActivate = false)
                    exec = e
                    plan = e.plan
                    auditTick++
                } catch (e: Exception) {
                    errorText = e.message ?: "execution failed"
                }
            }) { Text("Install + validate + smoke test") }
        }
        errorText?.let { Text("Error: $it", color = MaterialTheme.colorScheme.error) }

        plan?.let { p ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        if (p.classification == PlanClassification.DYNAMIC) {
                            "Plan: DYNAMIC — no APK reinstall needed"
                        } else {
                            "Plan: REQUIRES NEW APK"
                        },
                        fontWeight = FontWeight.Bold
                    )
                    p.reasons.forEach { Text("• $it") }
                    if (p.generatedFeatureId != null) {
                        Text("Package: ${p.generatedFeatureId}@${p.generatedVersion}")
                    }
                    if (p.requiredPermissions.isNotEmpty()) {
                        Text("Permissions you would approve: ${p.requiredPermissions.joinToString(", ")}")
                    }
                    if (p.usedAiProvider) {
                        Text("Generated by your AI provider; output passed all validation gates.")
                    }
                    p.notes.forEach { Text("Note: $it") }
                    p.steps.forEachIndexed { i, s -> Text("${i + 1}. $s") }
                    if (p.affectedFeatureIds.isNotEmpty()) {
                        Text("Affected features: ${p.affectedFeatureIds.joinToString(", ")}")
                    }
                }
            }
        }

        exec?.let { e ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("Execution", fontWeight = FontWeight.Bold)
                    Text("install ok=${e.install?.ok} ${e.install?.reason.orEmpty()}")
                    e.install?.report?.let { r ->
                        Text("validation: ${r.checks.count { it.passed }}/${r.checks.size} checks passed")
                        r.errors.forEach { Text("  ERROR: $it") }
                        r.warnings.forEach { Text("  WARN: $it") }
                    }
                    e.smokeNotes.forEach { Text("smoke: $it", style = MaterialTheme.typography.bodySmall) }
                    Text(if (e.activated) "Activated ✓" else "Not activated yet.")
                    e.activation?.let { Text("activation: $it") }
                    val p = e.plan
                    if (e.install?.ok == true && !e.activated &&
                        p.generatedFeatureId != null && p.generatedVersion != null
                    ) {
                        Button(onClick = {
                            val out = store.registry.activate(
                                p.generatedFeatureId, p.generatedVersion,
                                actor = "ui-studio",
                                approvedPermissions = p.requiredPermissions.toSet()
                            )
                            exec = e.copy(activated = out is OpOutcome.Ok, activation = out)
                            auditTick++
                            onChanged()
                        }) { Text("Activate (approve listed permissions)") }
                    }
                }
            }
        }

        HorizontalDivider()
        Text("Optional AI provider (OpenAI-compatible)", fontWeight = FontWeight.Bold)
        Text(
            "Leave the endpoint blank to stay fully offline with the local planner. " +
                "The key never leaves this device's private storage, and provider output " +
                "must pass the same validation gates as local packages.",
            style = MaterialTheme.typography.bodySmall
        )
        OutlinedTextField(
            value = aiEndpoint, onValueChange = { aiEndpoint = it },
            label = { Text("Endpoint (https://…/v1/chat/completions)") },
            modifier = Modifier.fillMaxWidth(), singleLine = true
        )
        OutlinedTextField(
            value = aiKey, onValueChange = { aiKey = it },
            label = { Text(if (store.aiKeyPresent()) "API key (saved — enter to replace)" else "API key") },
            modifier = Modifier.fillMaxWidth(), singleLine = true
        )
        OutlinedTextField(
            value = aiModel, onValueChange = { aiModel = it },
            label = { Text("Model") },
            modifier = Modifier.fillMaxWidth(), singleLine = true
        )
        Button(onClick = {
            store.saveAi(aiEndpoint, aiKey, aiModel)
            aiKey = ""
            Toast.makeText(context, "AI provider settings saved", Toast.LENGTH_SHORT).show()
        }) { Text("Save AI provider settings") }

        HorizontalDivider()
        Text("Audit log (latest first)", fontWeight = FontWeight.Bold)
        val entries = remember(auditTick) { store.registry.audit.readAll().takeLast(25).reversed() }
        if (entries.isEmpty()) Text("No entries yet.", style = MaterialTheme.typography.bodySmall)
        entries.forEach { e ->
            Text(
                "#${e.seq} [${e.actor}] ${e.event} — ${e.detail}",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
