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
session_stop/status, network_scan, port_scan, ping, bluetooth_devices,
wake_on_lan, ssh_exec, termux_status, termux_run_command. Every capability is behind a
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


def _tool(name: str, description: str, properties: dict, required: list | None = None) -> dict:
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
