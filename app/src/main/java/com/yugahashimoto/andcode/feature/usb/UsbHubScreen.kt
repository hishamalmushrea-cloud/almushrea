package com.yugahashimoto.andcode.feature.usb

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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.almushrea.selfdev.security.AuditLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * USB Hub: the user-facing view of the central [UsbCoreService] — the same
 * discovery/session state the guest agent drives over MCP (`usb_*` tools).
 *
 * Shows connected devices with descriptor detail and matched profiles,
 * per-device permission state (with a request button that raises the Android
 * system dialog), live sessions with counters and errors, and the shared
 * external-env audit log. All state changes go through [UsbCoreService];
 * nothing here talks to UsbManager directly.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UsbHubScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var devices by remember { mutableStateOf<List<UsbDeviceSnapshot>>(emptyList()) }
    var sessions by remember { mutableStateOf<List<UsbSessionSnapshot>>(emptyList()) }
    var auditLines by remember { mutableStateOf<List<String>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            val (devs, sess, audit) = withContext(Dispatchers.IO) {
                val auditFile = File(context.filesDir, "external-env/audit.log")
                val lines = runCatching {
                    if (auditFile.isFile) {
                        AuditLog(auditFile).readAll().takeLast(AUDIT_VISIBLE_LINES).map { entry ->
                            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                                .format(Date(entry.ts))
                            "$time  ${entry.event}  ${entry.detail}"
                        }
                    } else {
                        emptyList()
                    }
                }.getOrDefault(emptyList())
                Triple(
                    UsbCoreService.discoverSnapshots(context),
                    UsbCoreService.sessionSnapshots(),
                    lines
                )
            }
            devices = devs
            sessions = sess
            auditLines = audit
            loaded = true
            busy = false
        }
    }

    LaunchedEffect(Unit) { refresh() }

    fun act(block: () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { block() } }
            refresh()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("USB Hub") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            Text(
                "Devices reachable through the USB subsystem — the same core " +
                    "service the guest agent uses via MCP (usb_devices, usb_open, " +
                    "transfers, streaming sessions). Permission is per device and " +
                    "granted through the Android system dialog.",
                style = MaterialTheme.typography.bodyMedium
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Connected devices",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                Button(onClick = { act { } }, enabled = !busy) { Text("Refresh") }
            }
            Spacer(Modifier.height(8.dp))
            if (!loaded) {
                Text("Scanning USB bus…", style = MaterialTheme.typography.bodySmall)
            } else if (devices.isEmpty()) {
                Text(
                    "No USB devices detected. Connect a device (USB-C/OTG) and tap Refresh.",
                    style = MaterialTheme.typography.bodySmall
                )
            } else {
                devices.forEach { device ->
                    val session = sessions.firstOrNull { it.deviceName == device.deviceName }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                device.productName.ifBlank { device.deviceName },
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                "${device.manufacturerName} · " +
                                    "%04x:%04x".format(device.vendorId, device.productId) +
                                    " · class %02x/%02x/%02x".format(
                                        device.deviceClass,
                                        device.deviceSubclass,
                                        device.deviceProtocol
                                    ),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                "Profile: ${device.profileName} (${device.profileId}) · " +
                                    "interfaces: ${device.interfaceCount} · " +
                                    "endpoints: bulk ${device.bulkInCount}in/" +
                                    "${device.bulkOutCount}out, interrupt " +
                                    "${device.interruptInCount}in/${device.interruptOutCount}out" +
                                    if (device.isocCount > 0) ", isochronous ${device.isocCount}" else "",
                                style = MaterialTheme.typography.bodySmall
                            )
                            device.serialNumber?.let { serial ->
                                Text("Serial: $serial", style = MaterialTheme.typography.bodySmall)
                            }
                            Text(
                                if (device.hasPermission) {
                                    "Permission: granted"
                                } else {
                                    "Permission: not granted (needed to open)"
                                },
                                style = MaterialTheme.typography.bodySmall
                            )
                            Row {
                                if (!device.hasPermission) {
                                    Button(
                                        onClick = {
                                            act {
                                                UsbCoreService.requestPermission(
                                                    context, device.deviceName, 120_000L
                                                )
                                            }
                                        },
                                        enabled = !busy
                                    ) {
                                        Text("Request permission")
                                    }
                                } else if (session == null) {
                                    Button(
                                        onClick = { act { UsbCoreService.open(context, device.deviceName) } },
                                        enabled = !busy
                                    ) {
                                        Text("Open session")
                                    }
                                } else {
                                    Text(
                                        "Session ${session.sessionId} open",
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier
                                            .weight(1f)
                                            .align(Alignment.CenterVertically)
                                    )
                                    TextButton(
                                        onClick = { act { UsbCoreService.close(session.sessionId) } },
                                        enabled = !busy
                                    ) {
                                        Text("Close")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
            Text("Active sessions (agent-driven)", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            if (sessions.isEmpty()) {
                Text(
                    "No open USB sessions. The agent opens them via usb_open; " +
                        "you can open one above.",
                    style = MaterialTheme.typography.bodySmall
                )
            } else {
                sessions.forEach { session ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                "${session.sessionId} · %04x:%04x".format(
                                    session.vendorId, session.productId
                                ),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                "Claimed interfaces: ${session.claimedInterfaces.joinToString()} · " +
                                    "reader: ${if (session.readerRunning) "running on ep ${session.readerEndpoint}" else "stopped"}",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                "RX ${session.rxTotalBytes} B (buffered ${session.rxBufferedBytes}) · " +
                                    "TX ${session.txTotalBytes} B · dropped ${session.droppedBytes} B",
                                style = MaterialTheme.typography.bodySmall
                            )
                            session.lastError?.let { error ->
                                Text(
                                    "Last error: $error",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            Row {
                                if (session.readerRunning) {
                                    TextButton(
                                        onClick = {
                                            act { UsbCoreService.sessionStop(session.sessionId) }
                                        },
                                        enabled = !busy
                                    ) {
                                        Text("Stop reader")
                                    }
                                }
                                TextButton(
                                    onClick = { act { UsbCoreService.close(session.sessionId) } },
                                    enabled = !busy
                                ) {
                                    Text("Close session")
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
            Text("Audit log (external environment)", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    if (auditLines.isEmpty()) {
                        Text(
                            "No external-environment calls recorded yet.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        auditLines.forEach { line ->
                            Text(
                                line,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        }
    }
}

private const val AUDIT_VISIBLE_LINES = 50
