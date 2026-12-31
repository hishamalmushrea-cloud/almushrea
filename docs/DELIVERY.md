# Delivery report

Date: 2026-12-31. Branch: `arena/f7df23a8-almushrea` (local only — **nothing pushed**, per instructions).

## What actually works and was tested here

The complete self-development cycle runs in the pure-Kotlin engine (`core-engine/`),
compiled with kotlinc (provisioned via `scripts/setup-toolchain.sh`) and exercised by a
76-check test harness (`core-engine/src/test/.../CoreTests.kt`, run via
`scripts/run-core-tests.sh`). Latest full run: **76 passed, 0 failed** (fully offline).

Proven end-to-end (not mocked — temp directories, real files, real JVM processes):

1. **NL request → feature → activation without reinstall.** Arabic request
   "أضف مدير ملفات متقدماً، مع إمكانية البحث والفرز والنسخ والنقل." → plan `DYNAMIC`
   (intent `file-manager`) → package generated + checksummed → staged in dev workspace →
   validated → smoke-tested → activated. Calculator and notes likewise (Arabic + English).
2. **The activated features actually work**: file list/search(filter)/copy/move executed
   against real files in the confined workspace; calculator UI button evaluates `2+3*4=14`
   through the safe evaluator; notes persist across runtime instances via `state.persist`.
3. **Restart persistence (two real processes)**: process 1 develops+activates 3 features;
   a second JVM process boots the same store and finds all 3 ACTIVE with the audit chain
   intact (16–17 entries). Reproduced by `scripts/run-core-tests.sh demo`.
4. **Updates + rollback without reinstall**: install v1.1.0 → activate (v1.0.0 RETIRED,
   retained) → rollback restores v1.0.0. Same-version-different-bytes ⇒ conflict rejected.
5. **Update an existing dynamic feature by NL** ("Update Quick Notes…") → intent
   `modify:notes-quick`, version bumped 1.0.0 → 1.1.0, activated.
6. **APK-boundary honesty**: "أضف صلاحية CAMERA جديدة وعدّل AndroidManifest.xml" →
   `REQUIRES_APK` with reasons, no package generated, nothing activated.
7. **Security gates all firing**: unknown permission rejected; `http://` openUrl rejected
   (validator + runtime); `host` action in UI rejected; tool called without its permission
   denied at runtime even if validation were bypassed; 3 faults ⇒ quarantine refuses work;
   step budget stops runaway scripts; `../` workspace escapes rejected; on-disk tampering
   after install ⇒ activation refused + QUARANTINED; audit-log tampering detected by the
   hash chain; bogus AI-provider output falls back to the local planner (and valid AI
   output is used only after passing every gate).
8. **Arabic robustness**: intent matching is spelling-insensitive (آ/أ/إ/ا، ة/ه، harakat) —
   tests cover plain-alef and diacritic-laden variants. (Also discovered live: a POSIX
   locale mangles Arabic argv bytes; the demo sets a UTF-8 locale. In the Android UI text
   comes from an EditText, so this is a CLI/shell artifact, documented in AUDIT.md.)

## What was built

| Area | Files |
|---|---|
| Core engine (pure Kotlin, zero dependencies) | `core-engine/src/main/kotlin/com/almushrea/selfdev/{json,model,security,workspace,validation,registry,runtime,agent,host}` |
| Tests | `core-engine/src/test/kotlin/com/almushrea/selfdev/CoreTests.kt` (76 checks) |
| Android app (foundation APK) | `app/` — MainActivity, SelfDevApp screens (Features home, dynamic feature renderer, Self-Dev Studio with plan/execute/activate/rollback/disable + audit viewer + AI-provider settings), SelfDevStore, HttpAiProvider |
| Bundled dynamic features | `features/{file-manager-lite,calculator-lite,notes-quick}/feature.json` (agent-generated, checksummed), copied into `app/src/main/assets/features/` as seeds |
| Gradle | root/settings/app/core-engine build scripts, wrapper (gradle-8.9), `gradle.properties` |
| Tooling | `scripts/setup-toolchain.sh`, `scripts/run-core-tests.sh` (tested end-to-end from a clean provision) |

## What could NOT be executed in this sandbox (honest limits)

- **APK build**: impossible here — the sandbox network allowlist blocks `dl.google.com`
  and Maven Central (verified HTTP 000; see AUDIT.md §5). The Android module is complete
  source and was syntax-checked with kotlinc: **zero syntax errors**; all remaining
  diagnostics are unresolved Android-SDK/Compose references that exist only because no SDK
  is present. It has **not** been compiled against the real SDK or run on a device/emulator.
  First build on a normal machine:
  ```
  # JDK 17 + Android SDK platform 35 installed, then:
  ./gradlew :app:assembleDebug
  ```
- **Upstream merge**: upstream AndCode source was audited but not vendored (this repo started
  empty; upstream is 38 MB). `docs/ARCHITECTURE.md` §7 gives the exact additive integration
  (new module + one NavHost route + one feature package; no upstream deletions/changes).
- Android-specific behavior (Activity lifecycle, assets seeding on device, Toasts/intents
  from the renderer) is implemented but unverified until run on a device — only the engine
  semantics beneath it are test-proven.

## Dynamic vs APK-required (summary)

- **Dynamic now**: pages/UI in the DSL, agent tools over `files.*`/`calc.eval` primitives,
  workspace file operations (list/search/sort/copy/move/read/delete), notes/calculator/
  custom pages, NL updates to dynamic features, per-feature state persistence, rollback/disable.
- **Needs new foundation APK**: Manifest edits, new Android permissions/components,
  native libraries, new Gradle dependencies, core Kotlin changes. The agent classifier
  detects these from the request and explains why instead of pretending.

## Cost / offline

Zero mandatory cost: no paid libraries, no hosted service, no required API. The AI provider
is optional and user-configured (any OpenAI-compatible endpoint, including a free/local one);
offline local planning is the default. Dynamic features keep working with no network.

## Suggested next steps (in order)

1. Build `:app:assembleDebug` on a dev machine, install on a device, run the Studio demo.
2. Vendor as module into upstream AndCode per ARCHITECTURE §7; switch AI key storage to
   upstream `EncryptedPreferences`.
3. Add multi-screen navigation inside features (`navigate` already exists in the DSL; the
   renderer currently stays on the entry screen — extend with a screen map in the manifest).
4. Optional: layer a sandboxed JS engine behind the same permission catalog for richer logic.
