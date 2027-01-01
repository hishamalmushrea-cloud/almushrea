package com.almushrea.selfdev.env

/**
 * Tool catalog for the External Environment bridge: the native (Android) side of
 * AndCode reaching the physical environment around the phone — other devices over
 * ADB, USB, the LAN, SSH — on behalf of a guest agent running inside PRoot.
 *
 * Every tool belongs to exactly one [EnvCapability]; each capability (and the
 * bridge as a whole) is a user-controlled opt-in. Tools marked [EnvToolDef.dangerous]
 * additionally require an explicit, per-call user confirmation before execution
 * (see [ConfirmationGate]) and are always audit-logged.
 *
 * The Android shell implements execution ([EnvExecutor]); the guest sees these
 * tools through the `and-code-externalenv` MCP proxy server. This file is pure
 * JVM so the catalog, gating and routing logic unit-test on desktop exactly as
 * they run inside the app.
 */
enum class EnvCapability(val displayName: String) {
    ADB("ADB"),
    USB("USB"),
    NETWORK("Network"),
    SSH("SSH"),
    TERMUX("Termux API")
}

data class EnvToolDef(
    val name: String,
    val capability: EnvCapability,
    val dangerous: Boolean,
    val description: String
)

/**
 * The full external-environment tool set. Keep this in sync with the guest-side
 * proxy schemas in `andcode-externalenv-mcp.py` (same names, same danger flags).
 */
val ENV_TOOLS: List<EnvToolDef> = listOf(
    EnvToolDef(
        "adb_devices", EnvCapability.ADB, false,
        "List ADB endpoints: connected devices (model/serial) and discovered " +
            "wireless-debugging candidates on the LAN (host:port you can connect to)."
    ),
    EnvToolDef(
        "adb_connect", EnvCapability.ADB, false,
        "Connect to a device's adbd at host:port. For phones: enable Wireless " +
            "debugging, then either pair first (adb_pair) or use the IP:port shown " +
            "in the Wireless debugging screen. First connect may show an " +
            "'Allow USB debugging?' prompt on the target — the user accepts there."
    ),
    EnvToolDef(
        "adb_pair", EnvCapability.ADB, false,
        "Pair with Wireless Debugging using the pairing port and 6-digit code shown " +
            "on the target device (Settings → System → Developer options → Wireless debugging)."
    ),
    EnvToolDef(
        "adb_disconnect", EnvCapability.ADB, false,
        "Disconnect an ADB endpoint (host:port)."
    ),
    EnvToolDef(
        "adb_shell", EnvCapability.ADB, true,
        "Run a shell command on a connected device and return its output. " +
            "Requires explicit user approval."
    ),
    EnvToolDef(
        "adb_push", EnvCapability.ADB, true,
        "Push a file from the guest workspace (/workspace/...) to a path on a " +
            "connected device. Requires explicit user approval."
    ),
    EnvToolDef(
        "adb_pull", EnvCapability.ADB, true,
        "Pull a file from a connected device into the guest workspace " +
            "(/workspace/...). Requires explicit user approval."
    ),
    EnvToolDef(
        "adb_install", EnvCapability.ADB, true,
        "Install an APK from the guest workspace onto a connected device " +
            "(push to /data/local/tmp + pm install -r). Requires explicit user approval."
    ),
    EnvToolDef(
        "adb_input", EnvCapability.ADB, true,
        "Send input events to a connected device: tap(x,y), swipe(x1,y1,x2,y2,ms), " +
            "text(...), keyevent(code). Requires explicit user approval."
    ),
    EnvToolDef(
        "usb_devices", EnvCapability.USB, false,
        "Enumerate USB devices visible to the host via UsbManager (OTG): device name, " +
            "vendor/product ids, classes, permission state. Enumeration/metadata only — " +
            "arbitrary USB device control needs per-device grants and protocol drivers."
    ),
    EnvToolDef(
        "network_scan", EnvCapability.NETWORK, false,
        "Discover live hosts on the local network: ARP table plus TCP probes of common " +
            "ports (22/53/80/443/5555/8080/8443) across the local /24."
    ),
    EnvToolDef(
        "port_scan", EnvCapability.NETWORK, true,
        "TCP connect-scan a host (common ports by default, or an explicit capped list). " +
            "Requires explicit user approval."
    ),
    EnvToolDef(
        "ping", EnvCapability.NETWORK, false,
        "Ping a host (ICMP when permitted, TCP fallback) and report reachability/latency."
    ),
    EnvToolDef(
        "bluetooth_devices", EnvCapability.NETWORK, false,
        "List bonded Bluetooth devices (names/addresses/types). Fails with guidance if " +
            "the app lacks the Bluetooth-connect permission."
    ),
    EnvToolDef(
        "wake_on_lan", EnvCapability.NETWORK, true,
        "Send a Wake-on-LAN magic packet to a MAC address (broadcast). Requires approval."
    ),
    EnvToolDef(
        "ssh_exec", EnvCapability.SSH, true,
        "Run a command over SSH on another host (password auth, or a key file from the " +
            "guest workspace). Requires explicit user approval. Host keys are not verified " +
            "unless expectedFingerprint (SHA256 base64) is supplied."
    ),
    EnvToolDef(
        "termux_status", EnvCapability.TERMUX, false,
        "Report whether Termux and Termux:API are installed alongside AndCode, with versions."
    ),
    EnvToolDef(
        "termux_run_command", EnvCapability.TERMUX, true,
        "Dispatch a shell command into Termux via its RUN_COMMAND intent " +
            "(fire-and-forget: output stays inside Termux). Requires explicit user approval."
    )
)

fun envToolByName(name: String): EnvToolDef? = ENV_TOOLS.firstOrNull { it.name == name }
