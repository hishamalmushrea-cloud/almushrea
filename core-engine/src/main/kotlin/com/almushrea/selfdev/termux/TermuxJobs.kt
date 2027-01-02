package com.almushrea.selfdev.termux

/**
 * Result-returning Termux jobs: pure script generation + state derivation.
 *
 * Why files? Termux's RUN_COMMAND intent is fire-and-forget — there is no
 * stdout channel back to the calling app. So a job is a directory (written by
 * AndCode into its external files dir, readable by Termux when it has storage
 * access and always readable by AndCode itself):
 *
 *   command.sh   — the user's command (never interpolated into the wrapper)
 *   wrapper.sh   — generated here; records pid, redirects output, writes exit code
 *   pid          — wrapper shell pid (for best-effort cancel)
 *   stdout/stderr/exitcode — filled by the wrapper as the job runs
 *
 * The wrapper runs the command in the background (in its own session via
 * `setsid` when available, so the whole process GROUP can be signalled) and
 * polls for the `cancelled` marker every 0.2s. On cancel it sends TERM to
 * the command's process group, waits up to ~2s, then escalates to KILL —
 * so grandchildren spawned by the command die with it instead of being
 * orphaned (Phase 2.2). Command trees that setsid themselves into a new
 * session can still escape; that residue is inherent to Unix process
 * management and is documented, not hidden. [deriveTermuxJobState] is the
 * whole state
 * machine, pure and unit-tested: cancelled marker ⇒ CANCELLED (checked
 * first); exit code ⇒ DONE; age beyond the
 * caller's timeout ⇒ TIMEOUT (usually means Termux could not read the job
 * dir — surfaced honestly instead of hanging forever); pid present ⇒ RUNNING;
 * otherwise PREPARING (dispatched, wrapper not started yet).
 */
enum class TermuxJobState {
    PREPARING,
    RUNNING,
    DONE,
    TIMEOUT,
    CANCELLED,
}

fun buildTermuxWrapperScript(jobDirPath: String): String {
    require(jobDirPath.matches(Regex("[A-Za-z0-9/._-]+"))) {
        "unsafe job dir path: $jobDirPath"
    }
    val lines =
        listOf(
            "#!/bin/bash",
            "JOBDIR=\"$jobDirPath\"",
            "echo \$\$ > \"\$JOBDIR/pid\"",
            "USE_PGID=0",
            "if command -v setsid >/dev/null 2>&1; then",
            "  setsid bash \"\$JOBDIR/command.sh\" > \"\$JOBDIR/stdout\" 2> \"\$JOBDIR/stderr\" &",
            "  USE_PGID=1",
            "else",
            "  bash \"\$JOBDIR/command.sh\" > \"\$JOBDIR/stdout\" 2> \"\$JOBDIR/stderr\" &",
            "fi",
            "CMD=\$!",
            "echo \$CMD > \"\$JOBDIR/cmdpid\"",
            "alive() {",
            "  if [ \"\$USE_PGID\" = \"1\" ]; then kill -0 -- -\$CMD 2>/dev/null;",
            "  else kill -0 \$CMD 2>/dev/null; fi",
            "}",
            "kill_group() {",
            "  if [ \"\$USE_PGID\" = \"1\" ]; then kill -\$1 -- -\$CMD 2>/dev/null;",
            "  else kill -\$1 \$CMD 2>/dev/null; fi",
            "}",
            "while alive; do",
            "  if [ -e \"\$JOBDIR/cancelled\" ]; then",
            "    kill_group TERM",
            "    for i in 1 2 3 4 5 6 7 8 9 10; do",
            "      alive || break",
            "      sleep 0.2",
            "    done",
            "    if alive; then kill_group KILL; fi",
            "    break",
            "  fi",
            "  sleep 0.2",
            "done",
            "wait \$CMD 2>/dev/null",
            "echo \$? > \"\$JOBDIR/exitcode\"",
        )
    return lines.joinToString("\n") + "\n"
}

fun deriveTermuxJobState(
    exitCode: Int?,
    pidPresent: Boolean,
    ageMs: Long,
    timeoutMs: Long,
    cancelled: Boolean,
): TermuxJobState =
    when {
        cancelled -> TermuxJobState.CANCELLED
        exitCode != null -> TermuxJobState.DONE
        ageMs > timeoutMs -> TermuxJobState.TIMEOUT
        pidPresent -> TermuxJobState.RUNNING
        else -> TermuxJobState.PREPARING
    }

/** Parses `name=present|absent` probe lines into a tool-availability map. */
fun parseTermuxToolProbe(output: String): Map<String, Boolean> {
    val result = linkedMapOf<String, Boolean>()
    for (rawLine in output.lineSequence()) {
        val line = rawLine.trim()
        val sep = line.lastIndexOf('=')
        if (sep <= 0) continue
        val name = line.substring(0, sep).trim()
        val value = line.substring(sep + 1).trim()
        if (name.isEmpty()) continue
        result[name] = value.equals("present", ignoreCase = true)
    }
    return result
}

/** Shell probe run inside Termux to discover which external tools exist there. */
fun buildTermuxProbeCommand(tools: List<String> = DEFAULT_PROBE_TOOLS): String =
    tools.joinToString("; ") { tool ->
        "command -v $tool >/dev/null 2>&1 && echo \"$tool=present\" || echo \"$tool=absent\""
    }

val DEFAULT_PROBE_TOOLS: List<String> =
    listOf(
        "termux-usb",
        "termux-battery-status",
        "termux-wifi-connectioninfo",
        "termux-notification-list",
        "lsusb",
        "rtl_sdr",
        "adb",
    )
