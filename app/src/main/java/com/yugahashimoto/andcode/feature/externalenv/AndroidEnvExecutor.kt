package com.yugahashimoto.andcode.feature.externalenv

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import com.almushrea.selfdev.env.EnvExecutor
import com.almushrea.selfdev.env.HostKeyDecision
import com.almushrea.selfdev.env.KnownSshHosts
import com.almushrea.selfdev.env.SshFingerprints
import com.almushrea.selfdev.env.UsbDriverRegistry
import com.almushrea.selfdev.env.UsbIdInfo
import com.almushrea.selfdev.env.envOptional
import com.almushrea.selfdev.env.envRequired
import com.almushrea.selfdev.env.usbHexDecode
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.str
import com.almushrea.selfdev.nativestack.NativeStacks
import com.almushrea.selfdev.wifi.WifiBackends
import com.almushrea.selfdev.workspace.DevWorkspace
import com.yugahashimoto.andcode.feature.usb.FlipperManager
import com.yugahashimoto.andcode.feature.usb.HidManager
import com.yugahashimoto.andcode.feature.usb.MtpClient
import com.yugahashimoto.andcode.feature.usb.SerialPortManager
import com.yugahashimoto.andcode.feature.usb.UsbCoreService
import com.yugahashimoto.andcode.feature.usb.UsbDriverManager
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.PublicKey
import java.util.concurrent.TimeUnit

/**
 * Android implementation of every external-environment tool. Policy (master and
 * capability switches, audit) lives in the core [com.almushrea.selfdev.env.EnvRouter];
 * this class only executes, autonomously, once the user has enabled the capability. Filesystem paths in tool arguments are guest-workspace
 * relative (e.g. "build/app.apk" means /workspace/build/app.apk) and are resolved
 * through [DevWorkspace] so they can never escape the guest workspace.
 *
 * Honest v1 limits, also documented for the agent:
 * - ADB transport is network-only (Wireless Debugging / adbd TCP). USB-ADB
 *   transport to another phone is not wired up.
 * - USB device control runs through the central UsbCoreService (discovery,
 *   permission, sessions, raw transfers) plus protocol drivers: USB serial
 *   (usb-serial-for-android: CDC-ACM/FTDI/CP210x/CH34x), HID reports, and an
 *   MTP read subset. RTL-SDR/HackRF/UVC need native stacks this build does
 *   not ship and are identification-only; external Wi-Fi adapters are visible
 *   but uncontrollable on stock Android (see wifi_backend_status).
 * - SSH host keys use trust-on-first-use (Phase 2.2): the first connection
 *   to a host:port is accepted and its SHA256 fingerprint (OpenSSH format)
 *   persisted in app-private storage (`filesDir/external-env/known_hosts.txt`,
 *   outside the guest workspace); later connections must present the same
 *   key or are refused. `expectedFingerprint` pins a key explicitly and
 *   takes precedence over the store. The actual fingerprint and the
 *   decision are always returned.
 * - Plain termux_run_command is fire-and-forget; termux_job_* tools return
 *   results via files in the job directory (Termux needs storage access).
 *
 * This class is the single dispatch facade for all 70 external-env tools;
 * splitting by tool group already happened (the dispatch* functions), so the
 * remaining size is the catalog itself, not tangled logic. LargeClass is
 * therefore acknowledged here instead of a baseline entry.
 */
@Suppress("LargeClass")
class AndroidEnvExecutor(context: Context) : EnvExecutor {
    private val appContext = context.applicationContext
    private val guestWorkspaceDir = File(appContext.filesDir, "runtime/workspace")
    private val guestWorkspace = DevWorkspace(guestWorkspaceDir)
    private val adbBridge by lazy { AdbBridge(appContext) }
    private val networkTools by lazy { NetworkTools(appContext) }
    private val termuxJobs by lazy { TermuxJobManager(appContext) }

    /** App-private known-hosts store (outside the guest workspace; Phase 2.2). */
    private val knownHostsFile: File =
        File(File(appContext.filesDir, "external-env"), "known_hosts.txt")

    @Synchronized
    private fun loadKnownHosts(): MutableMap<String, String> =
        if (knownHostsFile.isFile) {
            runCatching { KnownSshHosts.parse(knownHostsFile.readText()) }
                .getOrDefault(mutableMapOf())
        } else {
            mutableMapOf()
        }

    @Synchronized
    private fun persistKnownHosts(store: Map<String, String>) {
        runCatching {
            knownHostsFile.parentFile?.mkdirs()
            knownHostsFile.writeText(KnownSshHosts.format(store))
        }
    }

    override fun execute(
        tool: String,
        args: Map<String, JsonValue>,
    ): JsonValue =
        dispatchAdb(tool, args)
            ?: dispatchUsbCore(tool, args)
            ?: dispatchUsbIo(tool, args)
            ?: dispatchSerialHid(tool, args)
            ?: dispatchMtpFlipper(tool, args)
            ?: dispatchNetworkMisc(tool, args)
            ?: dispatchTermux(tool, args)
            ?: throw IllegalArgumentException("unknown tool: $tool")

    /** adb_* tools (AdbBridge). Returns null when [tool] is not in this group. */
    private fun dispatchAdb(
        tool: String,
        args: Map<String, JsonValue>,
    ): JsonValue? =
        when (tool) {
            "adb_devices" -> adbBridge.devices()
            "adb_connect" ->
                adbBridge.connect(
                    envRequired(args, "host"),
                    envInt(args, "port", DEFAULT_ADB_PORT),
                )
            "adb_pair" ->
                adbBridge.pair(
                    envRequired(args, "host"),
                    envInt(args, "port", DEFAULT_PAIRING_PORT),
                    envRequired(args, "code"),
                )
            "adb_disconnect" -> adbBridge.disconnect(envRequired(args, "endpoint"))
            "adb_shell" ->
                adbBridge.shell(
                    envRequired(args, "endpoint"),
                    envRequired(args, "command"),
                )
            "adb_push" ->
                adbBridge.push(
                    envRequired(args, "endpoint"),
                    guestFile(envRequired(args, "localPath")),
                    envRequired(args, "remotePath"),
                )
            "adb_pull" ->
                adbBridge.pull(
                    envRequired(args, "endpoint"),
                    envRequired(args, "remotePath"),
                    guestFile(envRequired(args, "localPath")),
                )
            "adb_install" ->
                adbBridge.install(
                    envRequired(args, "endpoint"),
                    guestFile(envRequired(args, "localPath")),
                )
            "adb_input" -> adbBridge.input(envRequired(args, "endpoint"), buildInputCommand(args))
            else -> null
        }

    /** usb_* core-session tools (UsbCoreService). Returns null when [tool] is not in this group. */
    private fun dispatchUsbCore(
        tool: String,
        args: Map<String, JsonValue>,
    ): JsonValue? =
        when (tool) {
            "usb_devices" -> UsbCoreService.discover(appContext)
            "usb_inspect" -> UsbCoreService.inspect(appContext, envRequired(args, "selector"))
            "usb_capabilities" -> UsbCoreService.capabilities(appContext, envRequired(args, "selector"))
            "usb_request_permission" ->
                UsbCoreService.requestPermission(
                    appContext,
                    envRequired(args, "selector"),
                    envInt(args, "timeoutMs", 120000).toLong(),
                )
            "usb_open" -> UsbCoreService.open(appContext, envRequired(args, "selector"))
            "usb_close" -> UsbCoreService.close(envRequired(args, "sessionId"))
            "usb_claim_interface" ->
                UsbCoreService.claimInterface(
                    envRequired(args, "sessionId"),
                    envIntRequired(args, "interfaceId"),
                    (args["force"] as? JsonBool)?.value ?: false,
                )
            "usb_release_interface" ->
                UsbCoreService.releaseInterface(
                    envRequired(args, "sessionId"),
                    envIntRequired(args, "interfaceId"),
                )
            "usb_control_transfer" ->
                UsbCoreService.controlTransfer(
                    envRequired(args, "sessionId"),
                    envIntRequired(args, "requestType"),
                    envIntRequired(args, "request"),
                    envInt(args, "value", 0),
                    envInt(args, "index", 0),
                    args.str("dataHex"),
                    envInt(args, "length", 0),
                    envInt(args, "timeoutMs", 5000),
                )
            else -> null
        }

    /** usb bulk/session transfer tools. Returns null when [tool] is not in this group. */
    private fun dispatchUsbIo(
        tool: String,
        args: Map<String, JsonValue>,
    ): JsonValue? =
        when (tool) {
            "usb_bulk_read" ->
                UsbCoreService.bulkRead(
                    envRequired(args, "sessionId"),
                    envIntRequired(args, "endpoint"),
                    envIntRequired(args, "length"),
                    envInt(args, "timeoutMs", 5000),
                )
            "usb_bulk_write" ->
                UsbCoreService.bulkWrite(
                    envRequired(args, "sessionId"),
                    envIntRequired(args, "endpoint"),
                    envRequired(args, "dataHex"),
                    envInt(args, "timeoutMs", 5000),
                )
            "usb_session_start" ->
                UsbCoreService.sessionStart(
                    envRequired(args, "sessionId"),
                    envIntRequired(args, "endpoint"),
                )
            "usb_session_read" ->
                UsbCoreService.sessionRead(
                    envRequired(args, "sessionId"),
                    envInt(args, "maxBytes", Int.MAX_VALUE),
                )
            "usb_session_write" ->
                UsbCoreService.sessionWrite(
                    envRequired(args, "sessionId"),
                    envIntRequired(args, "endpoint"),
                    envRequired(args, "dataHex"),
                    envInt(args, "timeoutMs", 5000),
                )
            "usb_session_stop" -> UsbCoreService.sessionStop(envRequired(args, "sessionId"))
            "usb_status" -> UsbCoreService.status(appContext)
            "usb_interrupt_read" ->
                UsbCoreService.interruptRead(
                    envRequired(args, "sessionId"),
                    envIntRequired(args, "endpoint"),
                    envInt(args, "maxBytes", 64),
                    envInt(args, "timeoutMs", 5000),
                )
            else -> null
        }

    /** serial_* and hid_* protocol-driver tools. Returns null when [tool] is not in this group. */
    private fun dispatchSerialHid(
        tool: String,
        args: Map<String, JsonValue>,
    ): JsonValue? =
        when (tool) {
            "serial_ports" -> SerialPortManager.listPorts(appContext)
            "serial_open" ->
                UsbDriverManager.attachSerial(
                    envRequired(args, "sessionId"),
                    args,
                )
            "serial_configure" ->
                SerialPortManager.configure(
                    envRequired(args, "sessionId"),
                    args,
                )
            "serial_read" ->
                SerialPortManager.read(
                    envRequired(args, "sessionId"),
                    envInt(args, "maxBytes", 4096),
                    envInt(args, "timeoutMs", 1000),
                )
            "serial_write" ->
                SerialPortManager.write(
                    envRequired(args, "sessionId"),
                    usbHexDecode(envRequired(args, "dataHex")),
                    envInt(args, "timeoutMs", 5000),
                )
            "serial_close" -> UsbDriverManager.detach(envRequired(args, "sessionId"))
            "hid_inspect" ->
                HidManager.inspect(
                    envRequired(args, "sessionId"),
                    envIntRequired(args, "interfaceId"),
                )
            "hid_read" ->
                HidManager.read(
                    envRequired(args, "sessionId"),
                    envIntRequired(args, "interfaceId"),
                    envInt(args, "timeoutMs", 5000),
                )
            "hid_write" ->
                HidManager.write(
                    envRequired(args, "sessionId"),
                    envIntRequired(args, "interfaceId"),
                    usbHexDecode(envRequired(args, "dataHex")),
                    envInt(args, "timeoutMs", 5000),
                )
            "hid_get_report" ->
                HidManager.getReport(
                    envRequired(args, "sessionId"),
                    envIntRequired(args, "interfaceId"),
                    envInt(args, "reportType", 3),
                    envInt(args, "reportId", 0),
                    envIntRequired(args, "length"),
                    envInt(args, "timeoutMs", 5000),
                )
            "hid_set_report" ->
                HidManager.setReport(
                    envRequired(args, "sessionId"),
                    envIntRequired(args, "interfaceId"),
                    envIntRequired(args, "reportType"),
                    envInt(args, "reportId", 0),
                    usbHexDecode(envRequired(args, "dataHex")),
                    envInt(args, "timeoutMs", 5000),
                )
            else -> null
        }

    /** mtp_* and flipper_* protocol-driver tools. Returns null when [tool] is not in this group. */
    private fun dispatchMtpFlipper(
        tool: String,
        args: Map<String, JsonValue>,
    ): JsonValue? =
        when (tool) {
            "mtp_open" -> mtpOpenManaged(envRequired(args, "selector"))
            "mtp_storage" -> MtpClient.storage(envRequired(args, "sessionId"))
            "mtp_list" ->
                MtpClient.listObjects(
                    envRequired(args, "sessionId"),
                    envLongRequired(args, "storageId"),
                )
            "mtp_pull" ->
                MtpClient.pullObject(
                    envRequired(args, "sessionId"),
                    envLongRequired(args, "handle"),
                    guestFile(envRequired(args, "localPath")).absolutePath,
                )
            "mtp_info" ->
                MtpClient.info(
                    envRequired(args, "sessionId"),
                    envLongRequired(args, "handle"),
                )
            "mtp_push" ->
                MtpClient.pushObject(
                    envRequired(args, "sessionId"),
                    envLongRequired(args, "storageId"),
                    guestFile(envRequired(args, "localPath")),
                    args.str("deviceName"),
                    envLong(args, "parentHandle", 0),
                    envInt(args, "format", 0x3000),
                )
            "mtp_close" -> mtpCloseManaged(envRequired(args, "sessionId"))
            "flipper_ping" ->
                FlipperManager.ping(
                    envRequired(args, "sessionId"),
                    args.str("dataHex"),
                    envInt(args, "timeoutMs", 5000).toLong(),
                )
            "flipper_device_info" ->
                FlipperManager.deviceInfo(
                    envRequired(args, "sessionId"),
                    envInt(args, "timeoutMs", 10000).toLong(),
                )
            "flipper_protobuf_version" ->
                FlipperManager.protobufVersion(
                    envRequired(args, "sessionId"),
                    envInt(args, "timeoutMs", 5000).toLong(),
                )
            "flipper_storage_info" ->
                FlipperManager.storageInfo(
                    envRequired(args, "sessionId"),
                    args.str("path") ?: "/ext",
                    envInt(args, "timeoutMs", 5000).toLong(),
                )
            "flipper_storage_list" ->
                FlipperManager.storageList(
                    envRequired(args, "sessionId"),
                    args.str("path") ?: "/ext",
                    envInt(args, "timeoutMs", 10000).toLong(),
                )
            "flipper_storage_stat" ->
                FlipperManager.storageStat(
                    envRequired(args, "sessionId"),
                    envRequired(args, "path"),
                    envInt(args, "timeoutMs", 5000).toLong(),
                )
            "flipper_storage_read" ->
                FlipperManager.storageRead(
                    envRequired(args, "sessionId"),
                    envRequired(args, "path"),
                    guestFile(envRequired(args, "localPath")).absolutePath,
                    envInt(args, "timeoutMs", 30000).toLong(),
                )
            else -> null
        }

    /** Driver-framework, Wi-Fi/network, bluetooth and ssh_exec tools. Returns null when [tool] is not in this group. */
    private fun dispatchNetworkMisc(
        tool: String,
        args: Map<String, JsonValue>,
    ): JsonValue? =
        when (tool) {
            "driver_status" ->
                UsbCoreService.driverStatus(
                    appContext,
                    envRequired(args, "selector"),
                )
            "driver_attach" ->
                UsbDriverManager.attach(
                    envRequired(args, "sessionId"),
                    args.str("driverId"),
                    args,
                )
            "driver_detach" -> UsbDriverManager.detach(envRequired(args, "sessionId"))
            "native_stack_status" -> nativeStackStatus()
            "wifi_backend_status" -> wifiBackendStatus()
            "wifi_interfaces" -> wifiInterfaces()
            "network_scan" -> networkTools.scan()
            "port_scan" ->
                networkTools.portScan(
                    envRequired(args, "host"),
                    envOptional(args, "ports"),
                )
            "ping" -> networkTools.ping(envRequired(args, "host"))
            "bluetooth_devices" -> networkTools.bluetoothDevices()
            "wake_on_lan" -> networkTools.wakeOnLan(envRequired(args, "mac"))
            "ssh_exec" -> sshExec(args)
            else -> null
        }

    /** termux_* tools. Returns null when [tool] is not in this group. */
    private fun dispatchTermux(
        tool: String,
        args: Map<String, JsonValue>,
    ): JsonValue? =
        when (tool) {
            "termux_status" -> termuxStatus()
            "termux_run_command" -> termuxRunCommand(args)
            "termux_job_start" ->
                termuxJobs.start(
                    envRequired(args, "command"),
                    envInt(args, "timeoutMs", 120000),
                )
            "termux_job_poll" -> termuxJobs.poll(envRequired(args, "jobId"))
            "termux_job_cancel" -> termuxJobs.cancel(envRequired(args, "jobId"))
            "termux_job_cleanup" -> termuxJobs.cleanup(envRequired(args, "jobId"))
            "termux_available_tools" -> termuxJobs.probeAvailableTools()
            else -> null
        }

    /** mtp_open through the driver framework (single-driver-per-session). */
    private fun mtpOpenManaged(selector: String): JsonValue {
        val session = UsbCoreService.openSessionBySelector(appContext, selector)
        UsbDriverManager.attachMtp(session.id)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(session.id),
                "deviceName" to JsonString(session.deviceName),
                "driverId" to JsonString("mtp"),
                "state" to JsonString("ATTACHED"),
            ),
        )
    }

    /** mtp_close: detach driver (CloseSession), then close the core session. */
    private fun mtpCloseManaged(sessionId: String): JsonValue {
        val wasOpen = MtpClient.isOpen(sessionId)
        UsbDriverManager.detach(sessionId)
        if (wasOpen) UsbCoreService.close(sessionId)
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "sessionId" to JsonString(sessionId),
                "wasOpen" to JsonBool(wasOpen),
            ),
        )
    }

    private fun nativeStackStatus(): JsonValue {
        val stacks =
            NativeStacks.specs.map { spec ->
                JsonObject(
                    linkedMapOf<String, JsonValue>(
                        "id" to JsonString(spec.id),
                        "displayName" to JsonString(spec.displayName),
                        "status" to JsonString(spec.status.name),
                        "library" to JsonString(spec.library),
                        "license" to JsonString(spec.license),
                        "blockers" to JsonArray(spec.blockers.map { JsonString(it) }),
                        "kotlinBoundary" to JsonString(spec.kotlinBoundary),
                        "capabilities" to
                            JsonArray(
                                spec.capabilities.map { JsonString(it.name) },
                            ),
                        "receiveCapable" to JsonBool(spec.receiveCapable),
                        "transmitCapable" to JsonBool(spec.transmitCapable),
                        "transmitPolicy" to
                            JsonString(
                                if (spec.transmitCapable) {
                                    "TX disabled by default; requires explicit authorization"
                                } else {
                                    "receive-only device"
                                },
                            ),
                    ),
                )
            }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "stacks" to JsonArray(stacks),
                "note" to
                    JsonString(
                        "Design contract only: no native library is loaded in this build.",
                    ),
            ),
        )
    }

    private fun wifiBackendStatus(): JsonValue {
        val backend = WifiBackends.stockStatus()
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "backend" to JsonString(backend.kind.name.lowercase()),
                "operational" to JsonBool(backend.operational),
                "summary" to JsonString(backend.summary),
                "operations" to
                    JsonObject(
                        backend.operations.entries.associate { (name, note) ->
                            name to JsonString(note)
                        },
                    ),
                "missing" to JsonArray(backend.missing.map { JsonString(it) }),
            ),
        )
    }

    private fun wifiInterfaces(): JsonValue {
        val manager =
            appContext.getSystemService(Context.USB_SERVICE) as? UsbManager
                ?: throw IllegalArgumentException("UsbManager unavailable on this device")
        val adapters =
            manager.deviceList.values.mapNotNull { device ->
                val profile =
                    UsbDriverRegistry.match(
                        UsbIdInfo(
                            vendorId = device.vendorId,
                            productId = device.productId,
                            deviceClass = device.deviceClass,
                            deviceSubclass = device.deviceSubclass,
                            deviceProtocol = device.deviceProtocol,
                            manufacturerName = device.manufacturerName ?: "",
                            productName = device.productName ?: "",
                        ),
                    )
                if (profile.id != "wireless-adapter") return@mapNotNull null
                JsonObject(
                    linkedMapOf<String, JsonValue>(
                        "deviceName" to JsonString(device.deviceName ?: ""),
                        "vendorId" to JsonNumber(device.vendorId.toString()),
                        "productId" to JsonNumber(device.productId.toString()),
                        "productName" to JsonString(device.productName ?: ""),
                        "profile" to JsonString(profile.id),
                    ),
                )
            }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "count" to JsonNumber(adapters.size.toString()),
                "adapters" to JsonArray(adapters),
                "backend" to wifiBackendStatus(),
            ),
        )
    }

    private fun guestFile(guestPath: String): File =
        try {
            guestWorkspace.resolveInside(guestPath)
        } catch (e: Exception) {
            throw IllegalArgumentException("invalid workspace path '$guestPath': ${e.message}")
        }

    private fun buildInputCommand(args: Map<String, JsonValue>): String {
        val endpoint = envRequired(args, "endpoint")
        val type = envRequired(args, "type")

        fun intArg(key: String): Int =
            (args[key] as? JsonNumber)?.toLongOrNull()?.toInt()
                ?: throw IllegalArgumentException("$key is required for input type=$type")
        return when (type) {
            "tap" -> "input tap ${intArg("x")} ${intArg("y")}"
            "swipe" ->
                "input swipe ${intArg("x")} ${intArg("y")} ${intArg("x2")} ${intArg("y2")} " +
                    "${envInt(args, "durationMs", 300)}"
            "text" -> {
                val text = envRequired(args, "text").replace("'", "'\\''")
                "input text '$text'"
            }
            "keyevent" -> "input keyevent ${intArg("keycode")}"
            else -> throw IllegalArgumentException("unknown input type: $type (endpoint=$endpoint)")
        }
    }

    private fun sshExec(args: Map<String, JsonValue>): JsonValue {
        val host = envRequired(args, "host")
        val port = envInt(args, "port", 22)
        val user = envRequired(args, "user")
        val command = envRequired(args, "command")
        val password = args.str("password")?.takeIf { it.isNotBlank() }
        val keyPath = args.str("keyPath")?.takeIf { it.isNotBlank() }
        val expectedFingerprint = args.str("expectedFingerprint")?.takeIf { it.isNotBlank() }
        require(password != null || keyPath != null) {
            "ssh_exec needs either password or keyPath"
        }
        val client = SSHClient()
        var actualFingerprint: String? = null
        var hostKeyDecision: HostKeyDecision? = null
        client.addHostKeyVerifier(
            object : HostKeyVerifier {
                override fun findExistingAlgorithms(
                    hostname: String,
                    port: Int,
                ): List<String> = emptyList()

                override fun verify(
                    hostname: String,
                    port: Int,
                    key: PublicKey,
                ): Boolean {
                    // Phase 2.2 (F13): never silently accept an unknown key.
                    // FIRST_USE pins + persists (TOFU); a changed key is
                    // refused unless it matches an explicit pin.
                    val actual = SshFingerprints.fingerprint(key)
                    actualFingerprint = actual
                    val store = loadKnownHosts()
                    val decision =
                        KnownSshHosts.decide(
                            store,
                            hostname,
                            port,
                            actual,
                            expectedFingerprint,
                        )
                    hostKeyDecision = decision
                    return when (decision) {
                        HostKeyDecision.PINNED_MATCH,
                        HostKeyDecision.KNOWN_MATCH,
                        -> true
                        HostKeyDecision.PINNED_MISMATCH,
                        HostKeyDecision.KNOWN_MISMATCH,
                        -> false
                        HostKeyDecision.FIRST_USE -> {
                            KnownSshHosts.recordAccepted(store, hostname, port, actual)
                            persistKnownHosts(store)
                            true
                        }
                    }
                }
            },
        )
        try {
            client.connect(host, port)
            if (keyPath != null) {
                val keyFile = guestFile(keyPath)
                require(keyFile.isFile) {
                    "ssh key file not found in workspace: $keyPath"
                }
                client.authPublickey(user, client.loadKeys(keyFile.absolutePath))
            } else {
                client.authPassword(user, password ?: "")
            }
            val session = client.startSession()
            try {
                val cmd = session.exec(command)
                val stdout = readBounded(cmd.inputStream, SSH_READ_TIMEOUT_SECONDS)
                val stderr = readBounded(cmd.errorStream, SSH_READ_TIMEOUT_SECONDS)
                val exitStatus = runCatching { cmd.exitStatus }.getOrNull()
                return JsonObject(
                    linkedMapOf<String, JsonValue>(
                        "host" to JsonString(host),
                        "stdout" to JsonString(stdout.take(SSH_OUTPUT_CAP)),
                        "stderr" to JsonString(stderr.take(SSH_OUTPUT_CAP)),
                        "exitStatus" to (
                            exitStatus?.let { JsonNumber(it.toString()) }
                                ?: com.almushrea.selfdev.json.JsonNull
                        ),
                        "hostKeyFingerprint" to JsonString(actualFingerprint ?: ""),
                        "hostKeyDecision" to JsonString(hostKeyDecision?.name ?: ""),
                        "hostKeyVerified" to
                            JsonBool(
                                hostKeyDecision == HostKeyDecision.PINNED_MATCH ||
                                    hostKeyDecision == HostKeyDecision.KNOWN_MATCH ||
                                    hostKeyDecision == HostKeyDecision.FIRST_USE,
                            ),
                        "hostKeyPinned" to JsonBool(expectedFingerprint != null),
                    ),
                )
            } finally {
                session.close()
            }
        } catch (e: TransportException) {
            throw IllegalArgumentException("ssh failed: ${e.message}")
        } finally {
            runCatching { client.disconnect() }
        }
    }

    private fun termuxStatus(): JsonValue {
        fun versionOf(pkg: String): String? =
            runCatching {
                appContext.packageManager.getPackageInfo(pkg, 0).versionName
            }.getOrNull()
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "termuxInstalled" to JsonBool(versionOf("com.termux") != null),
                "termuxVersion" to JsonString(versionOf("com.termux") ?: ""),
                "termuxApiInstalled" to JsonBool(versionOf("com.termux.api") != null),
                "termuxApiVersion" to JsonString(versionOf("com.termux.api") ?: ""),
            ),
        )
    }

    private fun termuxRunCommand(args: Map<String, JsonValue>): JsonValue {
        val command = envRequired(args, "command")
        val workingDir = args.str("workingDir")
        val intent =
            Intent().apply {
                component = ComponentName("com.termux", "com.termux.app.RunCommandService")
                action = "com.termux.RUN_COMMAND"
                putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
                putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-c", command))
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                if (!workingDir.isNullOrBlank()) {
                    putExtra("com.termux.RUN_COMMAND_WORKDIR", workingDir)
                }
            }
        try {
            appContext.startService(intent)
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "could not dispatch to Termux (installed? initialized?): ${e.message}",
            )
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "dispatched" to JsonBool(true),
                "command" to JsonString(command),
            ),
        )
    }

    @Suppress("unused")
    private fun hasPackage(pkg: String): Boolean =
        runCatching {
            appContext.packageManager.getPackageInfo(pkg, 0)
            true
        }.getOrDefault(false)

    private companion object {
        const val DEFAULT_ADB_PORT = 5555
        const val DEFAULT_PAIRING_PORT = 37123
        const val SSH_READ_TIMEOUT_SECONDS = 60L
        const val SSH_OUTPUT_CAP = 256 * 1024

        @Suppress("unused")
        const val PM_PERMISSION_GRANTED = PackageManager.PERMISSION_GRANTED
    }
}

private fun envInt(
    args: Map<String, JsonValue>,
    key: String,
    default: Int,
): Int = (args[key] as? JsonNumber)?.toLongOrNull()?.toInt() ?: default

private fun envIntRequired(
    args: Map<String, JsonValue>,
    key: String,
): Int =
    (args[key] as? JsonNumber)?.toLongOrNull()?.toInt()
        ?: throw IllegalArgumentException("$key is required")

private fun envLongRequired(
    args: Map<String, JsonValue>,
    key: String,
): Long =
    (args[key] as? JsonNumber)?.toLongOrNull()
        ?: throw IllegalArgumentException("$key is required")

private fun envLong(
    args: Map<String, JsonValue>,
    key: String,
    default: Long,
): Long = (args[key] as? JsonNumber)?.toLongOrNull() ?: default

private fun readBounded(
    input: InputStream,
    timeoutSeconds: Long,
): String {
    val buffer = ByteArrayOutputStream()
    val reader =
        Thread {
            try {
                val chunk = ByteArray(8192)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    synchronized(buffer) { buffer.write(chunk, 0, n) }
                }
            } catch (e: Exception) {
                // Closed by the timeout path.
            }
        }
    reader.isDaemon = true
    reader.start()
    reader.join(TimeUnit.SECONDS.toMillis(timeoutSeconds))
    if (reader.isAlive) {
        runCatching { input.close() }
        reader.join(1_000)
    }
    return synchronized(buffer) { buffer.toString(Charsets.UTF_8.name()) }
}
