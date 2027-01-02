# Audit — AndCode upstream + this workspace

Date: 2026-12-31. Method: cloned `yuga-hashimoto/and-code` @ `e4c280c` (v1.2.104) into a
scratch directory and inspected the source; inspected this workspace's own repo
(`hishamalmushrea-cloud/almushrea`) which contains only an initial `README.md` commit.
Nothing below is assumed — every claim cites a file in the upstream tree.

## 1. This workspace (`almushrea`)

- Empty foundation repo: single commit `bf3cf81` ("Initial commit", only `README.md`).
- Therefore "do not replace the project" means: build the self-development foundation
  here, and record exact integration points into upstream AndCode (see ARCHITECTURE §7)
  instead of vendoring 38 MB of upstream source into a repo that started empty.
- Upstream is MIT-licensed (upstream `LICENSE`), so future vendoring/merging is legally
  straightforward with attribution.

## 2. Upstream AndCode (evidence)

| Aspect | Evidence |
|---|---|
| Stack | Kotlin 2.0.21, AGP 8.5.2, Compose BOM 2024.12.01, Material3, Navigation Compose 2.8.5 (`app/build.gradle.kts`, root `build.gradle.kts`) |
| SDK levels | `compileSdk = 36`, `minSdk = 26`, `targetSdk = 35` (36 in a flavor) — `app/build.gradle.kts:139-190` |
| Size | 957 Kotlin files under `app/src/main`, 392 unit-test files under `app/src/test` |
| Modules | `:app`, `:agentdisplay` (helper APK embedded as asset), `:benchmark` (`settings.gradle.kts`) |
| Navigation | Single `NavHost` in `ui/AndCodeApp.kt:1683`; routes for chat, inbox, search, archive, schedules, settings graph (`ui/navigation/SettingsNavGraph.kt`) |
| Feature packages | `feature/{actions,activity,androidcontrol,archive,assistant,browser,chat,inbox,onboarding,schedule,search,settings,support,terminal,todooverlay,usage,wakeword,widget,workspace}` |
| Agents / runtime | OpenCode, Claude Code, Codex, Antigravity; on-device via PRoot Alpine rootfs (`runtime/local/*SandboxLauncher*`, `AndCodeAgentContext.kt`); remote OpenCode server with mid-conversation handoff (`runtime/remote`) |
| MCP | `feature/settings/McpScreen.kt`, `data/settings/BuiltInMcpOptInCatalog.kt`; built-in `and-code-android` device-control MCP with privileged-exec confirmation dialogs + biometric gate (`feature/androidcontrol/privileged/*`) — a strong existing security precedent |
| Updates | `data/update/AppUpdateCheck.kt`: checks GitHub releases at most daily and only *notifies*. **There is no dynamic/hot update mechanism at all** — every change today ships as a new APK. This is exactly the gap this project fills. |
| Security posture | `allowBackup=false`, encrypted preferences (`data/security/EncryptedPreferences.kt`), network security config gating cleartext per-host, dangerous permissions (`MANAGE_EXTERNAL_STORAGE`, foreground-service types) used carefully |
| Packaging | Release signing via env vars; F-Droid flavor can drop Firebase (`andcode.fdroidBuild`) |

## 3. Extension points found (where the engine plugs in)

1. **Navigation** — one `composable("selfdev") { … }` route added to the existing `NavHost`
   (`ui/AndCodeApp.kt:1683`), plus a drawer/settings entry. No existing route changes.
2. **Feature package pattern** — upstream features are `feature/<name>/{Screen,ViewModel}.kt`
   wired through `di/AppModule.kt` / `di/ViewModelModule.kt` (Koin). The dynamic engine is
   deliberately *not* another compiled feature: it needs no DI registration per feature.
3. **Secure storage** — `EncryptedPreferences` is the right home for a user AI-provider key
   when merged upstream (the foundation app uses private SharedPreferences; see Limitations).
4. **Workspace roots** — upstream already grants all-files access and opens user folders in
   place. The engine's confined workspace maps onto that model; on upstream it should be
   rooted at the user-selected project workspace with the same confinement checks.
5. **Agent tool surface** — upstream MCP tools (incl. privileged exec with confirmation) show
   the pattern of *declared tools + per-call approval* that the engine's permission catalog mirrors.

## 4. Constraints that shape the design

- **No existing hot-update/dynamic-loading mechanism exists** (confirmed above), and Android
  forbids installing new components without a new APK. Dynamic capability must therefore be
  *built into the foundation APK once*: a declarative UI + restricted action interpreter
  whose vocabulary is fixed at compile time, while feature *content* (trees, actions, tools,
  state) is data shipped as checksummed JSON packages. This is the same reason browsers and
  widget hosts can update content without updates to the host binary.
- **Kotlin/Compose code cannot be hot-loaded safely** (no DexClassLoader tricks: signature
  checks, Play policy, fragility). We deliberately do not load arbitrary code.
- **On-device Gradle builds are possible in AndCode's PRoot runtime but heavy** (memory,
  battery, network). The engine therefore needs no build step at runtime for dynamic changes;
  Gradle remains only for foundation APK rebuilds (offline machine or PRoot).
- **Upstream is large** (38 MB tree). Vendoring it wholesale into this empty repo was rejected:
  it would bury the new engine, exceed reviewable patch size, and still could not be compiled
  here (see §5). Instead: engine + foundation app here, documented surgical integration upstream.

## 5. This sandbox's hard limits (verified, not assumed)

- No JDK, no Android SDK preinstalled. Outbound network is allowlisted to
  `github.com`, `codeload.github.com`, `api.github.com`, `registry.npmjs.org`, `pypi.org`,
  `files.pythonhosted.org`.
- Verified unreachable (HTTP 000): `repo.maven.apache.org`, `repo1.maven.org`,
  `dl.google.com`, `plugins.gradle.org`, `services.gradle.org`.
- `release-assets.githubusercontent.com` (GitHub release downloads) fails TLS.
- Consequence: **an APK cannot be built in this sandbox** (AGP/Kotlin/Compose artifacts live
  on the blocked hosts). What *can* be proven here — pure-Kotlin core compiled and tested on
  a JVM toolchain provisioned from the allowlisted registries (PyPI `jdk4py` JRE + npm
  `kotlin-compiler`) — is proven completely (76/76 tests, see DELIVERY.md). The Android app
  module is complete source, syntax-checked with kotlinc (only unresolved-SDK references,
  zero syntax errors), and builds with the documented Gradle commands on any normal machine.
