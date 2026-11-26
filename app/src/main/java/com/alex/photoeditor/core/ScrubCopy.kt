package com.alex.photoeditor.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * CapCraft-style scrub copy: a cache of one small JPEG per scrub slot,
 * written once when the editor opens. Every slot stands alone, so a drag
 * lands on a frame with a single file read instead of decoding from the last
 * keyframe of the original video. Playback and the playhead at rest still
 * use the original file.
 */
data class ScrubCopy(
    val folder: File,
    val fps: Int,
    val frameCount: Int,
    val startUs: Long,
    val durationUs: Long
) {
    fun frameAt(sourceUs: Long): Bitmap? {
        if (frameCount <= 0) return null
        val local = (sourceUs - startUs).coerceIn(0L, durationUs)
        val index = (local / 1_000_000f * fps).roundToInt()
            .coerceIn(0, frameCount - 1)
        // DO NOT REMOVE: a copy built within the open-time budget is usually
        // partial for a brand-new video. Nearest-frame lookup is what makes
        // scrubbing smooth before the cache finishes; exact-slot-only lookups
        // force slow original-file decoding on every step and feel terrible.
        for (offset in 0 until frameCount) {
            for (i in listOf(index - offset, index + offset)) {
                if (i !in 0 until frameCount) continue
                val file = File(folder, "$i.jpg")
                if (file.isFile) {
                    return runCatching { BitmapFactory.decodeFile(file.path) }.getOrNull()
                }
            }
        }
        return null
    }

    companion object {
        private const val FPS = 15
        private const val LONG_SIDE = 480
        private const val MAX_FRAMES = 300

        /** Real source frame rate, so index-based retrieval lands on the right frame. */
        private fun sourceFps(path: String): Int {
            val extractor = MediaExtractor()
            return try {
                extractor.setDataSource(path)
                var fps = 30
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/")) {
                        fps = runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE) }
                            .getOrDefault(30).coerceIn(1, 120)
                        break
                    }
                }
                fps
            } catch (_: Throwable) {
                30
            } finally {
                runCatching { extractor.release() }
            }
        }

        /** Writes the copy into the app cache. Safe to call off the main thread. */
        fun build(
            context: Context,
            sourcePath: String,
            startUs: Long,
            durationUs: Long
        ): ScrubCopy? {
            if (durationUs <= 0L) return null
            val count = min(
                MAX_FRAMES,
                (durationUs / 1_000_000f * FPS).roundToInt().coerceAtLeast(1)
            )
            val folder = File(
                context.cacheDir,
                "scrub/${sourcePath.hashCode()}_${startUs}_${durationUs}"
            )
            val existing = ScrubCopy(folder, FPS, count, startUs, durationUs)
            // Reuse a partial copy; missing frames fall back to the original.
            if (File(folder, "0.jpg").isFile) return existing
            if (folder.exists()) folder.deleteRecursively()
            if (!folder.mkdirs()) return null

            val sourceFps = sourceFps(sourcePath)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(sourcePath)
                val slotUs = 1_000_000L / FPS
                // Write every fourth slot first, then fill the gaps: if the
                // 5 s budget cuts the build short, the partial copy still
                // covers the whole timeline and nearest-frame lookup works.
                val order = (0 until 4).flatMap { start ->
                    (start until count step 4).toList()
                }
                for (i in order) {
                    val at = startUs + i * slotUs
                    val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val index = (at / 1_000_000f * sourceFps).roundToInt()
                        runCatching { retriever.getFrameAtIndex(index) }.getOrNull()
                            ?: retriever.getFrameAtTime(
                                at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                            )
                    } else {
                        retriever.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    } ?: continue
                    val scale = min(1f, LONG_SIDE.toFloat() / maxOf(frame.width, frame.height))
                    val w = (frame.width * scale).roundToInt().coerceAtLeast(2) and 1.inv()
                    val h = (frame.height * scale).roundToInt().coerceAtLeast(2) and 1.inv()
                    val small = Bitmap.createScaledBitmap(frame, w, h, true)
                    if (small !== frame) frame.recycle()
                    FileOutputStream(File(folder, "$i.jpg")).use { out ->
                        small.compress(Bitmap.CompressFormat.JPEG, 85, out)
                    }
                    small.recycle()
                }
                return if (File(folder, "0.jpg").isFile) existing else null
            } catch (_: Throwable) {
                return null
            } finally {
                runCatching { retriever.release() }
            }
        }
    }
}
