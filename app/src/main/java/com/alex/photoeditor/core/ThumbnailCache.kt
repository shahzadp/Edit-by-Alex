package com.alex.photoeditor.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlin.math.max

/**
 * High-quality, cached thumbnails for the gallery grid, folder covers and
 * previews.
 *
 * MediaStore's generated thumbnails are small, heavily compressed JPEGs, and
 * `MediaMetadataRetriever.getFrameAtTime` used to decode a full-resolution
 * video frame only to shrink it in Java — both looked soft and made scrolling
 * slow. Here we decode from the real file at ~1.5x the requested size and do
 * one filtered downscale (or ask the decoder to scale directly for videos on
 * Android 9+), then store the result in a bounded disk cache plus a small LRU
 * memory cache so revisiting a tile is effectively instant.
 */
object ThumbnailCache {

    private const val DIR_NAME = "thumbs"
    private const val MAX_DISK_BYTES = 48L * 1024 * 1024
    private const val MAX_MEMORY_ENTRIES = 64
    private const val WEBP_QUALITY = 92
    private const val JPEG_QUALITY = 94
    /** Decode at this multiple of [size] before the final filtered downscale. */
    private const val OVERSAMPLE = 1.5f

    private val memoryLock = Any()
    private val memory = object : LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?) =
            size > MAX_MEMORY_ENTRIES
    }

    fun cacheDir(context: Context): File = File(context.cacheDir, DIR_NAME)

    /** Loads a crisp [size]-pixel thumbnail, or null when the file cannot be decoded. */
    suspend fun load(context: Context, item: MediaItem, size: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            val path = MediaStoreRepository.filePathFor(context, item)
            val stamp = path?.let { runCatching { File(it).lastModified() }.getOrDefault(0L) } ?: 0L
            val key = key("${item.uri}|$size|$stamp|${item.kind.name}")
            synchronized(memoryLock) { memory[key] }?.let { return@withContext it }

            val cached = File(cacheDir(context), "$key.img")
            if (cached.exists()) {
                val bitmap = runCatching { BitmapFactory.decodeFile(cached.absolutePath) }.getOrNull()
                if (bitmap != null) {
                    putMemory(key, bitmap)
                    return@withContext bitmap
                }
                runCatching { cached.delete() }
            }

            val decoded = if (item.kind == MediaKind.VIDEO) {
                decodeVideo(context, item, path, size)
            } else {
                decodeImage(context, item, path, size)
            } ?: return@withContext null

            writeCache(cached, decoded)
            trimDisk(context)
            putMemory(key, decoded)
            decoded
        }

    /** Removes old/over-cap cached thumbnails. Returns bytes reclaimed. */
    fun trimDisk(context: Context): Long {
        val dir = cacheDir(context)
        val files = dir.listFiles()?.filter { it.isFile } ?: return 0L
        var total = files.sumOf { it.length() }
        if (total <= MAX_DISK_BYTES) return 0L
        var freed = 0L
        files.sortedBy { it.lastModified() }.forEach { file ->
            if (total <= MAX_DISK_BYTES) return@forEach
            val length = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                total -= length
                freed += length
            }
        }
        return freed
    }

    // ------------------------------------------------------------ internals

    private fun putMemory(key: String, bitmap: Bitmap) {
        synchronized(memoryLock) { memory[key] = bitmap }
    }

    private fun key(raw: String): String =
        MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun writeCache(file: File, bitmap: Bitmap) {
        runCatching {
            val dir = file.parentFile
            if (dir != null && !dir.exists() && !dir.mkdirs()) return@runCatching
            val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            val format = if (modern) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                Bitmap.CompressFormat.JPEG
            }
            val quality = if (modern) WEBP_QUALITY else JPEG_QUALITY
            FileOutputStream(file).use { out ->
                bitmap.compress(format, quality, out)
            }
        }.onFailure { runCatching { file.delete() } }
    }

    /** High-quality decode of a local file, for trash rows and other raw paths. */
    suspend fun decodeFile(path: String, size: Int): Bitmap? = withContext(Dispatchers.IO) {
        decodeImageFile(File(path), size)
    }

    /** Decodes an image from its real path (or provider stream) with high-quality downsampling. */
    private fun decodeImage(
        context: Context,
        item: MediaItem,
        path: String?,
        size: Int
    ): Bitmap? {
        val file = path?.let { File(it) }?.takeIf { it.exists() && it.canRead() }
        if (file != null) return decodeImageFile(file, size)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val readBounds = runCatching {
            context.contentResolver.openInputStream(item.uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
        }.getOrDefault(false)
        if (readBounds != true || bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        val oversampled = (size * OVERSAMPLE).toInt()
        while (max(bounds.outWidth / sample, bounds.outHeight / sample) / 2 >= oversampled) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = context.contentResolver.openInputStream(item.uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return null
        return scaleToLongEdge(raw, size)
    }

    /** Decodes a local image file at [size] pixels with filtered downscaling and EXIF rotation. */
    private fun decodeImageFile(file: File, size: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        // Stay above the target size so the final filtered scale never upsamples.
        var sample = 1
        val oversampled = (size * OVERSAMPLE).toInt()
        while (max(bounds.outWidth / sample, bounds.outHeight / sample) / 2 >= oversampled) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        val fitted = scaleToLongEdge(raw, size)
        val rotation = runCatching {
            when (ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        }.getOrDefault(0)
        return rotate(fitted, rotation)
    }

    /**
     * Decodes a video frame at display resolution. On Android 9+ the retriever
     * scales the frame natively (preserving aspect ratio and applying rotation)
     * instead of returning a full-resolution bitmap to be shrunk in Java.
     */
    private fun decodeVideo(
        context: Context,
        item: MediaItem,
        path: String?,
        size: Int
    ): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            val file = path?.let { File(it) }?.takeIf { it.exists() }
            if (file != null) retriever.setDataSource(file.absolutePath)
            else retriever.setDataSource(context, item.uri)
            val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val encW = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
                )?.toIntOrNull() ?: 0
                val encH = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
                )?.toIntOrNull() ?: 0
                val rotation = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
                )?.toIntOrNull() ?: 0
                val swapped = rotation % 180 == 90
                val dispW = if (swapped) encH else encW
                val dispH = if (swapped) encW else encH
                val scale = if (maxOf(dispW, dispH) > size) {
                    size.toFloat() / maxOf(dispW, dispH)
                } else 1f
                val targetW = (dispW * scale).toInt().coerceAtLeast(2)
                val targetH = (dispH * scale).toInt().coerceAtLeast(2)
                if (targetW > 0 && targetH > 0) {
                    retriever.getScaledFrameAtTime(
                        0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetW, targetH
                    )
                } else {
                    retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
            } else {
                retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } ?: return null
            scaleToLongEdge(raw, size)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun scaleToLongEdge(src: Bitmap, size: Int): Bitmap {
        val longEdge = maxOf(src.width, src.height)
        if (longEdge <= size || longEdge == 0) return src
        val k = size.toFloat() / longEdge
        val out = Bitmap.createScaledBitmap(
            src,
            max(1, (src.width * k).toInt()),
            max(1, (src.height * k).toInt()),
            true
        )
        if (out !== src) runCatching { src.recycle() }
        return out
    }

    private fun rotate(src: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return src
        val rotated = Bitmap.createBitmap(
            src, 0, 0, src.width, src.height,
            Matrix().apply { postRotate(degrees.toFloat()) },
            true
        )
        if (rotated !== src) runCatching { src.recycle() }
        return rotated
    }
}
