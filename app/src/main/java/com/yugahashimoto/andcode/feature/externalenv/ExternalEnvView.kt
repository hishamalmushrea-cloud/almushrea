package com.yugahashimoto.andcode.feature.externalenv

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.almushrea.selfdev.security.AuditLog
import com.yugahashimoto.andcode.data.settings.AppPreferences
import com.yugahashimoto.andcode.data.settings.AppPreferencesRepository
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "External Access" settings screen: the user-side control panel for the native
 * bridge. Master switch (starts/stops the foreground service and its loopback
 * socket), one opt-in per capability (ADB / USB / Network / SSH / Termux),
 * a request for the nearby-devices permission (bonded Bluetooth list only —
 * the ADB/USB/network tools themselves need nothing beyond INTERNET), and the
 * hash-chained audit log of every external-tool call and approval decision.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExternalEnvScreen(
    onBack: () -> Unit,
    preferences: AppPreferencesRepository,
) {
    val state by preferences.state.collectAsState()
    val context = LocalContext.current
    var auditLines by remember { mutableStateOf<List<String>>(emptyList()) }
    var hasBtPermission by remember { mutableStateOf(hasBluetoothPermission(context)) }

    fun reloadAudit() {
        auditLines = readAuditLines(context)
        hasBtPermission = hasBluetoothPermission(context)
    }
    val permissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            hasBtPermission = granted
        }

    LaunchedEffect(Unit) { reloadAudit() }

    fun applyMaster(enabled: Boolean) {
        preferences.setExternalEnvEnabled(enabled)
        if (enabled) {
            runCatching {
                androidx.core.content.ContextCompat.startForegroundService(
                    context,
                    ExternalEnvService.startIntent(context),
                )
            }
        } else {
            runCatching { context.stopService(ExternalEnvService.stopIntent(context)) }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("External Access") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
        ) {
            ExternalEnvIntro()

            ExternalEnvToggles(
                state = state,
                preferences = preferences,
                onMaster = { applyMaster(it) },
            )

            BluetoothPermissionSection(
                hasBtPermission = hasBtPermission,
                onGrant = { permissionLauncher.launch(bluetoothPermission()) },
            )

            ExternalEnvAuditSection(auditLines = auditLines, onRefresh = { reloadAudit() })
        }
    }
}

/** Static intro paragraph. */
@Composable
private fun ExternalEnvIntro() {
    Text(
        "Connect the in-app agent to the world outside its sandbox. " +
            "A native bridge service (outside PRoot) exposes tools over a " +
            "loopback-only MCP server: ADB devices, USB enumeration, LAN " +
            "discovery, SSH, and Termux. Everything is off by default. " +
            "Once you enable a capability, the agent acts on its own " +
            "within it — no per-operation confirmation — and every call " +
            "is recorded in the audit log below. Turning the master " +
            "switch off stops everything immediately.",
        style = MaterialTheme.typography.bodyMedium,
    )
    Spacer(Modifier.height(16.dp))
}

/** Master switch plus the five per-capability opt-ins. */
@Composable
private fun ExternalEnvToggles(
    state: AppPreferences,
    preferences: AppPreferencesRepository,
    onMaster: (Boolean) -> Unit,
) {
    ToggleRow(
        title = "External Environment bridge",
        subtitle = "Run the native bridge service (stops when off)",
        checked = state.externalEnvEnabled,
        onChecked = { onMaster(it) },
    )
    CapabilityRow("ADB devices", "adb tools (connect, shell, install, input)", state.extEnvAdbEnabled) {
        preferences.setExtEnvAdbEnabled(it)
    }
    CapabilityRow("USB access", "USB/OTG device enumeration", state.extEnvUsbEnabled) {
        preferences.setExtEnvUsbEnabled(it)
    }
    CapabilityRow("Network", "LAN scan, ping, port scan, Wake-on-LAN", state.extEnvNetworkEnabled) {
        preferences.setExtEnvNetworkEnabled(it)
    }
    CapabilityRow("SSH", "ssh_exec on other hosts", state.extEnvSshEnabled) {
        preferences.setExtEnvSshEnabled(it)
    }
    CapabilityRow("Termux API", "dispatch commands into Termux if installed", state.extEnvTermuxEnabled) {
        preferences.setExtEnvTermuxEnabled(it)
    }
}

/** Nearby-devices (Bluetooth) permission status and grant action. */
@Composable
private fun BluetoothPermissionSection(
    hasBtPermission: Boolean,
    onGrant: () -> Unit,
) {
    Spacer(Modifier.height(16.dp))
    Text("Android permissions", style = MaterialTheme.typography.titleMedium)
    Text(
        if (hasBtPermission) {
            "Bluetooth-connect granted — bluetooth_devices can list bonded devices."
        } else {
            "bluetooth_devices needs the 'Devices nearby' permission. " +
                "ADB/USB/network/SSH tools do not need any extra grant."
        },
        style = MaterialTheme.typography.bodySmall,
    )
    if (!hasBtPermission) {
        Spacer(Modifier.height(8.dp))
        Button(onClick = { onGrant() }) {
            Text("Grant nearby-devices permission")
        }
    }
}

/** Hash-chained audit log card with manual refresh. */
@Composable
private fun ExternalEnvAuditSection(
    auditLines: List<String>,
    onRefresh: () -> Unit,
) {
    Spacer(Modifier.height(24.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Audit log",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f),
        )
        Button(onClick = { onRefresh() }) { Text("Refresh") }
    }
    Spacer(Modifier.height(8.dp))
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            if (auditLines.isEmpty()) {
                Text(
                    "No external-environment calls recorded yet.",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                auditLines.forEach { line ->
                    Text(
                        line,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    Text(
        "Every call, approval, denial and refusal is hash-chained in " +
            "external-env/audit.log. The agent cannot bypass or edit this log.",
        style = MaterialTheme.typography.bodySmall,
    )
}

/** True when the nearby-devices permission needed by bluetooth_devices is granted. */
private fun hasBluetoothPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(
        context,
        bluetoothPermission(),
    ) == PackageManager.PERMISSION_GRANTED

/** Reads the visible tail of the external-env audit log. */
private fun readAuditLines(context: Context): List<String> {
    val file = File(context.filesDir, "external-env/audit.log")
    return runCatching {
        if (file.isFile) {
            AuditLog(file).readAll().takeLast(AUDIT_VISIBLE_LINES).map { entry ->
                val time =
                    SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                        .format(Date(entry.ts))
                "$time  ${entry.event}  ${entry.detail}"
            }
        } else {
            emptyList()
        }
    }.getOrDefault(emptyList())
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onChecked)
    }
}

@Composable
private fun CapabilityRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
) {
    ToggleRow(title, subtitle, checked, onChecked)
}

private fun bluetoothPermission(): String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Manifest.permission.BLUETOOTH_CONNECT
    } else {
        Manifest.permission.BLUETOOTH
    }

private const val AUDIT_VISIBLE_LINES = 50
