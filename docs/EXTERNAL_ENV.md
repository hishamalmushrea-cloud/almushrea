# External Environment bridge — guest agent ↔ physical world

The in-app agent (OpenCode / Claude Code / Antigravity) runs inside PRoot. PRoot
is a user-space sandbox: the guest can see the bind-mounted `/workspace`, but it
cannot talk ADB to another phone, enumerate USB/OTG devices, scan the LAN, or
SSH out — Android gives the guest process none of that.

The External Environment bridge closes the gap **without weakening PRoot**: a
native Android foreground service (outside PRoot, in the host app process)
exposes external tools over a loopback-only MCP server; the guest agent calls
them through the standard `and-code-externalenv` MCP proxy. Every capability is
behind a user toggle; dangerous operations additionally require a per-call
Approve/Deny decision on the device; everything is audit-logged.

## Architecture

```
Guest (PRoot)                                  Host app (Android, native)
OpenCode ──MCP stdio──► andcode-externalenv-mcp.py
                          │  HTTP 127.0.0.1:28741 + X-Env-Token
                          ▼
                        EnvHttpServer ──► EnvRouter (policy) ──► AndroidEnvExecutor
                          token file:      master switch            ├─ AdbBridge (libadb-android)
                          /workspace/      capability switches       ├─ NetworkTools (sockets, WoL, BT)
                          .and-code/       ConfirmationGate          ├─ sshj (ssh_exec)
                          external-env.    AuditLog (hash-chained)   ├─ UsbManager (enumeration)
                          json (per-run)                             └─ Termux RUN_COMMAND intent
```

| Piece | File |
|---|---|
| Tool catalog + capabilities | `core-engine/.../env/EnvModels.kt` |
| Approval gate (fail-closed, 120 s) | `core-engine/.../env/ConfirmationGate.kt` |
| Policy router (switches → approval → execute → audit) | `core-engine/.../env/EnvRouter.kt` |
| Loopback HTTP/MCP server | `app/.../feature/externalenv/EnvHttpServer.kt` |
| Foreground service + approval notifications | `app/.../feature/externalenv/ExternalEnvService.kt` |
| ADB client (connect/pair/shell/sync/install/input) | `app/.../feature/externalenv/AdbBridge.kt` |
| LAN scan / port scan / ping / WoL / bonded Bluetooth | `app/.../feature/externalenv/NetworkTools.kt` |
| Tool execution (USB list, SSH, Termux, ADB dispatch) | `app/.../feature/externalenv/AndroidEnvExecutor.kt` |
| Settings UI (toggles + audit viewer) | `app/.../feature/externalenv/ExternalEnvView.kt` |
| Guest MCP proxy (stdlib Python) | `app/src/main/assets/scripts/andcode-externalenv-mcp.py` |

### Security model

- **Loopback only.** The server binds `127.0.0.1` exclusively; it is never
  reachable from the LAN or the internet.
- **Per-run token.** On start the service generates a token and writes
  `{port, token}` to `<workspace>/.and-code/external-env.json`. That file lives
  in the host app's private storage — other apps cannot read it — and the guest
  proxy presents it as `X-Env-Token`. The token rotates every service start and
  the file is deleted on stop.
- **Opt-in everything.** Master switch + one switch per capability (ADB / USB /
  Network / SSH / Termux), all default **off**. The service — and therefore the
  listening socket — exists only while the user enables the master switch.
- **Per-call approval for dangerous tools.** `adb_shell`, `adb_push`,
  `adb_pull`, `adb_install`, `adb_input`, `port_scan`, `ssh_exec`,
  `wake_on_lan`, `termux_run_command` post a high-importance notification with
  Approve/Deny actions and block until the user decides (120 s timeout ⇒
  denied). There is no guest-side way to pre-approve or bypass this.
- **Audit.** Every call, approval, denial and refusal is appended to the
  hash-chained `external-env/audit.log` (same chain format as the Self-Dev
  audit) and viewable in the External Access screen. The guest cannot edit it.
- **Workspace confinement.** File arguments (`adb_push`/`adb_pull`/`adb_install`
  paths, SSH `keyPath`) resolve inside the guest workspace via `DevWorkspace`;
  `../` escapes are refused before any device is contacted.
- **No data leaves the device** except to the explicit targets the user
  approves (the ADB endpoint, the SSH host, the LAN hosts probed). Nothing is
  sent to AndCode servers.

## Tools

| Tool | Cap. | Approval | Notes |
|---|---|---|---|
| `adb_devices` | ADB | — | Connected endpoints + mDNS-discovered Wireless Debugging candidates (takes ~4 s). |
| `adb_connect` | ADB | — | `host:port`. Target may show “Allow USB debugging?” — user accepts there. |
| `adb_pair` | ADB | — | Wireless Debugging pairing port + 6-digit code from the target. |
| `adb_disconnect` | ADB | — | Drops one endpoint. |
| `adb_shell` | ADB | ✅ | One-shot `exec:` commands, output returned (30 s cap). |
| `adb_push` | ADB | ✅ | Guest-workspace file → device path (ADB sync protocol). |
| `adb_pull` | ADB | ✅ | Device path → guest-workspace file. |
| `adb_install` | ADB | ✅ | Push APK to `/data/local/tmp` + `pm install -r`. |
| `adb_input` | ADB | ✅ | `tap` / `swipe` / `text` / `keyevent` input injection. |
| `usb_devices` | USB | — | UsbManager enumeration: names, VID/PID, classes, permission state. |
| `network_scan` | Network | — | ARP table + TCP probes (22/53/80/443/5555/8080/8443) over the local /24. |
| `port_scan` | Network | ✅ | Common ports by default; explicit list/range capped at 256 ports. |
| `ping` | Network | — | Reachability + latency (`isReachable`, TCP-style). |
| `bluetooth_devices` | Network | — | Bonded devices; needs the “Devices nearby” permission (requested in-app). |
| `wake_on_lan` | Network | ✅ | Magic packet to broadcast + subnet-directed broadcast, port 9. |
| `ssh_exec` | SSH | ✅ | Password or workspace key file; 60 s read budget, 256 KiB output cap. Host-key fingerprint returned; pin with `expectedFingerprint`. |
| `termux_status` | Termux | — | Whether Termux / Termux:API are installed, versions. |
| `termux_run_command` | Termux | ✅ | RUN_COMMAND intent, background bash `-c`. Fire-and-forget. |

## How to use it

1. In AndCode open the drawer → **External Access**.
2. Turn on **External Environment bridge** (starts the foreground service;
   an ongoing notification appears).
3. Turn on the capabilities you want (e.g. ADB + Network). For
   `bluetooth_devices`, also grant the nearby-devices permission when prompted.
4. Start any guest agent session and ask it to use the tools, e.g.:
   - “List ADB devices and connect to the phone at 192.168.1.45” →
     agent: `adb_devices` → `adb_connect` → `adb_devices` shows model/serial.
   - “Run `getprop ro.build.version.incremental` on that phone” →
     `adb_shell` → you get an Approve notification → output returns to the agent.
   - “Scan my network” → `network_scan` lists live hosts with open ports + MACs.
   - “What USB devices are plugged in?” → `usb_devices`.
5. Approve/Deny dangerous calls from the notification. Denials and timeouts
   return an explicit error to the agent; nothing executes.
6. Turn the master switch off (or swipe the service away) when done — the
   socket closes and the token file is deleted.

### Connecting to another Android phone (Wireless Debugging)

1. Target phone: Settings → System → Developer options → **Wireless debugging**
   on. (Developer options may first need enabling.)
2. In the Wireless debugging screen tap **Pair device with pairing code** —
   it shows an IP, pairing port and 6-digit code. Ask the agent to call
   `adb_pair(host, pairingPort, code)`.
3. Then call `adb_devices`: the connect port for that phone appears under
   `discovered` (mDNS `_adb-tls-connect._tcp`). Call `adb_connect(host, port)`.
   The target shows “Allow USB debugging?” — accept there.
4. `adb_shell` / `adb_install` / `adb_input` now work (with per-call approval).

## Honest limits

- **ADB is network-only in v1.** USB-ADB transport (this phone as USB host to
  another device’s adbd-over-USB) is not wired; Wireless Debugging / Wi-Fi
  adbd (port 5555) is the path. The libadb keypair is generated once and stored
  in app-private storage, so a target’s authorization persists across restarts.
- **USB is enumeration only.** `usb_devices` reports metadata via UsbManager.
  Arbitrary device control (serial/Arduino/ESP32 protocols) needs per-device
  permission grants plus protocol libraries this app does not ship; the agent
  can add such code as a dynamic feature only within the Self-Dev DSL limits —
  real USB drivers require an APK build (see SELFDEV_INTEGRATION.md).
- **SSH host keys are unverified by default** (the actual SHA256 fingerprint is
  returned with every result). Pass `expectedFingerprint` to pin. TOFU would
  need persistent storage + UI; not in v1.
- **Termux bridge is one-way.** RUN_COMMAND is fire-and-forget; output stays
  inside Termux. Termux:API companion tools (`termux-battery-status`,
  `termux-wifi-connectioninfo`, …) are invoked inside Termux, not proxied.
- **`network_scan` is IPv4 /24.** It probes the subnet of the phone’s primary
  IPv4 interface. IPv6 neighbour discovery is not implemented.
- **Bluetooth is bonded-list only.** No scanning/pairing/control; Android
  runtime permission gates even the list.
- **Approvals need notifications.** If notifications are disabled for AndCode,
  dangerous calls simply time out (fail-closed) after 120 s.
- The service is **user-started and user-stopped**; it does not auto-start on
  boot and does not survive force-stop (standard Android behaviour).

## Dependencies added

- `com.github.MuntashirAkon:libadb-android:3.1.1` (JitPack) — in-process ADB
  protocol client (no `adb` binary, no root). Its README warns it has never had
  a security audit; the consent/audit/loopback design above is the mitigation.
- `com.hierynomus:sshj:0.39.0` (Maven Central) — SSH client for `ssh_exec`.

## Verification

- Core engine: `scripts/run-core-tests.sh` covers the router/gate policy
  (master-off refusal, capability-off refusal, approve runs, deny blocks,
  timeout denies, audit events) — desktop-runnable, no device needed.
- Guest proxy: smoke-tested against a stub bridge (initialize, tools/list =
  18 tools, token forwarding, denial surfacing).
- Android compile + on-device behaviour: GitHub Actions `pr-apk-build.yml`
  (label `build-apk` on PR #1). The sandbox cannot build the APK locally.
- Manual on-device checklist: enable bridge → `adb_devices` (empty ok) →
  pair/connect second phone → approve `adb_shell id` → deny one call and
  confirm nothing ran → `network_scan` shows LAN hosts → audit log shows all
  of the above → master off → guest calls fail fast with “not reachable”.
