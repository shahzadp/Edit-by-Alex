package com.alex.photoeditor.core

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.nio.ByteBuffer

/** Whether a timeline row holds picture or sound. */
@Serializable
enum class TimelineClipKind { VIDEO, AUDIO }

/**
 * A window into a source media file. Times are microseconds — the native
 * precision of MediaExtractor, MediaCodec and MediaMetadataRetriever. A frame
 * is still the smallest addressable unit (about 33 ms at 30 fps), but keeping
 * microsecond integers means seeking never drifts through float rounding.
 */
@Serializable
data class TimelineClip(
    val id: String = java.util.UUID.randomUUID().toString(),
    /** App-private copy of the source, so drafts survive URI expiry. */
    val sourcePath: String,
    val kind: TimelineClipKind = TimelineClipKind.VIDEO,
    val startUs: Long,
    val endUs: Long,
    /** Video clips only: leaves this clip's own sound out of preview and export. */
    val muted: Boolean = false,
    /**
     * Where this clip begins on the timeline, in microseconds. Older drafts
     * were saved before this field existed; -1 means "not positioned yet" and
     * is filled in sequentially when the draft loads.
     */
    val timelineStartUs: Long = -1L,
    /**
     * CapCraft catalogue id of a video effect laid over this clip, when one
     * is applied. Null means the clip renders through the existing native
     * path. Old drafts omit it, so the default keeps them unchanged.
     */
    val effectId: String? = null,
    /** The chosen look's intensity, on that catalogue entry's own scale. */
    val effectIntensity: Float? = null,
    /** Catalogue key of the parameter [effectIntensity] moves. */
    val effectIntensityKey: String? = null
) {
    val durationUs: Long get() = (endUs - startUs).coerceAtLeast(0L)

    /** Timeline start, falling back to zero for a not-yet-positioned clip. */
    val effectiveTimelineStartUs: Long get() = timelineStartUs.coerceAtLeast(0L)
}

/** A saved, still-editable video draft. */
@Serializable
data class VideoDraft(
    val id: String = java.util.UUID.randomUUID().toString(),
    val name: String,
    val videoClips: List<TimelineClip> = emptyList(),
    val audioClips: List<TimelineClip> = emptyList(),
    /** CapCraft's project and document, kept so overlays, body effects and
     * titles survive reopening beyond what the simple clip list can express. */
    val engineProjectPath: String? = null,
    val engineDocument: String? = null,
    val modifiedAt: Long = System.currentTimeMillis()
)

/** Everything the export process needs; crossed between processes as JSON. */
@Serializable
data class VideoExportRequest(
    val videoClips: List<TimelineClip> = emptyList(),
    val audioClips: List<TimelineClip> = emptyList(),
    /** Short side in pixels, when the caller offers a quality choice. */
    val exportResolution: Int? = null,
    val exportFps: Int? = null,
    val exportBitrateKbps: Int? = null,
    /** When set, pixels come from this CapCraft engine project (full timeline). */
    val engineProjectPath: String? = null,
    /** The engine's own timeline length, not the sum of exported source clips. */
    val timelineDurationUs: Long? = null,
    /** Canvas from the engine document, used when sources cannot be probed. */
    val exportWidth: Int? = null,
    val exportHeight: Int? = null
)

/**
 * Re-muxes video clips into one MP4 using only platform APIs.
 *
 * A stream copy, not a re-encode: fast and lossless, but cuts snap to the
 * preceding keyframe, so this export is not frame-exact. Frame-accurate
 * export needs a decode/encode pass and will be added separately.
 */
object VideoStitcher {

    suspend fun stitch(
        context: Context,
        clips: List<TimelineClip>,
        output: File
    ): Result<File> = withContext(Dispatchers.IO) {
        val first = clips.firstOrNull()
            ?: return@withContext Result.failure(IllegalStateException("No clips to join"))
        var muxer: MediaMuxer? = null
        try {
            // Track formats come from the first clip; every clip is then read
            // from its OWN file below, so added videos keep their content.
            val probe = MediaExtractor()
            val descriptor = context.contentResolver.openFileDescriptor(
                Uri.fromFile(File(first.sourcePath)), "r"
            ) ?: return@withContext Result.failure(IllegalStateException("Could not open the video"))
            val video: Track
            val audio: Track?
            try {
                probe.setDataSource(descriptor.fileDescriptor)
                video = findTrack(probe, "video/")
                    ?: return@withContext Result.failure(IllegalStateException("No video track found"))
                audio = findTrack(probe, "audio/")
            } finally {
                probe.release()
                descriptor.close()
            }

            val localMuxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = localMuxer
            val rotation = rotationOf(video.format, first.sourcePath)
            if (rotation != 0) runCatching { localMuxer.setOrientationHint(rotation) }
            val videoOut = localMuxer.addTrack(video.format)
            val audioOut = if (audio != null) localMuxer.addTrack(audio.format) else -1
            localMuxer.start()

            writeTrack(context, localMuxer, videoOut, "video/", clips)
            if (audio != null && audioOut >= 0) {
                writeTrack(context, localMuxer, audioOut, "audio/", clips)
            }

            localMuxer.stop()
            localMuxer.release()
            muxer = null
            if (output.length() == 0L) {
                output.delete()
                Result.failure(IllegalStateException("No video data was written"))
            } else Result.success(output)
        } catch (t: Throwable) {
            runCatching { muxer?.release() }
            output.delete()
            Result.failure(t)
        }
    }

    private data class Track(val index: Int, val format: MediaFormat)

    private fun findTrack(extractor: MediaExtractor, prefix: String): Track? {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return Track(i, format)
        }
        return null
    }

    /** Rotation the player should apply; MediaMuxer needs it explicitly. */
    private fun rotationOf(format: MediaFormat, path: String): Int {
        val fromFormat =
            if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                runCatching { format.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
            } else 0
        if (fromFormat != 0) return ((fromFormat % 360) + 360) % 360
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            val value = retriever
                .extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            ((value % 360) + 360) % 360
        } catch (_: Throwable) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun writeTrack(
        context: Context,
        muxer: MediaMuxer,
        outputIndex: Int,
        prefix: String,
        clips: List<TimelineClip>
    ) {
        val buffer = ByteBuffer.allocateDirect(COPY_BUFFER_BYTES)
        val info = MediaCodec.BufferInfo()
        var offsetUs = 0L
        for (clip in clips) {
            if (clip.durationUs <= 0L) continue
            val extractor = MediaExtractor()
            var descriptor: android.os.ParcelFileDescriptor? = null
            try {
                descriptor = context.contentResolver.openFileDescriptor(
                    Uri.fromFile(File(clip.sourcePath)), "r"
                ) ?: continue
                extractor.setDataSource(descriptor.fileDescriptor)
                val track = findTrack(extractor, prefix) ?: continue
                extractor.selectTrack(track.index)
                extractor.seekTo(clip.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                while (true) {
                    if (extractor.sampleTrackIndex != track.index) {
                        if (!extractor.advance()) break
                        continue
                    }
                    val pts = extractor.sampleTime
                    if (pts > clip.endUs) break
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    info.set(
                        0, size,
                        offsetUs + (pts - clip.startUs).coerceAtLeast(0L),
                        extractor.sampleFlags
                    )
                    muxer.writeSampleData(outputIndex, buffer, info)
                    extractor.advance()
                }
            } finally {
                extractor.release()
                descriptor?.close()
            }
            offsetUs += clip.durationUs
        }
    }

    private const val COPY_BUFFER_BYTES = 512 * 1024
}
