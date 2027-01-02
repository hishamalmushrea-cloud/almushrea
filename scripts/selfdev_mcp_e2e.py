#!/usr/bin/env python3
"""End-to-end proof of the guest-agent bridge, headlessly.

Spawns the real Kotlin host bridge (CliHost `bridge` mode, the same SelfDevBridge
the Android app launches) and the real MCP server asset
(app/src/main/assets/scripts/andcode-selfdev-mcp.py), then drives it exactly as
OpenCode would over stdio JSON-RPC:

  initialize -> tools/list -> validate -> install a brand-new agent-authored
  feature (not one of the built-in templates) -> test it -> create a feature
  from an Arabic natural-language request -> update + rollback -> list ->
  restart the host process and confirm the feature is still ACTIVE.

Usage: python3 scripts/selfdev_mcp_e2e.py <selfdev-tests.jar> <workdir>
Requires: java on PATH, python3. Exit code 0 only if every check passes.
"""

import json
import os
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FAILURES = []


def check(name: str, cond: bool, detail: str = "") -> None:
    print(("  PASS " if cond else "  FAIL ") + name + (f"  {detail}" if detail and not cond else ""), flush=True)
    if not cond:
        FAILURES.append(name)


class Mcp:
    def __init__(self, proc):
        self.proc = proc
        self.next_id = 0

    def call(self, method, params=None):
        self.next_id += 1
        msg = {"jsonrpc": "2.0", "id": self.next_id, "method": method}
        if params is not None:
            msg["params"] = params
        self.proc.stdin.write(json.dumps(msg) + "\n")
        self.proc.stdin.flush()
        line = self.proc.stdout.readline()
        if not line:
            raise RuntimeError(f"MCP server closed stdout during {method}")
        return json.loads(line)

    def tool(self, name, arguments=None):
        resp = self.call("tools/call", {"name": name, "arguments": arguments or {}})
        result = resp.get("result", {})
        text = "".join(c.get("text", "") for c in result.get("content", []))
        return result.get("isError", False), text


FOCUS_FEATURE = {
    "id": "focus-timer",
    "name": "Focus Timer",
    "version": "1.0.0",
    "coreApi": ">=1.0.0,<2.0.0",
    "description": "Agent-authored focus timer (not a built-in template).",
    "permissions": ["ui.render", "files.list:workspace", "state.persist"],
    "tools": [
        {
            "name": "files.list",
            "description": "List focus-session notes in the engine workspace.",
            "permission": "files.list:workspace",
            "script": [
                {
                    "do": "host",
                    "name": "files.list",
                    "args": {"path": "", "sort": "asc"},
                    "into": "entries",
                },
                {"do": "set", "key": "result", "value": {"$state": "entries"}},
            ],
        }
    ],
    "initialState": {"seconds": 0, "entries": []},
    "ui": {
        "type": "column",
        "children": [
            {"type": "text", "text": "Focus Timer", "props": {"size": "title", "bold": True}},
            {"type": "text", "props": {"bindState": "seconds"}},
            {
                "type": "button",
                "text": "Start 25:00",
                "onClick": [
                    {"do": "increment", "key": "seconds", "by": 1500},
                    {"do": "toast", "text": "Focus started"},
                ],
            },
            {"type": "list", "props": {"itemsState": "entries", "emptyText": "No session notes yet."}},
        ],
    },
}


def main() -> int:
    jar = Path(sys.argv[1]).resolve()
    work = Path(sys.argv[2]).resolve()
    work.mkdir(parents=True, exist_ok=True)
    registry_root = work / "registry"
    engine_ws = work / "engine-ws"
    guest_ws = work / "guest-ws"
    engine_ws.mkdir(parents=True, exist_ok=True)
    (engine_ws / "session-note.txt").write_text("deep work\n", encoding="utf-8")
    bridge_dir = guest_ws / ".and-code" / "selfdev-bridge"

    env = dict(os.environ, LANG="C.UTF-8", LC_ALL="C.UTF-8")
    host = subprocess.Popen(
        [
            "java", "-cp", str(jar), "com.almushrea.selfdev.host.CliHost",
            "bridge", str(registry_root), str(engine_ws), str(guest_ws), "180",
        ],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=env,
    )
    mcp_env = dict(env, ANDCODE_SELFDEV_BRIDGE_DIR=str(bridge_dir))
    server = subprocess.Popen(
        ["python3", str(ROOT / "app/src/main/assets/scripts/andcode-selfdev-mcp.py")],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, env=mcp_env,
    )
    try:
        # Wait for the bridge to announce itself (stdin of host is a pipe we keep open).
        time.sleep(1.0)
        mcp = Mcp(server)

        init = mcp.call("initialize", {"protocolVersion": "2024-11-05"})
        check("mcp-initialize", init.get("result", {}).get("serverInfo", {}).get("name") == "and-code-selfdev", str(init))

        ping = mcp.call("ping")
        check("mcp-ping", ping.get("result") == {}, str(ping))

        tools = mcp.call("tools/list").get("result", {}).get("tools", [])
        names = {t["name"] for t in tools}
        check(
            "mcp-tools-list",
            {"selfdev_install_feature", "selfdev_create_from_request", "selfdev_rollback_feature"} <= names,
            str(sorted(names)),
        )

        is_err, text = mcp.tool("selfdev_validate_feature", {"featureJson": json.dumps(FOCUS_FEATURE)})
        check("mcp-validate-agent-authored", not is_err and '"valid": true' in text, text[:200])

        is_err, text = mcp.tool(
            "selfdev_install_feature",
            {"featureJson": json.dumps(FOCUS_FEATURE), "activate": True},
        )
        check("mcp-install-and-activate", not is_err and "focus-timer" in text, text[:300])

        is_err, text = mcp.tool(
            "selfdev_test_feature",
            {"featureId": "focus-timer", "toolName": "files.list", "toolArgs": {"path": ""}},
        )
        check("mcp-test-tool", not is_err and "session-note.txt" in text, text[:300])

        is_err, text = mcp.tool(
            "selfdev_create_from_request",
            {"request": "اضف اله حاسبه بسيطه", "autoActivate": True},
        )
        check("mcp-create-from-arabic-request", not is_err and "DYNAMIC" in text and "calculator-lite" in text, text[:300])

        v2 = dict(FOCUS_FEATURE, version="1.1.0", description="v2 via MCP")
        is_err, text = mcp.tool(
            "selfdev_install_feature",
            {"featureJson": json.dumps(v2), "activate": True},
        )
        check("mcp-update-v2", not is_err and "1.1.0" in text, text[:300])

        is_err, text = mcp.tool("selfdev_rollback_feature", {"featureId": "focus-timer"})
        check("mcp-rollback", not is_err and '"activeVersion": "1.0.0"' in text, text[:300])

        is_err, text = mcp.tool("selfdev_list_features", {})
        check("mcp-list", not is_err and "focus-timer" in text and "calculator-lite" in text, text[:300])
    finally:
        server.terminate()
        try:
            server.wait(timeout=5)
        except subprocess.TimeoutExpired:
            server.kill()
        host.terminate()
        try:
            host.wait(timeout=10)
        except subprocess.TimeoutExpired:
            host.kill()

    # Restart proof: a brand-new host process still sees the feature ACTIVE.
    boot = subprocess.run(
        ["java", "-cp", str(jar), "com.almushrea.selfdev.host.CliHost", "boot", str(registry_root)],
        capture_output=True, text=True, env=env, timeout=60,
    )
    check(
        "restart-still-active",
        "focus-timer active=1.0.0" in boot.stdout and "audit chain: OK" in boot.stdout,
        boot.stdout[-400:],
    )

    print(f"\nMCP E2E: {'ALL PASS' if not FAILURES else 'FAILURES: ' + ', '.join(FAILURES)}")
    return 1 if FAILURES else 0


if __name__ == "__main__":
    raise SystemExit(main())
