package com.alex.photoeditor.core

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/** Output container formats supported by the exporter. */
enum class ExportFormat(
    val label: String,
    val extension: String,
    val mimeType: String
) {
    JPEG("JPEG", "jpg", "image/jpeg"),
    PNG("PNG", "png", "image/png"),
    WEBP("WebP", "webp", "image/webp")
}

/** Everything the user can configure in the export sheet. */
data class ExportSettings(
    val format: ExportFormat = ExportFormat.JPEG,
    val quality: Int = 92,
    val maxDimension: Int? = null,
    val stripMetadata: Boolean = true,
    val fileName: String? = null
)

/**
 * Writes the final image to shared storage and/or hands it to another app.
 *
 * Uses MediaStore on API 29+ so no storage permission is needed, and falls
 * back to the app's own directory on older releases.
 */
class Exporter(private val context: Context) {

    /** Renders, encodes and saves a copy into the device gallery. */
    suspend fun saveToGallery(
        bitmap: Bitmap,
        settings: ExportSettings
    ): Uri? = withContext(Dispatchers.IO) {
        val scaled = settings.maxDimension?.let { scaleToFit(bitmap, it) } ?: bitmap
        val name = buildFileName(settings)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveViaMediaStore(name, scaled, settings)
            } else {
                saveLegacy(name, scaled, settings)
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    /**
     * Overwrites the photo at [uri] in place ("Save Over").
     *
     * The caller is responsible for choosing a format that matches the source
     * file — writing JPEG bytes into a `.png` path would leave a corrupt file.
     */
    suspend fun saveOver(
        uri: Uri,
        bitmap: Bitmap,
        settings: ExportSettings
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            if (uri.scheme == "file") {
                val path = uri.path ?: return@withContext false
                FileOutputStream(File(path)).use { compress(bitmap, settings, it) }
                // Legacy file paths need an explicit media scan; a content://
                // MediaStore row is updated in place by openOutputStream.
                runCatching {
                    context.sendBroadcast(Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, uri))
                }
                true
            } else {
                val out = context.contentResolver.openOutputStream(uri, "wt")
                    ?: return@withContext false
                out.use { compress(bitmap, settings, it) }
                // If the source was HEIC (or any type we re-encode), keep the
                // MediaStore MIME column in sync with the bytes now in the file.
                if (uri.authority == "media") {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.MIME_TYPE, settings.format.mimeType)
                    }
                    runCatching { context.contentResolver.update(uri, values, null, null) }
                }
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    /** Copies a finished video file into the device's Movies folder. */
    suspend fun saveVideoToGallery(file: File, displayName: String): Uri? =
        withContext(Dispatchers.IO) {
            lastSaveInfo = ""
            val name = if (displayName.endsWith(".mp4", true)) displayName else "$displayName.mp4"

            // MediaStore is the only reliable way to make a file appear in the
            // gallery on modern Android; a plain file + scanFile is ignored.
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES)
                } else {
                    @Suppress("DEPRECATION")
                    put(
                        MediaStore.Video.Media.DATA,
                        File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                            name
                        ).absolutePath
                    )
                }
            }

            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: run {
                    android.util.Log.e("EBX-EXPORT", "insert returned null for $name")
                    return@withContext null
                }
            android.util.Log.w("EBX-EXPORT", "inserted $uri for $name")

            // Two write strategies; some providers reject openOutputStream.
            var written = false
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    java.io.FileInputStream(file).use { it.copyTo(out, DEFAULT_BUFFER_SIZE) }
                    written = true
                }
            }.onFailure { android.util.Log.e("EBX-EXPORT", "stream write failed: ${it.message}") }

            if (!written) {
                runCatching {
                    context.contentResolver.openFileDescriptor(uri, "w")?.use { pfd ->
                        FileOutputStream(pfd.fileDescriptor).use { out ->
                            java.io.FileInputStream(file).use { it.copyTo(out, DEFAULT_BUFFER_SIZE) }
                            written = true
                        }
                    }
                }.onFailure { android.util.Log.e("EBX-EXPORT", "fd write failed: ${it.message}") }
            }

            // Verify the row actually holds bytes. Some providers accept the
            // write but return an empty stream; that used to be reported as
            // "saved" while no video appeared anywhere.
            if (written) {
                written = runCatching {
                    context.contentResolver.openInputStream(uri)?.use { it.read() >= 0 } ?: false
                }.getOrDefault(false)
            }

            if (!written) {
                runCatching { context.contentResolver.delete(uri, null, null) }
                // The app already holds MANAGE_EXTERNAL_STORAGE, so a direct
                // file in Movies is the dependable last resort.
                val direct = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    name
                )
                val directOk = runCatching {
                    direct.parentFile?.mkdirs()
                    FileInputStream(file).use { input ->
                        FileOutputStream(direct).use { output -> input.copyTo(output, DEFAULT_BUFFER_SIZE) }
                    }
                    direct.length() > 0L
                }.getOrDefault(false)
                if (!directOk) {
                    android.util.Log.e("EBX-EXPORT", "no write strategy worked")
                    return@withContext null
                }
                MediaScannerConnection.scanFile(
                    context, arrayOf(direct.absolutePath), arrayOf("video/mp4"), null
                )
                lastSaveInfo = "direct ${direct.length()}B"
                android.util.Log.w("EBX-EXPORT", "direct save ${direct.absolutePath} len=${direct.length()}")
                return@withContext Uri.fromFile(direct)
            }

            lastSaveInfo = "MediaStore ${file.length()}B"
            android.util.Log.w("EBX-EXPORT", "wrote uri=$uri sourceLen=${file.length()}")
            uri
        }

    /** Writes a full-quality copy into app-private storage (for "backup"). */
    suspend fun saveToAppStorage(bitmap: Bitmap, settings: ExportSettings): File? =
        withContext(Dispatchers.IO) {
            val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "exports")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, buildFileName(settings))
            val ok = FileOutputStream(file).use { compress(bitmap, settings, it) }
            if (ok) file else null
        }

    /** Encodes to a temp file and returns a shareable content:// Uri. */
    suspend fun createShareUri(bitmap: Bitmap, settings: ExportSettings): Uri? =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "share").apply { mkdirs() }
            val file = File(dir, buildFileName(settings))
            val ok = FileOutputStream(file).use { compress(bitmap, settings, it) }
            if (!ok) return@withContext null

            val authority = "${context.packageName}.fileprovider"
            androidx.core.content.FileProvider.getUriForFile(context, authority, file)
        }

    /** Builds a share intent for the given image. */
    fun shareIntent(uri: Uri, format: ExportFormat): Intent {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = format.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Share edited photo")
    }

    // ------------------------------------------------------------ internals

    private fun saveViaMediaStore(
        name: String,
        bitmap: Bitmap,
        settings: ExportSettings
    ): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, settings.format.mimeType)
            // Deliberately omit DATE_TAKEN/LOCATION so stripped metadata stays
            // stripped even after the system re-scans the file.
            if (settings.stripMetadata) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
            }
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null

        // Encode straight into the resolver's stream. Building a ByteArray
        // first meant holding the whole encoded image in memory and copying it
        // in one more go, which for a large PNG was tens of megabytes of extra
        // work and allocation.
        val written = resolver.openOutputStream(uri)?.use {
            compress(bitmap, settings, it)
        } ?: false

        if (!written) {
            // Do not leave a zero-byte pending row behind.
            runCatching { resolver.delete(uri, null, null) }
            return null
        }

        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(name: String, bitmap: Bitmap, settings: ExportSettings): Uri? {
        val dir = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_PICTURES
        )
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, name)
        val written = FileOutputStream(file).use { compress(bitmap, settings, it) }
        if (!written) return null

        // Make it visible to the gallery immediately.
        MediaStore.Images.Media.insertImage(
            context.contentResolver, file.absolutePath, name, "Edited photo"
        )
        return Uri.fromFile(file)
    }

    /**
     * Compresses [bitmap] directly into [out].
     *
     * Returning the success flag rather than a byte array keeps the encoded
     * payload out of the heap entirely on the gallery and share paths.
     */
    private fun compress(
        bitmap: Bitmap,
        settings: ExportSettings,
        out: java.io.OutputStream
    ): Boolean {
        val quality = settings.quality.coerceIn(1, 100)
        return when (settings.format) {
            ExportFormat.JPEG -> bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            ExportFormat.PNG -> compressPng(bitmap, out)
            ExportFormat.WEBP ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, out)
                } else {
                    @Suppress("DEPRECATION")
                    bitmap.compress(Bitmap.CompressFormat.WEBP, quality, out)
                }
        }
    }

    /**
     * PNG encode, writing through a large buffer.
     *
     * `Bitmap.compress` emits the deflate stream in small chunks. Handing it
     * the resolver's output stream directly meant every one of those chunks
     * became a separate write syscall into a pipe, which is the single largest
     * avoidable cost in a PNG export. One large buffer absorbs them.
     *
     * Note on the remaining time: lossless PNG is dominated by zlib itself, and
     * that cost is unavoidable while keeping the file genuinely lossless. The
     * only ways to go materially faster are to reduce the pixel count or switch
     * to WebP, so this removes the overhead around the compression rather than
     * the compression itself.
     */
    private fun compressPng(bitmap: Bitmap, out: java.io.OutputStream): Boolean {
        val buffered = java.io.BufferedOutputStream(out, PNG_BUFFER_BYTES)
        val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffered)
        // Must flush before the caller closes the underlying stream, otherwise
        // the tail of the PNG can be lost.
        buffered.flush()
        return ok
    }

    private fun scaleToFit(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longEdge = maxOf(bitmap.width, bitmap.height)
        if (longEdge <= maxEdge) return bitmap
        val ratio = maxEdge.toFloat() / longEdge
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt().coerceAtLeast(1),
            (bitmap.height * ratio).toInt().coerceAtLeast(1),
            true
        )
    }

    private fun buildFileName(settings: ExportSettings): String {
        val base = settings.fileName
            ?.takeIf { it.isNotBlank() }
            ?: "PhotoEditor_${System.currentTimeMillis()}"
        val cleaned = base.substringBeforeLast('.').ifBlank { "PhotoEditor" }
        return "$cleaned.${settings.format.extension}"
    }

    companion object {
        /** Where the last video actually landed; surfaced in the save message. */
        @Volatile
        var lastSaveInfo: String = ""

        /**
         * Write buffer for encoding.
         *
         * Large enough that a full deflate stream is written in a handful of
         * calls rather than thousands.
         */
        const val PNG_BUFFER_BYTES = 256 * 1024
    }
}
