package com.alex.photoeditor.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.delay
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
    val fps: Float,
    val frameCount: Int,
    val durationUs: Long
) {
    // Decoded frames kept in memory, so jitter and back-and-forth scrubbing
    // reuse a slot instead of decoding its JPEG again. Pure speed: the file
    // remains the source of truth.
    private val decoded = object : android.util.LruCache<Int, Bitmap>(24) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }

    fun frameAt(sourceUs: Long): Bitmap? {
        val (index, file) = nearestSlot(sourceUs) ?: return null
        decoded.get(index)?.let { return it }
        val bitmap = runCatching { BitmapFactory.decodeFile(file.path) }.getOrNull()
            ?: return null
        decoded.put(index, bitmap)
        return bitmap
    }

    /**
     * A filmstrip tile: the nearest written slot, scaled down to [heightPx].
     * Reads the same small JPEGs the scrub copy already holds, so thumbnails
     * cost a file read instead of a video decode — this is why the strip fills
     * immediately instead of seconds later.
     */
    fun tileAt(sourceUs: Long, heightPx: Int): Bitmap? {
        if (heightPx <= 0) return null
        val file = fileAt(sourceUs) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outHeight / (sample * 2) >= heightPx) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val decodedTile = runCatching { BitmapFactory.decodeFile(file.path, options) }.getOrNull()
            ?: return null
        val scale = heightPx.toFloat() / decodedTile.height
        val width = (decodedTile.width * scale).roundToInt().coerceAtLeast(2)
        val scaled = Bitmap.createScaledBitmap(decodedTile, width, heightPx, true)
        if (scaled !== decodedTile) decodedTile.recycle()
        return scaled
    }

    private fun fileAt(sourceUs: Long): File? = nearestSlot(sourceUs)?.second

    /** Nearest written slot to [sourceUs] with its file; null while nothing is near. */
    private fun nearestSlot(sourceUs: Long): Pair<Int, File>? {
        if (frameCount <= 0) return null
        // Copy covers the whole source file; sourceUs is already absolute.
        val local = sourceUs.coerceIn(0L, durationUs)
        val index = (local / 1_000_000f * fps).roundToInt()
            .coerceIn(0, frameCount - 1)
        // DO NOT REMOVE: a copy built within the open-time budget is usually
        // partial for a brand-new video. Nearest-frame lookup is what makes
        // scrubbing smooth before the cache finishes; exact-slot-only lookups
        // force slow original-file decoding on every step and feel terrible.
        // Small radius only: a far neighbour would make the preview stick to
        // the first/last frame near a clip edge ("magnetic" ends).
        for (offset in 0 until minOf(frameCount, 8)) {
            for (i in listOf(index - offset, index + offset)) {
                if (i !in 0 until frameCount) continue
                val file = File(folder, "$i.jpg")
                if (file.isFile) return i to file
            }
        }
        return null
    }

    companion object {
        private const val FPS = 15
        private const val LONG_SIDE = 480
        private const val MAX_FRAMES = 600
        private const val META = "meta"

        /** Small identity file so [open] needs no duration probe. */
        private fun writeMeta(folder: File, fps: Float, count: Int, durationUs: Long) {
            runCatching { File(folder, META).writeText("$fps\n$count\n$durationUs") }
        }

        /** Copy rate: up to 15 fps, lowered on long files so frames span the whole video. */
        private fun rateFor(durationUs: Long, count: Int): Float =
            count.toFloat() / (durationUs / 1_000_000f).coerceAtLeast(0.001f)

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
        /** Folder identity: one copy per source file, independent of clips. */
        fun folderFor(context: Context, sourcePath: String): File {
            val file = File(sourcePath)
            val id = listOf(
                sourcePath.hashCode(), file.length(), file.lastModified()
            ).hashCode()
            return File(context.cacheDir, "scrub/$id")
        }

        /** Adopts an existing (possibly partial) copy without building. */
        fun existing(context: Context, sourcePath: String, durationUs: Long): ScrubCopy? {
            // A copy written by a newer build records how many slots it has,
            // which keeps a copy built with a different frame budget accurate.
            val folder = folderFor(context, sourcePath)
            val meta = File(folder, META)
            if (meta.isFile) {
                val lines = runCatching { meta.readLines() }.getOrNull()
                if (lines != null && lines.size >= 3) {
                    val fps = lines[0].toFloatOrNull()
                    val count = lines[1].toIntOrNull()
                    val duration = lines[2].toLongOrNull()
                    if (fps != null && count != null && count > 0 && duration != null) {
                        return ScrubCopy(folder, fps, count, duration)
                    }
                }
            }
            if (durationUs <= 0L) return null
            val count = min(
                MAX_FRAMES,
                (durationUs / 1_000_000f * FPS).roundToInt().coerceAtLeast(1)
            )
            if (!File(folder, "0.jpg").isFile) return null
            return ScrubCopy(folder, rateFor(durationUs, count), count, durationUs)
        }

        /**
         * Opens the copy from disk without knowing its duration, using the
         * metadata written alongside the frames. This is what lets the
         * filmstrip read the copy the moment a video is imported.
         */
        fun open(context: Context, sourcePath: String): ScrubCopy? {
            val folder = folderFor(context, sourcePath)
            if (!folder.isDirectory) return null
            val meta = File(folder, META)
            if (meta.isFile) {
                val lines = runCatching { meta.readLines() }.getOrNull()
                if (lines != null && lines.size >= 3) {
                    val fps = lines[0].toFloatOrNull()
                    val count = lines[1].toIntOrNull()
                    val duration = lines[2].toLongOrNull()
                    if (fps != null && count != null && count > 0 && duration != null) {
                        return ScrubCopy(folder, fps, count, duration)
                    }
                }
            }
            // Copy written by an older build, before the metadata file.
            val count = folder.list()?.count { it.endsWith(".jpg") } ?: 0
            if (count == 0) return null
            val durationUs = runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(sourcePath)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLong()?.times(1000L)
                } finally {
                    runCatching { retriever.release() }
                }
            }.getOrNull() ?: return null
            if (durationUs <= 0L) return null
            return ScrubCopy(folder, rateFor(durationUs, count), count, durationUs)
        }

        suspend fun build(
            context: Context,
            sourcePath: String,
            durationUs: Long,
            onProgress: (suspend (written: Int, total: Int) -> Unit)? = null
        ): ScrubCopy? {
            if (durationUs <= 0L) return null
            val count = min(
                MAX_FRAMES,
                (durationUs / 1_000_000f * FPS).roundToInt().coerceAtLeast(1)
            )
            val folder = folderFor(context, sourcePath)
            val existing = ScrubCopy(folder, rateFor(durationUs, count), count, durationUs)
            if (File(folder, "0.jpg").isFile) {
                // Adopted copy: make sure the strip can open it without the
                // duration being recomputed.
                writeMeta(folder, existing.fps, count, durationUs)
                return existing
            }
            if (folder.exists()) folder.deleteRecursively()
            if (!folder.mkdirs()) return null
            writeMeta(folder, existing.fps, count, durationUs)

            // Coverage first: a few frames spread over the whole file so even
            // a copy cut short at 5 s can scrub from 0:00 to the last second.
            val coverageStride = maxOf(1, (count + 63) / 64)
            val coverageRetriever = MediaMetadataRetriever()
            try {
                coverageRetriever.setDataSource(sourcePath)
                val sourceFps = sourceFps(sourcePath)
                for (i in 0 until count step coverageStride) {
                    val at = i * (durationUs / count).coerceAtLeast(1L)
                    val indexed = if (android.os.Build.VERSION.SDK_INT >=
                        android.os.Build.VERSION_CODES.R
                    ) {
                        val index = (at / 1_000_000f * sourceFps).roundToInt()
                        runCatching { coverageRetriever.getFrameAtIndex(index) }.getOrNull()
                    } else null
                    val frame = indexed ?: coverageRetriever.getFrameAtTime(
                        at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    )
                    if (frame != null) {
                        val small = Bitmap.createScaledBitmap(
                            frame,
                            (frame.width * min(
                                1f, LONG_SIDE.toFloat() / maxOf(frame.width, frame.height)
                            )).roundToInt().coerceAtLeast(2) and 1.inv(),
                            (frame.height * min(
                                1f, LONG_SIDE.toFloat() / maxOf(frame.width, frame.height)
                            )).roundToInt().coerceAtLeast(2) and 1.inv(),
                            true
                        )
                        if (small !== frame) frame.recycle()
                        FileOutputStream(File(folder, "$i.jpg")).use { out ->
                            small.compress(Bitmap.CompressFormat.JPEG, 85, out)
                        }
                        small.recycle()
                    }
                }
            } catch (_: Throwable) {
                Unit
            } finally {
                runCatching { coverageRetriever.release() }
            }

            // CapCraft-style: one hardware decode pass into an ImageReader.
            // Every decoded frame is written immediately as a standalone JPEG,
            // so no per-slot seek is ever needed.
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            var reader: ImageReader? = null
            var written = 0
            val hardware = try {
                extractor.setDataSource(sourcePath)
                var track = -1
                var format: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val f = extractor.getTrackFormat(i)
                    if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) {
                        track = i
                        format = f
                        break
                    }
                }
                check(track >= 0 && format != null) { "No video track" }
                extractor.selectTrack(track)
                val srcW = format.getInteger(MediaFormat.KEY_WIDTH)
                val srcH = format.getInteger(MediaFormat.KEY_HEIGHT)
                val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                    runCatching { format.getInteger(MediaFormat.KEY_ROTATION) }
                        .getOrDefault(0)
                } else 0
                val uprightW: Int
                val uprightH: Int
                if (rotation == 90 || rotation == 270) {
                    uprightW = srcH
                    uprightH = srcW
                } else {
                    uprightW = srcW
                    uprightH = srcH
                }
                val scale = min(1f, LONG_SIDE.toFloat() / maxOf(uprightW, uprightH))
                val outW = (uprightW * scale).roundToInt().coerceAtLeast(2) and 1.inv()
                val outH = (uprightH * scale).roundToInt().coerceAtLeast(2) and 1.inv()

                val images = ImageReader.newInstance(
                    outW, outH, PixelFormat.RGBA_8888, 6
                )
                reader = images
                val decoder = MediaCodec.createDecoderByType(
                    format.getString(MediaFormat.KEY_MIME)
                        ?: MediaFormat.MIMETYPE_VIDEO_AVC
                )
                decoder.configure(format, images.surface, null, 0)
                decoder.start()
                codec = decoder

                val info = MediaCodec.BufferInfo()
                val slotUs = (durationUs / count).coerceAtLeast(1L)
                var inputDone = false
                var nextSlot = 0
                val deadline = System.nanoTime() + 120_000_000_000L
                while (nextSlot < count && System.nanoTime() < deadline) {
                    if (!inputDone) {
                        val input = decoder.dequeueInputBuffer(10_000L)
                        if (input >= 0) {
                            val buffer = decoder.getInputBuffer(input) ?: break
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(
                                    input, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(
                                    input, 0, size, extractor.sampleTime, extractor.sampleFlags
                                )
                                extractor.advance()
                            }
                        }
                    }
                    val output = decoder.dequeueOutputBuffer(info, 0)
                    if (output >= 0) decoder.releaseOutputBuffer(output, true)

                    val image = images.acquireLatestImage()
                    if (image != null) {
                        val ptsUs = image.timestamp / 1_000L
                        while (nextSlot < count &&
                            nextSlot * slotUs <= ptsUs + slotUs / 2
                        ) {
                            val target = File(folder, "$nextSlot.jpg")
                            if (!target.isFile) {
                                val bitmap = bitmapFrom(image, outW, outH)
                                FileOutputStream(target).use { out ->
                                    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                                }
                                bitmap.recycle()
                            }
                            nextSlot++
                            written++
                            onProgress?.invoke(written, count)
                        }
                        image.close()
                    } else {
                        delay(2L)
                    }
                }
                if (File(folder, "0.jpg").isFile) existing else null
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { reader?.close() }
                runCatching { extractor.release() }
            }
            // The hardware path is not available on every device. DO NOT DROP
            // this fallback: it is what creates the scrub copy when ImageReader
            // cannot render decoder frames (and keeps scrubbing alive).
            if (hardware != null) return hardware
            return buildWithRetriever(context, sourcePath, durationUs, count, folder, existing, onProgress)
        }

        /** Sequential retriever fallback that writes the same JPEG slots. */
        private suspend fun buildWithRetriever(
            context: Context,
            sourcePath: String,
            durationUs: Long,
            count: Int,
            folder: File,
            existing: ScrubCopy,
            onProgress: (suspend (written: Int, total: Int) -> Unit)?
        ): ScrubCopy? {
            val sourceFps = sourceFps(sourcePath)
            val retriever = MediaMetadataRetriever()
            var written = 0
            return try {
                retriever.setDataSource(sourcePath)
                val slotUs = (durationUs / count).coerceAtLeast(1L)
                // Sparse-first: even a partial copy covers the whole video,
                // so scrubbing works past the point where loading dropped.
                val order = (0 until 4).flatMap { start ->
                    (start until count step 4).toList()
                }
                for (i in order) {
                    if (File(folder, "$i.jpg").isFile) continue
                    val at = i * slotUs
                    val frame = if (android.os.Build.VERSION.SDK_INT >=
                        android.os.Build.VERSION_CODES.R
                    ) {
                        val index = (at / 1_000_000f * sourceFps).roundToInt()
                        runCatching { retriever.getFrameAtIndex(index) }.getOrNull()
                            ?: retriever.getFrameAtTime(
                                at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                            )
                    } else {
                        retriever.getFrameAtTime(
                            at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                        )
                    } ?: continue
                    val scale = min(
                        1f,
                        LONG_SIDE.toFloat() / maxOf(frame.width, frame.height)
                    )
                    val w = (frame.width * scale).roundToInt().coerceAtLeast(2) and 1.inv()
                    val h = (frame.height * scale).roundToInt().coerceAtLeast(2) and 1.inv()
                    val small = Bitmap.createScaledBitmap(frame, w, h, true)
                    if (small !== frame) frame.recycle()
                    FileOutputStream(File(folder, "$i.jpg")).use { out ->
                        small.compress(Bitmap.CompressFormat.JPEG, 85, out)
                    }
                    small.recycle()
                    written++
                    onProgress?.invoke(written, count)
                }
                if (File(folder, "0.jpg").isFile) existing else null
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }

        /** Copies an RGBA ImageReader frame into a Bitmap. */
        private fun bitmapFrom(image: Image, width: Int, height: Int): Bitmap {
            val plane = image.planes[0]
            val row = ByteArray(width * 4)
            val pixels = IntArray(width * height)
            for (y in 0 until height) {
                plane.buffer.position(y * plane.rowStride)
                plane.buffer.get(row, 0, width * 4)
                for (x in 0 until width) {
                    val r = row[x * 4].toInt() and 0xFF
                    val g = row[x * 4 + 1].toInt() and 0xFF
                    val b = row[x * 4 + 2].toInt() and 0xFF
                    val a = row[x * 4 + 3].toInt() and 0xFF
                    pixels[y * width + x] =
                        (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        }
    }
}
