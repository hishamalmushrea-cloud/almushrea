package com.almushrea.selfdev.env

/**
 * Tool catalog for the External Environment bridge: the native (Android) side of
 * AndCode reaching the physical environment around the phone — other devices over
 * ADB, USB, the LAN, SSH — on behalf of a guest agent running inside PRoot.
 *
 * Every tool belongs to exactly one [EnvCapability]; each capability (and the
 * bridge as a whole) is a user-controlled opt-in. The switches are the consent
 * boundary: once the user enables a capability, the guest agent acts
 * autonomously within it — there is intentionally **no per-call confirmation**.
 * Every call is audit-logged by [EnvRouter], and turning a capability (or the
 * whole bridge) off cuts access immediately.
 *
 * The Android shell implements execution ([EnvExecutor]); the guest sees these
 * tools through the `and-code-externalenv` MCP proxy server. This file is pure
 * JVM so the catalog and routing logic unit-test on desktop exactly as they run
 * inside the app.
 */
enum class EnvCapability(val displayName: String) {
    ADB("ADB"),
    USB("USB"),
    NETWORK("Network"),
    SSH("SSH"),
    TERMUX("Termux API"),
}

data class EnvToolDef(
    val name: String,
    val capability: EnvCapability,
    /**
     * Marks tools that mutate state on external systems (write/erase/transmit/
     * execute). Enforced by the router: such calls require the agent to pass
     * acknowledgeDangerous=true explicitly (intent acknowledgement, not a user
     * confirmation prompt — autonomy within enabled capabilities is preserved),
     * and are audited as env.call.dangerous.
     */
    val dangerous: Boolean,
    val description: String,
)

/**
 * The full external-environment tool set. Keep this in sync with the guest-side
 * proxy schemas in `andcode-externalenv-mcp.py` (same names).
 */
val ENV_TOOLS: List<EnvToolDef> =
    listOf(
        EnvToolDef(
            "adb_devices",
            EnvCapability.ADB,
            false,
            "List ADB endpoints: connected devices (model/serial) and discovered " +
                "wireless-debugging candidates on the LAN (host:port you can connect to).",
        ),
        EnvToolDef(
            "adb_connect",
            EnvCapability.ADB,
            false,
            "Connect to a device's adbd at host:port. For phones: enable Wireless " +
                "debugging, then either pair first (adb_pair) or use the IP:port shown " +
                "in the Wireless debugging screen. First connect may show an " +
                "'Allow USB debugging?' prompt on the target — the user accepts there.",
        ),
        EnvToolDef(
            "adb_pair",
            EnvCapability.ADB,
            false,
            "Pair with Wireless Debugging using the pairing port and 6-digit code shown " +
                "on the target device (Settings → System → Developer options → Wireless debugging).",
        ),
        EnvToolDef(
            "adb_disconnect",
            EnvCapability.ADB,
            false,
            "Disconnect an ADB endpoint (host:port).",
        ),
        EnvToolDef(
            "adb_shell",
            EnvCapability.ADB,
            true,
            "Run a shell command on a connected device and return its output.",
        ),
        EnvToolDef(
            "adb_push",
            EnvCapability.ADB,
            true,
            "Push a file from the guest workspace (/workspace/...) to a path on a " +
                "connected device.",
        ),
        EnvToolDef(
            "adb_pull",
            EnvCapability.ADB,
            true,
            "Pull a file from a connected device into the guest workspace " +
                "(/workspace/...).",
        ),
        EnvToolDef(
            "adb_install",
            EnvCapability.ADB,
            true,
            "Install an APK from the guest workspace onto a connected device " +
                "(push to /data/local/tmp + pm install -r).",
        ),
        EnvToolDef(
            "adb_input",
            EnvCapability.ADB,
            true,
            "Send input events to a connected device: tap(x,y), swipe(x1,y1,x2,y2,ms), " +
                "text(...), keyevent(code).",
        ),
        EnvToolDef(
            "usb_devices",
            EnvCapability.USB,
            false,
            "Enumerate USB devices with descriptor-level detail: VID/PID, manufacturer/product " +
                "names, serial number when the system permits, device class/subclass/protocol, " +
                "permission state, interface/endpoint counts and the matched driver profile. " +
                "See usb_inspect for full interface/endpoint detail.",
        ),
        EnvToolDef(
            "usb_inspect",
            EnvCapability.USB,
            false,
            "Full descriptor view of one USB device (selector: deviceName or VID:PID): every " +
                "interface with its endpoints (address, direction, transfer type, max packet " +
                "size, interval) as derived from the device descriptors, serial number " +
                "when permitted, and the " +
                "matched profile. Opens no connection.",
        ),
        EnvToolDef(
            "usb_capabilities",
            EnvCapability.USB,
            false,
            "What can be done with a USB device: matched driver profile + support status, " +
                "endpoint inventory grouped by transfer type/direction, permission state, and " +
                "the operations this app can actually perform on it in this build.",
        ),
        EnvToolDef(
            "usb_request_permission",
            EnvCapability.USB,
            false,
            "Ask the user (Android system dialog) to grant this app access to a USB device " +
                "by selector (deviceName or VID:PID). Blocks until the user answers or " +
                "timeoutMs elapses (default 120000). Required before usb_open. Returns " +
                "granted=true/false; a timeout also returns false (the dialog may still be " +
                "answered later — retry usb_open to check).",
        ),
        EnvToolDef(
            "usb_open",
            EnvCapability.USB,
            true,
            "Open a USB connection to a device (permission must already be granted via " +
                "usb_request_permission) and create a session. Returns sessionId, claimed " +
                "interfaces (none yet) and device identity. Re-opening an already-open " +
                "device returns its live session.",
        ),
        EnvToolDef(
            "usb_close",
            EnvCapability.USB,
            true,
            "Close a USB session: stop its reader, release all claimed interfaces, close " +
                "the connection and free the device. Other sessions are unaffected.",
        ),
        EnvToolDef(
            "usb_claim_interface",
            EnvCapability.USB,
            true,
            "Claim an interface (by interface id) inside a session. Required before " +
                "bulk/interrupt transfers on that interface's endpoints. force=true " +
                "detaches a kernel driver first (only when safe).",
        ),
        EnvToolDef(
            "usb_release_interface",
            EnvCapability.USB,
            true,
            "Release a previously claimed interface in a session.",
        ),
        EnvToolDef(
            "usb_control_transfer",
            EnvCapability.USB,
            true,
            "Control transfer on endpoint 0 of a session (no claim needed): requestType, " +
                "request, value, index, plus dataHex for OUT transfers or length for IN. " +
                "Returns transferred count and, for IN, the data as hex.",
        ),
        EnvToolDef(
            "usb_bulk_read",
            EnvCapability.USB,
            true,
            "Synchronous bulk read: up to length bytes from a bulk IN endpoint in a " +
                "claimed interface. Returns bytesRead + dataHex. For streaming use " +
                "usb_session_start + usb_session_read.",
        ),
        EnvToolDef(
            "usb_bulk_write",
            EnvCapability.USB,
            true,
            "Synchronous bulk write: bytes from dataHex to a bulk OUT endpoint in a " +
                "claimed interface. Returns bytesWritten.",
        ),
        EnvToolDef(
            "usb_session_start",
            EnvCapability.USB,
            true,
            "Start continuous receiving on an IN endpoint (bulk or interrupt) into the " +
                "session buffer on a background thread. The MCP call returns immediately; " +
                "drain data with usb_session_read. One reader per session.",
        ),
        EnvToolDef(
            "usb_session_read",
            EnvCapability.USB,
            false,
            "Drain up to maxBytes (default all) from the session receive buffer as hex. " +
                "Returns bytes (hex), byteCount, bufferedRemaining and droppedBytes " +
                "(bytes evicted at the 1 MiB buffer cap).",
        ),
        EnvToolDef(
            "usb_session_write",
            EnvCapability.USB,
            true,
            "Write dataHex to an OUT endpoint (bulk or interrupt) within a session. " +
                "Returns bytesWritten.",
        ),
        EnvToolDef(
            "usb_session_stop",
            EnvCapability.USB,
            true,
            "Stop the session's background reader thread. The session and connection " +
                "stay open; buffered data remains readable.",
        ),
        EnvToolDef(
            "usb_status",
            EnvCapability.USB,
            false,
            "USB subsystem status: how many devices are currently enumerated and every " +
                "open session (device, claimed interfaces, reader state, rx/tx counters, " +
                "buffered bytes, last error).",
        ),
        EnvToolDef(
            "network_scan",
            EnvCapability.NETWORK,
            false,
            "Discover live hosts on the local network: ARP table plus TCP probes of common " +
                "ports (22/53/80/443/5555/8080/8443) across the local /24.",
        ),
        EnvToolDef(
            "port_scan",
            EnvCapability.NETWORK,
            true,
            "TCP connect-scan a host (common ports by default, or an explicit capped list).",
        ),
        EnvToolDef(
            "ping",
            EnvCapability.NETWORK,
            false,
            "Ping a host (ICMP when permitted, TCP fallback) and report reachability/latency.",
        ),
        EnvToolDef(
            "bluetooth_devices",
            EnvCapability.NETWORK,
            false,
            "List bonded Bluetooth devices (names/addresses/types). Fails with guidance if " +
                "the app lacks the Bluetooth-connect permission.",
        ),
        EnvToolDef(
            "wake_on_lan",
            EnvCapability.NETWORK,
            true,
            "Send a Wake-on-LAN magic packet to a MAC address (broadcast).",
        ),
        EnvToolDef(
            "ssh_exec",
            EnvCapability.SSH,
            true,
            "Run a command over SSH on another host (password auth, or a key file from the " +
                "guest workspace). Host keys are not verified unless expectedFingerprint " +
                "(SHA256 base64) is supplied.",
        ),
        EnvToolDef(
            "termux_status",
            EnvCapability.TERMUX,
            false,
            "Report whether Termux and Termux:API are installed alongside AndCode, with versions.",
        ),
        EnvToolDef(
            "termux_run_command",
            EnvCapability.TERMUX,
            true,
            "Dispatch a shell command into Termux via its RUN_COMMAND intent " +
                "(fire-and-forget: output stays inside Termux).",
        ),
        EnvToolDef(
            "serial_ports",
            EnvCapability.USB,
            false,
            "List USB serial devices recognized by the bundled usb-serial-for-android " +
                "drivers (CDC-ACM, FTDI, CP210x, CH34x, Prolific): deviceName, VID/PID, " +
                "library driver label, port count. Detection only — attach with serial_open " +
                "on a core session.",
        ),
        EnvToolDef(
            "serial_open",
            EnvCapability.USB,
            true,
            "Attach a USB serial port to an open core session (usb_open first, permission " +
                "granted). Applies parameters: baudRate (115200), dataBits (8), stopBits " +
                "('1'/'1.5'/'2'), parity (none/odd/even/mark/space). Returns the driver " +
                "label and applied parameters.",
        ),
        EnvToolDef(
            "serial_configure",
            EnvCapability.USB,
            true,
            "Re-apply baudRate/dataBits/stopBits/parity on an already-open serial port.",
        ),
        EnvToolDef(
            "serial_read",
            EnvCapability.USB,
            false,
            "Read up to maxBytes (default 4096) from an open serial port with timeoutMs " +
                "(default 1000). Returns byteCount + dataHex; 0 bytes means timeout/no data.",
        ),
        EnvToolDef(
            "serial_write",
            EnvCapability.USB,
            true,
            "Write dataHex to an open serial port, blocking up to timeoutMs (default 5000). " +
                "Returns bytesWritten.",
        ),
        EnvToolDef(
            "serial_close",
            EnvCapability.USB,
            true,
            "Close the library serial port attached to a session. The core USB session " +
                "stays open until usb_close.",
        ),
        EnvToolDef(
            "hid_inspect",
            EnvCapability.USB,
            false,
            "Fetch and parse the HID report descriptor of an interface in a session " +
                "(GET_DESCRIPTOR via control transfer): report ids with input/output/" +
                "feature byte lengths and usage page. Results are cached per session.",
        ),
        EnvToolDef(
            "hid_read",
            EnvCapability.USB,
            false,
            "One-shot interrupt-IN read from a claimed HID interface endpoint. Returns " +
                "dataHex + byteCount (and reportId when report ids are in use).",
        ),
        EnvToolDef(
            "hid_write",
            EnvCapability.USB,
            true,
            "Write an Output report (dataHex incl. report-id prefix when applicable) to " +
                "an interrupt OUT endpoint. Length validated against the parsed descriptor.",
        ),
        EnvToolDef(
            "hid_get_report",
            EnvCapability.USB,
            false,
            "GET_REPORT control transfer: reportType 1=input, 2=output, 3=feature; " +
                "reportId; length bytes. Returns dataHex.",
        ),
        EnvToolDef(
            "hid_set_report",
            EnvCapability.USB,
            true,
            "SET_REPORT control transfer: reportType 2=output or 3=feature (input is " +
                "rejected) with dataHex on an interface.",
        ),
        EnvToolDef(
            "usb_interrupt_read",
            EnvCapability.USB,
            true,
            "One-shot interrupt-IN transfer on a claimed endpoint (single packet up to " +
                "maxBytes, timeoutMs). For single-report protocols; use usb_session_start " +
                "for streaming.",
        ),
        EnvToolDef(
            "mtp_open",
            EnvCapability.USB,
            true,
            "Open an MTP session: creates a core USB session (permission required), claims " +
                "the class-06 interface, runs OpenSession. Returns sessionId for mtp_* tools.",
        ),
        EnvToolDef(
            "mtp_storage",
            EnvCapability.USB,
            false,
            "List storage ids (GetStorageIDs) of an open MTP session.",
        ),
        EnvToolDef(
            "mtp_list",
            EnvCapability.USB,
            false,
            "List object handles on an MTP storage (GetObjectHandles, all formats). " +
                "Returns count + handles.",
        ),
        EnvToolDef(
            "mtp_pull",
            EnvCapability.USB,
            true,
            "Download one MTP object by handle to a guest-workspace localPath, streamed " +
                "in chunks (large files are never held whole in memory). Returns bytes.",
        ),
        EnvToolDef(
            "mtp_close",
            EnvCapability.USB,
            true,
            "Close the MTP session (CloseSession) and its underlying core USB session.",
        ),
        EnvToolDef(
            "driver_status",
            EnvCapability.USB,
            false,
            "Resolved driver for a device selector (deviceName or VID:PID): profile, " +
                "driver id/display/status/operations/lifecycle/notes — IMPLEMENTED vs " +
                "identification-only vs blocked, stated plainly — plus permission state.",
        ),
        EnvToolDef(
            "wifi_backend_status",
            EnvCapability.NETWORK,
            false,
            "External USB Wi-Fi adapter backend status: what stock Android can and cannot " +
                "do (monitor mode/capture/injection need a Root/Shizuku backend with a " +
                "chipset driver). Reports real limits; never fakes capability.",
        ),
        EnvToolDef(
            "wifi_interfaces",
            EnvCapability.NETWORK,
            false,
            "Wireless-class USB adapters currently enumerated (VID/PID/profile) plus the " +
                "backend status. No interface control exists on stock Android.",
        ),
        EnvToolDef(
            "termux_job_start",
            EnvCapability.TERMUX,
            true,
            "Run a shell command inside Termux as a tracked job whose output you retrieve " +
                "with termux_job_poll (unlike fire-and-forget termux_run_command). Needs " +
                "Termux storage access to the job directory.",
        ),
        EnvToolDef(
            "termux_job_poll",
            EnvCapability.TERMUX,
            false,
            "Poll a Termux job: state (preparing/running/done/timeout/cancelled), exit " +
                "code, captured stdout/stderr (capped at 64 KiB each).",
        ),
        EnvToolDef(
            "termux_job_cancel",
            EnvCapability.TERMUX,
            true,
            "Cancel a Termux job: writes the marker the wrapper polls (stops the " +
                "command within ~0.2s) plus a best-effort external kill. Poll to confirm.",
        ),
        EnvToolDef(
            "termux_available_tools",
            EnvCapability.TERMUX,
            false,
            "Probe inside Termux which external tools exist (termux-usb, termux-* API " +
                "commands, lsusb, rtl_sdr, adb) by running a short job and polling it. " +
                "Presence only — termux-usb still needs its own per-device grant in Termux.",
        ),
        EnvToolDef(
            "mtp_info",
            EnvCapability.USB,
            false,
            "GetObjectInfo for one handle: filename, format, compressed size, storage, " +
                "parent. Use before mtp_pull to know the expected size.",
        ),
        EnvToolDef(
            "mtp_push",
            EnvCapability.USB,
            true,
            "Send a workspace file to MTP storage (SendObjectInfo+SendObject, streamed). " +
                "Args: sessionId, storageId, localPath, optional parentHandle and format " +
                "(hex, default 0x3000 undefined). Returns the device-assigned handle.",
        ),
        EnvToolDef(
            "termux_job_cleanup",
            EnvCapability.TERMUX,
            true,
            "Delete a finished Termux job's directory (output files). Refuses running " +
                "jobs. Frees the scratch space jobs accumulate in.",
        ),
        EnvToolDef(
            "driver_attach",
            EnvCapability.USB,
            true,
            "Attach the resolved executable driver to an open core session " +
                "(sessionId; optional driverId, otherwise auto-resolved from the " +
                "device profile). One driver per session — conflicts are refused. " +
                "Serial/MTP/Flipper/HID attach here; use driver_detach to release.",
        ),
        EnvToolDef(
            "driver_detach",
            EnvCapability.USB,
            true,
            "Detach the driver attached to a session (closes serial port / MTP session " +
                "as applicable). The core USB session itself stays open.",
        ),
        EnvToolDef(
            "native_stack_status",
            EnvCapability.USB,
            false,
            "Native (JNI) stack design status for RTL-SDR/HackRF/UVC: pinned library, " +
                "license, RX/TX capabilities, Kotlin-JNI boundary and concrete " +
                "blockers. Reporting only — nothing native is loaded by this call.",
        ),
        EnvToolDef(
            "flipper_ping",
            EnvCapability.USB,
            false,
            "Flipper RPC system ping over the session's open serial port: sends data " +
                "(hex, default '2a') and returns the echoed bytes. Requires " +
                "serial_open/driver_attach first.",
        ),
        EnvToolDef(
            "flipper_device_info",
            EnvCapability.USB,
            false,
            "Flipper device-info key/value stream (model, firmware, hardware, ...) " +
                "over RPC. Requires the serial port open.",
        ),
        EnvToolDef(
            "flipper_protobuf_version",
            EnvCapability.USB,
            false,
            "Flipper RPC protobuf protocol version (major.minor). Requires serial open.",
        ),
        EnvToolDef(
            "flipper_storage_info",
            EnvCapability.USB,
            false,
            "Flipper storage space for a path (default /ext): total and free bytes. " +
                "Requires the serial port open.",
        ),
        EnvToolDef(
            "flipper_storage_list",
            EnvCapability.USB,
            false,
            "Streamed Flipper directory listing (name, type, size, md5 when present). " +
                "Requires the serial port open.",
        ),
        EnvToolDef(
            "flipper_storage_stat",
            EnvCapability.USB,
            false,
            "Stat one Flipper path (type/name/size/md5). Requires the serial port open.",
        ),
        EnvToolDef(
            "flipper_storage_read",
            EnvCapability.USB,
            true,
            "Download a Flipper file over RPC into workspace localPath (streamed). " +
                "Returns bytes written. Requires the serial port open.",
        ),
    )

fun envToolByName(name: String): EnvToolDef? = ENV_TOOLS.firstOrNull { it.name == name }
