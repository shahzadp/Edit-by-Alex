package com.alex.photoeditor.core

import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Routes a gallery deletion so APKs never sit in app-private storage.
 *
 * Photos and videos carry MediaStore URIs and go straight to the system Trash.
 * Documents and APKs found by the disk scan carry FileProvider URIs, which
 * [MediaStore.createTrashRequest] rejects; previously that sent every deleted
 * APK into [TrashStore]'s app-private bin for 7 days. [plan] resolves the
 * MediaStore Files row for each item first, so an indexed APK can reach the
 * device's own Trash like everything else — through the system's trash request
 * or, when that URI cannot be trashed by the request, by setting
 * [MediaStore.MediaColumns.IS_TRASHED] directly under all-files access.
 * Only an APK with no MediaStore row at all is a candidate for permanent
 * deletion, and every "deleted" result is verified against the real file so
 * the gallery never hides an item that still exists in storage.
 */
object GalleryDelete {

    data class Plan(
        val items: List<MediaItem> = emptyList(),
        /** Resolved `content://media/...` URI per item URI string, when indexed. */
        val mediaUris: Map<String, Uri> = emptyMap(),
        /** System consent dialog for the indexed items, when available. */
        val trashSender: PendingIntent? = null
    ) {
        fun mediaUriFor(item: MediaItem): Uri? = mediaUris[item.uri.toString()]

        val indexedItems: List<MediaItem>
            get() = items.filter { mediaUriFor(it) != null }

        /** APKs MediaStore doesn't index at all — system Trash cannot take them. */
        val unindexedApks: List<MediaItem>
            get() = items.filter { isApkItem(it) && mediaUriFor(it) == null }

        /** Non-APK items MediaStore doesn't index — private-bin fallback. */
        val unindexedOthers: List<MediaItem>
            get() = items.filterNot(::isApkItem).filter { mediaUriFor(it) == null }
    }

    /**
     * Builds the deletion plan. Calling [MediaStore.createTrashRequest] only
     * creates a [PendingIntent] — it does not show a dialog or delete anything,
     * so it is safe to validate the request before asking the user to confirm.
     */
    fun plan(context: Context, items: List<MediaItem>): Plan {
        if (items.isEmpty()) return Plan()
        val uris = items.mapNotNull { item ->
            MediaStoreRepository.mediaStoreUriFor(context, item)?.let { item.uri.toString() to it }
        }.toMap()
        val sender = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && uris.isNotEmpty()) {
            val allUris = items.mapNotNull { uris[it.uri.toString()] }
            runCatching {
                MediaStore.createTrashRequest(context.contentResolver, allUris, true)
            }.getOrNull()
        } else null
        return Plan(items = items, mediaUris = uris, trashSender = sender)
    }

    /**
     * Sends an indexed file to the system Trash without a consent dialog.
     *
     * `IS_TRASHED` is a mutable MediaStore column; with all-files access the
     * provider moves the file into its own `.Trash-*` directory. Used when
     * [MediaStore.createTrashRequest] refuses a Files row (e.g. APKs). Returns
     * true only when the provider accepted the update AND the file actually
     * left its original path.
     */
    suspend fun trashDirectly(context: Context, item: MediaItem, mediaUri: Uri): Boolean =
        withContext(Dispatchers.IO) {
            val path = MediaStoreRepository.filePathFor(context, item)
            val updated = runCatching {
                context.contentResolver.update(
                    mediaUri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) },
                    null,
                    null
                )
            }.getOrDefault(0)
            updated > 0 && (path == null || !File(path).exists())
        }

    /**
     * Last chance to put an unindexed APK into the system Trash: asks
     * MediaProvider to scan the real file, then trashes the resulting row.
     * Returns false when the provider declines to index it (e.g. `.nomedia`
     * or `Android/data`), in which case permanent deletion is the only route
     * that keeps the file out of app-private storage.
     */
    suspend fun indexAndTrash(context: Context, item: MediaItem): Boolean =
        withContext(Dispatchers.IO) {
            val path = MediaStoreRepository.filePathFor(context, item) ?: return@withContext false
            if (!File(path).exists()) return@withContext false
            val scanned = CompletableDeferred<Boolean>()
            runCatching {
                android.media.MediaScannerConnection.scanFile(
                    context,
                    arrayOf(path),
                    arrayOf(item.mimeType.takeIf { it.isNotBlank() }
                        ?: SystemTrash.mimeTypeForName(item.name)),
                    android.media.MediaScannerConnection.OnScanCompletedListener { uri, _ ->
                        scanned.complete(uri != null)
                    }
                )
            }.onFailure { return@withContext false }
            if (withTimeoutOrNull(2_000L) { scanned.await() } != true) return@withContext false
            val row = MediaStoreRepository.mediaStoreUriFor(context, item) ?: return@withContext false
            trashDirectly(context, item, row)
        }

    /** True when the item's original file is no longer at its storage path. */
    suspend fun isGone(context: Context, item: MediaItem): Boolean = withContext(Dispatchers.IO) {
        val path = MediaStoreRepository.filePathFor(context, item)
        path == null || !File(path).exists()
    }

    /**
     * Erases an APK from shared storage and drops any MediaStore row for it.
     * Returns true only if the file is really gone from its original path; a
     * provider row disappearing alone must never hide an existing file.
     */
    suspend fun deleteApkForever(context: Context, item: MediaItem): Boolean =
        withContext(Dispatchers.IO) {
            val path = MediaStoreRepository.filePathFor(context, item)
            val file = path?.let(::File)
            if (file == null) {
                return@withContext runCatching {
                    context.contentResolver.delete(item.uri, null, null) > 0
                }.getOrDefault(false)
            }
            if (file.exists()) runCatching { file.delete() }
            if (file.exists()) {
                val uri = MediaStoreRepository.mediaStoreUriFor(context, item) ?: item.uri
                if (uri.scheme == "content") {
                    runCatching { context.contentResolver.delete(uri, null, null) }
                }
            }
            !file.exists()
        }
}
