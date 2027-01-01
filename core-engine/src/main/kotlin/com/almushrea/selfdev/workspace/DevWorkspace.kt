package com.almushrea.selfdev.workspace

import java.io.File

class WorkspaceException(message: String) : Exception(message)

/**
 * A confined file workspace: every operation is resolved against [root] and any path that
 * would escape it ("../", absolute paths outside root, symlink tricks via canonical paths)
 * is rejected. Dynamic features and the self-development agent only ever see this confined
 * view — never the host app's private files or the wider device storage.
 */
class DevWorkspace(val root: File) {
    init {
        root.mkdirs()
    }

    private val rootCanonical: String = root.canonicalPath

    /** Resolves [relative] inside the workspace or throws [WorkspaceException]. */
    fun resolveInside(relative: String): File {
        val rel = relative.trim()
        if (rel.isEmpty()) return root
        val sep = File.separatorChar
        val normalized = rel.replace('\\', '/').trimStart('/')
        val candidate = File(root, normalized)
        val canon = candidate.canonicalPath
        if (canon != rootCanonical && !canon.startsWith(rootCanonical + sep)) {
            throw WorkspaceException("path escapes workspace: '$relative'")
        }
        return candidate
    }

    fun isInside(relative: String): Boolean =
        try {
            resolveInside(relative)
            true
        } catch (e: WorkspaceException) {
            false
        }

    /** Sorted entry names of a directory; directories get a trailing '/'. */
    fun list(relative: String = ""): List<String> {
        val dir = resolveInside(relative)
        if (!dir.exists()) throw WorkspaceException("directory does not exist: '$relative'")
        if (!dir.isDirectory) throw WorkspaceException("not a directory: '$relative'")
        return dir.listFiles()?.sortedBy { it.name }?.map { f ->
            if (f.isDirectory) f.name + "/" else f.name
        } ?: emptyList()
    }

    /** Reads a text file with a hard size cap so a feature cannot exhaust memory. */
    fun readText(
        relative: String,
        maxBytes: Int = MAX_READ_BYTES,
    ): String {
        val f = resolveInside(relative)
        if (!f.exists()) throw WorkspaceException("file does not exist: '$relative'")
        if (!f.isFile) throw WorkspaceException("not a file: '$relative'")
        if (f.length() > maxBytes) throw WorkspaceException("file too large (${f.length()} bytes > $maxBytes): '$relative'")
        return f.readText(Charsets.UTF_8)
    }

    /** Writes text atomically (temp file + rename) inside the workspace. */
    fun writeText(
        relative: String,
        content: String,
    ) {
        val target = resolveInside(relative)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp-" + System.nanoTime())
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    fun exists(relative: String): Boolean =
        try {
            resolveInside(relative).exists()
        } catch (e: WorkspaceException) {
            false
        }

    fun delete(relative: String) {
        val f = resolveInside(relative)
        if (f.path == rootCanonical) throw WorkspaceException("refusing to delete workspace root")
        f.deleteRecursively()
    }

    /** All files under the workspace, as paths relative to the root (bounded). */
    fun snapshotFiles(maxFiles: Int = 500): List<String> {
        val out = mutableListOf<String>()

        fun walk(dir: File) {
            if (out.size >= maxFiles) return
            dir.listFiles()?.sortedBy { it.name }?.forEach { f ->
                if (f.isDirectory) {
                    walk(f)
                } else if (out.size < maxFiles) {
                    out.add(f.relativeTo(root).path.replace(File.separatorChar, '/'))
                }
            }
        }
        walk(root)
        return out
    }

    fun relativePathOf(file: File): String = file.relativeTo(root).path.replace(File.separatorChar, '/')

    companion object {
        const val MAX_READ_BYTES = 256 * 1024
    }
}
