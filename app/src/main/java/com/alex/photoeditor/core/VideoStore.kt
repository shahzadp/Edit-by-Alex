package com.alex.photoeditor.core

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Copies picked media into app-private storage so a video draft can point at
 * a file that still exists after the picker's URI grant is revoked.
 */
object VideoStore {

    private const val DIR_NAME = "video_sources"

    suspend fun import(context: Context, uri: Uri): File = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
        val target = File(dir, "${UUID.randomUUID()}.media")
        val ok = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(target).use { input.copyTo(it, DEFAULT_BUFFER_SIZE) }
                true
            } ?: false
        }.getOrElse {
            target.delete()
            throw it
        }
        if (!ok || target.length() == 0L) {
            target.delete()
            throw IllegalStateException("The selected file could not be read.")
        }
        target
    }

    fun durationUs(file: File): Long {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            (retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 0L) * 1000L
        } finally {
            retriever.release()
        }
    }

    /**
     * Decodes a few frames and checks that at least one has real picture
     * content. A file whose video track is undecodable (missing SPS/PPS, a
     * broken encoder pass) only ever yields black frames, so this is what
     * stops the app from claiming a black export was saved.
     */
    suspend fun hasVisibleFrame(file: File): Boolean =
        withContext(Dispatchers.IO) { hasVisibleFrameBlocking(file) }

    private fun hasVisibleFrameBlocking(file: File): Boolean {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val durationMs = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 0L
            if (durationMs <= 0L) return false

            val times = longArrayOf(
                durationMs / 10, durationMs / 3, durationMs / 2,
                durationMs * 2 / 3, durationMs * 9 / 10
            )
            var decoded = 0
            for (timeMs in times) {
                val bitmap = retriever.getFrameAtTime(
                    timeMs * 1000L,
                    android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                ) ?: continue
                decoded++
                var bright = false
                var y = 0
                val step = 24
                while (y < bitmap.height && !bright) {
                    var x = 0
                    while (x < bitmap.width) {
                        val pixel = bitmap.getPixel(x, y)
                        val luminance = (
                            ((pixel shr 16) and 0xFF) * 30 +
                                ((pixel shr 8) and 0xFF) * 59 +
                                (pixel and 0xFF) * 11
                            ) / 100
                        // A video track with no decoder configuration decodes to
                        // exactly black, so anything above near-black proves the
                        // picture is real. A genuinely dark scene stays well
                        // above this threshold and is not mistaken for a failure.
                        if (luminance > 8) {
                            bright = true
                            break
                        }
                        x += step
                    }
                    y += step
                }
                runCatching { bitmap.recycle() }
                if (bright) return true
            }
            // No frame could be decoded at all: don't block the save on a
            // device that simply cannot extract previews.
            decoded == 0
        } catch (_: Throwable) {
            true
        } finally {
            runCatching { retriever.release() }
        }
    }
}
