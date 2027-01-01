package com.yugahashimoto.andcode.feature.externalenv

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import com.almushrea.selfdev.env.EnvExecutor
import com.almushrea.selfdev.env.envOptional
import com.almushrea.selfdev.env.envRequired
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.str
import com.almushrea.selfdev.workspace.DevWorkspace
import com.yugahashimoto.andcode.feature.usb.UsbCoreService
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.security.PublicKey
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.TimeUnit
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.transport.verification.PromiscuousVerifier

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
 * - USB support is enumeration/metadata (UsbManager), not device control:
 *   arbitrary device protocols need per-device permission grants and drivers
 *   this app does not ship (serial/Arduino/ESP32 stacks would be extra deps).
 * - SSH host keys are not verified unless `expectedFingerprint` is supplied
 *   (RSA SHA256 OpenSSH fingerprint; the actual fingerprint is always returned).
 * - Termux RUN_COMMAND is fire-and-forget; results stay inside Termux.
 */
class AndroidEnvExecutor(context: Context) : EnvExecutor {

    private val appContext = context.applicationContext
    private val guestWorkspaceDir = File(appContext.filesDir, "runtime/workspace")
    private val guestWorkspace = DevWorkspace(guestWorkspaceDir)
    private val adbBridge by lazy { AdbBridge(appContext) }
    private val networkTools by lazy { NetworkTools(appContext) }

    override fun execute(tool: String, args: Map<String, JsonValue>): JsonValue {
        return when (tool) {
            "adb_devices" -> adbBridge.devices()
            "adb_connect" -> adbBridge.connect(
                envRequired(args, "host"),
                envInt(args, "port", DEFAULT_ADB_PORT)
            )
            "adb_pair" -> adbBridge.pair(
                envRequired(args, "host"),
                envInt(args, "port", DEFAULT_PAIRING_PORT),
                envRequired(args, "code")
            )
            "adb_disconnect" -> adbBridge.disconnect(envRequired(args, "endpoint"))
            "adb_shell" -> adbBridge.shell(
                envRequired(args, "endpoint"),
                envRequired(args, "command")
            )
            "adb_push" -> adbBridge.push(
                envRequired(args, "endpoint"),
                guestFile(envRequired(args, "localPath")),
                envRequired(args, "remotePath")
            )
            "adb_pull" -> adbBridge.pull(
                envRequired(args, "endpoint"),
                envRequired(args, "remotePath"),
                guestFile(envRequired(args, "localPath"))
            )
            "adb_install" -> adbBridge.install(
                envRequired(args, "endpoint"),
                guestFile(envRequired(args, "localPath"))
            )
            "adb_input" -> adbBridge.input(envRequired(args, "endpoint"), buildInputCommand(args))
            "usb_devices" -> UsbCoreService.discover(appContext)
            "usb_inspect" -> UsbCoreService.inspect(appContext, envRequired(args, "selector"))
            "usb_capabilities" -> UsbCoreService.capabilities(appContext, envRequired(args, "selector"))
            "usb_request_permission" -> UsbCoreService.requestPermission(
                appContext, envRequired(args, "selector"), envInt(args, "timeoutMs", 120000).toLong()
            )
            "usb_open" -> UsbCoreService.open(appContext, envRequired(args, "selector"))
            "usb_close" -> UsbCoreService.close(envRequired(args, "sessionId"))
            "usb_claim_interface" -> UsbCoreService.claimInterface(
                envRequired(args, "sessionId"),
                envIntRequired(args, "interfaceId"),
                (args["force"] as? JsonBool)?.value ?: false
            )
            "usb_release_interface" -> UsbCoreService.releaseInterface(
                envRequired(args, "sessionId"), envIntRequired(args, "interfaceId")
            )
            "usb_control_transfer" -> UsbCoreService.controlTransfer(
                envRequired(args, "sessionId"),
                envIntRequired(args, "requestType"),
                envIntRequired(args, "request"),
                envInt(args, "value", 0),
                envInt(args, "index", 0),
                args.str("dataHex"),
                envInt(args, "length", 0),
                envInt(args, "timeoutMs", 5000)
            )
            "usb_bulk_read" -> UsbCoreService.bulkRead(
                envRequired(args, "sessionId"),
                envIntRequired(args, "endpoint"),
                envIntRequired(args, "length"),
                envInt(args, "timeoutMs", 5000)
            )
            "usb_bulk_write" -> UsbCoreService.bulkWrite(
                envRequired(args, "sessionId"),
                envIntRequired(args, "endpoint"),
                envRequired(args, "dataHex"),
                envInt(args, "timeoutMs", 5000)
            )
            "usb_session_start" -> UsbCoreService.sessionStart(
                envRequired(args, "sessionId"), envIntRequired(args, "endpoint")
            )
            "usb_session_read" -> UsbCoreService.sessionRead(
                envRequired(args, "sessionId"), envInt(args, "maxBytes", Int.MAX_VALUE)
            )
            "usb_session_write" -> UsbCoreService.sessionWrite(
                envRequired(args, "sessionId"),
                envIntRequired(args, "endpoint"),
                envRequired(args, "dataHex"),
                envInt(args, "timeoutMs", 5000)
            )
            "usb_session_stop" -> UsbCoreService.sessionStop(envRequired(args, "sessionId"))
            "usb_status" -> UsbCoreService.status(appContext)
            "network_scan" -> networkTools.scan()
            "port_scan" -> networkTools.portScan(
                envRequired(args, "host"),
                envOptional(args, "ports")
            )
            "ping" -> networkTools.ping(envRequired(args, "host"))
            "bluetooth_devices" -> networkTools.bluetoothDevices()
            "wake_on_lan" -> networkTools.wakeOnLan(envRequired(args, "mac"))
            "ssh_exec" -> sshExec(args)
            "termux_status" -> termuxStatus()
            "termux_run_command" -> termuxRunCommand(args)
            else -> throw IllegalArgumentException("unknown tool: $tool")
        }
    }

    private fun envInt(args: Map<String, JsonValue>, key: String, default: Int): Int =
        (args[key] as? JsonNumber)?.toLongOrNull()?.toInt() ?: default

    private fun envIntRequired(args: Map<String, JsonValue>, key: String): Int =
        (args[key] as? JsonNumber)?.toLongOrNull()?.toInt()
            ?: throw IllegalArgumentException("$key is required")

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
            "swipe" -> "input swipe ${intArg("x")} ${intArg("y")} ${intArg("x2")} ${intArg("y2")} " +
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
        if (password == null && keyPath == null) {
            throw IllegalArgumentException("ssh_exec needs either password or keyPath")
        }
        val client = SSHClient()
        var actualFingerprint: String? = null
        client.addHostKeyVerifier(
            object : HostKeyVerifier {
                override fun findExistingAlgorithms(hostname: String, port: Int): List<String> =
                    emptyList()

                override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
                    actualFingerprint = rsaSha256Fingerprint(key)
                    if (expectedFingerprint == null) return true
                    val actual = actualFingerprint ?: return false
                    return normalizeFingerprint(actual) == normalizeFingerprint(expectedFingerprint)
                }
            }
        )
        try {
            client.connect(host, port)
            if (keyPath != null) {
                val keyFile = guestFile(keyPath)
                if (!keyFile.isFile) {
                    throw IllegalArgumentException("ssh key file not found in workspace: $keyPath")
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
                        "exitStatus" to (exitStatus?.let { JsonNumber(it.toString()) }
                            ?: com.almushrea.selfdev.json.JsonNull),
                        "hostKeyFingerprint" to JsonString(actualFingerprint ?: ""),
                        "hostKeyVerified" to JsonBool(expectedFingerprint != null)
                    )
                )
            } finally {
                session.close()
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: TransportException) {
            throw IllegalArgumentException("ssh failed: ${e.message}")
        } finally {
            runCatching { client.disconnect() }
        }
    }

    private fun readBounded(input: InputStream, timeoutSeconds: Long): String {
        val buffer = ByteArrayOutputStream()
        val reader = Thread {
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

    /** OpenSSH-style SHA256 fingerprint (base64, unpadded) for RSA host keys, else null. */
    private fun rsaSha256Fingerprint(key: PublicKey): String? {
        if (key !is RSAPublicKey) return null
        val out = ByteArrayOutputStream()
        fun writeString(value: ByteArray) {
            out.write((value.size ushr 24) and 0xFF)
            out.write((value.size ushr 16) and 0xFF)
            out.write((value.size ushr 8) and 0xFF)
            out.write(value.size and 0xFF)
            out.write(value)
        }
        writeString("ssh-rsa".toByteArray(Charsets.US_ASCII))
        writeString(key.publicExponent.toByteArray())
        writeString(key.modulus.toByteArray())
        val digest = MessageDigest.getInstance("SHA-256").digest(out.toByteArray())
        return Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    private fun normalizeFingerprint(value: String): String =
        value.trim().removePrefix("SHA256:").trimEnd('=')

    private fun termuxStatus(): JsonValue {
        fun versionOf(pkg: String): String? = runCatching {
            appContext.packageManager.getPackageInfo(pkg, 0).versionName
        }.getOrNull()
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "termuxInstalled" to JsonBool(versionOf("com.termux") != null),
                "termuxVersion" to JsonString(versionOf("com.termux") ?: ""),
                "termuxApiInstalled" to JsonBool(versionOf("com.termux.api") != null),
                "termuxApiVersion" to JsonString(versionOf("com.termux.api") ?: "")
            )
        )
    }

    private fun termuxRunCommand(args: Map<String, JsonValue>): JsonValue {
        val command = envRequired(args, "command")
        val workingDir = args.str("workingDir")
        val intent = Intent().apply {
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
                "could not dispatch to Termux (installed? initialized?): ${e.message}"
            )
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "dispatched" to JsonBool(true),
                "command" to JsonString(command)
            )
        )
    }

    @Suppress("unused")
    private fun hasPackage(pkg: String): Boolean = runCatching {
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
