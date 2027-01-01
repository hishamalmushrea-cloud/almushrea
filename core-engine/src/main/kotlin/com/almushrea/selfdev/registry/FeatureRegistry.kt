package com.almushrea.selfdev.registry

import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.json.arr
import com.almushrea.selfdev.json.asObjectOrNull
import com.almushrea.selfdev.json.obj
import com.almushrea.selfdev.json.str
import com.almushrea.selfdev.model.CoreInfo // referenced for ENGINE_NAME in docs
import com.almushrea.selfdev.model.FeaturePackage
import com.almushrea.selfdev.model.Semver
import com.almushrea.selfdev.model.parseManifest
import com.almushrea.selfdev.security.AuditLog
import com.almushrea.selfdev.security.Integrity
import com.almushrea.selfdev.validation.FeatureValidator
import com.almushrea.selfdev.validation.ValidationReport
import java.io.File

enum class FeatureState { STAGED, VALIDATED, ACTIVE, RETIRED, DISABLED, QUARANTINED, REJECTED }

data class VersionRecord(
    val version: Semver,
    val versionRaw: String,
    val checksum: String,
    var state: FeatureState,
    var validationErrors: List<String> = emptyList(),
)

data class FeatureRecord(
    val id: String,
    val versions: MutableMap<String, VersionRecord> = mutableMapOf(),
    var activeVersion: String? = null,
    /** Stack of previously active versions (most recent last) used by rollback. */
    val history: MutableList<String> = mutableListOf(),
) {
    fun sortedVersions(): List<VersionRecord> = versions.values.sortedByDescending { it.version }
}

sealed interface OpOutcome {
    data class Ok(val message: String = "") : OpOutcome

    data class Failed(val reason: String) : OpOutcome
}

data class InstallOutcome(
    val ok: Boolean,
    val pkg: FeaturePackage? = null,
    val report: ValidationReport? = null,
    val reason: String = "",
    val alreadyInstalled: Boolean = false,
)

/**
 * On-disk feature store and lifecycle manager.
 *
 * Layout under [root]:
 *   index.json                        feature/version/state index (atomic updates)
 *   packages/<id>/<version>/feature.json
 *   staging/<id>-<version>/feature.json   (transient, during install)
 *   state/<id>-<version>.state.json       (persisted runtime state, handed to DynamicRuntime)
 *   audit.log                         (hash-chained, see AuditLog)
 *
 * Activation is a single atomic pointer flip in index.json (write temp + rename), so a
 * crash mid-activation leaves either the old or the new version active, never neither,
 * and never a half-written mix. Checksums are re-verified from disk at activation and
 * at boot ([loadActivePackages]), so tampered/corrupted packages are quarantined
 * instead of executed. Everything is local files: dynamic features keep working
 * offline and across restarts with no APK reinstall.
 */
class FeatureRegistry(
    val root: File,
    val audit: AuditLog = AuditLog(File(root, "audit.log")),
    private val coreVersion: Semver = Semver.parse(CoreInfo.CORE_API_VERSION)!!,
) {
    private val packagesDir = File(root, "packages")
    private val stagingDir = File(root, "staging")
    private val stateDir = File(root, "state")
    private val indexFile = File(root, "index.json")

    private val records = mutableMapOf<String, FeatureRecord>()
    private var indexLoaded = false

    init {
        root.mkdirs()
        packagesDir.mkdirs()
        stagingDir.mkdirs()
        stateDir.mkdirs()
        loadOrRebuildIndex()
    }

    // ------------------------------------------------------------ lifecycle

    /**
     * Installs a package from raw JSON text: parse -> checksum -> validate -> store.
     * Invalid packages are recorded as REJECTED (with reasons) but never activated.
     * Re-installing the same id+version with different content is a version conflict.
     */
    @Synchronized
    fun installFromJson(
        jsonText: String,
        actor: String = "user",
    ): InstallOutcome {
        val parsed =
            try {
                MiniJson.parse(jsonText).asObjectOrNull()
                    ?: return reject(null, null, "manifest is not a JSON object", actor)
            } catch (e: Exception) {
                return reject(null, null, "JSON parse error: ${e.message}", actor)
            }
        val parseResult = parseManifest(parsed)
        val pkg = parseResult.pkg
        if (pkg == null) {
            return reject(null, null, "manifest errors: ${parseResult.errors.joinToString("; ")}", actor)
        }

        // Version-conflict guard: same id+version, different bytes => refuse.
        records[pkg.id]?.versions?.get(pkg.versionRaw)?.let { existing ->
            val incomingChecksum = Integrity.manifestChecksum(parsed)
            if (existing.checksum.equals(incomingChecksum, ignoreCase = true)) {
                audit.append(actor, "feature.install.dedup", "${pkg.id}@${pkg.versionRaw} already installed with identical checksum")
                return InstallOutcome(ok = true, pkg = pkg, alreadyInstalled = true)
            }
            val reason = "version conflict: ${pkg.id}@${pkg.versionRaw} already exists with checksum ${existing.checksum.take(
                12,
            )}..., incoming ${incomingChecksum.take(12)}..."
            audit.append(actor, "feature.install.conflict", reason)
            return InstallOutcome(ok = false, pkg = pkg, reason = reason)
        }

        if (!Integrity.verify(pkg)) {
            val reason = "checksum mismatch: manifest content does not match its declared sha256 (tampered or stale checksum)"
            storeVersion(pkg, parsed, FeatureState.REJECTED, listOf(reason))
            audit.append(actor, "feature.install.rejected", "${pkg.id}@${pkg.versionRaw}: $reason")
            return InstallOutcome(ok = false, pkg = pkg, reason = reason)
        }

        // Stage first, validate the staged copy, then promote into packages/.
        val stagingPkgDir = File(stagingDir, "${pkg.id}-${pkg.versionRaw}")
        stagingPkgDir.mkdirs()
        File(stagingPkgDir, "feature.json").writeText(jsonText, Charsets.UTF_8)

        val report = FeatureValidator.validate(pkg, coreVersion)
        return if (report.valid) {
            val destDir = File(packagesDir, "${pkg.id}/${pkg.versionRaw}")
            destDir.mkdirs()
            val stagedFile = File(stagingPkgDir, "feature.json")
            val destFile = File(destDir, "feature.json")
            stagedFile.copyTo(destFile, overwrite = true)
            stagingPkgDir.deleteRecursively()
            storeVersion(pkg, parsed, FeatureState.VALIDATED, emptyList())
            audit.append(
                actor,
                "feature.install.validated",
                "${pkg.id}@${pkg.versionRaw} checksum=${pkg.checksum?.take(12)}... permissions=${pkg.permissions.joinToString(",")}",
            )
            InstallOutcome(ok = true, pkg = pkg, report = report)
        } else {
            storeVersion(pkg, parsed, FeatureState.REJECTED, report.errors)
            audit.append(actor, "feature.install.rejected", "${pkg.id}@${pkg.versionRaw}: ${report.errors.joinToString("; ")}")
            InstallOutcome(ok = false, pkg = pkg, report = report, reason = "validation failed: ${report.errors.joinToString("; ")}")
        }
    }

    /**
     * Atomically activates [version] (or the newest VALIDATED version when null).
     * Re-verifies integrity from disk and (optionally) that every requested permission
     * is within the user-approved set before flipping the active pointer.
     */
    @Synchronized
    fun activate(
        id: String,
        version: String? = null,
        actor: String = "user",
        approvedPermissions: Set<String>? = null,
    ): OpOutcome {
        val record = records[id] ?: return fail("unknown feature '$id'")
        val targetRaw =
            version ?: record.sortedVersions()
                .firstOrNull { it.state == FeatureState.VALIDATED || it.state == FeatureState.RETIRED || it.state == FeatureState.DISABLED }
                ?.versionRaw ?: return fail("no activatable version of '$id'")
        val verRec = record.versions[targetRaw] ?: return fail("unknown version '$targetRaw' of '$id'")
        if (verRec.state == FeatureState.REJECTED || verRec.state == FeatureState.QUARANTINED) {
            return fail("version ${verRec.versionRaw} is ${verRec.state} and cannot be activated")
        }
        val (pkg, verifyError) = loadAndVerify(id, targetRaw)
        if (pkg == null) {
            verRec.state = FeatureState.QUARANTINED
            if (record.activeVersion == targetRaw) record.activeVersion = null
            saveIndex()
            audit.append(actor, "feature.quarantined", "$id@$targetRaw: $verifyError")
            return fail("integrity check failed for $id@$targetRaw: $verifyError (version quarantined)")
        }
        if (!pkg.coreApi.allows(coreVersion)) {
            return fail("$id@$targetRaw requires coreApi '${pkg.coreApi.raw}', host is ${CoreInfo.CORE_API_VERSION}")
        }
        if (approvedPermissions != null) {
            val escalated = pkg.permissions - approvedPermissions
            if (escalated.isNotEmpty()) {
                audit.append(
                    actor,
                    "feature.activation.denied",
                    "$id@$targetRaw requests unapproved permissions: ${escalated.joinToString(",")}",
                )
                return fail("$id@$targetRaw requests unapproved permissions: ${escalated.joinToString(", ")}")
            }
        }
        // Atomic pointer flip: previous active becomes RETIRED (kept for rollback).
        record.activeVersion?.let { prevRaw ->
            if (prevRaw != targetRaw) {
                record.versions[prevRaw]?.state = FeatureState.RETIRED
                record.history.add(prevRaw)
            }
        }
        verRec.state = FeatureState.ACTIVE
        record.activeVersion = targetRaw
        saveIndex()
        audit.append(actor, "feature.activated", "$id@$targetRaw")
        return OpOutcome.Ok("activated $id@$targetRaw")
    }

    /** Rolls back to the most recently retired version, integrity-checked from disk. */
    @Synchronized
    fun rollback(
        id: String,
        actor: String = "user",
    ): OpOutcome {
        val record = records[id] ?: return fail("unknown feature '$id'")
        while (record.history.isNotEmpty()) {
            val prevRaw = record.history.removeAt(record.history.lastIndex)
            val verRec = record.versions[prevRaw] ?: continue
            if (verRec.state == FeatureState.QUARANTINED || verRec.state == FeatureState.REJECTED) continue
            val (pkg, err) = loadAndVerify(id, prevRaw)
            if (pkg == null) {
                verRec.state = FeatureState.QUARANTINED
                audit.append(actor, "feature.rollback.skipped", "$id@$prevRaw quarantined: $err")
                continue
            }
            record.activeVersion?.let { cur ->
                record.versions[cur]?.state = FeatureState.RETIRED
            }
            verRec.state = FeatureState.ACTIVE
            record.activeVersion = prevRaw
            saveIndex()
            audit.append(actor, "feature.rollback", "$id -> @$prevRaw")
            return OpOutcome.Ok("rolled back $id to $prevRaw")
        }
        return fail("no retired version available to roll back to for '$id'")
    }

    @Synchronized
    fun disable(
        id: String,
        actor: String = "user",
    ): OpOutcome {
        val record = records[id] ?: return fail("unknown feature '$id'")
        record.activeVersion?.let { active ->
            record.versions[active]?.state = FeatureState.DISABLED
            record.history.add(active)
            record.activeVersion = null
        }
        saveIndex()
        audit.append(actor, "feature.disabled", id)
        return OpOutcome.Ok("disabled $id")
    }

    @Synchronized
    fun quarantine(
        id: String,
        actor: String = "runtime",
    ): OpOutcome {
        val record = records[id] ?: return fail("unknown feature '$id'")
        record.activeVersion?.let { active ->
            record.versions[active]?.state = FeatureState.QUARANTINED
            record.activeVersion = null
        }
        saveIndex()
        audit.append(actor, "feature.quarantined", id)
        return OpOutcome.Ok("quarantined $id")
    }

    // --------------------------------------------------------------- queries

    @Synchronized
    fun features(): List<FeatureRecord> = records.values.sortedBy { it.id }

    @Synchronized
    fun feature(id: String): FeatureRecord? = records[id]

    fun activeVersionOf(id: String): String? = records[id]?.activeVersion

    /** Loads and integrity-verifies an installed version from disk. Null pkg => failure reason. */
    fun loadAndVerify(
        id: String,
        versionRaw: String,
    ): Pair<FeaturePackage?, String> {
        val file = File(packagesDir, "$id/$versionRaw/feature.json")
        if (!file.exists()) return null to "package file missing: ${file.path}"
        val obj =
            try {
                MiniJson.parse(file.readText(Charsets.UTF_8)).asObjectOrNull()
            } catch (e: Exception) {
                return null to "stored manifest is unparsable: ${e.message}"
            }
        if (obj == null) return null to "stored manifest is not an object"
        val pkg = parseManifest(obj).pkg ?: return null to "stored manifest no longer parses"
        if (!Integrity.verify(pkg)) return null to "sha256 checksum mismatch (file was modified after install)"
        if (pkg.id != id || pkg.versionRaw != versionRaw) return null to "manifest id/version does not match its storage path"
        return pkg to ""
    }

    /**
     * Boot-time load: every ACTIVE pointer is re-verified from disk. Corrupted packages
     * are quarantined (and audited) instead of being executed. This is what makes
     * "restart the app and the dynamic feature is still there" safe.
     */
    @Synchronized
    fun loadActivePackages(actor: String = "boot"): Map<String, FeaturePackage> {
        val out = linkedMapOf<String, FeaturePackage>()
        var changed = false
        for (record in records.values) {
            val active = record.activeVersion ?: continue
            val verRec = record.versions[active] ?: continue
            val (pkg, err) = loadAndVerify(record.id, active)
            if (pkg == null) {
                verRec.state = FeatureState.QUARANTINED
                record.activeVersion = null
                changed = true
                audit.append(actor, "boot.quarantined", "${record.id}@$active: $err")
            } else {
                out[record.id] = pkg
            }
        }
        if (changed) saveIndex()
        return out
    }

    fun stateFileFor(
        id: String,
        versionRaw: String,
    ): File = File(stateDir, "$id-$versionRaw.state.json")

    private fun fail(reason: String): OpOutcome.Failed = OpOutcome.Failed(reason)

    private fun reject(
        id: String?,
        version: String?,
        reason: String,
        actor: String,
    ): InstallOutcome {
        audit.append(actor, "feature.install.rejected", "${id ?: "?"}@${version ?: "?"}: $reason")
        return InstallOutcome(ok = false, reason = reason)
    }

    private fun storeVersion(
        pkg: FeaturePackage,
        rawObj: Map<String, JsonValue>,
        state: FeatureState,
        errors: List<String>,
    ) {
        val destDir = File(packagesDir, "${pkg.id}/${pkg.versionRaw}")
        destDir.mkdirs()
        // Persist the manifest even when REJECTED so the studio UI can show what was submitted.
        val destFile = File(destDir, "feature.json")
        if (!destFile.exists() || state == FeatureState.REJECTED) {
            destFile.writeText(MiniJson.stringify(JsonObject(rawObj), pretty = true), Charsets.UTF_8)
        }
        val record = records.getOrPut(pkg.id) { FeatureRecord(pkg.id) }
        record.versions[pkg.versionRaw] =
            VersionRecord(
                version = pkg.version,
                versionRaw = pkg.versionRaw,
                checksum = pkg.checksum ?: Integrity.manifestChecksum(rawObj),
                state = state,
                validationErrors = errors,
            )
        saveIndex()
    }

    // ---------------------------------------------------------------- index

    private fun loadOrRebuildIndex() {
        if (indexFile.exists()) {
            try {
                val rootObj = MiniJson.parse(indexFile.readText(Charsets.UTF_8)).asObjectOrNull()
                val feats = rootObj?.obj("features") ?: throw IllegalStateException("index missing 'features'")
                for ((id, fv) in feats) {
                    val fo = (fv as? JsonObject)?.entries ?: continue
                    val rec = FeatureRecord(id)
                    rec.activeVersion = fo.str("active")
                    (fo.arr("history") ?: emptyList()).forEach { h ->
                        (h as? JsonString)?.value?.let { rec.history.add(it) }
                    }
                    val vers = fo.obj("versions") ?: emptyMap()
                    for ((vraw, vv) in vers) {
                        val vo = (vv as? JsonObject)?.entries ?: continue
                        val semver = Semver.parse(vraw) ?: continue
                        val st = runCatching { FeatureState.valueOf(vo.str("state") ?: "VALIDATED") }.getOrDefault(FeatureState.VALIDATED)
                        val errs = (vo.arr("errors") ?: emptyList()).mapNotNull { (it as? JsonString)?.value }
                        rec.versions[vraw] = VersionRecord(semver, vraw, vo.str("checksum") ?: "", st, errs)
                    }
                    records[id] = rec
                }
                indexLoaded = true
                return
            } catch (e: Exception) {
                val backup = File(root, "index.corrupt-${System.currentTimeMillis()}.json")
                indexFile.copyTo(backup, overwrite = true)
                audit.append(
                    "boot",
                    "registry.index.corrupt",
                    "index.json unreadable (${e.message}); backed up to ${backup.name}, rebuilding from packages/",
                )
                records.clear()
            }
        }
        rebuildFromPackages()
        indexLoaded = true
    }

    private fun rebuildFromPackages() {
        packagesDir.listFiles()?.filter { it.isDirectory }?.forEach { idDir ->
            val id = idDir.name
            val rec = FeatureRecord(id)
            idDir.listFiles()?.filter { it.isDirectory }?.forEach { verDir ->
                val (pkg, _) = loadAndVerify(id, verDir.name)
                if (pkg != null) {
                    rec.versions[verDir.name] =
                        VersionRecord(
                            pkg.version,
                            verDir.name,
                            pkg.checksum ?: "",
                            FeatureState.VALIDATED,
                        )
                }
            }
            if (rec.versions.isNotEmpty()) records[id] = rec
        }
        saveIndex()
        audit.append("boot", "registry.rebuilt", "rebuilt index from packages/: ${records.keys.joinToString(",")}")
    }

    @Synchronized
    fun saveIndex() {
        val feats =
            JsonObject(
                records.mapValues { (_, rec) ->
                    JsonObject(
                        linkedMapOf(
                            "active" to (rec.activeVersion?.let { JsonString(it) } ?: com.almushrea.selfdev.json.JsonNull),
                            "history" to JsonArray(rec.history.map { JsonString(it) }),
                            "versions" to
                                JsonObject(
                                    rec.versions.mapValues { (_, v) ->
                                        JsonObject(
                                            linkedMapOf(
                                                "state" to JsonString(v.state.name),
                                                "checksum" to JsonString(v.checksum),
                                                "errors" to JsonArray(v.validationErrors.map { JsonString(it) }),
                                            ),
                                        )
                                    },
                                ),
                        ),
                    )
                },
            )
        root.mkdirs()
        val tmp = File(root, "index.json.tmp")
        tmp.writeText(MiniJson.stringify(JsonObject(mapOf("features" to feats)), pretty = true), Charsets.UTF_8)
        if (!tmp.renameTo(indexFile)) {
            tmp.copyTo(indexFile, overwrite = true)
            tmp.delete()
        }
    }
}
