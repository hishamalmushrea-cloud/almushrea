package com.almushrea.selfdev.host

import com.almushrea.selfdev.agent.SelfDevelopmentAgent
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.json.asObjectOrNull
import com.almushrea.selfdev.model.CoreInfo
import com.almushrea.selfdev.registry.FeatureRegistry
import com.almushrea.selfdev.security.Integrity
import com.almushrea.selfdev.workspace.DevWorkspace
import java.io.File

/**
 * Headless host: the same engine the Android app embeds, driven from the command line.
 * Used to prove (a) features survive process restarts without any reinstall, and
 * (b) the self-development cycle works end-to-end offline.
 *
 *   boot <root>                              verify + list active features after a restart
 *   agent <root> <workspace> <request...>    run the full self-development cycle
 *   pack <feature.json>                      (re)compute the sha256 checksum of a manifest
 *   audit <root>                             verify the hash-chained audit log, print tail
 */
object CliHost {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) {
            println("usage: boot <root> | agent <root> <workspace> <request...> | pack <file> | audit <root>")
            return
        }
        when (args[0]) {
            "boot" -> boot(File(args[1]))
            "agent" -> agent(File(args[1]), File(args[2]), args.drop(3).joinToString(" "))
            "pack" -> pack(File(args[1]))
            "audit" -> audit(File(args[1]))
            else -> println("unknown command: ${args[0]}")
        }
    }

    private fun boot(root: File) {
        val registry = FeatureRegistry(root)
        val active = registry.loadActivePackages(actor = "cli-boot")
        println("coreApi=${CoreInfo.CORE_API_VERSION} active=${active.keys}")
        registry.features().forEach { rec ->
            println("feature ${rec.id} active=${rec.activeVersion}")
            rec.sortedVersions().forEach { v ->
                println("  v${v.versionRaw} state=${v.state} checksum=${v.checksum.take(16)}...")
            }
        }
        val auditProblem = registry.audit.verify()
        println(if (auditProblem == null) "audit chain: OK (${registry.audit.readAll().size} entries)" else "audit chain BROKEN: $auditProblem")
    }

    private fun agent(root: File, workspaceDir: File, request: String) {
        val registry = FeatureRegistry(root)
        registry.loadActivePackages(actor = "cli-boot")
        val workspace = DevWorkspace(workspaceDir)
        val agent = SelfDevelopmentAgent(registry, workspace)
        val exec = agent.execute(request, actor = "cli", autoActivate = true)
        println("classification=${exec.plan.classification} intent=${exec.plan.intent}")
        exec.plan.reasons.forEach { println("reason: $it") }
        exec.plan.steps.forEach { println("step: $it") }
        exec.install?.let { println("install ok=${it.ok} reason=${it.reason}") }
        exec.smokeNotes.forEach { println("smoke: $it") }
        println("activated=${exec.activated} outcome=${exec.activation}")
        val active = registry.loadActivePackages(actor = "cli-boot-2")
        println("active features now: ${active.keys}")
    }

    private fun pack(file: File) {
        val obj = MiniJson.parse(file.readText(Charsets.UTF_8)).asObjectOrNull()
            ?: error("not a JSON object: ${file.path}")
        val m = LinkedHashMap(obj).apply { remove("checksum") }
        val checksum = Integrity.manifestChecksum(m)
        m["checksum"] = JsonString(checksum)
        file.writeText(MiniJson.stringify(JsonObject(m), pretty = true), Charsets.UTF_8)
        println("packed ${file.path} checksum=$checksum")
    }

    private fun audit(root: File) {
        val registry = FeatureRegistry(root)
        val problem = registry.audit.verify()
        println(if (problem == null) "audit chain: OK" else "audit chain BROKEN: $problem")
        registry.audit.readAll().takeLast(15).forEach { e ->
            println("#${e.seq} [${e.actor}] ${e.event} — ${e.detail}")
        }
    }
}
