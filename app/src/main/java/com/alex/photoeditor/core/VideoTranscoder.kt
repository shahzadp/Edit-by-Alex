package com.alex.photoeditor.core

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.alex.photoeditor.engine.EngineRenderer
import io.github.artcraftandroid.capcraft.core.MobileSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Re-encodes the whole timeline into one H.264 MP4 that matches what the
 * preview plays, frame for frame.
 *
 * The pipeline is decoder -> NV12/I420 bytes -> encoder. Byte buffers (rather
 * than a Surface) keep every frame explicit, so a clip cut in the middle of a
 * GOP still starts on the exact frame the user chose.
 *
 * Three details matter for a correct file and are easy to get wrong:
 *  - The muxer may only add the video track after the encoder reports
 *    `INFO_OUTPUT_FORMAT_CHANGED`. The format available right after `start()`
 *    has no SPS/PPS, and an MP4 muxed with it plays as a black video with
 *    audio in the background.
 *  - Video samples must stop at `clip.endUs`; feeding the extractor to EOF
 *    makes the export longer than the timeline and breaks timestamp order.
 *  - Frames before `clip.startUs` still have to be decoded (they are
 *    references for later frames) but must not be forwarded.
 */
object VideoTranscoder {

    private const val TIMEOUT_US = 10_000L
    private const val FRAME_RATE = 30
    private const val BLACK_Y: Byte = 16
    private const val NEUTRAL_UV: Byte = 128.toByte()

    /** Set only when a clip that has an audio track yields no decodable sound. */
    @Volatile
    var lastAudioWarning: String? = null

    /** How many AAC packets the last mixdown produced; 0 means no audio track. */
    @Volatile
    var lastAudioPackets = 0

    suspend fun stitch(
        context: Context,
        clips: List<TimelineClip>,
        output: File,
        onProgress: (Float) -> Unit = {},
        replacementAudio: List<TimelineClip> = emptyList(),
        exportResolution: Int? = null,
        exportFps: Int? = null,
        exportBitrateKbps: Int? = null,
        engineProjectPath: String? = null,
        timelineDurationUs: Long? = null,
        exportWidth: Int? = null,
        exportHeight: Int? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        lastAudioWarning = null
        lastAudioPackets = 0
        onProgress(0.01f)
        try {
            Result.success(
                transcode(
                    context, clips, output, onProgress, replacementAudio,
                    exportResolution, exportFps, exportBitrateKbps, engineProjectPath, timelineDurationUs,
                    exportWidth, exportHeight,
                )
            ).also {
                android.util.Log.w(
                    "EBX-TRANSCODE",
                    "export took ${System.currentTimeMillis() - startedAt} ms"
                )
            }
        } catch (t: Throwable) {
            // Cancellation is a control signal, not an export failure.
            if (t is kotlinx.coroutines.CancellationException) throw t
            val where = t.stackTrace.firstOrNull()?.let { "${it.fileName}:${it.lineNumber}" }
            android.util.Log.e(
                "EBX-TRANSCODE",
                "stitch failed: ${t.javaClass.simpleName}: ${t.message} at $where", t
            )
            output.delete()
            Result.failure(
                IllegalStateException(
                    t.javaClass.simpleName + (t.message?.let { ": $it" } ?: "") +
                        (where?.let { " ($it)" } ?: ""),
                    t
                )
            )
        }
    }

    private suspend fun transcode(
        context: Context,
        clips: List<TimelineClip>,
        output: File,
        onProgress: (Float) -> Unit,
        replacementAudio: List<TimelineClip>,
        exportResolution: Int?,
        exportFps: Int?,
        exportBitrateKbps: Int?,
        engineProjectPath: String?,
        timelineDurationUs: Long?,
        exportWidth: Int?,
        exportHeight: Int?
    ): File {
        val active = clips.filter { it.durationUs > 0L }.let { list ->
            // Clips are exported in timeline order, not list order, so a moved
            // clip can never be rendered out of sequence.
            if (list.all { it.timelineStartUs >= 0L }) {
                list.sortedBy { it.timelineStartUs }
            } else list
        }
        if (active.isEmpty()) throw IllegalStateException("The timeline is empty")

        val probes = active.associate { it.sourcePath to probe(context, it.sourcePath) }
        // Engine exports render pixels from the project, so still images and
        // engine-generated media need no MediaExtractor probe at all.
        val first = probes[active.first().sourcePath] ?: if (engineProjectPath != null) {
            SourceInfo(
                width = exportWidth ?: 1080,
                height = exportHeight ?: 1920,
                rotation = 0,
                durationUs = timelineDurationUs ?: 0L,
                bitRate = 0,
            )
        } else {
            throw IllegalStateException("Could not read the first clip")
        }

        // A single clip that is simply the whole file is already exact; copy it
        // instead of burning minutes of encoding.
        // The stream-copy fast path always copies the source's embedded audio,
        // so it is only valid when original sound is kept and nothing replaces it.
        if (engineProjectPath == null &&
            replacementAudio.isEmpty() && active.none { it.muted } &&
            active.none { it.effectId != null } &&
            active.size == 1 && active.first().startUs <= 0L && first.durationUs > 0L &&
            active.first().endUs >= first.durationUs - 40_000L
        ) {
            onProgress(0.35f)
            val result = VideoStitcher.stitch(context, active, output).getOrThrow()
            onProgress(1f)
            return result
        }

        // When every clip uses the same rotation, encode in coded orientation
        // and let the MP4 carry the rotation. Only mixed rotations need the
        // (slower) upright canvas.
        val sharedRotation = active.map { probes[it.sourcePath]?.rotation ?: 0 }.distinct().size == 1
        val hint = if (sharedRotation) first.rotation else 0
        val canvasW = if (sharedRotation) first.width else displayWidth(first)
        val canvasH = if (sharedRotation) first.height else displayHeight(first)
        // A chosen quality reports the short side; keep the source aspect.
        val scale = exportResolution?.takeIf { it > 0 }
            ?.let { it.toFloat() / minOf(canvasW, canvasH).coerceAtLeast(1) }
            ?: 1f
        val encW = even((canvasW * scale).roundToInt())
        val encH = even((canvasH * scale).roundToInt())
        val outFps = exportFps?.takeIf { it in 12..60 } ?: FRAME_RATE

        // The whole timeline's audio is decoded and encoded up front, before the
        // muxer exists. An audio problem can then never abort the video, and the
        // audio track is only registered when it really has samples.
        val replacement = replacementAudio.filter { it.durationUs > 0L }
        val audio = when {
            replacement.isNotEmpty() -> buildAudio(context, replacement, onProgress)
            active.any {
                !it.muted && AudioMixdown.hasAudioTrack(context, it.sourcePath)
            } -> buildAudio(context, active, onProgress, skipMuted = true)
            else -> {
                onProgress(0.15f)
                Mixdown(null, emptyList())
            }
        }

        // Progress follows timeline time rather than an assumed frame rate, so
        // a 24/60 fps source cannot leave the counter stuck part-way. Only
        // whole percents are published to avoid a flood of notification updates.
        val totalTimelineUs = active.sumOf { it.durationUs }.coerceAtLeast(1L)
        var lastPercent = -1
        fun frameDone(timelineUs: Long) {
            val percent = (timelineUs * 100 / totalTimelineUs).toInt().coerceIn(0, 100)
            if (percent != lastPercent) {
                lastPercent = percent
                onProgress(0.15f + percent / 100f * 0.82f)
            }
        }

        val bitRate = exportBitrateKbps?.takeIf { it > 0 }
            ?: bitRateFor(encW, encH, first.bitRate)
        val encoderChoice = encoderSetup(encW, encH, bitRate, outFps)
        val sink = Sink(output, audio.format, hint)
        val packer = FramePacker(encW, encH, encoderChoice.interleaved)
        val info = MediaCodec.BufferInfo()
        val encoder = encoderChoice.create()
        var offsetUs = 0L
        var audioCursor = 0

        // Keep the two tracks roughly in step in the container: flush the audio
        // that belongs before the playhead we just encoded.
        fun flushAudio(untilUs: Long) {
            // Keep the cursor where it is until the muxer exists. Dropping
            // samples here used to leave the beginning of the audio silent.
            if (!sink.started) return
            while (audioCursor < audio.samples.size) {
                val sample = audio.samples[audioCursor]
                if (sample.presentationTimeUs > untilUs) break
                sink.writeAudio(sample.asBuffer(), sample.asInfo())
                audioCursor++
            }
        }

        try {
            encoder.configure(encoderChoice.format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            android.util.Log.w(
                "EBX-TRANSCODE",
                "start clips=${active.size} canvas=$encW x $encH hint=$hint " +
                    "audioSamples=${audio.samples.size}"
            )

            if (engineProjectPath != null) {
                // CapCraft's timeline owns every visual element - titles,
                // overlays, effects, masks, reverse copies, transitions. Ask
                // the engine for the composited frame at each output time and
                // keep your encoder, muxer and audio mixdown.
                val started = System.currentTimeMillis()
                // The engine's own duration includes text, overlays and effect
                // layers; summing exported source clips would double-count them.
                val engineDuration = timelineDurationUs?.takeIf { it > 0L }
                    ?: totalTimelineUs
                val frames = encodeEngineTimeline(
                    context, engineProjectPath, offsetUs, engineDuration,
                    encoder, sink, packer, info, ::frameDone, outFps,
                )
                if (frames == 0) {
                    throw IllegalStateException("The engine produced no frames")
                }
                flushAudio(offsetUs + engineDuration)
                offsetUs += engineDuration
                android.util.Log.w(
                    "EBX-TRANSCODE",
                    "engine timeline $frames frames took ${System.currentTimeMillis() - started} ms"
                )
            } else {
                for (clip in active) {
                    val clipStartedAt = System.currentTimeMillis()
                    val clipRotation = if (sharedRotation) 0 else probes[clip.sourcePath]?.rotation ?: 0
                    val frames = if (clip.effectId != null) {
                        encodeEngineClip(
                            context, clip, offsetUs, encoder, sink, packer, info, ::frameDone, outFps
                        )
                    } else {
                        encodeClip(
                            context, clip, offsetUs, encoder, sink, packer, info, clipRotation,
                            onFrame = ::frameDone, outputFps = outFps,
                        )
                    }
                    if (frames == 0) {
                        throw IllegalStateException("One of the clips has no usable frames")
                    }
                    flushAudio(offsetUs + clip.durationUs)
                    android.util.Log.w(
                        "EBX-TRANSCODE",
                        "clip $frames frames took ${System.currentTimeMillis() - clipStartedAt} ms"
                    )
                    offsetUs += clip.durationUs
                }
            }

            // Flush: end of stream, then drain everything still inside the codec.
            var eosAttempts = 0
            while (eosAttempts < 200) {
                eosAttempts++
                val index = encoder.dequeueInputBuffer(TIMEOUT_US)
                if (index >= 0) {
                    encoder.queueInputBuffer(
                        index, 0, 0, offsetUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                    break
                }
            }
            drainEncoder(encoder, sink, info, endOfStream = true)
            // Write anything still queued once the muxer is definitely running.
            flushAudio(Long.MAX_VALUE)

            if (!sink.started) throw IllegalStateException("No video frames were encoded")
            sink.report()
            sink.release()
            if (output.length() == 0L) {
                throw IllegalStateException("No video data was written")
            }
            onProgress(0.98f)
            android.util.Log.w(
                "EBX-TRANSCODE",
                "done bytes=${output.length()} durationUs=$offsetUs"
            )
            return output
        } finally {
            sink.release()
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
        }
    }

    /**
     * Renders the whole CapCraft timeline through the engine. Used for
     * exports started in the vendored editor: text, overlays, effects,
     * masks, reverse copies and transitions all live in the engine document,
     * so only its compositor can produce them.
     */
    private fun encodeEngineTimeline(
        context: Context,
        projectPath: String,
        offsetUs: Long,
        durationUs: Long,
        encoder: MediaCodec,
        sink: Sink,
        packer: FramePacker,
        info: MediaCodec.BufferInfo,
        onFrame: (Long) -> Unit,
        fps: Int,
    ): Int {
        EngineRenderer.init(context.applicationContext)
        val session = MobileSession.open(projectPath)
        var frames = 0
        val step = 1_000_000L / fps.coerceAtLeast(1)
        try {
            var t = 0L
            while (t < durationUs) {
                val rgba = EngineRenderer.rgba(session, t, packer.width, packer.height)
                packer.packRgba(rgba, packer.width, packer.height)
                val timelineUs = offsetUs + t
                onFrame(timelineUs)
                feedEncoder(encoder, packer, timelineUs, sink, info)
                frames++
                t += step
            }
        } finally {
            session.close()
        }
        return frames
    }

    /**
     * Renders one filtered clip through the CapCraft engine and pushes the
     * resulting frames to the same encoder the native path uses. Preview and
     * export therefore call the identical renderer for an effect, which is
     * what makes them match frame for frame.
     */
    private fun encodeEngineClip(
        context: Context,
        clip: TimelineClip,
        offsetUs: Long,
        encoder: MediaCodec,
        sink: Sink,
        packer: FramePacker,
        info: MediaCodec.BufferInfo,
        onFrame: (Long) -> Unit,
        outputFps: Int = FRAME_RATE,
    ): Int {
        val effect = clip.effectId ?: return 0
        val app = context.applicationContext
        EngineRenderer.init(app)
        val fps = outputFps
        val key = "export|${clip.id}|${clip.sourcePath}|${clip.startUs}|" +
            "${clip.endUs}|$effect|${clip.effectIntensity}"
        val session = EngineRenderer.sessionFor(
            app, key, clip.sourcePath, clip.startUs, clip.durationUs, fps, effect,
            clip.effectIntensityKey, clip.effectIntensity,
        )
        val frameUs = 1_000_000L / fps
        var frames = 0
        var t = 0L
        while (t < clip.durationUs) {
            val rgba = EngineRenderer.rgba(session, t, packer.width, packer.height)
            packer.packRgba(rgba, packer.width, packer.height)
            val timelineUs = offsetUs + t
            onFrame(timelineUs)
            feedEncoder(encoder, packer, timelineUs, sink, info)
            frames++
            t += frameUs
        }
        return frames
    }

    /** Decodes one source window and pushes it to the shared encoder. */
    private fun encodeClip(
        context: Context,
        clip: TimelineClip,
        offsetUs: Long,
        encoder: MediaCodec,
        sink: Sink,
        packer: FramePacker,
        info: MediaCodec.BufferInfo,
        rotation: Int,
        onFrame: (Long) -> Unit,
        outputFps: Int = FRAME_RATE
    ): Int {
        val frameInterval = 1_000_000L / outputFps.coerceAtLeast(1)
        var lastPushed = -1L
        val extractor = MediaExtractor()
        val descriptor = context.contentResolver.openFileDescriptor(
            Uri.fromFile(File(clip.sourcePath)), "r"
        ) ?: throw IllegalStateException("Could not open ${File(clip.sourcePath).name}")
        var decoder: MediaCodec? = null
        var frames = 0
        try {
            extractor.setDataSource(descriptor.fileDescriptor)
            val track = findTrack(extractor, "video/")
                ?: throw IllegalStateException("The clip has no video track")
            extractor.selectTrack(track.index)

            val mime = track.format.getString(MediaFormat.KEY_MIME) ?: "video/avc"
            // Re-read the format (a fresh copy each call) so csd-0, the coded
            // size and max-input-size all reach the decoder.
            val choice = decoderSetup(mime, extractor.getTrackFormat(track.index))
            val decodeFormat = extractor.getTrackFormat(track.index).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, choice.colorFormat)
            }

            decoder = choice.codec
            decoder.configure(decodeFormat, null, null, 0)
            decoder.start()
            extractor.seekTo(clip.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            var inputDone = false
            var outputDone = false
            var guard = 0
            while (!outputDone && guard < 500_000) {
                guard++
                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buffer = decoder.getInputBuffer(inIndex)
                        val sampleTime = extractor.sampleTime
                        if (buffer == null || sampleTime < 0L || sampleTime > clip.endUs) {
                            decoder.queueInputBuffer(
                                inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            buffer.clear()
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(
                                    inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(
                                    inIndex, 0, size, sampleTime, extractor.sampleFlags
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIndex = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIndex >= 0) {
                    val sourcePts = info.presentationTimeUs
                    val end = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    // Frames outside the window are decoded for reference but
                    // never forwarded, which makes the cut frame-exact.
                    if (info.size > 0 && sourcePts >= clip.startUs && sourcePts <= clip.endUs) {
                        val image = decoder.getOutputImage(outIndex)
                        if (image != null) {
                            val timelineUs = offsetUs + (sourcePts - clip.startUs)
                            onFrame(timelineUs)
                            // A lower chosen frame rate drops intermediate
                            // source frames instead of rewriting their PTS.
                            if (lastPushed < 0L ||
                                timelineUs - lastPushed >= frameInterval - 2_000L
                            ) {
                                packer.pack(image, rotation)
                                frames++
                                feedEncoder(encoder, packer, timelineUs, sink, info)
                                lastPushed = timelineUs
                            }
                            image.close()
                        }
                    }
                    decoder.releaseOutputBuffer(outIndex, false)
                    if (end) outputDone = true
                } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    drainEncoder(encoder, sink, info, endOfStream = false)
                }
            }
            drainEncoder(encoder, sink, info, endOfStream = false)
            android.util.Log.w(
                "EBX-TRANSCODE",
                "clip frames=$frames window=${clip.startUs}..${clip.endUs}"
            )
            return frames
        } finally {
            decoder?.let { runCatching { it.stop() } }
            decoder?.let { runCatching { it.release() } }
            extractor.release()
            descriptor.close()
        }
    }

    private fun feedEncoder(
        encoder: MediaCodec,
        packer: FramePacker,
        ptsUs: Long,
        sink: Sink,
        info: MediaCodec.BufferInfo
    ) {
        var attempts = 0
        while (attempts < 400) {
            attempts++
            val index = encoder.dequeueInputBuffer(TIMEOUT_US)
            if (index >= 0) {
                val input = encoder.getInputBuffer(index)
                if (input != null) {
                    if (packer.frameBytes > input.capacity()) {
                        throw IllegalStateException(
                            "Encoder input too small: ${input.capacity()} < ${packer.frameBytes}"
                        )
                    }
                    val need = packer.writeTo(input)
                    encoder.queueInputBuffer(index, 0, need, ptsUs, 0)
                } else {
                    encoder.queueInputBuffer(index, 0, 0, ptsUs, 0)
                }
                drainEncoder(encoder, sink, info, endOfStream = false)
                return
            }
            drainEncoder(encoder, sink, info, endOfStream = false)
        }
        throw IllegalStateException("The encoder stopped accepting frames")
    }

    private fun drainEncoder(
        encoder: MediaCodec,
        sink: Sink,
        info: MediaCodec.BufferInfo,
        endOfStream: Boolean
    ) {
        var emptyPolls = 0
        while (true) {
            val index = encoder.dequeueOutputBuffer(info, if (endOfStream) TIMEOUT_US else 0L)
            if (index >= 0) {
                emptyPolls = 0
                val codecConfig =
                    (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (!codecConfig && info.size > 0 && sink.started) {
                    val buffer = encoder.getOutputBuffer(index)
                    if (buffer != null) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        sink.writeVideo(buffer, info)
                    }
                }
                val end = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                encoder.releaseOutputBuffer(index, false)
                if (end) return
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // Only now does the format carry SPS/PPS.
                sink.start(encoder.outputFormat)
            } else {
                if (!endOfStream) return
                emptyPolls++
                if (emptyPolls > 5) return
            }
        }
    }

    /**
     * Owns the muxer and starts it at the right moment. Audio is added as a
     * real track (not mixed in), so clips keep their own sound.
     */
    private class Sink(
        private val output: File,
        private val audioFormat: MediaFormat?,
        private val hint: Int
    ) {
        private var muxer: MediaMuxer? = null
        private var videoTrack = -1
        private var audioTrack = -1
        private var lastVideoPts = Long.MIN_VALUE
        private var lastAudioPts = Long.MIN_VALUE
        private var droppedFrames = 0

        var started = false
            private set

        fun start(videoFormat: MediaFormat) {
            if (started) return
            val m = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (hint != 0) runCatching { m.setOrientationHint(hint) }
            videoTrack = m.addTrack(videoFormat)
            audioFormat?.let { audioTrack = m.addTrack(it) }
            m.start()
            muxer = m
            started = true
            android.util.Log.w("EBX-TRANSCODE", "muxer started video=$videoTrack audio=$audioTrack")
        }

        fun writeVideo(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            if (!started) return
            // MediaMuxer rejects timestamps that go backwards or repeat.
            if (info.presentationTimeUs <= lastVideoPts) {
                droppedFrames++
                return
            }
            lastVideoPts = info.presentationTimeUs
            // A real write failure must abort the export instead of quietly
            // producing a short file that still claims success.
            muxer!!.writeSampleData(videoTrack, buffer, info)
        }

        fun writeAudio(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            if (!started || audioTrack < 0) return
            // MediaMuxer rejects repeated or backwards timestamps. Nudge
            // instead of dropping — a packet late by a microsecond is better
            // than a gap in the track.
            if (info.presentationTimeUs <= lastAudioPts) {
                info.presentationTimeUs = lastAudioPts + 1
            }
            lastAudioPts = info.presentationTimeUs
            muxer!!.writeSampleData(audioTrack, buffer, info)
        }

        fun report() {
            if (droppedFrames > 0) {
                android.util.Log.w(
                    "EBX-TRANSCODE", "dropped $droppedFrames duplicate/backdated frames"
                )
            }
        }

        fun release() {
            muxer?.let { m ->
                if (started) runCatching { m.stop() }
                    .onFailure { android.util.Log.e("EBX-TRANSCODE", "muxer stop: ${it.message}") }
                runCatching { m.release() }
            }
            muxer = null
            started = false
        }
    }

    /**
     * Turns one decoded frame into the encoder's input layout: upright,
     * letterboxed into the canvas (never stretched), chroma kept neutral in
     * the letterbox so bars are black rather than green.
     */
    private class FramePacker(
        private val encW: Int,
        private val encH: Int,
        private val interleaved: Boolean
    ) {
        private val cw = encW / 2
        private val ch = encH / 2
        private val yOut = ByteArray(encW * encH)
        private val uOut = ByteArray(cw * ch)
        private val vOut = ByteArray(cw * ch)
        private var rowUv = ByteArray(encW)
        private var yTmp = ByteArray(0)
        private var uTmp = ByteArray(0)
        private var vTmp = ByteArray(0)
        private var scratch = ByteArray(0)
        private var loggedGeometry = false

        val frameBytes: Int get() = yOut.size + cw * ch * 2
        val width: Int get() = encW
        val height: Int get() = encH

        /**
         * Fills the same output planes from an engine-rendered RGBA frame.
         * CapCraft composites at the encoder's own size, so no scaling or
         * letterboxing is needed here — only the colour conversion to I420.
         */
        fun packRgba(rgba: ByteArray, width: Int, height: Int) {
            if (width != encW || height != encH || rgba.size < encW * encH * 4) return
            var p = 0
            for (y in 0 until encH) {
                val row = y * encW
                for (x in 0 until encW) {
                    val r = rgba[p].toInt() and 0xff
                    val g = rgba[p + 1].toInt() and 0xff
                    val b = rgba[p + 2].toInt() and 0xff
                    p += 4
                    yOut[row + x] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16)
                        .coerceIn(0, 255).toByte()
                }
            }
            for (y in 0 until ch) {
                for (x in 0 until cw) {
                    var r = 0
                    var g = 0
                    var b = 0
                    repeat(2) { dy ->
                        repeat(2) { dx ->
                            val q = ((y * 2 + dy) * encW + x * 2 + dx) * 4
                            r += rgba[q].toInt() and 0xff
                            g += rgba[q + 1].toInt() and 0xff
                            b += rgba[q + 2].toInt() and 0xff
                        }
                    }
                    r = (r + 2) shr 2
                    g = (g + 2) shr 2
                    b = (b + 2) shr 2
                    val at = y * cw + x
                    uOut[at] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128)
                        .coerceIn(0, 255).toByte()
                    vOut[at] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128)
                        .coerceIn(0, 255).toByte()
                }
            }
        }

        fun pack(image: Image, rotation: Int) {
            val iw = image.width
            val ih = image.height
            if (iw <= 0 || ih <= 0) return
            val planes = image.planes
            if (planes.isEmpty()) return
            val scw = iw / 2
            val sch = ih / 2
            if (yTmp.size < iw * ih) yTmp = ByteArray(iw * ih)
            if (uTmp.size < scw * sch) uTmp = ByteArray(scw * sch)
            if (vTmp.size < scw * sch) vTmp = ByteArray(scw * sch)

            if (!loggedGeometry) {
                loggedGeometry = true
                val geometry = planes.joinToString(" | ") { p ->
                    "stride=${p.rowStride} pixel=${p.pixelStride} cap=${p.buffer.limit()}"
                }
                android.util.Log.w(
                    "EBX-TRANSCODE",
                    "image ${iw}x$ih planes=${planes.size} rotation=$rotation :: $geometry"
                )
            }

            copyPlane(planes[0], iw, ih, yTmp, null)
            if (planes.size >= 3) {
                copyPlane(planes[1], scw, sch, uTmp, null)
                copyPlane(planes[2], scw, sch, vTmp, null)
            } else {
                // Some decoders hand back a two-plane image: luma plus one
                // interleaved chroma plane. Split it instead of giving up and
                // reusing the previous frame.
                copyPlane(planes[1], scw, sch, uTmp, vTmp)
            }

            if (rotation == 0 && iw == encW && ih == encH) {
                System.arraycopy(yTmp, 0, yOut, 0, encW * encH)
                System.arraycopy(uTmp, 0, uOut, 0, cw * ch)
                System.arraycopy(vTmp, 0, vOut, 0, cw * ch)
                return
            }

            val dw = if (rotation % 180 == 0) iw else ih
            val dh = if (rotation % 180 == 0) ih else iw
            val scale = min(encW.toDouble() / dw, encH.toDouble() / dh)
            val fitW = (((dw * scale).toInt()) / 2 * 2).coerceIn(2, encW)
            val fitH = (((dh * scale).toInt()) / 2 * 2).coerceIn(2, encH)
            val ox = ((encW - fitW) / 4) * 2
            val oy = ((encH - fitH) / 4) * 2

            // Only repaint the letterbox when the frame does not fill the
            // canvas; a full-frame scale would just waste a few MB per frame.
            val letterbox = fitW < encW || fitH < encH || ox > 0 || oy > 0
            if (letterbox) {
                java.util.Arrays.fill(yOut, BLACK_Y)
                java.util.Arrays.fill(uOut, NEUTRAL_UV)
                java.util.Arrays.fill(vOut, NEUTRAL_UV)
            }

            for (dy in 0 until fitH) {
                val py = (dy * dh) / fitH
                val row = (oy + dy) * encW + ox
                when (rotation) {
                    90 -> for (dx in 0 until fitW) {
                        val px = (dx * dw) / fitW
                        yOut[row + dx] = yTmp[(ih - 1 - px) * iw + py]
                    }
                    180 -> for (dx in 0 until fitW) {
                        val px = (dx * dw) / fitW
                        yOut[row + dx] = yTmp[(ih - 1 - py) * iw + (iw - 1 - px)]
                    }
                    270 -> for (dx in 0 until fitW) {
                        val px = (dx * dw) / fitW
                        yOut[row + dx] = yTmp[px * iw + (iw - 1 - py)]
                    }
                    else -> for (dx in 0 until fitW) {
                        val px = (dx * dw) / fitW
                        yOut[row + dx] = yTmp[py * iw + px]
                    }
                }
            }

            val dcw = dw / 2
            val dch = dh / 2
            val qw = (fitW / 2).coerceAtLeast(1)
            val qh = (fitH / 2).coerceAtLeast(1)
            val cox = ox / 2
            val coy = oy / 2
            for (cy in 0 until qh) {
                val py = (cy * dch) / qh
                val row = (coy + cy) * cw + cox
                for (cx in 0 until qw) {
                    val px = (cx * dcw) / qw
                    val index = when (rotation) {
                        90 -> (sch - 1 - px) * scw + py
                        180 -> (sch - 1 - py) * scw + (scw - 1 - px)
                        270 -> px * scw + (scw - 1 - py)
                        else -> py * scw + px
                    }
                    uOut[row + cx] = uTmp[index]
                    vOut[row + cx] = vTmp[index]
                }
            }
        }

        /** Writes the packed frame into a codec input buffer, returning its size. */
        fun writeTo(buffer: ByteBuffer): Int {
            buffer.clear()
            buffer.put(yOut)
            if (interleaved) {
                if (rowUv.size < cw * 2) rowUv = ByteArray(cw * 2)
                for (row in 0 until ch) {
                    var i = 0
                    val src = row * cw
                    for (col in 0 until cw) {
                        rowUv[i++] = uOut[src + col]
                        rowUv[i++] = vOut[src + col]
                    }
                    buffer.put(rowUv, 0, cw * 2)
                }
            } else {
                buffer.put(uOut)
                buffer.put(vOut)
            }
            return yOut.size + cw * ch * 2
        }

        /**
         * Copies one plane, row by row, never reading past what the buffer
         * really holds. Decoders do not agree on plane geometry (a chroma
         * stride can be reported in samples instead of bytes, or the image can
         * be cropped), and a wrong assumption used to abort the whole export
         * with a BufferUnderflowException. A bad stride now costs picture
         * quality in the worst case, not the export.
         */
        private fun copyPlane(
            plane: Image.Plane,
            w: Int,
            h: Int,
            dest: ByteArray,
            second: ByteArray?
        ) {
            val buffer = plane.buffer
            val limit = buffer.limit()
            val start = buffer.position().coerceIn(0, limit)
            val available = limit - start
            val pixelStride = plane.pixelStride.coerceAtLeast(1)
            val rowBytes = w * pixelStride
            if (available <= 0 || rowBytes <= 0) {
                java.util.Arrays.fill(dest, 0, w * h, NEUTRAL_UV)
                second?.let { java.util.Arrays.fill(it, 0, w * h, NEUTRAL_UV) }
                return
            }

            // Trust the declared stride only when it is consistent with the
            // bytes that are actually there; otherwise assume packed rows.
            val declared = plane.rowStride
            val stride = if (declared >= rowBytes && declared <= available) declared else rowBytes
            val rows = min(h, available / stride)

            if (scratch.size < rowBytes) scratch = ByteArray(rowBytes)
            for (row in 0 until rows) {
                val from = start + row * stride
                val take = min(rowBytes, limit - from)
                if (take <= 0) break
                buffer.position(from)
                buffer.get(scratch, 0, take)
                if (take < rowBytes) java.util.Arrays.fill(scratch, take, rowBytes, 0)
                if (pixelStride == 1) {
                    System.arraycopy(scratch, 0, dest, row * w, w)
                } else {
                    var d = row * w
                    var s = 0
                    for (col in 0 until w) {
                        dest[d] = scratch[s]
                        // Interleaved chroma: even bytes are U, odd bytes V.
                        second?.let { it[d] = scratch[min(s + 1, rowBytes - 1)] }
                        d++
                        s += pixelStride
                    }
                }
            }

            val filled = rows * w
            if (filled < w * h) {
                java.util.Arrays.fill(dest, filled, w * h, NEUTRAL_UV)
                second?.let { java.util.Arrays.fill(it, filled, w * h, NEUTRAL_UV) }
            }
        }
    }

    // ------------------------------------------------------------- probing

    private data class SourceInfo(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val durationUs: Long,
        val bitRate: Int
    )

    private fun displayWidth(info: SourceInfo) =
        if (info.rotation == 90 || info.rotation == 270) info.height else info.width

    private fun displayHeight(info: SourceInfo) =
        if (info.rotation == 90 || info.rotation == 270) info.width else info.height

    private fun even(value: Int): Int = (value / 2 * 2).coerceAtLeast(2)

    private fun bitRateFor(width: Int, height: Int, sourceBitRate: Int): Int {
        if (sourceBitRate in 1_000_000..30_000_000) {
            return sourceBitRate.coerceIn(3_000_000, 20_000_000)
        }
        val target = (width.toLong() * height * FRAME_RATE * 0.12).toInt()
        return target.coerceIn(2_000_000, 20_000_000)
    }

    private fun probe(context: Context, path: String): SourceInfo? {
        val extractor = MediaExtractor()
        var descriptor: ParcelFileDescriptor? = null
        return try {
            descriptor = context.contentResolver.openFileDescriptor(
                Uri.fromFile(File(path)), "r"
            ) ?: return null
            extractor.setDataSource(descriptor.fileDescriptor)
            val track = findTrack(extractor, "video/") ?: return null
            val format = track.format
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            var rotation =
                if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                    format.getInteger(MediaFormat.KEY_ROTATION)
                } else 0
            if (rotation == 0) rotation = retrieverRotation(path)
            val duration =
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    format.getLong(MediaFormat.KEY_DURATION)
                } else 0L
            val bitRate =
                runCatching { format.getInteger(MediaFormat.KEY_BIT_RATE) }.getOrDefault(0)
            SourceInfo(
                width = width,
                height = height,
                rotation = ((rotation % 360) + 360) % 360,
                durationUs = duration,
                bitRate = bitRate
            )
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
            runCatching { descriptor?.close() }
        }
    }

    private fun retrieverRotation(path: String): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
        } catch (_: Throwable) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** An encoder plus the exact input layout it expects. */
    private class EncoderChoice(
        val format: MediaFormat,
        val interleaved: Boolean,
        private val codecName: String?
    ) {
        fun create(): MediaCodec =
            if (codecName != null) MediaCodec.createByCodecName(codecName)
            else MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    }

    /**
     * Picks the AVC encoder first and derives the color format from that same
     * codec, so `configure()` can never be given a format the codec rejects.
     */
    private fun encoderSetup(width: Int, height: Int, bitRate: Int, fps: Int = FRAME_RATE): EncoderChoice {
        val semi = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        val flexible = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        val planar = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC

        val base = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // Ask for throughput rather than realtime pacing; this is an
            // offline export, so waiting on a frame clock only wastes time.
            runCatching { setInteger(MediaFormat.KEY_OPERATING_RATE, Int.MAX_VALUE) }
        }
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val codecName = runCatching { list.findEncoderForFormat(base) }.getOrNull()
        val info = codecName?.let { name -> list.codecInfos.firstOrNull { it.name == name } }
        val formats = runCatching {
            info?.getCapabilitiesForType(mime)?.colorFormats
        }.getOrNull() ?: IntArray(0)

        val color: Int
        val interleaved: Boolean
        when {
            formats.contains(semi) -> {
                color = semi
                interleaved = true
            }
            formats.contains(flexible) -> {
                color = flexible
                interleaved = true
            }
            formats.contains(planar) -> {
                color = planar
                interleaved = false
            }
            else -> {
                color = semi
                interleaved = true
            }
        }
        base.setInteger(MediaFormat.KEY_COLOR_FORMAT, color)
        return EncoderChoice(base, interleaved, codecName)
    }

    private class DecoderChoice(val codec: MediaCodec, val colorFormat: Int)

    /** Picks a decoder and a color format that this exact decoder supports. */
    private fun decoderSetup(mime: String, trackFormat: MediaFormat): DecoderChoice {
        val flexible = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        val semi = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        val planar = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val codecName = runCatching { list.findDecoderForFormat(trackFormat) }.getOrNull()
        val info = codecName?.let { name -> list.codecInfos.firstOrNull { it.name == name } }
        val formats = runCatching {
            info?.getCapabilitiesForType(mime)?.colorFormats
        }.getOrNull() ?: IntArray(0)

        val color = when {
            formats.contains(flexible) -> flexible
            formats.contains(semi) -> semi
            formats.contains(planar) -> planar
            formats.isEmpty() -> flexible
            else -> throw IllegalStateException(
                "This video's decoder cannot be read for editing"
            )
        }
        val codec = if (codecName != null) MediaCodec.createByCodecName(codecName)
        else MediaCodec.createDecoderByType(mime)
        return DecoderChoice(codec, color)
    }

    private data class Track(val index: Int, val format: MediaFormat)

    private class AudioSample(val bytes: ByteArray, val presentationTimeUs: Long) {
        fun asBuffer(): ByteBuffer = ByteBuffer.wrap(bytes)
        fun asInfo(): MediaCodec.BufferInfo = MediaCodec.BufferInfo().apply {
            // `presentationTimeUs` alone resolves to the BufferInfo receiver's
            // own (zero) field inside apply {}. Every packet used to be written
            // at timestamp 0, producing a track a few microseconds long.
            set(0, bytes.size, this@AudioSample.presentationTimeUs, 0)
        }
    }

    private class Mixdown(val format: MediaFormat?, val samples: List<AudioSample>)

    /**
     * Decodes every clip's audio to PCM and encodes the whole timeline into one
     * AAC-LC track. Two source files sharing a codec configuration is the
     * exception, not the rule, so compressed frames cannot simply be copied.
     */
    private fun buildAudio(
        context: Context,
        clips: List<TimelineClip>,
        onProgress: (Float) -> Unit,
        skipMuted: Boolean = false
    ): Mixdown {
        val encoder = runCatching { AacEncoder() }.getOrElse {
            android.util.Log.w("EBX-TRANSCODE", "no audio encoder: ${it.message}")
            return Mixdown(null, emptyList())
        }
        return try {
            val samples = ArrayList<AudioSample>(4096)
            var offsetUs = 0L
            var encodedPackets = 0L

            // Audio is mixed before a single video frame is touched. Without
            // reporting here the notification sat at 0% for minutes on long
            // clips, which looked exactly like a frozen export.
            val totalAudioFrames = clips.sumOf {
                (it.durationUs / 1_000_000.0 * AudioMixdown.SAMPLE_RATE).toLong()
            }.coerceAtLeast(1L)
            var audioFramesDone = 0L
            var lastAudioReport = 0L
            fun reportAudio(frames: Int) {
                audioFramesDone += frames
                val now = System.currentTimeMillis()
                if (now - lastAudioReport < 300) return
                lastAudioReport = now
                val percent = (audioFramesDone * 100 / totalAudioFrames)
                    .toInt().coerceAtMost(100)
                onProgress(0.01f + percent / 100f * 0.14f)
            }

            fun collect(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
                if (info.size <= 0) return
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                // Some AAC encoders hand back the same presentationTimeUs for
                // every packet. MediaMuxer rejects non-increasing timestamps,
                // so only the first packet would survive and the track played
                // silent. AAC-LC is exactly 1024 frames per packet, so build a
                // strict monotonic timeline ourselves.
                val pts = encodedPackets * 1024L * 1_000_000L /
                    AudioMixdown.SAMPLE_RATE
                encodedPackets++
                samples.add(AudioSample(bytes, pts))
            }

            /** Fills a gap with encoded silence so later audio keeps its place. */
            fun encodeSilence(durationUs: Long, atUs: Long) {
                val frames = (durationUs / 1_000_000.0 * AudioMixdown.SAMPLE_RATE)
                    .toLong().coerceAtLeast(0L)
                var done = 0L
                while (done < frames) {
                    val take = min(4_800L, frames - done).toInt()
                    val pcm = ShortArray(take * AudioMixdown.CHANNELS)
                    encoder.encode(
                        pcm,
                        atUs + done * 1_000_000L / AudioMixdown.SAMPLE_RATE
                    ) { buffer, info -> collect(buffer, info) }
                    done += take
                }
            }
            for ((index, clip) in clips.withIndex()) {
                // A soundtrack keeps its own timeline position. Anything before
                // it is padded with silence instead of being pulled to zero.
                val placedStart = if (skipMuted) {
                    offsetUs
                } else {
                    clip.timelineStartUs.takeIf { it >= 0L } ?: offsetUs
                }
                if (placedStart > offsetUs) {
                    encodeSilence(placedStart - offsetUs, offsetUs)
                    offsetUs = placedStart
                }
                if (skipMuted && clip.muted) {
                    // Keep the gap in the timeline, just leave it silent.
                    encodeSilence(clip.durationUs, offsetUs)
                    offsetUs += clip.durationUs
                    continue
                }
                val first = samples.size
                var chunks = 0
                val stats = AudioMixdown.decodeTo(context, clip) { pcm, withinUs ->
                    chunks++
                    reportAudio(pcm.size / AudioMixdown.CHANNELS)
                    encoder.encode(pcm, offsetUs + withinUs) { buffer, info ->
                        collect(buffer, info)
                    }
                }
                android.util.Log.w(
                    "EBX-TRANSCODE",
                    "audio clip $index window=${clip.startUs}..${clip.endUs} " +
                        "chunks=$chunks pcmFrames=${stats.frames} peak=${stats.peak} " +
                        "encoded=${samples.size - first}"
                )
                if (stats.frames == 0L &&
                    AudioMixdown.hasAudioTrack(context, clip.sourcePath)
                ) {
                    val warning = "clip ${index + 1}'s audio could not be decoded"
                    lastAudioWarning = warning
                    android.util.Log.e("EBX-TRANSCODE", warning)
                }
                offsetUs += clip.durationUs
            }
            encoder.finish { buffer, info -> collect(buffer, info) }
            lastAudioPackets = samples.size
            onProgress(0.15f)
            if (samples.isEmpty()) Mixdown(null, emptyList())
            else Mixdown(encoder.trackFormat, samples)
        } catch (t: Throwable) {
            android.util.Log.w("EBX-TRANSCODE", "audio mixdown failed: ${t.message}")
            Mixdown(null, emptyList())
        } finally {
            encoder.release()
        }
    }

    private fun findTrack(extractor: MediaExtractor, prefix: String): Track? {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return Track(i, format)
        }
        return null
    }
}
