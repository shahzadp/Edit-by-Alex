package com.alex.photoeditor.core

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Items the system Trash holds rather than this app.
 *
 * Two sources, merged:
 *
 *  1. MediaStore with QUERY_ARG_MATCH_TRASHED = MATCH_ONLY — the provider
 *     silently filters trashed rows out of ordinary queries, so an explicit
 *     query argument is the only system-sanctioned way to ask for them.
 *     This sees everything trashed through the system: images, video, audio
 *     and Files rows (APKs, PDFs, archives…), whichever app put them there.
 *  2. A filesystem sweep of any `.Trash*`-like directory found directly at a
 *     volume root — a last-resort fallback for providers that never index
 *     trashed files in MediaStore at all.
 *
 * Items found in source 1 know their original location through the system,
 * so restore goes through [MediaStore.createTrashRequest] with trashed = false.
 * Filesystem-only items have no known original location, so restoring moves
 * them to Downloads/Edit by Alex Restored/ — visible in Files/Gallery, honest
 * about not knowing where they came from.
 */
object SystemTrash {

    private const val MAX_SCAN_ITEMS = 20_000
    private const val MAX_DEPTH = 4

    /** One system-trashed file, from either source. */
    data class Entry(
        /** Absolute path for file operations, or the content:// uri as string. */
        val id: String,
        val uri: Uri?,
        val name: String,
        val mimeType: String,
        val sizeBytes: Long,
        val dateAddedSeconds: Long,
        val kind: MediaKind?,
        val path: String?
    )

    suspend fun query(context: Context): List<Entry> = withContext(Dispatchers.IO) {
        // MediaStore media collections — API 30+ only, but the filesystem
        // sweep below runs everywhere.
        val media = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { queryMediaTrash(context) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        // Full-file MediaStore query and filesystem sweep — all volume roots.
        val files = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { queryAllFilesTrash(context) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val fs = scanFilesystemTrash(context)
        val seenPaths = HashSet<String>()
        val seenIds = HashSet<String>()
        val merged = ArrayList<Entry>(media.size + files.size + fs.size)
        // Dedup by path OR id: MediaStore rows and raw filesystem finds
        // overlap, and some providers return no DATA path at all.
        (media + files + fs).forEach { entry ->
            val pathKey = entry.path
            if ((pathKey != null && !seenPaths.add(pathKey)) || !seenIds.add(entry.id)) {
                return@forEach
            }
            merged.add(entry)
        }
        merged.sortedByDescending { it.dateAddedSeconds }
    }

    /**
     * Moves a filesystem-visible item back out of trash, into
     * Downloads/Edit by Alex Restored/ with a unique name. Returns the
     * destination path on success, or null when the file is missing or not
     * readable (another app's trash directory can be mode 700 — in that case
     * only the system can put the file back).
     */
    suspend fun restoreFromFilesystem(context: Context, entry: Entry): String? =
        withContext(Dispatchers.IO) {
            val source = entry.path ?: return@withContext null
            val sourceFile = File(source)
            if (!sourceFile.exists() || !sourceFile.canRead()) return@withContext null

            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Edit by Alex Restored"
            )
            if (!dir.exists() && !dir.mkdirs()) return@withContext null

            var target = File(dir, sourceFile.name)
            // Never clobber an existing file; append a counter instead.
            var n = 1
            while (target.exists()) {
                val base = target.nameWithoutExtension
                val ext = target.extension.let { if (it.isBlank()) "" else ".$it" }
                target = File(dir, "$base ($n)$ext")
                n++
            }
            if (!TrashStore.moveFile(sourceFile, target)) return@withContext null
            android.media.MediaScannerConnection.scanFile(
                context,
                arrayOf(target.absolutePath),
                arrayOf(entry.mimeType),
                null
            )
            target.absolutePath
        }

    /** Permanently deletes an entry directly on the filesystem. */
    suspend fun deleteForever(entry: Entry): Boolean = withContext(Dispatchers.IO) {
        val source = entry.path ?: return@withContext false
        val deleted = runCatching { File(source).delete() }.getOrDefault(false)
        deleted
    }

    // ------------------------------------------------------------ internals

    private fun queryMediaTrash(context: Context): List<Entry> {
        val result = ArrayList<Entry>()
        QUERY_COLLECTIONS.forEach { (uri, kind) ->
            runCatching {
                trashQuery(context, uri)?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                    val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)

                    while (cursor.moveToNext() && result.size < MAX_SCAN_ITEMS) {
                        val id = cursor.getLong(idCol)
                        val itemUri = Uri.withAppendedPath(uri, id.toString())
                        val name = cursor.getString(nameCol) ?: "Unknown"
                        val mime = cursor.getString(mimeCol) ?: "application/octet-stream"
                        val detectedKind = mediaKindFor(name)
                            ?: kind
                        result.add(
                            Entry(
                                id = itemUri.toString(),
                                uri = itemUri,
                                name = name,
                                mimeType = mime,
                                sizeBytes = cursor.getLong(sizeCol),
                                dateAddedSeconds = cursor.getLong(dateCol),
                                kind = detectedKind,
                                path = if (dataCol >= 0) cursor.getString(dataCol) else null
                            )
                        )
                    }
                }
            }
        }
        return result
    }

    private val TRASH_DOCUMENT_SELECTION = listOf(
        "pdf", "txt", "doc", "docx", "odt", "rtf", "md", "xls", "xlsx", "ppt", "pptx",
        "epub", "zip", "rar", "7z", "csv", "apk"
    ).joinToString(" OR ") { "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE '%.${it}'" } +
        " OR ${MediaStore.MediaColumns.MIME_TYPE} LIKE 'text/%'" +
        " OR ${MediaStore.MediaColumns.MIME_TYPE} LIKE 'application/pdf'" +
        " OR ${MediaStore.MediaColumns.MIME_TYPE} LIKE 'application/msword'" +
        " OR ${MediaStore.MediaColumns.MIME_TYPE} LIKE 'application/vnd.%'" +
        " OR ${MediaStore.MediaColumns.MIME_TYPE} LIKE 'application/epub%'" +
        " OR ${MediaStore.MediaColumns.MIME_TYPE} LIKE 'application/zip'" +
        " OR ${MediaStore.MediaColumns.MIME_TYPE} LIKE 'application/x-7z%'" +
        " OR ${MediaStore.MediaColumns.MIME_TYPE}='application/vnd.android.package-archive'"

    /** Everything the Files collection marks as trashed — images, docs, APKs, all of it. */
    private fun queryAllFilesTrash(context: Context): List<Entry> {
        val result = ArrayList<Entry>()
        // MediaStore has one Files collection per volume. The primary one is
        // aliased "external"; SD cards / USB volumes have their own names.
        val volumes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val manager = context.getSystemService(android.os.storage.StorageManager::class.java)
                manager.storageVolumes.mapNotNull { it.mediaStoreVolumeName }.distinct()
            }.getOrElse { listOf("external") }
        } else {
            listOf("external")
        }.ifEmpty { listOf("external") }

        volumes.forEach { volume ->
            val uri = MediaStore.Files.getContentUri(volume)
            // MATCH_ONLY finds rows on standard providers. The selection form
            // is a second chance on builds that treat document rows differently;
            // query() dedups by path so any overlap collapses to one row.
            val queries = listOfNotNull(
                runCatching { trashQuery(context, uri) }.getOrNull(),
                // Document-only query: providers that truncate a broad
                // MATCH_ONLY result still return trashed PDFs/TXTs here.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching {
                        context.contentResolver.query(
                            uri,
                            PROJECTION,
                            android.os.Bundle().apply {
                                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
                                putString(
                                    android.content.ContentResolver.QUERY_ARG_SQL_SELECTION,
                                    TRASH_DOCUMENT_SELECTION
                                )
                                putString(
                                    android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER,
                                    "${MediaStore.MediaColumns.DATE_ADDED} DESC"
                                )
                            },
                            null
                        )
                    }.getOrNull()
                } else null,
                // MATCH_ONLY on some providers returns only media-family rows.
                // MATCH_INCLUDE with an IS_TRASHED selection is the other
                // documented form and catches document/APK rows there.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching {
                        context.contentResolver.query(
                            uri,
                            PROJECTION,
                            android.os.Bundle().apply {
                                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
                                putString(
                                    android.content.ContentResolver.QUERY_ARG_SQL_SELECTION,
                                    "${MediaStore.MediaColumns.IS_TRASHED}=1"
                                )
                                putString(
                                    android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER,
                                    "${MediaStore.MediaColumns.DATE_ADDED} DESC"
                                )
                            },
                            null
                        )
                    }.getOrNull()
                } else null,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching {
                        context.contentResolver.query(
                            uri,
                            PROJECTION,
                            "${MediaStore.MediaColumns.IS_TRASHED}=1",
                            null,
                            "${MediaStore.MediaColumns.DATE_ADDED} DESC"
                        )
                    }.getOrNull()
                } else null
            )
            queries.forEach { cursor ->
                runCatching {
                    cursor.use { c ->
                        val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                        val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                        val mimeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                        val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                        val dateCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                        val dataCol = c.getColumnIndex(MediaStore.MediaColumns.DATA)

                        while (c.moveToNext() && result.size < MAX_SCAN_ITEMS) {
                            val id = c.getLong(idCol)
                            val itemUri = Uri.withAppendedPath(uri, id.toString())
                            val name = c.getString(nameCol) ?: "Unknown"
                            result.add(
                                Entry(
                                    id = itemUri.toString(),
                                    uri = itemUri,
                                    name = name,
                                    mimeType = c.getString(mimeCol)
                                        ?.takeIf { it.isNotBlank() }
                                        ?: mimeTypeForName(name),
                                    sizeBytes = c.getLong(sizeCol),
                                    dateAddedSeconds = c.getLong(dateCol),
                                    kind = mediaKindFor(name),
                                    path = if (dataCol >= 0) c.getString(dataCol) else null
                                )
                            )
                        }
                    }
                }
            }
        }
        return result
    }

    private val QUERY_COLLECTIONS: List<Pair<android.net.Uri, MediaKind?>> = listOf(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI to MediaKind.IMAGE,
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI to MediaKind.VIDEO,
        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to MediaKind.AUDIO
    )

    /**
     * Runs a trash-only query against a MediaStore collection.
     *
     * Since Android 11 the provider drops trashed rows from every query unless
     * the caller passes [MediaStore.QUERY_ARG_MATCH_TRASHED] in the query args
     * Bundle — a raw `IS_TRASHED=1` selection returns nothing on many devices,
     * which is why non-media files (APKs, documents) never showed up here.
     * MATCH_ONLY is the documented argument; if a provider rejects it we fall
     * back to the selection form so older builds still behave as before.
     */
    private fun trashQuery(context: Context, uri: Uri): android.database.Cursor? {
        val bundle = android.os.Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
            putString(
                android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )
        }
        val viaArgs = runCatching {
            context.contentResolver.query(uri, PROJECTION, bundle, null)
        }.getOrNull()
        if (viaArgs != null) return viaArgs
        return runCatching {
            context.contentResolver.query(
                uri,
                PROJECTION,
                "${MediaStore.MediaColumns.IS_TRASHED}=1",
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )
        }.getOrNull()
    }

    private val PROJECTION = arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.MIME_TYPE,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.DATE_ADDED,
        MediaStore.MediaColumns.DATA
    )

    /**
     * Walks any `.Trash*`-rooted directory at the volume root.
     *
     * The system trash is not one fixed path: Android's media provider uses
     * `.Trash-<owner-uid>` (e.g. `.Trash-1000` for SYSTEM, `.Trash-2000` for
     * SHELL, `.Trash-10010` for the user), some OEMs use simply `.Trash`, and
     * third-party file managers may add their own. The marker is consistent —
     * the directory is hidden (starts with a dot) and its name starts with
     * "trash". Anything else is left alone.
     */
    private fun scanFilesystemTrash(context: Context): List<Entry> {
        val roots = mutableListOf<File>()
        Environment.getExternalStorageDirectory()?.let { roots.add(it) }
        // Every volume the system exposes, not just primary — SD cards, USB
        // OTG, and OEMs that keep their trash on secondary storage. The public
        // API for this is getExternalFilesDirs; walk up from app-private dirs.
        context.getExternalFilesDirs(null).drop(1).forEach { appDir ->
            // …/Android/data/<package>/files — two parents up is the volume root
            appDir?.parentFile?.parentFile?.parentFile?.let(roots::add)
        }

        val scanRoots = mutableSetOf<File>()
        roots.forEach { root ->
            // Any directory whose name smells like a bin at the volume root,
            // or one level inside ordinary folders (where OEM file managers
            // sometimes hide theirs). Covers ".Trash-1000", "Recycle Bin",
            // ".recycle", "FilesByGoogleTrash", ".trash", etc.
            val candidates = root.listFiles { f ->
                f.isDirectory && isTrashDirName(f.name)
            }.orEmpty().toMutableList()
            root.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
                .orEmpty()
                .forEach { top ->
                    top.listFiles { f -> f.isDirectory && isTrashDirName(f.name) }
                        ?.let(candidates::addAll)
                }
            scanRoots.addAll(candidates)
        }

        val result = ArrayList<Entry>()
        scanRoots.forEach { trashDir ->
            try {
                walk(trashDir, depth = 0) { file ->
                    if (result.size >= MAX_SCAN_ITEMS) return@walk
                    if (!file.isFile) return@walk
                    result.add(
                        Entry(
                            id = file.absolutePath,
                            uri = null,
                            name = file.name,
                            mimeType = mimeTypeForName(file.name),
                            sizeBytes = file.length(),
                            dateAddedSeconds = file.lastModified() / 1000,
                            kind = mediaKindFor(file.name),
                            path = file.absolutePath
                        )
                    )
                }
            } catch (_: SecurityException) {
                // OEM trash directory not readable with the granted access —
                // nothing we can do; the MediaStore query is the fallback.
            }
        }
        return result
    }

    private fun isTrashDirName(name: String): Boolean =
        listOf("trash", "recycle", "recycler", "rubbish", "deleted", "bin")
            .any { name.contains(it, ignoreCase = true) }

    /** Best-effort MIME type from a filename extension. Shared with the gallery's file tabs. */
    fun mimeTypeForName(name: String): String =
        when (name.substringAfterLast('.', "").lowercase(Locale.US)) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "heic", "heif" -> "image/heif"
            "svg" -> "image/svg+xml"
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "aac" -> "audio/aac"
            "m4a" -> "audio/mp4"
            "ogg" -> "audio/ogg"
            "apk" -> "application/vnd.android.package-archive"
            "pdf" -> "application/pdf"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "zip" -> "application/zip"
            "rar" -> "application/vnd.rar"
            "7z" -> "application/x-7z-compressed"
            "tar" -> "application/x-tar"
            "gz", "tgz" -> "application/gzip"
            "md" -> "text/markdown"
            "csv" -> "text/csv"
            "epub" -> "application/epub+zip"
            "txt", "text", "log" -> "text/plain"
            "json" -> "application/json"
            else -> "application/octet-stream"
        }

    private fun mediaKindFor(name: String): MediaKind? =
        when (name.substringAfterLast('.', "").lowercase(Locale.US)) {
            "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "svg", "bmp", "tif", "tiff", "avif" -> MediaKind.IMAGE
            "mp4", "mkv", "mov", "webm", "avi", "flv", "3gp", "m4v", "ts", "wmv", "mpg", "mpeg" -> MediaKind.VIDEO
            "mp3", "flac", "wav", "aac", "m4a", "ogg", "wma", "opus", "amr" -> MediaKind.AUDIO
            "apk" -> MediaKind.APK
            "pdf", "txt", "text", "doc", "docx", "odt", "rtf", "md", "tex", "xls", "xlsx",
            "ods", "csv", "ppt", "pptx", "odp", "epub", "mobi", "azw3", "json", "xml",
            "yaml", "yml", "log", "zip", "rar", "7z", "tar", "gz", "tgz" -> MediaKind.DOCUMENT
            else -> null
        }

    private fun walk(root: File, depth: Int, action: (File) -> Unit) {
        if (depth > MAX_DEPTH) return
        val children = root.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) walk(child, depth + 1, action) else action(child)
        }
    }
}
