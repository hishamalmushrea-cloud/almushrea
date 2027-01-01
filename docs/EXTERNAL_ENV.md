# External Environment bridge — guest agent ↔ physical world

The in-app agent (OpenCode / Claude Code / Antigravity) runs inside PRoot. PRoot
is a user-space sandbox: the guest can see the bind-mounted `/workspace`, but it
cannot talk ADB to another phone, enumerate USB/OTG devices, scan the LAN, or
SSH out — Android gives the guest process none of that.

The External Environment bridge closes the gap **without weakening PRoot**: a
native Android foreground service (outside PRoot, in the host app process)
exposes external tools over a loopback-only MCP server; the guest agent calls
them through the standard `and-code-externalenv` MCP proxy. Every capability is
behind a user toggle; once enabled, the agent acts autonomously within it,
and every call is audit-logged.

## Architecture

```
Guest (PRoot)                                  Host app (Android, native)
OpenCode ──MCP stdio──► andcode-externalenv-mcp.py
                          │  HTTP 127.0.0.1:28741 + X-Env-Token
                          ▼
                        EnvHttpServer ──► EnvRouter (policy) ──► AndroidEnvExecutor
                          token file:      master switch            ├─ AdbBridge (libadb-android)
                          /workspace/      capability switches       ├─ NetworkTools (sockets, WoL, BT)
                          .and-code/       AuditLog (hash-chained)   ├─ sshj (ssh_exec)
                          external-env.    AuditLog (hash-chained)   ├─ UsbCoreService (sessions/raw)
                          json (per-run)                             └─ Termux RUN_COMMAND intent
```

| Piece | File |
|---|---|
| Tool catalog + capabilities | `core-engine/.../env/EnvModels.kt` |
| Policy router (switches → execute → audit) | `core-engine/.../env/EnvRouter.kt` |
| Loopback HTTP/MCP server | `app/.../feature/externalenv/EnvHttpServer.kt` |
| Foreground service | `app/.../feature/externalenv/ExternalEnvService.kt` |
| ADB client (connect/pair/shell/sync/install/input) | `app/.../feature/externalenv/AdbBridge.kt` |
| LAN scan / port scan / ping / WoL / bonded Bluetooth | `app/.../feature/externalenv/NetworkTools.kt` |
| Tool execution (USB dispatch to the core service, SSH, Termux, ADB) | `app/.../feature/externalenv/AndroidEnvExecutor.kt` |
| USB core: discovery, permissions, sessions, raw transfers | `app/.../feature/usb/UsbCoreService.kt` |
| Device profiles (pure) + RX buffer/hex helpers (pure) | `core-engine/.../env/UsbProfiles.kt`, `UsbBuffers.kt` |
| USB Hub UI (same core service) | `app/.../feature/usb/UsbHubScreen.kt` |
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
- **Autonomous within enabled capabilities (no per-call prompts).** The
  user's consent boundary is the per-capability switch: once e.g. ADB is
  enabled, the agent runs `adb_shell` / `adb_install` / `adb_input` immediately,
  with no confirmation step — this is the requested hands-free mode. The
  controls are the switches themselves (master off, or a capability off, cuts
  access instantly) plus the audit log below.
- **Audit.** Every call and refusal is appended to the
  hash-chained `external-env/audit.log` (same chain format as the Self-Dev
  audit) and viewable in the External Access screen. The guest cannot edit it.
- **Workspace confinement.** File arguments (`adb_push`/`adb_pull`/`adb_install`
  paths, SSH `keyPath`) resolve inside the guest workspace via `DevWorkspace`;
  `../` escapes are refused before any device is contacted.
- **No data leaves the device** except to the targets of the enabled
  capabilities (the ADB endpoint, the SSH host, the LAN hosts probed). Nothing
  is sent to AndCode servers.

## Tools

| Tool | Cap. | Notes |
|---|---|---|
| `adb_devices` | ADB | Connected endpoints + mDNS-discovered Wireless Debugging candidates (takes ~4 s). |
| `adb_connect` | ADB | `host:port`. Target may show “Allow USB debugging?” — user accepts there. |
| `adb_pair` | ADB | Wireless Debugging pairing port + 6-digit code from the target. |
| `adb_disconnect` | ADB | Drops one endpoint. |
| `adb_shell` | ADB | One-shot `exec:` commands, output returned (30 s cap). |
| `adb_push` | ADB | Guest-workspace file → device path (ADB sync protocol). |
| `adb_pull` | ADB | Device path → guest-workspace file. |
| `adb_install` | ADB | Push APK to `/data/local/tmp` + `pm install -r`. |
| `adb_input` | ADB | `tap` / `swipe` / `text` / `keyevent` input injection. |
| `usb_devices` | USB | Enriched enumeration: VID/PID, names, serial (when permitted), classes, permission, profile, interface/endpoint counts. |
| `usb_inspect` | USB | Full interfaces/endpoints for one device (structure derived from descriptors; raw descriptor bytes are not exposed by Android's public API). No connection opened. |
| `usb_capabilities` | USB | Matched profile, endpoint inventory, supportedNow + limitations. |
| `usb_request_permission` | USB | Android system dialog; waits up to timeoutMs (default 120 s) for the user's answer. |
| `usb_open` | USB | Open connection → sessionId (permission required first). |
| `usb_close` | USB | Stop reader, release interfaces, close connection. |
| `usb_claim_interface` | USB | Claim an interface by id in a session. |
| `usb_release_interface` | USB | Release a claimed interface. |
| `usb_control_transfer` | USB | ep0 control IN/OUT with exact transferred counts + IN dataHex. |
| `usb_bulk_read` | USB | Synchronous bulk IN read → dataHex. |
| `usb_bulk_write` | USB | Synchronous bulk OUT write from dataHex. |
| `usb_session_start` | USB | Background streaming receive (bulk/interrupt IN via UsbRequest) into the session buffer. |
| `usb_session_read` | USB | Drain buffered RX as hex (+ droppedBytes at the 1 MiB cap). |
| `usb_session_write` | USB | Write dataHex to bulk/interrupt OUT endpoint. |
| `usb_session_stop` | USB | Stop the reader; session stays open. |
| `usb_status` | USB | Device count + all sessions (claimed, reader, counters, last error). |
| `network_scan` | Network | ARP table + TCP probes (22/53/80/443/5555/8080/8443) over the local /24. |
| `port_scan` | Network | Common ports by default; explicit list/range capped at 256 ports. |
| `ping` | Network | Reachability + latency (`isReachable`, TCP-style). |
| `bluetooth_devices` | Network | Bonded devices; needs the “Devices nearby” permission (requested in-app). |
| `wake_on_lan` | Network | Magic packet to broadcast + subnet-directed broadcast, port 9. |
| `ssh_exec` | SSH | Password or workspace key file; 60 s read budget, 256 KiB output cap. Host-key fingerprint returned; pin with `expectedFingerprint`. |
| `termux_status` | Termux | Whether Termux / Termux:API are installed, versions. |
| `termux_run_command` | Termux | RUN_COMMAND intent, background bash `-c`. Fire-and-forget. |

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
     `adb_shell` runs immediately (no prompt) → output returns to the agent.
   - “Scan my network” → `network_scan` lists live hosts with open ports + MACs.
   - “What USB devices are plugged in?” → `usb_devices`, then `usb_inspect` for
     descriptor detail. To actually talk to one: `usb_request_permission`
     (you tap Allow in the Android dialog) → `usb_open` → `usb_claim_interface`
     → `usb_bulk_read`/`usb_session_start`+`usb_session_read` → `usb_close`.
5. There are no per-call prompts — the agent acts as soon as a capability is
   enabled. Keep an eye on the audit log (live, below) if you want visibility,
   and flip a capability off to cut it off instantly.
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
4. `adb_shell` / `adb_install` / `adb_input` now work autonomously.

## Honest limits

- **ADB is network-only in v1.** USB-ADB transport (this phone as USB host to
  another device’s adbd-over-USB) is not wired; Wireless Debugging / Wi-Fi
  adbd (port 5555) is the path. The libadb keypair is generated once and stored
  in app-private storage, so a target’s authorization persists across restarts.
- **USB subsystem: discovery + raw sessions, no device protocols yet.** One
  core service (`feature/usb/UsbCoreService.kt`) backs both MCP paths:
  descriptor-level discovery/inspect without permission, per-device permission
  requests (Android dialog — the platform requires the user's grant; no
  bypass), connection sessions with claim/release, exact control/bulk
  transfers, and background streaming receive (bulk/interrupt IN via
  `UsbRequest`). Device families are identified by the pure-JVM
  `UsbDriverRegistry` (RTL-SDR, HackRF, Arduino, ESP32, FTDI/CP210x/CH34x,
  CDC-serial, HID, ADB/fastboot gadget functions, UVC, storage, ...) —
  identification only: serial/SDR/HID/MTP/UVC protocol handlers are future
  drivers. Hard limits: isochronous transfers are not exposed by Android's
  public USB API (reported by `usb_capabilities`, never faked); sessions do
  not auto-reopen after a physical disconnect — re-run `usb_open` (the system
  permission normally persists); interrupt OUT writes are kernel-dependent
  (streaming is the reliable interrupt path). The USB Hub screen
  (drawer → USB Hub) mirrors the same core state for the user.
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
- **No per-call confirmation, by design.** Enabling a capability is the
  consent: the agent can shell, install, scan and ssh immediately. Mitigations
  are the default-off switches, workspace confinement, and the audit log —
  review it regularly, and disable capabilities you are not using.
- The service is **user-started and user-stopped**; it does not auto-start on
  boot and does not survive force-stop (standard Android behaviour).

## Dependencies added

- `com.github.MuntashirAkon:libadb-android:3.1.1` (JitPack) — in-process ADB
  protocol client (no `adb` binary, no root). Its README warns it has never had
  a security audit; the consent/audit/loopback design above is the mitigation.
  The ADB keypair certificate is generated with BouncyCastle (`bcprov-jdk15to18`
  kept; libadb's `bcprov-jdk18on` is excluded module-wide — same classes).
- `com.hierynomus:sshj:0.39.0` (Maven Central) — SSH client for `ssh_exec`.

## Verification

- Core engine: `scripts/run-core-tests.sh` covers the router/gate policy
  (master-off refusal, capability-off refusal, autonomous dangerous-tool
  execution, audit events) — desktop-runnable, no device needed.
- Guest proxy: smoke-tested against a stub bridge (initialize, tools/list =
  18 tools, token forwarding, denial surfacing).
- Android compile + on-device behaviour: GitHub Actions `pr-apk-build.yml`
  (label `build-apk` on PR #1). The sandbox cannot build the APK locally.
- Manual on-device checklist: enable bridge → `adb_devices` (empty ok) →
  pair/connect second phone → run `adb_shell id` (no prompt, output returns) →
  turn the ADB capability off and confirm the next call is refused →
  `network_scan` shows LAN hosts → plug a USB device → `usb_devices` lists it →
  `usb_request_permission` (tap Allow) → `usb_open` → claim a bulk interface →
  one `usb_bulk_read` or `usb_session_start`+`usb_session_read` round-trip
  (device-dependent) → `usb_close` → audit log shows all
  of the above → master off → guest calls fail fast with “not reachable”.
