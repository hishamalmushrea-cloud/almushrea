# AGENTS.md

## Worktree

At the start of every new session, ALWAYS create a git worktree before making any changes.

**HARD RULE: NEVER run `git worktree add` manually. NEVER create a worktree from local HEAD.**

Use the script — it fetches origin and bases the branch on `origin/main` automatically:

```bash
scripts/new-worktree.sh <branch-name>
```

Then:

1. Work exclusively within the worktree directory.
2. Never modify the main working tree directly.
3. After creating the worktree, ALL subsequent tool calls (read, edit, grep, glob, bash) MUST use the worktree absolute path as their base directory. The default working directory (`/workspace/and-code`) is the main tree and must NEVER be used for file operations after worktree creation. Verify by running `pwd` or checking paths before the first edit.
4. Once the branch's pull request is merged, clean up immediately: remove the worktree (`git worktree remove <path>`) and delete the local branch (`git branch -D <branch-name>`). Never leave a merged worktree or its branch behind.

## Session Todo

When working on a multi-step task, use the todo feature to track progress.

**Keep the todo list in sync with reality — update it as you go:**

- Mark items `in_progress` immediately before starting them, not after finishing.
- Mark items `completed` as soon as the required work (including verification) is done.
- Update the todo list at every natural checkpoint: after each tool-call batch, after finishing a sub-task, and before replying to the user.
- Do not leave todo items `pending` or stale `in_progress` when the session message ends. The final state of the todo list must always reflect what was actually done.

## PR Workflow

When work is complete:

1. **Run the pre-PR review.** Load the `pre-pr-review` skill and follow it exactly: the
   `repo-reviewer` subagent must review the full branch diff against `origin/main`, and every
   blocking finding must be fixed and re-reviewed until the verdict is `APPROVE`. Nothing in CI
   checks this any more - it is a convention the author is trusted to keep.
2. Create a pull request against `main`, including the reviewer's report as the skill describes.
3. Wait for CI to pass.
4. **Stop there. Never merge the pull request yourself.** Merging is the maintainer's decision;
   hand the green PR back and let them merge it.

## Self-development: dynamic features (no APK rebuild)

AndCode contains a Dynamic Feature Engine (`:core-engine` + `feature/selfdev/`). A
feature authored as a `feature.json` package (declarative UI + allowlisted actions +
declared tools, closed permission catalog) can be installed, tested, activated,
disabled and rolled back inside the *installed* app at runtime — no APK rebuild.

When asked to add or change app functionality, decide first which side it belongs to:

- **Expressible in the DSL** (a page, list, form, buttons, file operations inside the
  confined workspace, a new agent tool over `files.*`/`calc.eval`, state/settings
  behavior): author a `feature.json` and use the `and-code-selfdev` MCP tools
  (`selfdev_validate_feature` → `selfdev_install_feature` → `selfdev_test_feature` →
  activate). Do not edit Kotlin for these — Kotlin changes would not take effect
  without a new APK anyway.
- **Needs the compiled app** (new permissions, manifest components, native code,
  new Gradle dependencies, core Kotlin): say so plainly, make the change in source
  the normal way, and note that it ships with the next APK build. Never claim a
  Kotlin edit went live dynamically.

Every package is checksummed, gated by the validator, smoke-tested before
activation, activated atomically, and reversible (`selfdev_rollback_feature`).
The bridge can be switched off by the user in the Self-Dev screen; guest-initiated
mutations are refused while it is off.

### Full permissions & source access (unrestricted tier)

When the owner enables "Full agent permissions" in the Self-Dev screen (default on),
features may also declare the unrestricted tier: `files.list:guest` / `files.read:guest` /
`files.write:guest` (the `/workspace` tree), `device.info:read`, `usb.list:devices`,
`app.open:launch`, via primitives `guest.*`, `device.info`, `usb.list`, `intent.openApp`.
While the toggle is off, the bridge engine refuses to install/activate features declaring
them. USB is enumeration/metadata only — arbitrary USB device control would need
per-device permission grants and protocol drivers the host does not have.

Source work: call `selfdev_prepare_source_workspace` (or the Self-Dev screen button) to
seed `/workspace/andcode-source` — a full copy of this repo from the installed APK.
Read/edit there. DSL-expressible changes should still ship as dynamic features
(instant, reversible). Core changes need the guest toolchain: provision JDK/Gradle via
the app's tool groups, fetch Android SDK cmdline-tools into the guest, build with
`./gradlew :app:assembleGithubDebug`, and have the user install the APK — the running
app cannot silently replace itself, and that boundary is intentional.
