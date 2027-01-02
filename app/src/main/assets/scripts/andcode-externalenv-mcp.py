#!/usr/bin/env python3
"""AndCode guest external-environment MCP server (stdlib only).

Forwards tool calls from a PRoot guest agent (OpenCode / Claude Code /
Antigravity) to the native External Environment bridge running inside the
AndCode app as a foreground service. The bridge listens on
http://127.0.0.1:28741 (loopback only) and is guarded by a per-run token
written to /workspace/.and-code/external-env.json in the guest workspace —
other apps on the device cannot read that file (it lives in the host app's
private storage), so they cannot call the bridge.

Tools: adb_devices/connect/pair/disconnect/shell/push/pull/install/input,
usb_devices/inspect/capabilities/request_permission/open/close/claim/release/
control_transfer/bulk_read/bulk_write/session_start/session_read/session_write/
session_stop/status, driver_status, usb_interrupt_read,
serial_ports/open/configure/read/write/close, hid_inspect/read/write/get_report/set_report,
mtp_open/storage/list/pull/close, wifi_backend_status/interfaces, network_scan, port_scan,
ping, bluetooth_devices, wake_on_lan, ssh_exec, termux_status, termux_run_command,
termux_job_start/poll/cancel/cleanup, termux_available_tools, mtp_info/push,
driver_attach/detach, native_stack_status,
flipper_ping/device_info/protobuf_version/storage_info/list/stat/read.
Dangerous tools require acknowledgeDangerous=true. Every capability is behind a
user toggle in AndCode → External Access. Once the user enables a capability
the agent acts autonomously within it — no per-call confirmation — and every
call is recorded in the on-device audit log.

Speaks MCP over stdio (newline-delimited JSON-RPC), same shape as the other
built-in AndCode guest servers. Bridge protocol envelope (both directions):
{"ok": true, "data": ...} or {"ok": false, "error": "..."}.
"""

import http.client
import json
import os
import sys
from pathlib import Path

TOKEN_FILE = Path(
    os.environ.get(
        "ANDCODE_EXTERNAL_ENV_FILE", "/workspace/.and-code/external-env.json"
    )
)
DEFAULT_PORT = 28741
CALL_TIMEOUT_S = 300


class BridgeUnreachable(RuntimeError):
    pass


def _bridge_config() -> tuple[int, str]:
    """Reads {port, token} written by the native service on start."""
    try:
        data = json.loads(TOKEN_FILE.read_text(encoding="utf-8"))
        return int(data.get("port", DEFAULT_PORT)), str(data.get("token", ""))
    except Exception:  # noqa: BLE001 - fall back to defaults; call will fail auth if wrong
        return DEFAULT_PORT, ""


def _call_bridge(tool: str, args: dict) -> str:
    port, token = _bridge_config()
    payload = json.dumps(
        {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "tools/call",
            "params": {"name": tool, "arguments": args or {}},
        }
    )
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=CALL_TIMEOUT_S)
    try:
        conn.request(
            "POST",
            "/mcp",
            body=payload,
            headers={
                "Content-Type": "application/json",
                "X-Env-Token": token,
            },
        )
        response = conn.getresponse()
        raw = response.read().decode("utf-8", errors="replace")
    except OSError as exc:
        raise BridgeUnreachable(
            f"External Environment service is not reachable at 127.0.0.1:{port} "
            f"({exc}). Enable it in AndCode → External Access."
        ) from exc
    finally:
        conn.close()
    parsed = json.loads(raw)
    result = parsed.get("result", {})
    content = result.get("content", [])
    text = "".join(c.get("text", "") for c in content if isinstance(c, dict))
    if result.get("isError"):
        raise BridgeUnreachable(text or "bridge returned an error")
    return text


def _handler(tool: str):
    def run(args: dict) -> str:
        return _call_bridge(tool, args)

    return run


DANGEROUS_TOOLS = {
    "adb_input", "adb_install", "adb_pull", "adb_push", "adb_shell", "driver_attach", "driver_detach", "flipper_storage_read", "hid_set_report", "hid_write", "mtp_close", "mtp_open", "mtp_pull", "mtp_push", "port_scan", "serial_close", "serial_configure", "serial_open", "serial_write", "ssh_exec", "termux_job_cancel", "termux_job_cleanup", "termux_job_start", "termux_run_command", "usb_bulk_read", "usb_bulk_write", "usb_claim_interface", "usb_close", "usb_control_transfer", "usb_interrupt_read", "usb_open", "usb_release_interface", "usb_session_start", "usb_session_stop", "usb_session_write", "wake_on_lan",
}


def _tool(name: str, description: str, properties: dict, required: list | None = None) -> dict:
    # Dangerous tools (mirrors the core catalog flag) require an explicit
    # acknowledgeDangerous=true argument; the bridge router enforces it.
    if name in DANGEROUS_TOOLS:
        properties = {**properties, "acknowledgeDangerous": {"type": "boolean"}}
    schema: dict = {"type": "object", "properties": properties}
    if required:
        schema["required"] = required
    return {"name": name, "description": description, "inputSchema": schema}


_S = {"type": "string"}
_I = {"type": "integer"}

TOOLS = [
    _tool(
        "adb_devices",
        "List ADB endpoints: connected devices (model/serial) and discovered wireless-debugging candidates on the LAN (host:port).",
        {},
    ),
    _tool(
        "adb_connect",
        "Connect to a device's adbd at host:port. Phones: enable Wireless debugging; pair first (adb_pair) or use the IP:port from the Wireless debugging screen. The target may show an 'Allow USB debugging?' prompt the user must accept.",
        {"host": _S, "port": _I},
        ["host", "port"],
    ),
    _tool(
        "adb_pair",
        "Pair with Wireless Debugging using the pairing host:port and the 6-digit code shown on the target device.",
        {"host": _S, "port": _I, "code": _S},
        ["host", "port", "code"],
    ),
    _tool(
        "adb_disconnect",
        "Disconnect an ADB endpoint (host:port).",
        {"endpoint": _S},
        ["endpoint"],
    ),
    _tool(
        "adb_shell",
        "Run a shell command on a connected device (endpoint host:port) and return output.",
        {"endpoint": _S, "command": _S},
        ["endpoint", "command"],
    ),
    _tool(
        "adb_push",
        "Push a file from the guest workspace (localPath like 'notes/x.apk' under /workspace) to remotePath on the device.",
        {"endpoint": _S, "localPath": _S, "remotePath": _S},
        ["endpoint", "localPath", "remotePath"],
    ),
    _tool(
        "adb_pull",
        "Pull remotePath from a connected device into the guest workspace at localPath.",
        {"endpoint": _S, "remotePath": _S, "localPath": _S},
        ["endpoint", "remotePath", "localPath"],
    ),
    _tool(
        "adb_install",
        "Install an APK from the guest workspace (localPath) onto a connected device.",
        {"endpoint": _S, "localPath": _S},
        ["endpoint", "localPath"],
    ),
    _tool(
        "adb_input",
        "Send input to a connected device. type=tap (x,y) | swipe (x,y,x2,y2,durationMs) | text (text) | keyevent (keycode).",
        {
            "endpoint": _S,
            "type": _S,
            "x": _I,
            "y": _I,
            "x2": _I,
            "y2": _I,
            "durationMs": _I,
            "text": _S,
            "keycode": _I,
        },
        ["endpoint", "type"],
    ),
    _tool(
        "usb_devices",
        "Enumerate USB devices with descriptor detail: VID/PID, manufacturer/product, serial when permitted, classes, permission state, interface/endpoint counts and matched profile.",
        {},
    ),
    _tool(
        "usb_inspect",
        "Full descriptor view of one device (selector = deviceName path or VID:PID hex): all interfaces and endpoints (address, direction, transfer type, max packet, interval) as derived from descriptors, profile. No connection opened.",
        {"selector": _S},
        ["selector"],
    ),
    _tool(
        "usb_capabilities",
        "What can be done with a device: matched profile + support status, endpoints grouped by type/direction, permission state, supported operations and honest limitations.",
        {"selector": _S},
        ["selector"],
    ),
    _tool(
        "usb_request_permission",
        "Ask the user (Android dialog) to grant access to a USB device. Blocks until answered or timeoutMs (default 120000). Required before usb_open.",
        {"selector": _S, "timeoutMs": _I},
        ["selector"],
    ),
    _tool(
        "usb_open",
        "Open a USB connection (permission must be granted first) and create a session. Returns sessionId. Re-opening returns the live session.",
        {"selector": _S},
        ["selector"],
    ),
    _tool(
        "usb_close",
        "Close a USB session: stop reader, release interfaces, close connection.",
        {"sessionId": _S},
        ["sessionId"],
    ),
    _tool(
        "usb_claim_interface",
        "Claim an interface by id in a session (required before bulk/interrupt transfers on its endpoints). force=true detaches the kernel driver.",
        {"sessionId": _S, "interfaceId": _I, "force": {"type": "boolean"}},
        ["sessionId", "interfaceId"],
    ),
    _tool(
        "usb_release_interface",
        "Release a claimed interface in a session.",
        {"sessionId": _S, "interfaceId": _I},
        ["sessionId", "interfaceId"],
    ),
    _tool(
        "usb_control_transfer",
        "Control transfer on endpoint 0: requestType/request/value/index + dataHex (OUT) or length (IN). Returns transferred and IN dataHex. No claim needed.",
        {"sessionId": _S, "requestType": _I, "request": _I, "value": _I, "index": _I, "dataHex": _S, "length": _I, "timeoutMs": _I},
        ["sessionId", "requestType", "request"],
    ),
    _tool(
        "usb_bulk_read",
        "Synchronous bulk read from a bulk IN endpoint in a claimed interface. Returns bytesRead + dataHex.",
        {"sessionId": _S, "endpoint": _I, "length": _I, "timeoutMs": _I},
        ["sessionId", "endpoint", "length"],
    ),
    _tool(
        "usb_bulk_write",
        "Synchronous bulk write of dataHex to a bulk OUT endpoint in a claimed interface. Returns bytesWritten.",
        {"sessionId": _S, "endpoint": _I, "dataHex": _S, "timeoutMs": _I},
        ["sessionId", "endpoint", "dataHex"],
    ),
    _tool(
        "usb_session_start",
        "Start continuous receiving on a bulk/interrupt IN endpoint into the session buffer (background thread, returns immediately). Drain with usb_session_read.",
        {"sessionId": _S, "endpoint": _I},
        ["sessionId", "endpoint"],
    ),
    _tool(
        "usb_session_read",
        "Drain up to maxBytes from the session receive buffer. Returns dataHex, byteCount, bufferedRemaining, droppedBytes.",
        {"sessionId": _S, "maxBytes": _I},
        ["sessionId"],
    ),
    _tool(
        "usb_session_write",
        "Write dataHex to a bulk/interrupt OUT endpoint within a session. Returns bytesWritten.",
        {"sessionId": _S, "endpoint": _I, "dataHex": _S, "timeoutMs": _I},
        ["sessionId", "endpoint", "dataHex"],
    ),
    _tool(
        "usb_session_stop",
        "Stop the session reader thread; session and connection stay open, buffered data remains readable.",
        {"sessionId": _S},
        ["sessionId"],
    ),
    _tool(
        "usb_status",
        "USB subsystem status: connected device count and all open sessions (claimed interfaces, reader state, rx/tx counters, last error).",
        {},
    ),
    _tool(
        "network_scan",
        "Discover live hosts on the local network (ARP + TCP probes of common ports across the local /24).",
        {},
    ),
    _tool(
        "port_scan",
        "TCP connect-scan a host (ports: '22,80,443' or '1-1024', capped).",
        {"host": _S, "ports": _S},
        ["host"],
    ),
    _tool(
        "ping",
        "Ping a host (ICMP if permitted, TCP fallback); returns reachability and resolved address.",
        {"host": _S},
        ["host"],
    ),
    _tool(
        "bluetooth_devices",
        "List bonded Bluetooth devices (name/address/type). Fails with guidance if the app lacks Bluetooth permission.",
        {},
    ),
    _tool(
        "wake_on_lan",
        "Send a Wake-on-LAN magic packet to a MAC address (e.g. AA:BB:CC:DD:EE:FF).",
        {"mac": _S},
        ["mac"],
    ),
    _tool(
        "ssh_exec",
        "Run a command over SSH on another host. Auth: password, or keyPath (path inside /workspace). Optional expectedFingerprint (SHA256 base64) pins the host key.",
        {
            "host": _S,
            "port": _I,
            "user": _S,
            "password": _S,
            "keyPath": _S,
            "command": _S,
            "expectedFingerprint": _S,
        },
        ["host", "user", "command"],
    ),
    _tool(
        "termux_status",
        "Report whether Termux and Termux:API are installed alongside AndCode, with versions.",
        {},
    ),
    _tool(
        "termux_run_command",
        "Dispatch a shell command into Termux via RUN_COMMAND intent (fire-and-forget; output stays in Termux).",
        {"command": _S, "workingDir": _S},
        ["command"],
    ),
    _tool(
        "driver_status",
        "Resolved driver for a device (selector = deviceName or VID:PID): profile, driver id/status/operations/lifecycle/notes — IMPLEMENTED vs identification-only vs blocked — plus permission state.",
        {"selector": _S},
        ["selector"],
    ),
    _tool(
        "usb_interrupt_read",
        "One-shot interrupt-IN read on a claimed endpoint (single packet). Returns dataHex + byteCount. Use usb_session_start for streaming.",
        {"sessionId": _S, "endpoint": _I, "maxBytes": _I, "timeoutMs": _I},
        ["sessionId", "endpoint"],
    ),
    _tool(
        "serial_ports",
        "USB serial devices recognized by the bundled usb-serial-for-android drivers (CDC-ACM, FTDI, CP210x, CH34x, Prolific): deviceName, VID/PID, driver label, port count.",
        {},
    ),
    _tool(
        "serial_open",
        "Attach a USB serial port to an open core session (usb_open first). Params: baudRate (115200), dataBits (8), stopBits 1/1.5/2, parity none/odd/even/mark/space.",
        {"sessionId": _S, "baudRate": _I, "dataBits": _I, "stopBits": _S, "parity": _S},
        ["sessionId"],
    ),
    _tool(
        "serial_configure",
        "Re-apply baudRate/dataBits/stopBits/parity on an open serial port.",
        {"sessionId": _S, "baudRate": _I, "dataBits": _I, "stopBits": _S, "parity": _S},
        ["sessionId"],
    ),
    _tool(
        "serial_read",
        "Read up to maxBytes (4096) from an open serial port; timeoutMs (1000). Returns dataHex; 0 bytes = no data yet.",
        {"sessionId": _S, "maxBytes": _I, "timeoutMs": _I},
        ["sessionId"],
    ),
    _tool(
        "serial_write",
        "Write dataHex to an open serial port (blocking, timeoutMs default 5000). Returns bytesWritten.",
        {"sessionId": _S, "dataHex": _S, "timeoutMs": _I},
        ["sessionId", "dataHex"],
    ),
    _tool(
        "serial_close",
        "Close the serial port on a session. The core USB session stays open until usb_close.",
        {"sessionId": _S},
        ["sessionId"],
    ),
    _tool(
        "hid_inspect",
        "Fetch + parse the HID report descriptor of an interface (GET_DESCRIPTOR): report ids with input/output/feature byte lengths, usage page. Cached per session.",
        {"sessionId": _S, "interfaceId": _I},
        ["sessionId", "interfaceId"],
    ),
    _tool(
        "hid_read",
        "One-shot interrupt-IN read from a claimed HID interface. Returns dataHex (+ reportId when report ids in use).",
        {"sessionId": _S, "interfaceId": _I, "timeoutMs": _I},
        ["sessionId", "interfaceId"],
    ),
    _tool(
        "hid_write",
        "Write an Output report (dataHex incl. report-id prefix) to an interrupt-OUT endpoint. Length validated against the parsed descriptor.",
        {"sessionId": _S, "interfaceId": _I, "dataHex": _S, "timeoutMs": _I},
        ["sessionId", "interfaceId", "dataHex"],
    ),
    _tool(
        "hid_get_report",
        "GET_REPORT control transfer: reportType 1=input 2=output 3=feature, reportId, length. Returns dataHex.",
        {"sessionId": _S, "interfaceId": _I, "reportType": _I, "reportId": _I, "length": _I, "timeoutMs": _I},
        ["sessionId", "interfaceId", "length"],
    ),
    _tool(
        "hid_set_report",
        "SET_REPORT control transfer (output=2/feature=3) with dataHex on an interface.",
        {"sessionId": _S, "interfaceId": _I, "reportType": _I, "reportId": _I, "dataHex": _S, "timeoutMs": _I},
        ["sessionId", "interfaceId", "reportType", "dataHex"],
    ),
    _tool(
        "mtp_open",
        "Open an MTP session: creates core session (permission required), claims class-06 interface, OpenSession. Returns sessionId for mtp_* tools.",
        {"selector": _S},
        ["selector"],
    ),
    _tool(
        "mtp_storage",
        "List storage ids (GetStorageIDs) of an open MTP session.",
        {"sessionId": _S},
        ["sessionId"],
    ),
    _tool(
        "mtp_list",
        "List object handles on an MTP storage (GetObjectHandles). Returns count + handles.",
        {"sessionId": _S, "storageId": _I},
        ["sessionId", "storageId"],
    ),
    _tool(
        "mtp_pull",
        "Download one MTP object by handle to workspace localPath, streamed in chunks (large files never fully in memory). Returns bytesWritten.",
        {"sessionId": _S, "handle": _I, "localPath": _S},
        ["sessionId", "handle", "localPath"],
    ),
    _tool(
        "mtp_close",
        "CloseSession + underlying core USB session.",
        {"sessionId": _S},
        ["sessionId"],
    ),
    _tool(
        "wifi_backend_status",
        "External USB Wi-Fi adapter backend status: what stock Android can/cannot do (monitor mode/capture/injection need Root/Shizuku + chipset driver). Honest limits, never faked.",
        {},
    ),
    _tool(
        "wifi_interfaces",
        "Wireless-class USB adapters currently enumerated (VID/PID/profile) plus backend status.",
        {},
    ),
    _tool(
        "termux_job_start",
        "Run a shell command in Termux as a tracked job; retrieve results with termux_job_poll (needs Termux storage access to the job dir).",
        {"command": _S, "timeoutMs": _I},
        ["command"],
    ),
    _tool(
        "termux_job_poll",
        "Poll a Termux job: state (preparing/running/done/timeout/cancelled), exit code, stdout/stderr (64 KiB tail each).",
        {"jobId": _S},
        ["jobId"],
    ),
    _tool(
        "termux_job_cancel",
        "Best-effort cancel of a Termux job (records intent; kill usually blocked by uid boundary). Poll to confirm state.",
        {"jobId": _S},
        ["jobId"],
    ),
    _tool(
        "termux_available_tools",
        "Probe inside Termux which tools exist (termux-usb, termux-* API, lsusb, rtl_sdr, adb). Presence only; termux-usb still needs its own grant in Termux.",
        {},
    ),
    _tool(
        "mtp_info",
        "GetObjectInfo for a handle: filename, format, size, parent. Call before mtp_pull to know the expected size.",
        {"sessionId": _S, "handle": _I},
        ["sessionId", "handle"],
    ),
    _tool(
        "mtp_push",
        "Send a workspace file to MTP storage (streamed). Args: sessionId, storageId, localPath; optional parentHandle, format (int), deviceName.",
        {"sessionId": _S, "storageId": _I, "localPath": _S, "parentHandle": _I, "format": _I, "deviceName": _S},
        ["sessionId", "storageId", "localPath"],
    ),
    _tool(
        "termux_job_cleanup",
        "Delete a finished Termux job directory. Refuses running jobs.",
        {"jobId": _S},
        ["jobId"],
    ),
    _tool(
        "driver_attach",
        "Attach the resolved executable driver to a session (optional driverId; auto-resolved otherwise). One driver per session; conflicts refused.",
        {"sessionId": _S, "driverId": _S, "interfaceId": _I},
        ["sessionId"],
    ),
    _tool(
        "driver_detach",
        "Detach the session's driver (closes serial port / MTP session). Core session stays open.",
        {"sessionId": _S},
        ["sessionId"],
    ),
    _tool(
        "native_stack_status",
        "Native JNI stack design status (RTL-SDR/HackRF/UVC): pinned library, license, capabilities, blockers. Reporting only.",
        {},
    ),
    _tool(
        "flipper_ping",
        "Flipper RPC ping over the open serial port; returns echoed bytes. Requires serial/driver_attach first.",
        {"sessionId": _S, "dataHex": _S, "timeoutMs": _I},
        ["sessionId"],
    ),
    _tool(
        "flipper_device_info",
        "Flipper device-info key/value stream over RPC. Requires serial open.",
        {"sessionId": _S, "timeoutMs": _I},
        ["sessionId"],
    ),
    _tool(
        "flipper_protobuf_version",
        "Flipper RPC protobuf protocol version. Requires serial open.",
        {"sessionId": _S, "timeoutMs": _I},
        ["sessionId"],
    ),
    _tool(
        "flipper_storage_info",
        "Flipper storage total/free for path (default /ext). Requires serial open.",
        {"sessionId": _S, "path": _S, "timeoutMs": _I},
        ["sessionId"],
    ),
    _tool(
        "flipper_storage_list",
        "Streamed Flipper directory listing. Requires serial open.",
        {"sessionId": _S, "path": _S, "timeoutMs": _I},
        ["sessionId"],
    ),
    _tool(
        "flipper_storage_stat",
        "Stat one Flipper path. Requires serial open.",
        {"sessionId": _S, "path": _S, "timeoutMs": _I},
        ["sessionId"],
    ),
    _tool(
        "flipper_storage_read",
        "Download a Flipper file over RPC into workspace localPath (streamed). Requires serial open.",
        {"sessionId": _S, "path": _S, "localPath": _S, "timeoutMs": _I},
        ["sessionId", "path", "localPath"],
    ),
]

HANDLERS = {t["name"]: _handler(t["name"]) for t in TOOLS}


def respond(obj: dict) -> None:
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


def main() -> None:
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError:
            continue
        method = msg.get("method")
        mid = msg.get("id")
        if method == "initialize":
            respond(
                {
                    "jsonrpc": "2.0",
                    "id": mid,
                    "result": {
                        "protocolVersion": msg.get("params", {}).get("protocolVersion", "2024-11-05"),
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": "and-code-externalenv", "version": "1.0.0"},
                    },
                }
            )
        elif method in ("notifications/initialized", "initialized"):
            continue
        elif method == "ping":
            respond({"jsonrpc": "2.0", "id": mid, "result": {}})
        elif method == "tools/list":
            respond({"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}})
        elif method == "tools/call":
            params = msg.get("params", {})
            name = params.get("name")
            args = params.get("arguments", {}) or {}
            handler = HANDLERS.get(name)
            if handler is None:
                respond(
                    {
                        "jsonrpc": "2.0",
                        "id": mid,
                        "result": {
                            "content": [{"type": "text", "text": f"unknown tool: {name}"}],
                            "isError": True,
                        },
                    }
                )
            else:
                try:
                    text = handler(args)
                    respond(
                        {"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": text}]}}
                    )
                except Exception as exc:  # noqa: BLE001 - report any failure to the agent
                    respond(
                        {
                            "jsonrpc": "2.0",
                            "id": mid,
                            "result": {
                                "content": [{"type": "text", "text": f"{type(exc).__name__}: {exc}"}],
                                "isError": True,
                            },
                        }
                    )
        elif mid is not None:
            respond(
                {
                    "jsonrpc": "2.0",
                    "id": mid,
                    "error": {"code": -32601, "message": f"method not found: {method}"},
                }
            )


if __name__ == "__main__":
    main()
