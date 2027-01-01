# Self-Dev integration into upstream AndCode

Status: integrated into the upstream AndCode tree (this repo root **is** AndCode now,
with the engine added). The standalone foundation app from the first pass was replaced
by the real upstream app; its engine (`:core-engine`) and sample packages were kept.

## The scenario, end to end

1. Install an AndCode build that includes `:core-engine` (one foundation APK, built
   with `./gradlew :app:assembleDebug` on a normal dev machine — this sandbox cannot
   reach Gradle/Android SDK downloads, see DELIVERY.md).
2. Open AndCode, start OpenCode (or Claude Code / Antigravity) in any workspace,
   and ask e.g.: «أضف إلى AndCode مدير ملفات متقدماً يحتوي على البحث والفرز والنسخ والنقل والحذف»
   or "add a Pomodoro timer page to AndCode itself".
3. The agent calls the built-in **`and-code-selfdev`** MCP tools:
   `selfdev_validate_feature` → `selfdev_install_feature` (activate) →
   `selfdev_test_feature`. The feature appears in the app under the **Self-Dev drawer
   entry** — no APK reinstall. Updates are a new `feature.json` version;
   `selfdev_rollback_feature` / `selfdev_disable_feature` revert instantly.
4. Anything the DSL cannot express (new permissions/components, native code, core
   Kotlin) is classified `REQUIRES_APK` with reasons — the agent is instructed
   (tool descriptions + AGENTS.md in this repo) not to pretend otherwise.

This is not template-bound: the agent authors arbitrary `feature.json` packages
within the engine's DSL (UI trees, actions, declared tools, permissions catalog).
The headless e2e (`scripts/selfdev_mcp_e2e.py`) proves exactly that path with a
hand-authored "focus-timer" feature that is not one of the built-in templates.

## External Environment bridge (devices / LAN / USB / SSH / Termux)

When the user enables **External Access** (drawer entry), a native foreground
service outside PRoot serves the **`and-code-externalenv`** guest MCP tools
(`adb_devices/connect/pair/shell/push/pull/install/input`, `usb_devices`,
`network_scan`, `port_scan`, `ping`, `bluetooth_devices`, `wake_on_lan`,
`ssh_exec`, `termux_status/termux_run_command`) over a loopback-only,
token-authenticated HTTP endpoint. The guest agent calls them like any other
MCP tools; the native side enforces per-capability switches (the agent then acts
autonomously within enabled ones) and a hash-chained audit log of every call.
Full design, limits and manual test steps: [EXTERNAL_ENV.md](EXTERNAL_ENV.md).

## How the bridge works (same pattern as schedule/settings)

```
Guest (PRoot)                                   Host app (Android)
OpenCode ──MCP stdio──► andcode-selfdev-mcp.py ──files──► .and-code/selfdev-bridge/
 (python3 asset,                                  pending/<id>.json ──poll 800ms──►
  provisioned to /usr/local/bin)                                     │
                                            SelfDevBridge (:core-engine)
                                            → CoreSelfDevEngine → FeatureRegistry
                                            → responses/<id>.json ◄──┘
```

- MCP server asset: `app/src/main/assets/scripts/andcode-selfdev-mcp.py`
  (stdlib-only Python, newline JSON-RPC, same shape as `andcode-schedule-mcp.py`).
- Seeded into every guest agent config by `LocalRuntimeInstaller`
  (`and-code-selfdev`, timeout 120 s) and listed in `AgentMcpConfig.BUILT_IN`.
- Host side: `SelfDevBridge` in `:core-engine` (pure JVM, no Android deps),
  launched from `AndCodeApplication` on the application scope, gated by the same
  foreground-or-runtime-work flow as the schedule/settings bridges.
- Operations: list / get / validate / install(+activate) / create-from-request /
  activate / disable / rollback / test / audit-tail. The packager owns the
  checksum; every mutation is validated, smoke-testable, audited (hash-chained),
  and gated by the **Self-Dev tools toggle** (default on; off ⇒ mutations refused,
  reads still work).

## Files changed vs upstream `e4c280c`

Added:

- `:core-engine` module (registry, validator, sandbox runtime, bridge, agent,
  workspace, JSON, integrity/audit) + its tests (`CoreTests.kt`, 88 checks).
- `feature/selfdev/` — `SelfDevStore`, `SelfDevViewModel`, `SelfDevScreen`,
  `SelfDevFeatureRenderer`, `HttpAiProvider`.
- `app/src/main/assets/scripts/andcode-selfdev-mcp.py` (MCP server),
  `app/src/main/assets/features/*.json` (bundled seed features),
  `features/` at repo root (the same sample packages, for reference),
  `scripts/selfdev_mcp_e2e.py`, `scripts/{setup-toolchain,run-core-tests}.sh`,
  this doc + `docs/AUDIT|ARCHITECTURE|DELIVERY.md`.

Modified (additive only — no upstream behavior removed):

- `settings.gradle.kts` (`include(":core-engine")`), root `build.gradle.kts`
  (kotlin-jvm plugin version), `app/build.gradle.kts` (`implementation(project(":core-engine"))`).
- `ui/navigation/Routes.kt` (`ROUTE_SELFDEV`), `ui/AndCodeApp.kt` (one route),
  `ui/AppDrawerContent.kt` (one drawer row), `res/values/strings.xml` (`selfdev_title`).
- `AndCodeApplication.kt` (`selfDevStore` property + bridge launch next to the
  existing bridges), `LocalRuntimeInstaller.kt` (seed MCP), `AgentMcpConfig.kt`
  (built-in name), `SecureSettingsRepository.kt` + `AppPreferencesRepository.kt`
  (`selfDevToolsEnabled` pref), `AGENTS.md` (agent guidance section).

## Verified here vs still needs a dev machine

Verified in this sandbox (2026-12-31): core engine 88/88 tests; MCP↔bridge↔registry
e2e 10/10 (real Kotlin host process + real Python MCP asset; install/activate/test/
update/rollback from an Arabic request and an agent-authored feature; restart
persistence); new upstream Kotlin syntax-checked (no syntax errors — only
unresolved SDK references, since no Android SDK exists here).

Still required on a normal machine before calling the APK "done":

1. `./gradlew :app:assembleDebug` (needs JDK 17 + Android SDK + Maven/Google access;
   all unreachable from this sandbox — Gradle distribution download fails with
   SSL handshake errors, verified).
2. `./gradlew spotlessApply detekt` (upstream CI lint; our files follow the style
   but were not lint-checked here).
3. On-device smoke test with a real OpenCode session using the prompt above.
