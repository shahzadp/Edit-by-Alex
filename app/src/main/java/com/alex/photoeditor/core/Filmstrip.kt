package com.alex.photoeditor.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.util.LruCache
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Filmstrip frames, built the way CapCraft builds them: seek to the keyframe
 * before each tile and decode that one frame. Eight seeks and eight small
 * decodes give a whole strip in a fraction of a second, instead of decoding
 * the footage up to each tile or waiting for a scrub copy to finish.
 *
 * The strip is one bitmap holding [count] tiles side by side, so the timeline
 * draws slices of a single image.
 */
object Filmstrip {
    private const val CACHE_BYTES = 32 * 1024 * 1024

    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val locks = ConcurrentHashMap<String, Any>()

    /** Blocking; call off the main thread. Returns the cached strip when built. */
    fun strip(path: String, fromUs: Long, toUs: Long, count: Int, height: Int): Bitmap? {
        if (count <= 0 || height <= 0) return null
        val key = "$path|$fromUs|$toUs|$count|$height"
        cache.get(key)?.let { return it }
        val lock = locks.getOrPut(key) { Any() }
        synchronized(lock) {
            cache.get(key)?.let { return it }
            val built = runCatching { build(path, fromUs, toUs, count, height) }.getOrNull()
            if (built != null) cache.put(key, built)
            locks.remove(key)
            return built
        }
    }

    private fun build(path: String, fromUs: Long, toUs: Long, count: Int, height: Int): Bitmap? {
        val span = (toUs - fromUs).coerceAtLeast(1L)
        // Sample the middle of each slice, so a black first frame is not what
        // every strip starts with.
        val times = LongArray(count) { i ->
            fromUs + span * (2L * i + 1L) / (2L * count)
        }
        return keyframeStrip(path, times, height)
            ?: retrieverStrip(path, times, height)
    }

    /** One keyframe decode per tile; the fast path. */
    private fun keyframeStrip(path: String, times: LongArray, height: Int): Bitmap? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var reader: ImageReader? = null
        return try {
            extractor.setDataSource(path)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                if ((candidate.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) {
                    track = i
                    format = candidate
                    break
                }
            }
            if (track < 0 || format == null) return null
            extractor.selectTrack(track)

            val srcW = format.getInteger(MediaFormat.KEY_WIDTH)
            val srcH = format.getInteger(MediaFormat.KEY_HEIGHT)
            val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                runCatching { format.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
            } else 0
            val uprightW = if (rotation == 90 || rotation == 270) srcH else srcW
            val uprightH = if (rotation == 90 || rotation == 270) srcW else srcH
            if (uprightW <= 0 || uprightH <= 0) return null

            val tileH = height.coerceIn(16, 512)
            val tileW = (tileH.toFloat() * uprightW / uprightH).roundToInt()
                .coerceAtLeast(2) and 1.inv()

            val images = ImageReader.newInstance(tileW, tileH, PixelFormat.RGBA_8888, 4)
            reader = images
            val decoder = MediaCodec.createDecoderByType(
                format.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_VIDEO_AVC
            )
            decoder.configure(format, images.surface, null, 0)
            decoder.start()
            codec = decoder

            val tiles = arrayOfNulls<Bitmap>(times.size)
            val info = MediaCodec.BufferInfo()
            var drawn = 0
            times.forEachIndexed { index, at ->
                val image = decodeAt(extractor, decoder, images, info, at) ?: return@forEachIndexed
                tiles[index] = bitmapFrom(image, tileW, tileH)
                image.close()
                drawn++
            }
            if (drawn == 0) return null
            // No black tiles: a slot that would not decode takes the picture
            // before it, or the first one after when it is the very first.
            val first = tiles.indexOfFirst { it != null }
            var previous: Bitmap? = null
            for (i in tiles.indices) {
                val tile = tiles[i] ?: previous ?: tiles.drop(first).firstOrNull { it != null }
                tiles[i] = tile
                previous = tile
            }
            val strip = Bitmap.createBitmap(tileW * times.size, tileH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(strip)
            tiles.forEachIndexed { index, tile ->
                if (tile != null) {
                    canvas.drawBitmap(
                        tile, null,
                        Rect(index * tileW, 0, (index + 1) * tileW, tileH), null
                    )
                }
            }
            strip
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { reader?.close() }
            runCatching { extractor.release() }
        }
    }

    /** Decodes the frame at (or just before) [atUs] after a keyframe seek. */
    private fun decodeAt(
        extractor: MediaExtractor,
        decoder: MediaCodec,
        images: ImageReader,
        info: MediaCodec.BufferInfo,
        atUs: Long
    ): Image? {
        extractor.seekTo(atUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        decoder.flush()
        // Drop anything left over from the previous seek.
        while (true) {
            val stale = images.acquireLatestImage() ?: break
            stale.close()
        }
        var queued = 0
        var drained = false
        val deadline = System.nanoTime() + 1_000_000_000L
        while (System.nanoTime() < deadline) {
            if (queued < 6 && !drained) {
                val input = decoder.dequeueInputBuffer(2_000L)
                if (input >= 0) {
                    val buffer = decoder.getInputBuffer(input)
                    val size = if (buffer == null) -1 else extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        decoder.queueInputBuffer(
                            input, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        drained = true
                    } else {
                        decoder.queueInputBuffer(
                            input, 0, size, extractor.sampleTime, extractor.sampleFlags
                        )
                        extractor.advance()
                    }
                    queued++
                }
            }
            val output = decoder.dequeueOutputBuffer(info, 2_000L)
            if (output >= 0) decoder.releaseOutputBuffer(output, true)
            val image = images.acquireLatestImage()
            if (image != null) return image
            if (drained && output == MediaCodec.INFO_TRY_AGAIN_LATER) break
        }
        return null
    }

    /** Last resort: ask the retriever for each tile. */
    private fun retrieverStrip(path: String, times: LongArray, height: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        var strip: Bitmap? = null
        var canvas: Canvas? = null
        var tileW = 0
        var drawn = 0
        return try {
            retriever.setDataSource(path)
            val first = times.firstOrNull() ?: return null
            val probe = retriever.getFrameAtTime(first, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null
            tileW = (height.toFloat() * probe.width / probe.height).roundToInt()
                .coerceAtLeast(2) and 1.inv()
            val out = Bitmap.createBitmap(tileW * times.size, height, Bitmap.Config.ARGB_8888)
            strip = out
            val c = Canvas(out)
            canvas = c
            times.forEachIndexed { index, at ->
                val frame = if (index == 0) probe else
                    retriever.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: return@forEachIndexed
                c.drawBitmap(
                    frame, null,
                    Rect(index * tileW, 0, (index + 1) * tileW, height), null
                )
                if (frame !== probe) frame.recycle()
                drawn++
            }
            probe.recycle()
            if (drawn == 0) {
                out.recycle()
                null
            } else out
        } catch (_: Throwable) {
            strip?.recycle()
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** Copies an RGBA_8888 reader frame, cropping to fill the tile. */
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
                pixels[y * width + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }
}
