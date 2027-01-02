#!/usr/bin/env python3
"""AndCode guest self-development MCP server (stdlib only).

Bridges the guest agent (OpenCode / Claude Code / Antigravity) to the AndCode app's
dynamic feature engine, so an agent working inside AndCode can develop AndCode
itself: author a new dynamic feature, validate it, test it, activate it inside the
installed app, update it, roll it back or disable it — with no APK reinstall.

- Agents run inside the app's embedded Linux guest, where the engine's registry
  (in the app's private storage) is unreachable. This server routes every
  ``selfdev_*`` call through a request/response file bridge under the workspace
  (``/workspace/.and-code/selfdev-bridge``). The app polls ``pending/``, executes
  the operation against its real feature registry, and drops the reply into
  ``responses/``. (Same pattern as andcode-schedule-mcp.py; the host side is
  SelfDevBridge in :core-engine.)

Dynamic feature format (feature.json) — the agent authors this, the host gates it:

  {
    "id": "my-feature",                 # ^[a-z][a-z0-9-]{2,63}$
    "name": "My Feature",
    "version": "1.0.0",                 # semver; same id+version with new content is refused
    "coreApi": ">=1.0.0,<2.0.0",
    "description": "…",
    "permissions": ["ui.render", …],    # closed catalog, see below
    "tools": [                          # tools this feature exposes to agents
      {"name": "files.list", "description": "…",
       "permission": "files.list:workspace",
       "script": [
         {"do": "host", "name": "files.list",
          "args": {"path": {"$arg": "path"}, "sort": "asc"}, "into": "entries"},
         {"do": "set", "key": "result", "value": {"$state": "entries"}}
       ]}
    ],
    "initialState": {"entries": []},
    "ui": {"type": "column", "children": [ … ]}
  }

UI node types: column, row, text (props: size/bold/bindState), button,
textField/searchField (props: hint; edits mirror to state key "input:<nodeId>"),
list (props: itemsState, emptyText), card, divider, chip, icon (props: name).
Button "onClick" is a list of actions:
  {"do":"set","key":K,"value":V}        {"do":"append","key":K,"value":V}
  {"do":"clear","key":K}                {"do":"increment","key":K,"by":N}
  {"do":"toast","text":T}               {"do":"navigate","screen":S}
  {"do":"tool","name":T,"args":{…}}     {"do":"openUrl","url":"https://…"}
Values may reference {"$state":"key"}, {"$input":"nodeId"}, {"$arg":"name"}.
Permission catalog (closed): ui.render, files.list:workspace,
files.read:workspace, files.write:workspace, state.persist, calc.eval,
net.openUrl. Host primitives (only inside a tool script whose permission
matches): files.list, files.read, files.write, files.copy, files.move,
files.delete, calc.eval.

Unrestricted tier (requires the owner's "Full agent permissions" toggle in
the Self-Dev screen; refused while it is off): files.list:guest,
files.read:guest, files.write:guest (the /workspace tree you are working in),
device.info:read, usb.list:devices, app.open:launch. Primitives:
guest.list/read/write/copy/move/delete, device.info, usb.list,
intent.openApp{package}. USB is enumeration/metadata only (no arbitrary
device control). Source work: call selfdev_prepare_source_workspace to copy
the AndCode source tree into /workspace/andcode-source, read/edit it there,
and — for changes the DSL cannot express — provision a JDK/Android SDK into
this guest, build an APK, and ask the user to install it (the running app
cannot silently replace itself).
The "checksum" field is optional: the host packager computes it. Anything that
needs new Android components/permissions, native code or core Kotlin changes
cannot be expressed here and needs a new APK instead.

Speaks MCP over stdio (newline-delimited JSON-RPC) with no third-party deps so
it runs on the bare runtime rootfs python3.
"""

import json
import os
import sys
import time
import uuid
from pathlib import Path

BRIDGE_ROOT = Path(
    os.environ.get("ANDCODE_SELFDEV_BRIDGE_DIR", "/workspace/.and-code/selfdev-bridge")
)
PENDING_DIR = BRIDGE_ROOT / "pending"
RESPONSES_DIR = BRIDGE_ROOT / "responses"

RESPONSE_TIMEOUT_S = 90
POLL_INTERVAL_S = 0.3


class BridgeError(RuntimeError):
    pass


def _write_atomic(file: Path, payload: dict) -> None:
    file.parent.mkdir(parents=True, exist_ok=True)
    tmp = file.with_name(file.name + ".tmp")
    tmp.write_text(json.dumps(payload), encoding="utf-8")
    os.replace(tmp, file)


def _call(op: str, args: dict) -> str:
    """Writes a request for the AndCode app and waits for its reply."""
    PENDING_DIR.mkdir(parents=True, exist_ok=True)
    request_id = uuid.uuid4().hex
    _write_atomic(
        PENDING_DIR / f"{request_id}.json",
        {
            "op": op,
            "args": args or {},
            "createdAtMs": int(time.time() * 1000),
        },
    )
    response_file = RESPONSES_DIR / f"{request_id}.json"
    deadline = time.monotonic() + RESPONSE_TIMEOUT_S
    while time.monotonic() < deadline:
        if response_file.is_file():
            payload = json.loads(response_file.read_text(encoding="utf-8"))
            try:
                response_file.unlink()
            except OSError:
                pass
            if payload.get("ok"):
                return json.dumps(payload.get("data"), ensure_ascii=False, indent=2)
            raise BridgeError(payload.get("error") or "the app rejected the request")
        time.sleep(POLL_INTERVAL_S)
    raise BridgeError(f"no reply from the AndCode app within {RESPONSE_TIMEOUT_S} s")


def tool_list_features(args: dict) -> str:
    return _call("listFeatures", args)


def tool_get_feature(args: dict) -> str:
    return _call("getFeature", args)


def _with_package_json(args: dict) -> dict:
    """The tool schema calls it featureJson; the bridge op calls it packageJson."""
    mapped = dict(args)
    if "featureJson" in mapped and "packageJson" not in mapped:
        mapped["packageJson"] = mapped.pop("featureJson")
    return mapped


def tool_validate_feature(args: dict) -> str:
    return _call("validatePackage", _with_package_json(args))


def tool_install_feature(args: dict) -> str:
    return _call("installPackage", _with_package_json(args))


def tool_create_from_request(args: dict) -> str:
    return _call("createFromRequest", args)


def tool_activate_feature(args: dict) -> str:
    return _call("activateFeature", args)


def tool_disable_feature(args: dict) -> str:
    return _call("disableFeature", args)


def tool_rollback_feature(args: dict) -> str:
    return _call("rollbackFeature", args)


def tool_test_feature(args: dict) -> str:
    return _call("testFeature", args)


def tool_audit_tail(args: dict) -> str:
    return _call("auditTail", args)


def tool_prepare_source_workspace(args: dict) -> str:
    return _call("prepareSourceWorkspace", args)


FEATURE_JSON_HINT = (
    "featureJson is a feature.json manifest for AndCode's dynamic feature engine. "
    "Required: id, name, version, coreApi, permissions, ui. Optional: description, tools, "
    "initialState. The checksum field is computed by the host packager, so omit it. "
    "Permissions (closed catalog): ui.render, files.list:workspace, files.read:workspace, "
    "files.write:workspace, state.persist, calc.eval, net.openUrl. Unrestricted tier (needs the owner's Full-permissions toggle): files.list:guest, files.read:guest, files.write:guest, device.info:read, usb.list:devices, app.open:launch. UI nodes: column, row, "
    "text, button, textField, searchField, list, card, divider, chip, icon. Button onClick "
    "actions: set/append/clear/increment/toast/navigate/tool/openUrl with values or "
    "{\"$state\":\"key\"}, {\"$input\":\"nodeId\"}, {\"$arg\":\"name\"} references. Tools expose "
    "script actions; a tool script may call exactly one host primitive matching its "
    "permission: files.list/files.read/files.write/files.copy/files.move/files.delete/calc.eval, or on the unrestricted tier guest.list/guest.read/guest.write/guest.copy/guest.move/guest.delete/device.info/usb.list/intent.openApp "
    "via {\"do\":\"host\",\"name\":…,\"args\":{…},\"into\":\"stateKey\"}."
)

TOOLS = [
    {
        "name": "selfdev_list_features",
        "description": "List every dynamic feature installed in AndCode with its versions, states and active version.",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "selfdev_get_feature",
        "description": "Return one installed dynamic feature's manifest, permissions, tools and version states. Use manifestJson to author an updated version.",
        "inputSchema": {
            "type": "object",
            "properties": {"featureId": {"type": "string"}},
            "required": ["featureId"],
        },
    },
    {
        "name": "selfdev_validate_feature",
        "description": "Validate a candidate feature.json against all host gates (format, core API, permissions, UI tree, tool scripts) without installing it. Returns per-check results and the packaged JSON with checksum.",
        "inputSchema": {
            "type": "object",
            "properties": {"featureJson": {"type": "string", "description": FEATURE_JSON_HINT}},
            "required": ["featureJson"],
        },
    },
    {
        "name": "selfdev_install_feature",
        "description": "Install a feature.json into AndCode (checksum is computed by the host packager; validation gates must pass). With activate=true the feature goes live in the installed app immediately, no APK reinstall. Same id+version with different content is refused as a version conflict.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "featureJson": {"type": "string", "description": FEATURE_JSON_HINT},
                "activate": {"type": "boolean", "description": "Activate right after installing (default false)."},
            },
            "required": ["featureJson"],
        },
    },
    {
        "name": "selfdev_create_from_request",
        "description": "Ask the app's built-in Self-Development Agent to plan and generate a feature from a natural-language request (Arabic or English), optionally activating it. Returns the classification: DYNAMIC, or REQUIRES_APK with reasons when the request needs a new app build.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "request": {"type": "string"},
                "autoActivate": {"type": "boolean"},
            },
            "required": ["request"],
        },
    },
    {
        "name": "selfdev_activate_feature",
        "description": "Activate an installed (validated) feature version inside AndCode. The previous active version is retired and kept for rollback.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "featureId": {"type": "string"},
                "version": {"type": "string", "description": "Semver to activate; omit for the newest."},
            },
            "required": ["featureId"],
        },
    },
    {
        "name": "selfdev_disable_feature",
        "description": "Disable the active version of a dynamic feature (kept on disk; can be re-activated or rolled back to).",
        "inputSchema": {
            "type": "object",
            "properties": {"featureId": {"type": "string"}},
            "required": ["featureId"],
        },
    },
    {
        "name": "selfdev_rollback_feature",
        "description": "Roll a feature back to its previous active version, integrity-checked from disk.",
        "inputSchema": {
            "type": "object",
            "properties": {"featureId": {"type": "string"}},
            "required": ["featureId"],
        },
    },
    {
        "name": "selfdev_test_feature",
        "description": "Smoke-test an active feature by invoking its declared tools against the confined engine workspace. Omit toolName to test every tool. Returns faults and outputs.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "featureId": {"type": "string"},
                "toolName": {"type": "string"},
                "toolArgs": {"type": "object", "description": "String arguments for the tool, e.g. {\"path\": \"\"}."},
            },
            "required": ["featureId"],
        },
    },
    {
        "name": "selfdev_prepare_source_workspace",
        "description": "Copy the full AndCode source tree into /workspace/andcode-source so you can READ and EDIT the host app's own code (idempotent per app version). Editing the copy does not change the installed app: core changes take effect only after building an APK (provision JDK/Android SDK in this guest, e.g. via the app's tool groups, then ./gradlew :app:assembleGithubDebug) and the user installing it. For DSL-expressible features prefer install/activate instead.",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "selfdev_audit_tail",
        "description": "Return the latest self-development audit entries (installs, activations, rollbacks, quarantines).",
        "inputSchema": {
            "type": "object",
            "properties": {"limit": {"type": "integer"}},
        },
    },
]

HANDLERS = {
    "selfdev_list_features": tool_list_features,
    "selfdev_get_feature": tool_get_feature,
    "selfdev_validate_feature": tool_validate_feature,
    "selfdev_install_feature": tool_install_feature,
    "selfdev_create_from_request": tool_create_from_request,
    "selfdev_activate_feature": tool_activate_feature,
    "selfdev_disable_feature": tool_disable_feature,
    "selfdev_rollback_feature": tool_rollback_feature,
    "selfdev_test_feature": tool_test_feature,
    "selfdev_audit_tail": tool_audit_tail,
    "selfdev_prepare_source_workspace": tool_prepare_source_workspace,
}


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
                        "serverInfo": {"name": "and-code-selfdev", "version": "1.0.0"},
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
