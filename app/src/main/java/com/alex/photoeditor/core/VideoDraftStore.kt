package com.alex.photoeditor.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Holds still-editable video drafts using the same idea as photo projects:
 * the source media lives in app-private storage and the edit is a small JSON
 * file, so nothing is flattened until the user explicitly stitches.
 */
object VideoDraftStore {

    private const val DIR_NAME = "video_drafts"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun dir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { mkdirs() }

    private fun fileFor(context: Context, id: String): File =
        File(dir(context), "$id.json")

    suspend fun save(context: Context, draft: VideoDraft): VideoDraft =
        withContext(Dispatchers.IO) {
            val target = fileFor(context, draft.id)
            val tmp = File(target.parentFile, "${draft.id}.tmp")
            runCatching {
                tmp.writeText(json.encodeToString(draft))
                if (!tmp.renameTo(target)) {
                    target.writeText(tmp.readText())
                    tmp.delete()
                }
            }
            draft
        }

    suspend fun list(context: Context): List<VideoDraft> = withContext(Dispatchers.IO) {
        dir(context).listFiles { f -> f.extension == "json" }
            .orEmpty()
            .mapNotNull { file ->
                runCatching {
                    @Suppress("OPT_IN_USAGE")
                    json.decodeFromString<VideoDraft>(file.readText())
                }.getOrNull()
            }
            .sortedByDescending { it.modifiedAt }
    }

    /**
     * Deletes the draft and everything that belongs only to it: the engine
     * project (which holds a full copy of the media), the imported source
     * copies, and their scrub filmstrips. Source files still referenced by
     * another draft or a photo project are kept.
     */
    fun delete(context: Context, id: String) {
        val draft = runCatching {
            @Suppress("OPT_IN_USAGE")
            json.decodeFromString<VideoDraft>(fileFor(context, id).readText())
        }.getOrNull()
        fileFor(context, id).delete()

        val retained = runCatching { listBlocking(context) }
            .getOrDefault(emptyList())
            .flatMap { it.videoClips + it.audioClips }
            .map { File(it.sourcePath).canonicalPath }
            .toSet()

        draft?.engineProjectPath?.let { path ->
            if (path.isNotBlank()) runCatching { File(path).deleteRecursively() }
        }
        (draft?.videoClips.orEmpty() + draft?.audioClips.orEmpty())
            .map { it.sourcePath }
            .distinct()
            .forEach { path ->
                if (path.isBlank()) return@forEach
                val file = File(path)
                if (runCatching { file.canonicalPath }.getOrNull() !in retained) {
                    runCatching { file.delete() }
                }
                // The filmstrip is keyed by the source path, not the clip.
                runCatching {
                    ScrubCopy.folderFor(context, path).deleteRecursively()
                }
            }
    }

    /** Synchronous listing, for cleanup code already off the main thread. */
    fun listBlocking(context: Context): List<VideoDraft> =
        dir(context).listFiles { f -> f.extension == "json" }
            .orEmpty()
            .mapNotNull { file ->
                runCatching {
                    @Suppress("OPT_IN_USAGE")
                    json.decodeFromString<VideoDraft>(file.readText())
                }.getOrNull()
            }
}
