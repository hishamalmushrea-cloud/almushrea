# Architecture — AndCode Self-Developing Foundation

Hybrid design: a small, stable **Core** compiled into the foundation APK once, plus a
**Dynamic Feature Engine** whose features are data (checksummed JSON packages) loaded,
validated, activated, rolled back and quarantined entirely on-device — no APK reinstall,
no server, works offline.

```
┌────────────────────────────────────────────────────────────────────────┐
│ Foundation APK (installed once)                                        │
│                                                                        │
│  Android shell (app/)            Core engine (core-engine/, pure JVM)  │
│  ┌────────────────────┐          ┌──────────────────────────────────┐  │
│  │ MainActivity       │          │ FeatureRegistry  lifecycle/store │  │
│  │ SelfDevApp screens │◄────────►│ FeatureValidator gates           │  │
│  │ FeatureRenderer    │  calls   │ DynamicRuntime sandbox           │  │
│  │ HttpAiProvider     │          │ SelfDevelopmentAgent (NL→plan)   │  │
│  │ SelfDevStore       │          │ DevWorkspace confinement         │  │
│  └────────────────────┘          │ MiniJson / Integrity / AuditLog  │  │
│        ▲                         └──────────────────────────────────┘  │
│        │ HostPrimitives (files.*, calc.eval) — permission-checked      │
│  filesDir/selfdev/{registry,workspace,state} + audit.log               │
└────────────────────────────────────────────────────────────────────────┘
        ▲                                   ▲
        │ generated/updated                 │ user request (AR/EN)
        │ feature packages (JSON)           │
   Self-Development Agent              Features: file-manager-lite,
   (local planner offline,             calculator-lite, notes-quick,
    optional user AI provider)         custom pages, updates to any of them
```

## 1. Why this technology (options compared)

| Option | Verdict |
|---|---|
| **Declarative JSON UI + restricted action DSL (chosen)** | Data-only packages: zero code execution surface, checksumable, diffable, testable headlessly; vocabulary fixed at compile time so the shell never needs new components. Runs identically in Android and desktop JVM tests. |
| DexClassLoader / dynamic Kotlin | Rejected: loads arbitrary bytecode (signature/policy/fragility), cannot be checksum-trusted the same way, breaks with R8/Compose. |
| Embedded JS engine (QuickJS/Rhino) | Viable but a second runtime + bridge surface to audit; JSON DSL covers the required feature classes (pages, tools, state, files, calc) with far less attack surface. JS can be layered later behind the same permission catalog if ever needed. |
| WebView/HTML features | Rejected as primary: weak typing, messy file/tool bridging, CSP footguns. (Upstream already has a WebView browser feature; not needed here.) |
| On-device Gradle rebuild per change | Rejected for runtime updates: minutes of CPU/battery/network per change, needs SDK+deps on phone. Kept only for foundation rebuilds. |
| Lua scripting | Similar to JS; DSL is sufficient and more analyzable (validator can statically prove tool/permission usage). |

## 2. Feature package format (`feature.json`)

```jsonc
{
  "id": "file-manager-lite",            // ^[a-z][a-z0-9-]{2,63}$
  "name": "File Manager Lite",
  "version": "1.1.0",                   // semver; same id+version with different bytes = conflict
  "coreApi": ">=1.0.0,<2.0.0",          // host range check, enforced at install AND activation
  "description": "...",
  "permissions": ["ui.render", "files.list:workspace", "state.persist"],
  "tools": [                            // agent-callable tools exposed BY the feature
    {"name": "files.list", "description": "...", "permission": "files.list:workspace",
     "script": [{"do":"host","name":"files.list","args":{...},"into":"entries"},
                {"do":"set","key":"result","value":{"$state":"entries"}}]}
  ],
  "initialState": {"entries": []},
  "ui": {"type":"column","children":[ /* text|button|textField|searchField|list|card|row|divider|chip|icon */ ]},
  "checksum": "sha256 over canonical JSON without this field"
}
```

Actions (the entire executable vocabulary): `set append clear increment toast navigate
tool openUrl` in UI; tool scripts additionally `host` (exactly one primitive, matching the
tool's declared permission). Values may reference `{"$state":k}`, `{"$input":nodeId}`,
`{"$arg":name}`. Validator bounds: UI depth ≤ 12, nodes ≤ 200, actions ≤ 2000, text ≤ 500.

## 3. Permission catalog (closed world)

`ui.render`, `files.list:workspace`, `files.read:workspace`, `files.write:workspace`,
`state.persist`, `calc.eval`, `net.openUrl`. Unknown strings are rejected at validation.
Enforcement is defense-in-depth: **validator** (static) → **registry activation**
(approved-set check) → **runtime** (per-call grant check before any host primitive) →
**host workspace** (path confinement via canonical paths, no `../` escapes, size caps).
Host primitives exist only inside declared tools — UI clicks can never reach the OS directly.
`openUrl` is https-only and still host-mediated. Three runtime faults quarantine a feature.

## 4. Lifecycle: Development → Validation → Testing → Staging → Activation

`SelfDevelopmentAgent.execute()`: NL request → classify (DYNAMIC vs REQUIRES_APK, with
reasons) → generate package (local planner, or user AI provider gated identically) →
**stage** in the isolated dev workspace (`workspace/staging/<id>-<ver>/`, never over live
packages) → registry **install** (parse → checksum → full validation; failures recorded as
REJECTED with reasons) → **smoke test** (every declared tool invoked once in staging) →
explicit **activation** (integrity re-verified from disk; atomic pointer flip in
`index.json` via temp-file + rename; previous version RETIRED, kept for rollback).
Boot re-verifies every active package; corruption ⇒ quarantine + audit. Every transition is
appended to a hash-chained, tamper-evident `audit.log`.

## 5. Dynamic-without-APK vs requires-APK boundary

Dynamic (supported now): new pages/screens in the DSL, buttons/lists/search fields/cards,
new agent tools over existing primitives, file operations inside the confined workspace,
calculator/notes/custom pages, updates to any dynamic feature, settings/state behavior.
Requires new APK (classifier detects and explains, never fakes it): `AndroidManifest`
changes, new Android permissions, new Activity/Service/Receiver/Provider, native `.so`/JNI,
Gradle dependencies, edits to core Kotlin/Compose code.

## 6. On-device operation

All state is local files — features keep working offline and across restarts (proven by
two-process tests). No network is required; the optional AI provider is user-configured
(endpoint/key/model in private prefs) and silently falls back to the offline planner.
No background work, no wake locks: the engine only runs while the user interacts.

## 7. Integration map into upstream AndCode (minimal, additive)

1. `core-engine` module → add as `:core-engine` in upstream `settings.gradle.kts` (it is a
   plain kotlin-jvm library; `:app` depends on it — no upstream code changes needed).
2. New `feature/selfdev/` UI package + one `composable("selfdev")` route in the existing
   `NavHost` (`ui/AndCodeApp.kt:1683`) and a drawer entry — mirrors how other features dock in.
3. Root `SelfDevStore`'s workspace at the existing user-selected project/workspace roots;
   keep `DevWorkspace` confinement as-is.
4. Store the AI-provider key via upstream `EncryptedPreferences` instead of plain prefs.
5. Expose active dynamic tools through the existing MCP/tool catalog alongside built-in tools.
6. Wire `registry.quarantine` to upstream diagnostics (`core/diagnostics`) for visibility.

## 8. Threat model (selected)

| Threat | Mitigation (where) |
|---|---|
| Malicious/tampered package | sha256 checksum gate at install, activation, boot; quarantine on mismatch |
| Permission escalation in manifest | closed catalog validator; activation requires approved set ⊆ granted |
| UI escaping sandbox to OS | `host` actions forbidden in UI; tools bound 1:1 to one permission; runtime re-checks |
| Path traversal / reading app files | `DevWorkspace` canonical-path confinement; size caps; tests |
| Malicious arithmetic/code strings | `SafeCalc` recursive-descent, digits/operators only |
| Infinite loops / resource exhaustion | step budget (64/dispatch), host-call budget (16), node/action caps |
| Runaway faulty feature | 3-fault quarantine; user disable/rollback always available |
| Audit history rewriting | hash-chained log; `verify()` detects any edit |
| Version confusion attacks | same id+version with different checksum ⇒ hard conflict rejection |
| AI provider returning garbage/hostile JSON | same parser+validator gates; fallback to local planner; provider output never trusted |

## Integration status (second pass)

Section 7 above described the planned upstream integration. It has now been
implemented in-tree: `:core-engine` module, `feature/selfdev` UI + route,
`and-code-selfdev` MCP bridge (Python asset + `SelfDevBridge`), preference-gated
from `AndCodeApplication`. See `docs/SELFDEV_INTEGRATION.md` for the file-by-file
list and the end-to-end OpenCode scenario. Remaining before a release build:
compile/lint on a machine with Android SDK + Maven access, and on-device smoke
test (documented in DELIVERY.md).
