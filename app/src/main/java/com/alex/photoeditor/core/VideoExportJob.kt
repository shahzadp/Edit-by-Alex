package com.alex.photoeditor.core

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The actual export, shared by the foreground service and the in-app fallback.
 * The caller owns the progress reporting and the notification; this object only
 * turns a timeline into a file in the gallery.
 */
/** Thrown from the progress callback when the user cancels a save. */
class ExportCancelled : CancellationException("Export cancelled")

object VideoExportJob {

    /** Non-fatal audio problem worth surfacing to the user. */
    @Volatile
    var lastWarning: String? = null

    /** AAC packets produced by the last export. */
    @Volatile
    var lastAudioPackets = 0

    suspend fun run(
        context: Context,
        request: VideoExportRequest,
        onProgress: (Float) -> Unit
    ): Result<Uri> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val output = File(app.cacheDir, "saved_${System.currentTimeMillis()}.mp4")
        lastWarning = null
        lastAudioPackets = 0
        try {
            val encoded = VideoTranscoder.stitch(
                app,
                request.videoClips,
                output,
                onProgress,
                replacementAudio = if (request.audioClips.isNotEmpty()) {
                    request.audioClips
                } else emptyList(),
                exportResolution = request.exportResolution,
                exportFps = request.exportFps,
                exportBitrateKbps = request.exportBitrateKbps,
                engineProjectPath = request.engineProjectPath,
                timelineDurationUs = request.timelineDurationUs,
                exportWidth = request.exportWidth,
                exportHeight = request.exportHeight,
            )
            lastWarning = VideoTranscoder.lastAudioWarning
            lastAudioPackets = VideoTranscoder.lastAudioPackets
            if (encoded.isFailure) {
                return@withContext Result.failure(
                    encoded.exceptionOrNull()
                        ?: IllegalStateException("The video could not be encoded")
                )
            }
            // Never claim success for a file whose video track is undecodable.
            if (!VideoStore.hasVisibleFrame(output)) {
                return@withContext Result.failure(
                    IllegalStateException("the exported video came out black")
                )
            }
            onProgress(0.99f)
            val name = "Edit_by_Alex_" +
                SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val uri = Exporter(app).saveVideoToGallery(output, name)
            if (uri == null) {
                Result.failure(IllegalStateException("Could not write the video to the gallery"))
            } else {
                onProgress(1f)
                Result.success(uri)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // FFmpegKit wraps the real UnsatisfiedLinkError as a cause. Surface
            // the chain so a native load failure is diagnosable without logcat.
            val detail = generateSequence<Throwable>(t) { it.cause }
                .toList()
                .asReversed()
                .mapNotNull { it.message?.take(240) }
                .take(3)
                .joinToString(" | ")
            Result.failure(IllegalStateException(detail, t))
        } finally {
            // The gallery already holds a copy; the staging file is pure waste.
            output.delete()
        }
    }
}
