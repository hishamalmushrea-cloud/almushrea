package com.yugahashimoto.andcode.feature.externalenv

import android.content.Context
import android.content.ContextWrapper
import com.almushrea.selfdev.env.ENV_TOOLS
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Minimal [Context] for JVM unit tests: [AndroidEnvExecutor] only touches it
 * during construction (applicationContext, filesDir) and through the USB
 * manager lookup, which this fake answers with null (no USB service), letting
 * tests observe routing and argument validation without a device.
 */
private class FakeContext(private val root: File) : ContextWrapper(null) {
    override fun getApplicationContext(): Context = this

    override fun getFilesDir(): File = root

    override fun getExternalFilesDir(type: String?): File? = root

    override fun getPackageName(): String = "com.yugahashimoto.andcode"
}

/**
 * Dispatch contract for [AndroidEnvExecutor.execute]: every catalog tool is
 * routed to a handler (never "unknown tool"), missing arguments name the
 * first required key, and handler failures propagate unwrapped. The tables
 * below mirror the executor's when-arms; [ENV_TOOLS] is the core catalog, so
 * a renamed/added/removed tool fails [catalogMatchesExpectedToolNames] or
 * [everyCatalogToolIsRouted] instead of silently drifting.
 */
class AndroidEnvExecutorDispatchTest {
    private lateinit var executor: AndroidEnvExecutor

    @Before
    fun setUp() {
        val root = Files.createTempDirectory("executor-dispatch-test").toFile()
        executor = AndroidEnvExecutor(FakeContext(root))
    }

    @Test
    fun catalogMatchesExpectedToolNames() {
        val catalog = ENV_TOOLS.map { it.name }.toSet()
        assertEquals(70, EXPECTED_TOOLS.size)
        assertEquals(EXPECTED_TOOLS.toSet(), catalog)
    }

    @Test
    fun unknownToolsThrowUnknownToolError() {
        for (bad in listOf("no_such_tool_xyz", "USB_DEVICES", "usb_device", "")) {
            val error = runCatching { executor.execute(bad, emptyMap()) }.exceptionOrNull()
            assertTrue(
                "tool='$bad'",
                error is IllegalArgumentException && error.message == "unknown tool: $bad",
            )
        }
    }

    @Test
    fun everyCatalogToolIsRouted() {
        for (tool in EXPECTED_TOOLS) {
            val error = runCatching { executor.execute(tool, emptyMap()) }.exceptionOrNull()
            val message = (error as? IllegalArgumentException)?.message
            assertFalse(
                "tool '$tool' must be routed, got: $message",
                message?.startsWith("unknown tool:") == true,
            )
        }
    }

    @Test
    fun missingArgumentsNameFirstRequiredKey() {
        for ((tool, firstKey) in FIRST_REQUIRED) {
            if (firstKey == null) continue
            val error = runCatching { executor.execute(tool, emptyMap()) }.exceptionOrNull()
            assertEquals(
                "tool '$tool'",
                "$firstKey is required",
                (error as? IllegalArgumentException)?.message,
            )
        }
    }

    @Test
    fun fullArgumentsReachHandlers() {
        for (tool in EXPECTED_TOOLS) {
            val error =
                runCatching {
                    executor.execute(tool, fullArgs(tool))
                }.exceptionOrNull()
            val message = (error as? IllegalArgumentException)?.message
            assertFalse(
                "tool '$tool' must not report unknown tool, got: $message",
                message?.startsWith("unknown tool:") == true,
            )
            assertFalse(
                "tool '$tool' must not report missing argument, got: $message",
                message?.endsWith("is required") == true,
            )
        }
    }

    @Test
    fun invalidArgumentTypesAreReportedAsMissing() {
        val selectorError =
            runCatching {
                executor.execute("usb_open", mapOf("selector" to JsonNumber("3")))
            }.exceptionOrNull()
        assertEquals(
            "selector is required",
            (selectorError as? IllegalArgumentException)?.message,
        )
        val endpointError =
            runCatching {
                executor.execute(
                    "usb_bulk_read",
                    mapOf(
                        "sessionId" to JsonString("s"),
                        "endpoint" to JsonString("x"),
                    ),
                )
            }.exceptionOrNull()
        assertEquals(
            "endpoint is required",
            (endpointError as? IllegalArgumentException)?.message,
        )
    }

    @Test
    fun sshExecRequiresPasswordOrKeyPath() {
        val error =
            runCatching {
                executor.execute(
                    "ssh_exec",
                    mapOf(
                        "host" to JsonString("h"),
                        "user" to JsonString("u"),
                        "command" to JsonString("c"),
                    ),
                )
            }.exceptionOrNull()
        assertEquals(
            "ssh_exec needs either password or keyPath",
            (error as? IllegalArgumentException)?.message,
        )
    }

    @Test
    fun termuxJobPollRejectsMalformedJobId() {
        val error =
            runCatching {
                executor.execute("termux_job_poll", mapOf("jobId" to JsonString("bad id!")))
            }.exceptionOrNull()
        assertEquals(
            "invalid jobId: bad id!",
            (error as? IllegalArgumentException)?.message,
        )
    }

    @Test
    fun termuxJobPollReportsUnknownJob() {
        val error =
            runCatching {
                executor.execute(
                    "termux_job_poll",
                    mapOf("jobId" to JsonString("job-missing123")),
                )
            }.exceptionOrNull()
        assertTrue(
            "got: ${(error as? IllegalArgumentException)?.message}",
            (error as? IllegalArgumentException)?.message
                ?.contains("unknown jobId: job-missing123") == true,
        )
    }

    @Test
    fun managerFailurePropagatesUnwrapped() {
        val error =
            runCatching {
                executor.execute("usb_devices", emptyMap())
            }.exceptionOrNull()
        assertEquals(
            "USB service unavailable on this device",
            (error as? IllegalArgumentException)?.message,
        )
    }

    private fun valueFor(
        key: String,
        kind: String,
    ): JsonValue =
        when (kind) {
            "I", "L" -> JsonNumber(if (key == "reportType") "2" else "1")
            else ->
                JsonString(
                    when (key) {
                        "dataHex" -> "00"
                        "path" -> "/"
                        "mac" -> "00:11:22:33:44:55"
                        "localPath" -> "in.bin"
                        "remotePath" -> "out.bin"
                        "host" -> "127.0.0.1"
                        "command" -> "echo hi"
                        "selector" -> "missing-device-xyz"
                        "sessionId" -> "missing-session"
                        "endpoint" -> "127.0.0.1:5555"
                        "jobId" -> "job-missing123"
                        "code" -> "123456"
                        else -> "x"
                    },
                )
        }

    private fun fullArgs(tool: String): Map<String, JsonValue> {
        val args = mutableMapOf<String, JsonValue>()
        for ((key, kind) in REQUIRED[tool].orEmpty()) {
            args[key] = valueFor(key, kind)
        }
        when (tool) {
            "adb_input" -> {
                args["type"] = JsonString("keyevent")
                args["keycode"] = JsonNumber("7")
            }
            "ssh_exec" -> args["password"] = JsonString("pw")
            "usb_bulk_read", "usb_bulk_write", "usb_session_read", "usb_session_write",
            "usb_interrupt_read", "serial_read", "serial_write", "hid_read", "hid_write",
            "flipper_ping", "flipper_device_info", "flipper_protobuf_version",
            "flipper_storage_info", "flipper_storage_list", "flipper_storage_stat",
            "flipper_storage_read",
            -> {
                // The "endpoint" key is a String for adb_* but an address (Int)
                // for the USB tools above; give those tools the Int form.
                if (args.containsKey("endpoint")) args["endpoint"] = JsonNumber("1")
            }
        }
        return args
    }

    private companion object {
        val EXPECTED_TOOLS =
            listOf(
                "adb_connect",
                "adb_devices",
                "adb_disconnect",
                "adb_input",
                "adb_install",
                "adb_pair",
                "adb_pull",
                "adb_push",
                "adb_shell",
                "bluetooth_devices",
                "driver_attach",
                "driver_detach",
                "driver_status",
                "flipper_device_info",
                "flipper_ping",
                "flipper_protobuf_version",
                "flipper_storage_info",
                "flipper_storage_list",
                "flipper_storage_read",
                "flipper_storage_stat",
                "hid_get_report",
                "hid_inspect",
                "hid_read",
                "hid_set_report",
                "hid_write",
                "mtp_close",
                "mtp_info",
                "mtp_list",
                "mtp_open",
                "mtp_pull",
                "mtp_push",
                "mtp_storage",
                "native_stack_status",
                "network_scan",
                "ping",
                "port_scan",
                "serial_close",
                "serial_configure",
                "serial_open",
                "serial_ports",
                "serial_read",
                "serial_write",
                "ssh_exec",
                "termux_available_tools",
                "termux_job_cancel",
                "termux_job_cleanup",
                "termux_job_poll",
                "termux_job_start",
                "termux_run_command",
                "termux_status",
                "usb_bulk_read",
                "usb_bulk_write",
                "usb_capabilities",
                "usb_claim_interface",
                "usb_close",
                "usb_control_transfer",
                "usb_devices",
                "usb_inspect",
                "usb_interrupt_read",
                "usb_open",
                "usb_release_interface",
                "usb_request_permission",
                "usb_session_read",
                "usb_session_start",
                "usb_session_stop",
                "usb_session_write",
                "usb_status",
                "wake_on_lan",
                "wifi_backend_status",
                "wifi_interfaces",
            )

        val FIRST_REQUIRED: Map<String, String?> =
            mapOf(
                "adb_connect" to "host",
                "adb_devices" to null,
                "adb_disconnect" to "endpoint",
                "adb_input" to "endpoint",
                "adb_install" to "endpoint",
                "adb_pair" to "host",
                "adb_pull" to "endpoint",
                "adb_push" to "endpoint",
                "adb_shell" to "endpoint",
                "bluetooth_devices" to null,
                "driver_attach" to "sessionId",
                "driver_detach" to "sessionId",
                "driver_status" to "selector",
                "flipper_device_info" to "sessionId",
                "flipper_ping" to "sessionId",
                "flipper_protobuf_version" to "sessionId",
                "flipper_storage_info" to "sessionId",
                "flipper_storage_list" to "sessionId",
                "flipper_storage_read" to "sessionId",
                "flipper_storage_stat" to "sessionId",
                "hid_get_report" to "sessionId",
                "hid_inspect" to "sessionId",
                "hid_read" to "sessionId",
                "hid_set_report" to "sessionId",
                "hid_write" to "sessionId",
                "mtp_close" to "sessionId",
                "mtp_info" to "sessionId",
                "mtp_list" to "sessionId",
                "mtp_open" to "selector",
                "mtp_pull" to "sessionId",
                "mtp_push" to "sessionId",
                "mtp_storage" to "sessionId",
                "native_stack_status" to null,
                "network_scan" to null,
                "ping" to "host",
                "port_scan" to "host",
                "serial_close" to "sessionId",
                "serial_configure" to "sessionId",
                "serial_open" to "sessionId",
                "serial_ports" to null,
                "serial_read" to "sessionId",
                "serial_write" to "sessionId",
                "ssh_exec" to "host",
                "termux_available_tools" to null,
                "termux_job_cancel" to "jobId",
                "termux_job_cleanup" to "jobId",
                "termux_job_poll" to "jobId",
                "termux_job_start" to "command",
                "termux_run_command" to "command",
                "termux_status" to null,
                "usb_bulk_read" to "sessionId",
                "usb_bulk_write" to "sessionId",
                "usb_capabilities" to "selector",
                "usb_claim_interface" to "sessionId",
                "usb_close" to "sessionId",
                "usb_control_transfer" to "sessionId",
                "usb_devices" to null,
                "usb_inspect" to "selector",
                "usb_interrupt_read" to "sessionId",
                "usb_open" to "selector",
                "usb_release_interface" to "sessionId",
                "usb_request_permission" to "selector",
                "usb_session_read" to "sessionId",
                "usb_session_start" to "sessionId",
                "usb_session_stop" to "sessionId",
                "usb_session_write" to "sessionId",
                "usb_status" to null,
                "wake_on_lan" to "mac",
                "wifi_backend_status" to null,
                "wifi_interfaces" to null,
            )

        val REQUIRED: Map<String, List<Pair<String, String>>> =
            mapOf(
                "adb_connect" to listOf(Pair("host", "S")),
                "adb_devices" to listOf(),
                "adb_disconnect" to listOf(Pair("endpoint", "S")),
                "adb_input" to listOf(Pair("endpoint", "S")),
                "adb_install" to listOf(Pair("endpoint", "S"), Pair("localPath", "S")),
                "adb_pair" to listOf(Pair("host", "S"), Pair("code", "S")),
                "adb_pull" to listOf(Pair("endpoint", "S"), Pair("remotePath", "S"), Pair("localPath", "S")),
                "adb_push" to listOf(Pair("endpoint", "S"), Pair("localPath", "S"), Pair("remotePath", "S")),
                "adb_shell" to listOf(Pair("endpoint", "S"), Pair("command", "S")),
                "bluetooth_devices" to listOf(),
                "driver_attach" to listOf(Pair("sessionId", "S")),
                "driver_detach" to listOf(Pair("sessionId", "S")),
                "driver_status" to listOf(Pair("selector", "S")),
                "flipper_device_info" to listOf(Pair("sessionId", "S")),
                "flipper_ping" to listOf(Pair("sessionId", "S")),
                "flipper_protobuf_version" to listOf(Pair("sessionId", "S")),
                "flipper_storage_info" to listOf(Pair("sessionId", "S")),
                "flipper_storage_list" to listOf(Pair("sessionId", "S")),
                "flipper_storage_read" to listOf(Pair("sessionId", "S"), Pair("path", "S"), Pair("localPath", "S")),
                "flipper_storage_stat" to listOf(Pair("sessionId", "S"), Pair("path", "S")),
                "hid_get_report" to listOf(Pair("sessionId", "S"), Pair("interfaceId", "I"), Pair("length", "I")),
                "hid_inspect" to listOf(Pair("sessionId", "S"), Pair("interfaceId", "I")),
                "hid_read" to listOf(Pair("sessionId", "S"), Pair("interfaceId", "I")),
                "hid_set_report" to listOf(Pair("sessionId", "S"), Pair("interfaceId", "I"), Pair("reportType", "I"), Pair("dataHex", "S")),
                "hid_write" to listOf(Pair("sessionId", "S"), Pair("interfaceId", "I"), Pair("dataHex", "S")),
                "mtp_close" to listOf(Pair("sessionId", "S")),
                "mtp_info" to listOf(Pair("sessionId", "S"), Pair("handle", "L")),
                "mtp_list" to listOf(Pair("sessionId", "S"), Pair("storageId", "L")),
                "mtp_open" to listOf(Pair("selector", "S")),
                "mtp_pull" to listOf(Pair("sessionId", "S"), Pair("handle", "L"), Pair("localPath", "S")),
                "mtp_push" to listOf(Pair("sessionId", "S"), Pair("storageId", "L"), Pair("localPath", "S")),
                "mtp_storage" to listOf(Pair("sessionId", "S")),
                "native_stack_status" to listOf(),
                "network_scan" to listOf(),
                "ping" to listOf(Pair("host", "S")),
                "port_scan" to listOf(Pair("host", "S")),
                "serial_close" to listOf(Pair("sessionId", "S")),
                "serial_configure" to listOf(Pair("sessionId", "S")),
                "serial_open" to listOf(Pair("sessionId", "S")),
                "serial_ports" to listOf(),
                "serial_read" to listOf(Pair("sessionId", "S")),
                "serial_write" to listOf(Pair("sessionId", "S"), Pair("dataHex", "S")),
                "ssh_exec" to listOf(Pair("host", "S"), Pair("user", "S"), Pair("command", "S")),
                "termux_available_tools" to listOf(),
                "termux_job_cancel" to listOf(Pair("jobId", "S")),
                "termux_job_cleanup" to listOf(Pair("jobId", "S")),
                "termux_job_poll" to listOf(Pair("jobId", "S")),
                "termux_job_start" to listOf(Pair("command", "S")),
                "termux_run_command" to listOf(Pair("command", "S")),
                "termux_status" to listOf(),
                "usb_bulk_read" to listOf(Pair("sessionId", "S"), Pair("endpoint", "I"), Pair("length", "I")),
                "usb_bulk_write" to listOf(Pair("sessionId", "S"), Pair("endpoint", "I"), Pair("dataHex", "S")),
                "usb_capabilities" to listOf(Pair("selector", "S")),
                "usb_claim_interface" to listOf(Pair("sessionId", "S"), Pair("interfaceId", "I")),
                "usb_close" to listOf(Pair("sessionId", "S")),
                "usb_control_transfer" to listOf(Pair("sessionId", "S"), Pair("requestType", "I"), Pair("request", "I")),
                "usb_devices" to listOf(),
                "usb_inspect" to listOf(Pair("selector", "S")),
                "usb_interrupt_read" to listOf(Pair("sessionId", "S"), Pair("endpoint", "I")),
                "usb_open" to listOf(Pair("selector", "S")),
                "usb_release_interface" to listOf(Pair("sessionId", "S"), Pair("interfaceId", "I")),
                "usb_request_permission" to listOf(Pair("selector", "S")),
                "usb_session_read" to listOf(Pair("sessionId", "S")),
                "usb_session_start" to listOf(Pair("sessionId", "S"), Pair("endpoint", "I")),
                "usb_session_stop" to listOf(Pair("sessionId", "S")),
                "usb_session_write" to listOf(Pair("sessionId", "S"), Pair("endpoint", "I"), Pair("dataHex", "S")),
                "usb_status" to listOf(),
                "wake_on_lan" to listOf(Pair("mac", "S")),
                "wifi_backend_status" to listOf(),
                "wifi_interfaces" to listOf(),
            )
    }
}
