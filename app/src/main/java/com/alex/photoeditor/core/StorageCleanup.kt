package com.alex.photoeditor.core

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Reclaims the app's own working files.
 *
 * APK icon inspection, exports, scrub filmstrips and CapCraft's per-effect
 * engine projects all copy real media into app storage. They are normally
 * removed after use, but a killed process — or simply doing many edits — can
 * leave gigabytes behind, so the sweep covers every directory that grows and
 * enforces a hard cap rather than just the cache root.
 */
object StorageCleanup {

    private const val DAY = 24L * 60 * 60 * 1000
    private const val STALE_AGE_MS = DAY
    private const val OLD_WORK_AGE_MS = 7 * DAY
    private const val MAX_CACHE_BYTES = 2L * 1024 * 1024 * 1024
    private const val MAX_TRASH_BYTES = 512L * 1024 * 1024

    /** Removes stale working files. Returns bytes reclaimed. */
    fun sweepCache(context: Context): Long {
        val now = System.currentTimeMillis()
        val cutoff = now - STALE_AGE_MS
        val oldWork = now - OLD_WORK_AGE_MS
        var freed = 0L

        // Top-level cache: exports, APK/icon copies, staged full images.
        listOf(context.cacheDir, File(context.cacheDir, "share")).forEach { dir ->
            dir.listFiles()?.forEach { file ->
                if (!file.isFile) return@forEach
                val workingCopy = file.name.startsWith("apk-icon-") ||
                    file.name.startsWith("gallery_full_") ||
                    file.name.startsWith("apk-preview-") ||
                    file.name.startsWith("saved_") ||
                    file.name.startsWith("joined_")
                if (file.lastModified() < cutoff || workingCopy) freed += delete(file)
            }
        }

        // Gallery thumbnail cache: bounded, oldest-first so repeated browsing
        // stays fast without letting cached previews grow without limit.
        freed += ThumbnailCache.trimDisk(context)

        // Filmstrip frames: one folder per source video, up to 600 JPEGs.
        File(context.cacheDir, "scrub").listFiles()?.forEach { folder ->
            if (folder.isDirectory && folder.lastModified() < oldWork) {
                freed += deleteTree(folder)
            }
        }

        // CapCraft keeps a project (with a full media copy) for every edit.
        // Two kinds exist: effect-render scratch projects and the persistent
        // projects behind video drafts. Only remove ones no draft references.
        val retainedProjects = runCatching { VideoDraftStore.listBlocking(context) }
            .getOrDefault(emptyList())
            .mapNotNull { it.engineProjectPath }
            .map { File(it).canonicalPath }
            .toSet()
        File(context.filesDir, "engine-projects").listFiles()?.forEach { folder ->
            if (folder.isDirectory && folder.lastModified() < oldWork) {
                freed += deleteTree(folder)
            }
        }
        File(context.filesDir, "projects").listFiles()?.forEach { folder ->
            if (!folder.isDirectory) return@forEach
            val retained = runCatching { folder.canonicalPath }.getOrNull() in retainedProjects
            if (!retained && folder.lastModified() < oldWork) {
                freed += deleteTree(folder)
            }
        }

        // The app-private bin has its own retention, but enforce its cap here
        // too so a session with hundreds of deletions cannot balloon data.
        val trash = File(context.filesDir, "trash")
        val trashBytes = dirSize(trash)
        if (trashBytes > MAX_TRASH_BYTES) {
            trash.listFiles()
                ?.filter { it.isFile && it.name != "trash.json" }
                ?.sortedBy { it.lastModified() }
                ?.forEach { file ->
                    if (dirSize(trash) <= MAX_TRASH_BYTES) return@forEach
                    freed += delete(file)
                }
        }

        // Final safety net: if the cache is still huge, drop the oldest files.
        val cacheBytes = dirSize(context.cacheDir)
        if (cacheBytes > MAX_CACHE_BYTES) {
            val files = ArrayList<File>()
            collectFiles(context.cacheDir, files)
            files.sortedBy { it.lastModified() }.forEach { file ->
                if (dirSize(context.cacheDir) <= MAX_CACHE_BYTES) return@forEach
                freed += delete(file)
            }
        }

        if (freed > 0L) {
            Log.i("StorageCleanup", "reclaimed ${freed / (1024 * 1024)} MB")
        }
        return freed
    }

    private fun delete(file: File): Long {
        val size = if (file.isFile) file.length() else 0L
        return if (runCatching {
            if (file.isDirectory) file.deleteRecursively() else file.delete()
        }.getOrDefault(false)) size else 0L
    }

    private fun deleteTree(dir: File): Long {
        val size = dirSize(dir)
        return if (runCatching { dir.deleteRecursively() }.getOrDefault(false)) size else 0L
    }

    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        val files = ArrayList<File>()
        collectFiles(dir, files)
        return files.sumOf { it.length() }
    }

    private fun collectFiles(dir: File, out: MutableList<File>) {
        dir.listFiles()?.forEach { file ->
            if (file.isDirectory) collectFiles(file, out) else out.add(file)
        }
    }
}
