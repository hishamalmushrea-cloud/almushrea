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
| Executable drivers (pure descriptors + lifecycle state machine) | `core-engine/.../env/UsbDriver.kt` |
| Driver enforcement (one attach per session) | `app/.../feature/usb/UsbDriverManager.kt` |
| Flipper RPC (pure framing/session in core `flipper/` attributed below) | `app/.../feature/usb/FlipperManager.kt` |
| Native JNI stack design model (pure, reporting only) | `core-engine/.../nativestack/NativeStack.kt` |
| USB serial (CDC/FTDI/CP210x/CH34x via usb-serial-for-android, Apache-2.0) | `app/.../feature/usb/SerialPortManager.kt` |
| HID reports (descriptor parse in core `hid/HidDescriptor.kt`) | `app/.../feature/usb/HidManager.kt` |
| MTP subset (codec in core `mtp/MtpCodec.kt`, streaming pull) | `app/.../feature/usb/MtpClient.kt` |
| Termux result-returning jobs (pure script/state in core `termux/TermuxJobs.kt`) | `app/.../feature/externalenv/TermuxJobManager.kt` |
| Wi-Fi adapter backend model (pure) | `core-engine/.../wifi/WifiBackend.kt` |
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
  the file is deleted on stop. The bridge refuses to start with a blank token
  and compares presented tokens in constant time (Phase 2.2). The HTTP layer
  also bounds socket reads (10s timeout), header lines/count, and body size
  (1 MiB), so a stalled local client cannot pin the bridge.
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
| `driver_status` | USB | Resolved executable driver for a device: id/display/status (IMPLEMENTED vs identification-only vs blocked-native vs blocked-privilege)/operations/lifecycle/notes. Identification never implies support. |
| `usb_interrupt_read` | USB | One-shot interrupt-IN packet on a claimed endpoint → dataHex. |
| `serial_ports` | USB | Serial devices the bundled usb-serial-for-android drivers recognize (CDC-ACM, FTDI, CP210x, CH34x, Prolific). |
| `serial_open` | USB | Attach serial port to a core session; baudRate/dataBits/stopBits/parity. |
| `serial_configure` | USB | Re-apply line parameters on an open port. |
| `serial_read` | USB | Read up to maxBytes with timeout → dataHex (0 bytes = no data). |
| `serial_write` | USB | Write dataHex to the port → bytesWritten. |
| `serial_close` | USB | Detach the port (core session stays open). |
| `hid_inspect` | USB | GET_DESCRIPTOR report descriptor, parsed: report ids + input/output/feature byte lengths (cached per session). |
| `hid_read` | USB | One-shot interrupt-IN report (+ reportId when ids in use). |
| `hid_write` | USB | Output report to interrupt-OUT; length validated against the descriptor. |
| `hid_get_report` | USB | GET_REPORT (1=input, 2=output, 3=feature) → dataHex. |
| `hid_set_report` | USB | SET_REPORT for output/feature reports. |
| `mtp_open` | USB | Core session + claim class-06 interface + OpenSession → sessionId. |
| `mtp_storage` | USB | GetStorageIDs. |
| `mtp_list` | USB | GetObjectHandles (count + handles). |
| `mtp_pull` | USB | GetObject streamed to a workspace file (never whole-file in memory) → bytesWritten. |
| `mtp_close` | USB | CloseSession + core session. |
| `wifi_backend_status` | Network | External Wi-Fi adapter backend truth: stock Android can only enumerate; monitor/capture/injection need Root/Shizuku + chipset driver. |
| `wifi_interfaces` | Network | Wireless-class USB adapters enumerated + backend status. |
| `termux_job_start` | Termux | Run a command in Termux as a tracked job (results via files). |
| `termux_job_poll` | Termux | Job state (preparing/running/done/timeout/cancelled), exit code, stdout/stderr tail. |
| `termux_job_cancel` | Termux | Best-effort cancel (uid boundary makes kill usually fail; recorded honestly). |
| `termux_available_tools` | Termux | Probe inside Termux: termux-usb, termux-* API, lsusb, rtl_sdr, adb presence. |
| `mtp_info` | USB | GetObjectInfo: filename/format/size/parent for a handle. |
| `mtp_push` | USB | SendObjectInfo+SendObject: streamed upload from a workspace file → device handle. |
| `termux_job_cleanup` | Termux | Delete a finished job's directory (refuses running jobs; jobs are also pruned past 50). |
| `driver_attach` | USB | Attach the resolved/explicit driver to a session (one per session; conflicts refused). |
| `driver_detach` | USB | Detach the session's driver (closes port / MTP session); core session stays open. |
| `native_stack_status` | USB | RTL-SDR/HackRF/UVC native design: pinned library, license, RX/TX capabilities, blockers. Reporting only. |
| `flipper_ping` | USB | Flipper RPC ping echo over the open serial port. |
| `flipper_device_info` | USB | Flipper device-info key/value stream over RPC. |
| `flipper_protobuf_version` | USB | Flipper RPC protobuf protocol version. |
| `flipper_storage_info` | USB | Flipper storage total/free for a path. |
| `flipper_storage_list` | USB | Streamed Flipper directory listing. |
| `flipper_storage_stat` | USB | Stat one Flipper path. |
| `flipper_storage_read` | USB | Download a Flipper file over RPC into the workspace (streamed). |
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
- **Dangerous tools require an acknowledgement.** Tools flagged dangerous in
  the catalog refuse to run unless the call passes `acknowledgeDangerous=true`
  (agent-side intent confirmation, not a user prompt) and are audited
  distinctly. Everything else runs autonomously once its capability is on.
- **USB subsystem: core + executable drivers (Phase 2/2.1).** One
  core service (`feature/usb/UsbCoreService.kt`) backs both MCP paths:
  descriptor-level discovery/inspect without permission, per-device permission
  requests (Android dialog — the platform requires the user's grant; no
  bypass), connection sessions with claim/release, exact control/bulk
  transfers, and background streaming receive (bulk/interrupt IN via
  `UsbRequest`). Device families are identified by the pure-JVM
  `UsbDriverRegistry` (RTL-SDR, HackRF, Flipper Zero, Arduino, ESP32,
  FTDI/CP210x/CH34x, CDC-serial, HID, MTP, ADB/fastboot gadget functions,
  UVC, storage, wireless, ...). On top, **executable drivers**
  (`UsbDrivers`, core) state plainly what runs today — enforced by
  `UsbDriverManager` (attach/detach lifecycle, one driver per session,
  endpoint-based capability filtering in `driver_status`): USB serial
  (CDC-ACM/FTDI/CP210x/CH34x via usb-serial-for-android **v3.10.0**, pinned
  because 0.5.x tags vanished upstream and v3 adds the I/O manager
  start/stop API), HID reports (full descriptor fetch, PUSH/POP-aware
  parser, multi-packet accumulation), MTP read+write with transaction-id
  verification and size-checked streamed transfers (failed pulls delete the
  partial file), and a Flipper Zero RPC subset (delimited-protobuf framing:
  ping, device info, protobuf version, storage info/list/stat/read) are
  IMPLEMENTED at the protocol-codec level — all unit-tested with mock
  responders, none yet hardware-verified. Phase 2.2 hardening: a physical
  detach invalidates the device's sessions immediately; raw
  claim/transfer tools refuse while a driver owns the session (HID tools
  likewise refuse under a non-HID driver, and one-shot interrupt reads
  refuse while streaming is active); serial IO failures invalidate the
  driver attachment instead of leaving a phantom ATTACHED state; one
  serialized RPC session is cached per Flipper device; a failed MTP push
  drains its final response and best-effort deletes the partial
  device-side object. RTL-SDR/HackRF/UVC remain
  BLOCKED_NATIVE: `native_stack_status` states the pinned libraries,
  licenses, Kotlin↔JNI boundary and blockers, and HackRF transmit is
  designed default-off behind an explicit authorization policy. Query with
  `driver_status` — identification is never presented as support. Hard limits: isochronous transfers are not exposed by Android's
  public USB API (reported by `usb_capabilities`, never faked); sessions do
  not auto-reopen after a physical disconnect — re-run `usb_open` (the system
  permission normally persists); interrupt OUT writes are kernel-dependent
  (streaming is the reliable interrupt path). The USB Hub screen
  (drawer → USB Hub) mirrors the same core state for the user.
- **SSH host keys use trust-on-first-use (Phase 2.2).** The first connection
  to a `host:port` is accepted and its SHA256 fingerprint (OpenSSH format, any
  key type) is persisted in app-private storage outside the guest workspace;
  a later connection presenting a different key is refused. Pass
  `expectedFingerprint` to pin explicitly (takes precedence over the store).
  Every result reports `hostKeyFingerprint`, `hostKeyDecision`
  (FIRST_USE/KNOWN_MATCH/KNOWN_MISMATCH/PINNED_MATCH/PINNED_MISMATCH),
  `hostKeyVerified` and `hostKeyPinned`.
- **Termux: fire-and-forget + result jobs.** Plain `termux_run_command`
  stays fire-and-forget; `termux_job_*` return results via job-directory
  files (Termux needs storage access to AndCode's external files dir —
  without it jobs report TIMEOUT, never hang; a timed-out poll then flags
  the job cancelled so the wrapper stops any still-running command).
  Cancel is real (Phase 2.2): the wrapper runs the command in its own
  session (`setsid` when available) and polls the marker every 0.2s; on
  cancel it SIGTERMs the command's whole process group, waits ~2s, then
  SIGKILLs — grandchildren die with the command. A command tree that
  `setsid`s itself into a new session can still escape (inherent Unix
  limit, documented rather than hidden). Job dirs are pruned
  past 50 finished jobs and deletable via `termux_job_cleanup`.
  `termux_available_tools` reports presence only: **termux-usb is not
  integrated** — it runs inside Termux with its own per-device grant, which
  the host app cannot bestow.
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

- Core engine: `scripts/run-core-tests.sh` — 245 checks, all passing at
  Phase 2.2 (router/gate policy, USB drivers, MTP/Flipper/HID/Termux/SSH
  pure layers, detach/raw-conflict policies, concurrency). Desktop-runnable,
  no device needed. This is a JVM test run, not an APK build.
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
