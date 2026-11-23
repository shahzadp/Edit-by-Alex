package com.alex.photoeditor.core

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Turns the audio of every clip into one uniform AAC track.
 *
 * Copying compressed audio frames only works when two files share exactly the
 * same codec configuration. They usually do not — a second video with a
 * different sample rate or AAC profile was silently dropped before, which is
 * how an export ends up with picture but no sound. Decoding to PCM and
 * re-encoding one 48 kHz stereo track removes that constraint entirely.
 */
internal object AudioMixdown {

    data class DecodeStats(val frames: Long, val peak: Int)

    const val SAMPLE_RATE = 48_000
    const val CHANNELS = 2

    private const val TIMEOUT_US = 10_000L
    const val BIT_RATE = 128_000

    fun hasAudioTrack(context: Context, path: String): Boolean {
        val extractor = MediaExtractor()
        var descriptor: ParcelFileDescriptor? = null
        return try {
            descriptor = context.contentResolver.openFileDescriptor(
                Uri.fromFile(File(path)), "r"
            ) ?: return false
            extractor.setDataSource(descriptor.fileDescriptor)
            (0 until extractor.trackCount).any {
                (extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) ?: "")
                    .startsWith("audio/")
            }
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { extractor.release() }
            runCatching { descriptor?.close() }
        }
    }

    /**
     * The muxer needs the track format before it starts, but an encoder only
     * publishes its CSD after the first output. AAC-LC's AudioSpecificConfig is
     * fully determined by sample rate and channel count, so it can be built
     * up front.
     */
    fun trackFormat(): MediaFormat {
        val index = samplingIndex(SAMPLE_RATE)
        val csd = byteArrayOf(
            ((2 shl 3) or (index shr 1)).toByte(),
            (((index and 1) shl 7) or (CHANNELS shl 3)).toByte()
        )
        return MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS
        ).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            setByteBuffer("csd-0", ByteBuffer.wrap(csd))
        }
    }

    private fun samplingIndex(rate: Int): Int = when (rate) {
        96_000 -> 0
        88_200 -> 1
        64_000 -> 2
        48_000 -> 3
        44_100 -> 4
        32_000 -> 5
        24_000 -> 6
        22_050 -> 7
        16_000 -> 8
        12_000 -> 9
        11_025 -> 10
        8_000 -> 11
        else -> 3
    }

    /**
     * Decodes one clip window and hands every chunk of 48 kHz stereo 16-bit PCM
     * to [emit], together with that chunk's offset inside the clip.
     *
     * Streaming matters: buffering a whole clip's PCM needs tens of megabytes
     * for a few minutes of audio, and on a phone that ends in an
     * OutOfMemoryError which was silently swallowed — leaving the longest clip
     * silent while shorter ones still worked.
     */
    fun decodeTo(
        context: Context,
        clip: TimelineClip,
        emit: (ShortArray, Long) -> Unit
    ): DecodeStats {
        val extractor = MediaExtractor()
        var descriptor: ParcelFileDescriptor? = null
        var decoder: MediaCodec? = null
        var emittedFrames = 0L
        var peak = 0
        try {
            descriptor = context.contentResolver.openFileDescriptor(
                Uri.fromFile(File(clip.sourcePath)), "r"
            ) ?: return DecodeStats(0, 0)
            extractor.setDataSource(descriptor.fileDescriptor)

            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    trackFormat = format
                    break
                }
            }
            val source = trackFormat ?: return DecodeStats(0, 0)
            if (trackIndex < 0) return DecodeStats(0, 0)
            val mime = source.getString(MediaFormat.KEY_MIME) ?: return DecodeStats(0, 0)

            extractor.selectTrack(trackIndex)
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(source, null, null, 0)
            decoder.start()
            extractor.seekTo(clip.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            var rate = runCatching { source.getInteger(MediaFormat.KEY_SAMPLE_RATE) }
                .getOrDefault(SAMPLE_RATE)
            var channels = runCatching { source.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }
                .getOrDefault(CHANNELS)
            var floatPcm = false
            if (rate <= 0) rate = SAMPLE_RATE
            if (channels <= 0) channels = CHANNELS

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var guard = 0

            while (!outputDone && guard < 400_000) {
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
                    val end = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (info.size > 0) {
                        val buffer = decoder.getOutputBuffer(outIndex)
                        if (buffer != null) {
                            val bytesPerFrame = (if (floatPcm) 4 else 2) * channels
                            var frames = if (bytesPerFrame > 0) info.size / bytesPerFrame else 0
                            var pts = info.presentationTimeUs
                            var start = info.offset
                            // Drop the part of this buffer that precedes the cut.
                            if (frames > 0 && pts < clip.startUs) {
                                val skip = ((clip.startUs - pts) * rate / 1_000_000L).toInt()
                                if (skip >= frames) {
                                    frames = 0
                                } else {
                                    frames -= skip
                                    start += skip * bytesPerFrame
                                    pts += skip * 1_000_000L / rate
                                }
                            }
                            if (pts > clip.endUs) {
                                frames = 0
                            } else if (frames > 0) {
                                // Never run past the end of the cut window.
                                val room = ((clip.endUs - pts) * rate / 1_000_000L).toInt()
                                if (room < frames) frames = room.coerceAtLeast(0)
                            }
                            if (frames > 0) {
                                buffer.position(start)
                                val take = min(frames * bytesPerFrame, buffer.remaining())
                                if (take > 0) {
                                    val chunk = ByteArray(take)
                                    buffer.get(chunk)
                                    val pcm = resampleChunk(chunk, rate, channels, floatPcm)
                                    if (pcm.isNotEmpty()) {
                                        for (sampleValue in pcm) {
                                            val magnitude = if (sampleValue < 0) {
                                                -sampleValue.toInt()
                                            } else sampleValue.toInt()
                                            if (magnitude > peak) peak = magnitude
                                        }
                                        emit(pcm, emittedFrames * 1_000_000L / SAMPLE_RATE)
                                        emittedFrames += pcm.size / CHANNELS
                                    }
                                }
                            }
                        }
                    }
                    decoder.releaseOutputBuffer(outIndex, false)
                    if (end) outputDone = true
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val out = decoder.outputFormat
                    runCatching { out.getInteger(MediaFormat.KEY_SAMPLE_RATE) }
                        .getOrNull()?.let { if (it > 0) rate = it }
                    runCatching { out.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }
                        .getOrNull()?.let { if (it > 0) channels = it }
                    floatPcm = runCatching {
                        out.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            out.getInteger(MediaFormat.KEY_PCM_ENCODING) ==
                            android.media.AudioFormat.ENCODING_PCM_FLOAT
                    }.getOrDefault(false)
                }
            }
            return DecodeStats(emittedFrames, peak)
        } catch (_: Throwable) {
            return DecodeStats(emittedFrames, peak)
        } finally {
            decoder?.let { runCatching { it.stop() } }
            decoder?.let { runCatching { it.release() } }
            runCatching { extractor.release() }
            runCatching { descriptor?.close() }
        }
    }

    /** Converts one chunk of any PCM layout to interleaved 48 kHz stereo 16-bit. */
    private fun resampleChunk(
        raw: ByteArray,
        sourceRate: Int,
        sourceChannels: Int,
        floatPcm: Boolean
    ): ShortArray {
        val bytesPerSample = if (floatPcm) 4 else 2
        val bytesPerFrame = bytesPerSample * sourceChannels
        val sourceFrames = raw.size / bytesPerFrame
        if (sourceFrames <= 0) return ShortArray(0)

        val outFrames = (sourceFrames.toLong() * SAMPLE_RATE / sourceRate)
            .toInt().coerceAtLeast(1)
        val out = ShortArray(outFrames * CHANNELS)
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val step = sourceRate.toDouble() / SAMPLE_RATE

        fun sample(frame: Int, channel: Int): Float {
            val channelIndex = when {
                sourceChannels == 1 -> 0
                channel >= sourceChannels -> sourceChannels - 1
                else -> channel
            }
            val index = frame * sourceChannels + channelIndex
            return if (floatPcm) buffer.getFloat(index * 4)
            else buffer.getShort(index * 2) / 32768f
        }

        for (i in 0 until outFrames) {
            val position = i * step
            val first = position.toInt().coerceIn(0, sourceFrames - 1)
            val second = (first + 1).coerceAtMost(sourceFrames - 1)
            val fraction = (position - first).toFloat()
            for (channel in 0 until CHANNELS) {
                val a = sample(first, channel)
                val b = sample(second, channel)
                val value = a + (b - a) * fraction
                out[i * CHANNELS + channel] =
                    (value * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            }
        }
        return out
    }

    /**
     * Decodes one encoded packet and returns the loudest decoded sample.
     * This distinguishes "the AAC encoder produced silence" from "the muxer
     * or player dropped the track" without needing a logcat connection.
     * -1 means no decoder could be created, -2 means it could not be fed.
     */
    fun probeAac(format: MediaFormat, packet: ByteArray): Int {
        val decoder = runCatching {
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        }.getOrElse { return -1 }
        return try {
            decoder.configure(format, null, null, 0)
            decoder.start()
            val input = decoder.dequeueInputBuffer(1_000_000L)
            if (input < 0) return -2
            val inputBuffer = decoder.getInputBuffer(input) ?: return -2
            inputBuffer.clear()
            inputBuffer.put(packet)
            decoder.queueInputBuffer(input, 0, packet.size, 0, 0)

            val info = MediaCodec.BufferInfo()
            var peak = 0
            var polls = 0
            while (polls < 20 && peak == 0) {
                polls++
                when (val out = decoder.dequeueOutputBuffer(info, 100_000L)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                    in 0..Int.MAX_VALUE -> {
                        if (info.size > 0) {
                            val buffer = decoder.getOutputBuffer(out) ?: break
                            buffer.position(info.offset)
                            val count = min(info.size / 2, buffer.remaining() / 2)
                            var i = 0
                            while (i < count) {
                                val value = buffer.short.toInt()
                                val magnitude = if (value < 0) -value else value
                                if (magnitude > peak) peak = magnitude
                                i++
                            }
                        }
                        decoder.releaseOutputBuffer(out, false)
                    }
                    else -> break
                }
            }
            peak
        } catch (_: Throwable) {
            -3
        } finally {
            runCatching { decoder.stop() }
            runCatching { decoder.release() }
        }
    }
}

/** AAC-LC encoder that always emits 48 kHz stereo, one chunk at a time. */
internal class AacEncoder {

    private val codec: MediaCodec =
        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val info = MediaCodec.BufferInfo()
    private var pcmBytes = ByteArray(8192)

    /**
     * Format for `MediaMuxer.addTrack`. Prefer the codec's own announcement —
     * some encoders emit HE-AAC/SBR while still being asked for LC, and a
     * hand-written LC AudioSpecificConfig would then describe the wrong data.
     * Only fall back to the deterministic `0x11 0x90` config when the codec
     * publishes nothing usable.
     */
    val trackFormat: MediaFormat

    init {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, AudioMixdown.SAMPLE_RATE, AudioMixdown.CHANNELS
        ).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, AudioMixdown.BIT_RATE)
            setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()

        var published: MediaFormat? = null
        var attempts = 0
        while (published == null && attempts < 20) {
            attempts++
            when (val index = codec.dequeueOutputBuffer(info, 5_000L)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val candidate = codec.outputFormat
                    if (runCatching { candidate.getByteBuffer("csd-0") }.getOrNull() != null) {
                        published = candidate
                    }
                }
                in 0..Int.MAX_VALUE -> codec.releaseOutputBuffer(index, false)
            }
        }
        trackFormat = published ?: AudioMixdown.trackFormat()
    }

    fun encode(
        pcm: ShortArray,
        basePtsUs: Long,
        write: (ByteBuffer, MediaCodec.BufferInfo) -> Unit
    ) {
        val framesPerChunk = 1024
        val maxShorts = framesPerChunk * AudioMixdown.CHANNELS
        var offset = 0
        while (offset < pcm.size) {
            val count = min(maxShorts, pcm.size - offset)
            val pts = basePtsUs +
                offset / AudioMixdown.CHANNELS * 1_000_000L / AudioMixdown.SAMPLE_RATE
            val consumed = feed(pcm, offset, count, pts, write)
            if (consumed <= 0) {
                android.util.Log.e(
                    "EBX-TRANSCODE",
                    "audio encoder stalled: dropped ${pcm.size - offset} samples at $basePtsUs"
                )
                return
            }
            offset += consumed
            drain(endOfStream = false, write)
        }
    }

    fun finish(write: (ByteBuffer, MediaCodec.BufferInfo) -> Unit) {
        var attempts = 0
        while (attempts < 50) {
            attempts++
            val index = codec.dequeueInputBuffer(10_000L)
            if (index >= 0) {
                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                break
            }
            drain(endOfStream = false, write)
        }
        drain(endOfStream = true, write)
    }

    fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    /** Queues up to `count` samples and returns how many were accepted. */
    private fun feed(
        pcm: ShortArray,
        offset: Int,
        count: Int,
        ptsUs: Long,
        write: (ByteBuffer, MediaCodec.BufferInfo) -> Unit
    ): Int {
        var attempts = 0
        while (attempts < 200) {
            attempts++
            val index = codec.dequeueInputBuffer(10_000L)
            if (index >= 0) {
                val buffer = codec.getInputBuffer(index)
                if (buffer == null) {
                    // An empty buffer is not fatal: release it and keep trying.
                    codec.queueInputBuffer(index, 0, 0, ptsUs, 0)
                    continue
                }
                buffer.clear()
                // Encoder input buffers are not guaranteed to hold a whole
                // 1024-frame chunk; overflow here used to abort the export.
                val take = min(count, buffer.capacity() / 2)
                if (take <= 0) {
                    codec.queueInputBuffer(index, 0, 0, ptsUs, 0)
                    continue
                }
                // ByteBuffer.asShortBuffer() is ALWAYS big-endian — setting
                // order(LITTLE_ENDIAN) on the ByteBuffer does not change it —
                // so every sample was byte-swapped before reaching the AAC
                // encoder. Write the little-endian bytes explicitly instead.
                if (pcmBytes.size < take * 2) pcmBytes = ByteArray(take * 2)
                var i = 0
                while (i < take) {
                    val value = pcm[offset + i].toInt()
                    pcmBytes[i * 2] = (value and 0xFF).toByte()
                    pcmBytes[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
                    i++
                }
                buffer.put(pcmBytes, 0, take * 2)
                codec.queueInputBuffer(index, 0, take * 2, ptsUs, 0)
                return take
            }
            drain(endOfStream = false, write)
        }
        return 0
    }

    private fun drain(
        endOfStream: Boolean,
        write: (ByteBuffer, MediaCodec.BufferInfo) -> Unit
    ) {
        var emptyPolls = 0
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
            if (index >= 0) {
                emptyPolls = 0
                val codecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (!codecConfig && info.size > 0) {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        write(buffer, info)
                    }
                }
                val end = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                codec.releaseOutputBuffer(index, false)
                if (end) return
            } else {
                if (!endOfStream) return
                emptyPolls++
                if (emptyPolls > 5) return
            }
        }
    }
}
