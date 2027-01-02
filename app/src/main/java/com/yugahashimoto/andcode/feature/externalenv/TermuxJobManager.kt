package com.yugahashimoto.andcode.feature.externalenv

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNull
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.termux.TermuxJobState
import com.almushrea.selfdev.termux.buildTermuxProbeCommand
import com.almushrea.selfdev.termux.buildTermuxWrapperScript
import com.almushrea.selfdev.termux.deriveTermuxJobState
import com.almushrea.selfdev.termux.parseTermuxToolProbe
import java.io.File
import java.util.UUID

/**
 * Result-returning Termux jobs (Phase 2.8). Termux's RUN_COMMAND intent has
 * no stdout back-channel, so each job is a directory under our external
 * files dir: AndCode writes `command.sh` + a wrapper script (see the pure
 * generator in :core-engine), dispatches the wrapper to Termux, and later
 * polls the files the wrapper produces (`pid`, `stdout`, `stderr`,
 * `exitcode`).
 *
 * Requirements, stated honestly in every result: Termux must be able to
 * read the job directory, i.e. Termux needs storage access to
 * `/storage/emulated/0/Android/data/<andcode-package>/files/...`. If it
 * cannot, the job never starts and polling reports TIMEOUT instead of
 * hanging. Cancel is best-effort: Termux runs under a different uid, so
 * killing its pid usually fails — the cancelled marker still records intent.
 */
class TermuxJobManager(context: Context) {
    private val appContext = context.applicationContext
    private val jobsRoot: File =
        File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "termux-jobs")
            .apply { mkdirs() }

    fun start(
        command: String,
        timeoutMs: Int,
    ): JsonValue {
        pruneFinishedJobs()
        val jobId = "job-" + UUID.randomUUID().toString().take(8)
        val dir = File(jobsRoot, jobId).apply { mkdirs() }
        File(dir, "command.sh").writeText(command + "\n")
        val wrapperPath = File(dir, "wrapper.sh").absolutePath
        File(dir, "wrapper.sh").writeText(buildTermuxWrapperScript(dir.absolutePath))
        File(dir, "meta").writeText("$timeoutMs\n${System.currentTimeMillis()}")
        dispatchToTermux("bash '$wrapperPath'")
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "jobId" to JsonString(jobId),
                "state" to JsonString(TermuxJobState.PREPARING.name.lowercase()),
                "jobDir" to JsonString(dir.absolutePath),
                "timeoutMs" to JsonNumber(timeoutMs.toString()),
                "note" to
                    JsonString(
                        "Poll with termux_job_poll. Requires Termux storage access to " +
                            "the job directory; if Termux cannot read it, the job " +
                            "reports TIMEOUT instead of hanging.",
                    ),
            ),
        )
    }

    fun poll(jobId: String): JsonValue {
        val dir = jobDirOrThrow(jobId)
        val (timeoutMs, startedAtMs) = readMeta(dir)
        val exitCode =
            File(dir, "exitcode").let { f ->
                if (f.exists()) f.readText().trim().toIntOrNull() else null
            }
        val pidPresent = File(dir, "pid").exists()
        val cancelled = File(dir, "cancelled").exists()
        val state =
            deriveTermuxJobState(
                exitCode = exitCode,
                pidPresent = pidPresent,
                ageMs = System.currentTimeMillis() - startedAtMs,
                timeoutMs = timeoutMs.toLong(),
                cancelled = cancelled,
            )
        val timeoutExpired =
            exitCode == null && !cancelled &&
                (System.currentTimeMillis() - startedAtMs) > timeoutMs
        if (state == TermuxJobState.TIMEOUT) {
            // Stop any still-running command: the wrapper polls this marker
            // and kills its child. Next poll will report CANCELLED.
            val marker = File(dir, "cancelled")
            if (!marker.exists()) marker.writeText("timeout-expired\n")
        }
        val fields =
            linkedMapOf<String, JsonValue>(
                "jobId" to JsonString(jobId),
                "state" to JsonString(state.name.lowercase()),
                "timeoutExpired" to JsonBool(timeoutExpired),
                "exitCode" to (exitCode?.let { JsonNumber(it.toString()) } ?: JsonNull),
                "stdout" to JsonString(readTail(File(dir, "stdout"))),
                "stderr" to JsonString(readTail(File(dir, "stderr"))),
                "pidPresent" to JsonBool(pidPresent),
            )
        return JsonObject(fields)
    }

    fun cancel(jobId: String): JsonValue {
        val dir = jobDirOrThrow(jobId)
        File(dir, "cancelled").writeText("cancel-requested\n")
        val pid =
            File(dir, "pid").let { f ->
                if (f.exists()) f.readText().trim().toIntOrNull() else null
            }
        var killAttempted = false
        var killSucceeded = false
        if (pid != null) {
            killAttempted = true
            killSucceeded =
                runCatching {
                    ProcessBuilder("sh", "-c", "kill $pid").redirectErrorStream(true).start()
                        .waitFor() == 0
                }.getOrDefault(false)
        }
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "jobId" to JsonString(jobId),
                "cancelRequested" to JsonBool(true),
                "killAttempted" to JsonBool(killAttempted),
                "killSucceeded" to JsonBool(killSucceeded),
                "note" to
                    JsonString(
                        "The wrapper (Phase 2.2) signals the command's process " +
                            "group: SIGTERM, ~2s grace, then SIGKILL — grandchildren " +
                            "die with it unless the tree setsid's into a new " +
                            "session. The direct kill above is best-effort only " +
                            "(Termux runs as a different uid). Poll for state.",
                    ),
            ),
        )
    }

    /**
     * Runs the tool-availability probe as a job and waits (bounded) for it.
     * Presence in Termux does not by itself grant anything: `termux-usb`
     * still needs its own per-device permission grant inside Termux.
     */
    fun probeAvailableTools(waitBudgetMs: Long = 15_000): JsonValue {
        val started = start(buildTermuxProbeCommand(), timeoutMs = 60_000)
        val jobId =
            (started as JsonObject).entries.getValue("jobId").let {
                (it as JsonString).value
            }
        val deadline = System.currentTimeMillis() + waitBudgetMs
        var lastPoll: JsonValue = poll(jobId)
        while (System.currentTimeMillis() < deadline) {
            val state = ((lastPoll as JsonObject).entries.getValue("state") as JsonString).value
            if (state == "done" || state == "timeout" || state == "cancelled") break
            Thread.sleep(500)
            lastPoll = poll(jobId)
        }
        val pollObj = lastPoll as JsonObject
        val state = (pollObj.entries.getValue("state") as JsonString).value
        val stdout = (pollObj.entries.getValue("stdout") as JsonString).value
        val tools = if (state == "done") parseTermuxToolProbe(stdout) else emptyMap()
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "jobId" to JsonString(jobId),
                "probeState" to JsonString(state),
                "tools" to
                    JsonObject(
                        tools.entries.associate { (name, present) ->
                            name to JsonBool(present)
                        },
                    ),
                "note" to
                    JsonString(
                        "Presence only. termux-usb additionally needs its device " +
                            "permission granted inside Termux (termux-usb -l / -r).",
                    ),
            ),
        )
    }

    /**
     * Deletes a finished job's directory. Refuses jobs that are still
     * preparing/running (per the same state derivation as poll).
     */
    fun cleanup(jobId: String): JsonValue {
        val dir = jobDirOrThrow(jobId)
        val (timeoutMs, startedAtMs) = readMeta(dir)
        val exitCode =
            File(dir, "exitcode").let { f ->
                if (f.exists()) f.readText().trim().toIntOrNull() else null
            }
        val state =
            deriveTermuxJobState(
                exitCode = exitCode,
                pidPresent = File(dir, "pid").exists(),
                ageMs = System.currentTimeMillis() - startedAtMs,
                timeoutMs = timeoutMs.toLong(),
                cancelled = File(dir, "cancelled").exists(),
            )
        require(
            state == TermuxJobState.DONE ||
                state == TermuxJobState.CANCELLED ||
                state == TermuxJobState.TIMEOUT,
        ) { "job $jobId is ${state.name.lowercase()}; cleanup runs on finished jobs only" }
        val deleted = dir.deleteRecursively()
        return JsonObject(
            linkedMapOf<String, JsonValue>(
                "jobId" to JsonString(jobId),
                "deleted" to JsonBool(deleted),
                "state" to JsonString(state.name.lowercase()),
            ),
        )
    }

    /** Bounds job-directory accumulation: drop oldest finished jobs past the cap. */
    private fun pruneFinishedJobs() {
        val dirs = jobsRoot.listFiles()?.filter { it.isDirectory } ?: return
        if (dirs.size <= MAX_RETAINED_JOBS) return
        val finished =
            dirs
                .filter { File(it, "exitcode").exists() || File(it, "cancelled").exists() }
                .sortedBy { it.lastModified() }
        var remaining = dirs.size
        for (dir in finished) {
            if (remaining <= MAX_RETAINED_JOBS) break
            if (dir.deleteRecursively()) remaining--
        }
    }

    private fun dispatchToTermux(shellCommand: String) {
        val intent =
            Intent().apply {
                component = ComponentName("com.termux", "com.termux.app.RunCommandService")
                action = "com.termux.RUN_COMMAND"
                putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
                putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-c", shellCommand))
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            }
        try {
            appContext.startService(intent)
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "could not dispatch to Termux (installed? initialized?): ${e.message}",
            )
        }
    }

    private fun jobDirOrThrow(jobId: String): File {
        require(jobId.matches(Regex("job-[A-Za-z0-9-]+"))) { "invalid jobId: $jobId" }
        val dir = File(jobsRoot, jobId)
        require(dir.isDirectory) {
            "unknown jobId: $jobId (list via termux_job_start)"
        }
        return dir
    }

    private fun readMeta(dir: File): Pair<Int, Long> {
        val meta = File(dir, "meta")
        if (!meta.exists()) return 120_000 to System.currentTimeMillis()
        val lines = meta.readText().trim().split("\n")
        val timeoutMs = lines.getOrNull(0)?.toIntOrNull() ?: 120_000
        val startedAt = lines.getOrNull(1)?.toLongOrNull() ?: System.currentTimeMillis()
        return timeoutMs to startedAt
    }

    private fun readTail(file: File): String {
        if (!file.exists()) return ""
        val bytes = file.readBytes()
        val tail =
            if (bytes.size > OUTPUT_CAP_BYTES) {
                bytes.copyOfRange(bytes.size - OUTPUT_CAP_BYTES, bytes.size)
            } else {
                bytes
            }
        return String(tail, Charsets.UTF_8)
    }

    private companion object {
        const val OUTPUT_CAP_BYTES = 65_536
        const val MAX_RETAINED_JOBS = 50
    }
}
