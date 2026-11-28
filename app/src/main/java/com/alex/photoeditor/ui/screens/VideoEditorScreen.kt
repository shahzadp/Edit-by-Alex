package com.alex.photoeditor.ui.screens

import android.Manifest
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.AcUnit
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CompareArrows
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Gradient
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VolumeDown
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Slider
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.alex.photoeditor.engine.EngineRenderer
import com.alex.photoeditor.ui.capcraft.CapChoiceGrid
import com.alex.photoeditor.ui.capcraft.CapGridTile
import com.alex.photoeditor.ui.capcraft.CapPalette
import com.alex.photoeditor.ui.capcraft.CapTileImage
import com.alex.photoeditor.ui.capcraft.CapTilePlaceholder
import com.alex.photoeditor.ui.capcraft.CapPanelFrame
import com.alex.photoeditor.ui.capcraft.CapSlider
import com.alex.photoeditor.ui.capcraft.CapTabs
import com.alex.photoeditor.ui.capcraft.CapType
import com.alex.photoeditor.ui.capcraft.rememberEffectPreview
import io.github.artcraftandroid.capcraft.core.MobileSession
import io.github.artcraftandroid.capcraft.core.Motion
import com.alex.photoeditor.core.ScrubCopy
import com.alex.photoeditor.core.VideoStore
import com.alex.photoeditor.core.TimelineClip
import com.alex.photoeditor.ui.EditorViewModel
import com.alex.photoeditor.ui.components.NamedActionIconButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

private data class ScrubRenderRequest(
    val path: String,
    val sourceUs: Long,
    val minUs: Long,
    val maxUs: Long,
    val exact: Boolean = false,
    val seq: Long = 0L,
    /** Engine catalogue id when this clip renders through CapCraft. */
    val effectId: String? = null,
    /** Playing back rather than dragging: the engine reads the source files. */
    val playing: Boolean = false,
    val effectIntensity: Float? = null,
    val effectIntensityKey: String? = null
)

/** Small, rotating distractions for the wait while a frame-exact export runs. */
private val SAVING_TIPS = listOf(
    "Tip: drag a clip's edge on the filmstrip to trim it.",
    "Tip: reorder clips by dragging them left or right.",
    "Every cut is encoded frame by frame so the saved file matches this preview.",
    "Audio from both clips is mixed into one clean 48 kHz stereo track.",
    "Encoding is the slowest part of a precise export — it is worth the wait."
)

/**
 * Video editor: a precise player over a DaVinci-style strip of real frames.
 * Clips are split at the playhead, reordered by dragging, and stitched into
 * one file. All timeline positions are microseconds.
 */
@Composable
fun VideoEditorScreen(
    vm: EditorViewModel,
    onPickVideo: () -> Unit = {},
    onPickAudio: () -> Unit = {}
) {
    val context = LocalContext.current
    val uri = vm.videoUri

    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var surfaceHolder by remember { mutableStateOf<SurfaceHolder?>(null) }
    var prepared by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var positionUs by remember { mutableStateOf(0L) }
    var scrubbing by remember { mutableStateOf(false) }
    var lastScrubSeekMs by remember { mutableStateOf(0L) }
    // CapCraft-style scrub copies: small all-keyframe JPEG sets written once
    // at open; dragging reads one file per instant.
    var scrubCopies by remember { mutableStateOf<List<ScrubCopy?>>(emptyList()) }
    var scrubFrame by remember { mutableStateOf<Bitmap?>(null) }
    val scrubFrameCache = remember { android.util.LruCache<String, Bitmap>(12) }
    // Scrub copies found by path. Probing the disk for one on every drag frame
    // stalls the decode lane, so a miss is retried at most twice a second and
    // a hit is remembered for the whole session.
    val foundCopies = remember { java.util.concurrent.ConcurrentHashMap<String, ScrubCopy>() }
    val lastCopyProbe = remember { AtomicLong(0L) }
    fun copyFor(path: String): ScrubCopy? {
        foundCopies[path]?.let { return it }
        val now = android.os.SystemClock.elapsedRealtime()
        val last = lastCopyProbe.get()
        if (now - last < 500L) return null
        if (!lastCopyProbe.compareAndSet(last, now)) return null
        val full = runCatching { VideoStore.durationUs(File(path)) }.getOrNull() ?: return null
        val copy = ScrubCopy.existing(context, path, full) ?: return null
        foundCopies[path] = copy
        return copy
    }
    var scrubSegmentIndex by remember { mutableStateOf(0) }
    // All per-frame work happens on one dedicated thread; the UI only posts
    // timestamps. Preparation still happens once at editor open.
    val decoderDispatcher = remember {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    }
    val renderRequests = remember { Channel<ScrubRenderRequest>(Channel.CONFLATED) }
    val renderSeq = remember { AtomicLong(0L) }
    var lastAppliedSeq by remember { mutableStateOf(0L) }

    fun postRender(request: ScrubRenderRequest) {
        val tagged = request.copy(seq = renderSeq.incrementAndGet())
        renderRequests.trySend(tagged)
    }
    var videoAspect by remember { mutableStateOf(16f / 9f) }
    // While a filtered clip plays, the engine's frames replace MediaPlayer's
    // picture; the raw SurfaceView is hidden so it cannot flash through.
    var playEffectActive by remember { mutableStateOf(false) }
    /** CapCraft-style playback picture: engine frames, triple-buffered. */
    var playbackFrame by remember { mutableStateOf<ImageBitmap?>(null) }
    var lastPlaybackFrameMs by remember { mutableStateOf(0L) }
    /** Pixel size of the preview on this screen, measured from its layout. */
    var previewLongSidePx by remember { mutableStateOf(720) }
    var saveMenuOpen by remember { mutableStateOf(false) }
    var showBatteryPrompt by remember { mutableStateOf(false) }
    // Tapping a clip opens its own tool bar under the timeline.
    var selectedClipId by remember { mutableStateOf<String?>(null) }
    var clipActionHint by remember { mutableStateOf<String?>(null) }
    var filterPickerOpen by remember { mutableStateOf(false) }
    var filterTab by remember { mutableStateOf(0) }
    var engineFilters by remember {
        mutableStateOf<List<EngineRenderer.FilterInfo>>(emptyList())
    }
    var engineError by remember { mutableStateOf<String?>(null) }
    val filterScope = rememberCoroutineScope()

    fun loadFilters() {
        filterScope.launch(Dispatchers.IO) {
            runCatching {
                EngineRenderer.init(context)
                EngineRenderer.filters()
            }.onSuccess { found ->
                engineFilters = found
                engineError = null
            }.onFailure { failure ->
                val chain = generateSequence<Throwable>(failure) { it.cause }
                    .take(4)
                    .joinToString(" <- ") {
                        "${it.javaClass.simpleName}: ${it.message ?: "no message"}"
                    }
                engineError = chain
                android.util.Log.e("EBX-ENGINE", "filter catalogue failed", failure)
            }
        }
    }

    fun comingNext(feature: String): () -> Unit = {
        clipActionHint = "$feature editing is coming in the next update."
    }

    // Upgrades skipped onboarding, so ask for notifications once at the first
    // save. The export starts either way; a denied notification is not fatal.
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        NotificationAskPrefs.markAsked(context)
        android.util.Log.w("EBX-SAVE", "notification permission granted=$granted")
        vm.saveVideoToGallery()
    }

    fun startSave() {
        if (!hasNotificationPermission(context) && !NotificationAskPrefs.asked(context)) {
            NotificationAskPrefs.markAsked(context)
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            vm.saveVideoToGallery()
        }
    }

    fun requestSave() {
        // Some firmwares freeze the export process when the app is closed. The
        // exemption is asked once; the save starts immediately either way.
        if (!ignoresBatteryOptimizations(context) && !BatteryAskPrefs.asked(context)) {
            BatteryAskPrefs.markAsked(context)
            showBatteryPrompt = true
        }
        startSave()
    }

    if (showBatteryPrompt) {
        AlertDialog(
            onDismissRequest = { showBatteryPrompt = false },
            title = { Text("Keep saving in the background") },
            text = {
                Text(
                    "Your phone may pause a video export when you close the app. " +
                        "Allow Edit by Alex to ignore battery optimisation so saving " +
                        "continues without you having to reopen the app. Asked only once."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showBatteryPrompt = false
                    openBatterySettings(context)
                }) { Text("Open battery settings") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        showBatteryPrompt = false
                        openAppInfo(context)
                    }) { Text("App info") }
                    TextButton(onClick = { showBatteryPrompt = false }) { Text("Not now") }
                }
            }
        )
    }

    var activeSegment by remember { mutableStateOf(0) }
    var pendingStartUs by remember { mutableStateOf(0L) }
    var pendingAutoPlay by remember { mutableStateOf(false) }
    var loadedSegmentPath by remember { mutableStateOf<String?>(null) }

    fun segmentOffset(index: Int): Long =
        vm.videoPreviewSegments.getOrNull(index)?.timelineStartUs ?: 0L

    // One player is reused for each segment in turn: reset, set the next
    // source, prepare, then continue. Each segment is a valid single-format
    // file, so every added clip plays its own video and audio.
    fun openSegment(index: Int, localUs: Long, autoPlay: Boolean) {
        val mp = player ?: return
        val segments = vm.videoPreviewSegments
        val segment = segments.getOrNull(index) ?: return
        val segmentVolume = if (segment.muted) 0f else 1f
        runCatching { mp.setVolume(segmentVolume, segmentVolume) }
        val sourceUs = segment.startUs + localUs
        // Same file already prepared: just seek, never re-prepare. Re-preparing
        // on every rebuild was what stopped playback unexpectedly.
        if (loadedSegmentPath == segment.path && prepared) {
            val ms = (sourceUs / 1000L).coerceAtLeast(0L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { mp.seekTo(ms, MediaPlayer.SEEK_CLOSEST) }
            } else {
                @Suppress("DEPRECATION")
                runCatching { mp.seekTo(ms.toInt()) }
            }
            if (autoPlay && !mp.isPlaying) runCatching { mp.start() }
            activeSegment = index
            positionUs = segmentOffset(index) + localUs
            return
        }
        prepared = false
        activeSegment = index
        pendingStartUs = sourceUs
        pendingAutoPlay = autoPlay
        runCatching {
            mp.reset()
            mp.setDataSource(segment.path)
            loadedSegmentPath = segment.path
            surfaceHolder?.let { mp.setSurface(it.surface) }
            mp.setOnPreparedListener { ready ->
                prepared = true
                ready.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                if (ready.videoWidth > 0 && ready.videoHeight > 0) {
                    val rotation = runCatching {
                        val retriever = android.media.MediaMetadataRetriever()
                        try {
                            retriever.setDataSource(segment.path)
                            retriever.extractMetadata(
                                android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
                            )?.toIntOrNull() ?: 0
                        } finally {
                            retriever.release()
                        }
                    }.getOrDefault(0)
                    videoAspect = if (rotation == 90 || rotation == 270) {
                        ready.videoHeight.toFloat() / ready.videoWidth.toFloat()
                    } else {
                        ready.videoWidth.toFloat() / ready.videoHeight.toFloat()
                    }
                }
                if (pendingStartUs > 0L) {
                    val ms = (pendingStartUs / 1000L).coerceAtLeast(0L)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        runCatching { ready.seekTo(ms, MediaPlayer.SEEK_CLOSEST) }
                    } else {
                        @Suppress("DEPRECATION")
                        runCatching { ready.seekTo(ms.toInt()) }
                    }
                }
                if (pendingAutoPlay) {
                    ready.start()
                    isPlaying = true
                }
            }
            mp.setOnCompletionListener {
                val next = activeSegment + 1
                if (next < vm.videoPreviewSegments.size) {
                    openSegment(next, 0L, true)
                } else {
                    isPlaying = false
                }
            }
            // A transient seek error should not latch the screen into a dead
            // "could not be opened" state forever.
            mp.setOnErrorListener { _, _, _ -> failed = false; true }
            mp.prepareAsync()
        }.onFailure { failed = true }
    }

    // A second player carries the added soundtrack. The source videos keep
    // playing picture only when the original audio is muted.
    var audioPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var audioReady by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        val mp = MediaPlayer()
        audioPlayer = mp
        onDispose {
            runCatching { mp.reset() }
            mp.release()
            if (audioPlayer === mp) audioPlayer = null
        }
    }

    fun syncAddedAudio(play: Boolean, seek: Boolean = false) {
        val a = audioPlayer ?: return
        val clip = vm.audioClips.firstOrNull() ?: return
        if (!audioReady) return
        val offsetUs = vm.videoPlayheadUs - clip.effectiveTimelineStartUs
        if (play) {
            // Before the soundtrack's own position, or after its end, it stays
            // silent instead of starting early and drifting.
            if (offsetUs < 0L || offsetUs >= clip.durationUs) {
                runCatching { if (a.isPlaying) a.pause() }
                return
            }
            if (seek || !a.isPlaying) {
                val fileUs = (clip.startUs + offsetUs).coerceAtLeast(0L)
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        a.seekTo(fileUs / 1000L, MediaPlayer.SEEK_CLOSEST)
                    } else {
                        @Suppress("DEPRECATION")
                        a.seekTo((fileUs / 1000L).toInt())
                    }
                }
            }
            if (!a.isPlaying) runCatching { a.start() }
        } else {
            runCatching { if (a.isPlaying) a.pause() }
        }
    }

    LaunchedEffect(vm.audioClips, audioPlayer) {
        val a = audioPlayer ?: return@LaunchedEffect
        audioReady = false
        runCatching { a.reset() }
        val clip = vm.audioClips.firstOrNull()
        if (clip == null) {
            runCatching { a.stop() }
            return@LaunchedEffect
        }
        runCatching {
            a.setDataSource(clip.sourcePath)
            a.setOnPreparedListener {
                audioReady = true
                if (isPlaying) syncAddedAudio(play = true, seek = true)
            }
            a.prepareAsync()
        }
    }

    // Toggling a clip's mute rebuilds the segments; re-apply the current
    // clip's volume so the change is heard immediately without a seek.
    LaunchedEffect(vm.videoPreviewSegments, player, prepared) {
        val muted = vm.videoPreviewSegments.getOrNull(activeSegment)?.muted == true
        val volume = if (muted) 0f else 1f
        runCatching { player?.setVolume(volume, volume) }
    }

    fun seekTimeline(timelineUs: Long) {
        val segments = vm.videoPreviewSegments
        if (segments.isEmpty()) return
        // Use each segment's own timeline position, not cumulative durations,
        // so seeking matches exactly what the strip draws.
        var index = segments.lastIndex
        for (i in segments.indices) {
            val s = segments[i]
            if (timelineUs < s.timelineStartUs + s.durationUs) {
                index = i
                break
            }
        }
        val segment = segments[index]
        val local = (timelineUs - segment.timelineStartUs)
            .coerceIn(0L, segment.durationUs)
        if (index != activeSegment) {
            openSegment(index, local, isPlaying)
        } else {
            player?.let { mp ->
                val ms = (local / 1000L).coerceAtLeast(0L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching { mp.seekTo(ms, MediaPlayer.SEEK_CLOSEST) }
                } else {
                    @Suppress("DEPRECATION")
                    runCatching { mp.seekTo(ms.toInt()) }
                }
            }
        }
        positionUs = timelineUs
        syncAddedAudio(play = isPlaying, seek = true)
    }

    // The effect catalogue lives in the native library; load it once, off
    // the main thread, when the editor opens.
    LaunchedEffect(Unit) { loadFilters() }

    // CapCraft has the plain session open before the shelf is opened: tiles
    // only have to composite a frame. Prepare it as soon as a clip is selected,
    // so tapping Filters never waits for the file to be imported and seeked.
    var tileSession by remember { mutableStateOf<MobileSession?>(null) }
    LaunchedEffect(selectedClipId) {
        val clip = vm.videoClips.firstOrNull { it.id == selectedClipId } ?: return@LaunchedEffect
        tileSession = withContext(Dispatchers.IO) {
            val key = "tiles|${clip.sourcePath}|${clip.startUs}|${clip.endUs}"
            val prepared = runCatching {
                EngineRenderer.sessionFor(
                    context, key, clip.sourcePath, clip.startUs, clip.durationUs, 30, null
                )
            }.getOrNull()
            // Warm the decoder once: CapCraft's session is already playing by
            // the time its picker opens, so its first tile is a warm frame.
            prepared?.let { session ->
                val warm = engineFilters.firstOrNull()
                if (warm != null) {
                    runCatching { EngineRenderer.thumbnail(session, warm.id, 0L, 64, 64) }
                }
            }
            prepared
        }
    }
    // One exact frame per request, decoded off the main thread. The source
    // time is clamped to the clip's own window, so nothing can spill over a cut.
    /** Resolution tier: sharp when stopped, lighter when playing, fast in a drag. */
    fun engineSize(request: ScrubRenderRequest): Pair<Int, Int> {
        val cap = when {
            request.exact -> 1920
            request.playing -> 720
            else -> 540
        }
        val long = minOf(previewLongSidePx, cap).coerceAtLeast(2)
        val w: Int
        val h: Int
        if (videoAspect >= 1f) {
            w = long
            h = (long / videoAspect).roundToInt()
        } else {
            h = long
            w = (long * videoAspect).roundToInt()
        }
        return w / 2 * 2 to h / 2 * 2
    }

    fun frameKey(request: ScrubRenderRequest): String {
        val (w, h) = if (request.effectId != null) engineSize(request) else 0 to 0
        return "${request.path}|${request.sourceUs / 33_000L}|" +
            "${request.effectId ?: ""}|${request.effectIntensity ?: 0f}|${w}x$h"
    }

    fun decodeFrame(request: ScrubRenderRequest): Bitmap? {
        val key = frameKey(request)
        scrubFrameCache.get(key)?.let { return it }
        val at = request.sourceUs.coerceIn(request.minUs, request.maxUs - 1L)

        // A clip with a CapCraft effect must come from the same renderer the
        // export will use, or preview and export would disagree. The engine
        // session holds just this clip, trimmed to this exact source window.
        request.effectId?.let { effect ->
            return runCatching {
                val sessionKey = "preview|${request.path}|${request.minUs}|" +
                    "${request.maxUs}|$effect|${request.effectIntensity}"
                val session = EngineRenderer.sessionFor(
                    context,
                    sessionKey,
                    request.path,
                    request.minUs,
                    request.maxUs - request.minUs,
                    30,
                    effect,
                    request.effectIntensityKey,
                    request.effectIntensity,
                )
                val (w, h) = engineSize(request)
                val motion = when {
                    request.exact -> Motion.STILL
                    request.playing -> Motion.PLAYING
                    else -> Motion.SCRUBBING
                }
                EngineRenderer.frame(session, at - request.minUs, w, h, motion)
            }.getOrNull()
        }

        // Look the copy up live: it is still being written in the background,
        // so a cached null would starve scrubbing until the editor reopened.
        val copy = if (request.exact) null else copyFor(request.path)
        var bitmap = copy?.frameAt(at)
        // If the scrub copy isn't ready (or the playhead is at rest), decode
        // the original file directly. Never leave the preview black.
        if (bitmap == null) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(request.path)
                bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val index = (at / 1_000_000f * 30f).roundToInt()
                    runCatching { retriever.getFrameAtIndex(index) }.getOrNull()
                        ?: retriever.getFrameAtTime(
                            at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                        )
                } else {
                    retriever.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
            } catch (_: Throwable) {
                bitmap = null
            } finally {
                runCatching { retriever.release() }
            }
        }
        if (bitmap != null) scrubFrameCache.put(key, bitmap)
        return bitmap
    }

    LaunchedEffect(Unit) {
        for (request in renderRequests) {
            // Exact frames decode the original file and can be slow; keep them
            // off the scrub-copy lane so a drag never queues behind one.
            val dispatcher = if (request.exact) Dispatchers.IO else decoderDispatcher
            val bitmap = withContext(dispatcher) { decodeFrame(request) }
            // Apply the newest completed frame, even while the finger moves.
            // Requiring seq == current dropped every in-flight frame during a
            // drag, so the preview only moved after the playhead stopped.
            if (bitmap != null && request.seq >= lastAppliedSeq) {
                lastAppliedSeq = request.seq
                withContext(Dispatchers.Main) { scrubFrame = bitmap }
            }
        }
    }

    // Copies are built at import time by the ViewModel. Adopt whatever exists
    // now and again when preparation advances; never build in the editor.
    LaunchedEffect(vm.videoPreviewSegments) {
        val segments = vm.videoPreviewSegments
        withContext(decoderDispatcher) {
            scrubFrameCache.evictAll()
            val built = segments.map { segment ->
                val full = runCatching {
                    VideoStore.durationUs(File(segment.path))
                }.getOrDefault(segment.durationUs)
                ScrubCopy.existing(context, segment.path, full)
            }
            scrubCopies = built
            segments.forEachIndexed { index, segment ->
                built.getOrNull(index)?.let { foundCopies[segment.path] = it }
            }
            val first = segments.firstOrNull()
            if (first != null) {
                val frame = built.firstOrNull()?.frameAt(first.startUs)
                    ?: decodeFrame(
                        ScrubRenderRequest(
                            path = first.path,
                            sourceUs = first.startUs,
                            minUs = first.startUs,
                            maxUs = first.startUs + first.durationUs,
                            effectId = first.effectId,
                            effectIntensity = first.effectIntensity,
                            effectIntensityKey = first.effectIntensityKey
                        )
                    )
                if (frame != null) withContext(Dispatchers.Main) { scrubFrame = frame }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            renderRequests.close()
            decoderDispatcher.close()
            scrubFrameCache.evictAll()
        }
    }

    // The player lives for the whole screen; rebuilding segments must never
    // tear it down, or playback stops and restarts on every edit.
    DisposableEffect(Unit) {
        val mp = MediaPlayer()
        player = mp
        onDispose {
            isPlaying = false
            runCatching { mp.reset() }
            mp.release()
            if (player === mp) player = null
            loadedSegmentPath = null
        }
    }

    // Returning from the background can leave MediaPlayer paused with stale
    // Compose state. Stop playback while away and restore the exact frame on
    // return, so the timeline and preview never disagree.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    isPlaying = false
                    runCatching { player?.pause() }
                    syncAddedAudio(play = false)
                }
                Lifecycle.Event.ON_RESUME -> seekTimeline(vm.videoPlayheadUs)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // When segments change, map the playhead to the new layout and only open
    // a different source if it actually changed. Same source: keep playing.
    LaunchedEffect(vm.videoPreviewSegments) {
        val segments = vm.videoPreviewSegments
        if (segments.isEmpty()) return@LaunchedEffect
        var index = segments.lastIndex
        for (i in segments.indices) {
            val s = segments[i]
            if (vm.videoPlayheadUs < s.timelineStartUs + s.durationUs) {
                index = i
                break
            }
        }
        val local = (vm.videoPlayheadUs - segments[index].timelineStartUs)
            .coerceIn(0L, segments[index].durationUs)
        if (segments[index].path != loadedSegmentPath || activeSegment != index) {
            openSegment(index, local, isPlaying)
        }
    }

    LaunchedEffect(isPlaying, player, activeSegment) {
        while (isPlaying) {
            if (scrubbing || !prepared) {
                delay(33)
                continue
            }
            val absolute = runCatching {
                ((player?.currentPosition ?: 0).toLong() * 1000L)
            }.getOrDefault(positionUs)
            val segment = vm.videoPreviewSegments.getOrNull(activeSegment)
            if (segment == null) break
            val local = (absolute - segment.startUs).coerceAtLeast(0L)

            if (local >= segment.durationUs - 50_000L) {
                val next = activeSegment + 1
                if (next < vm.videoPreviewSegments.size) {
                    openSegment(next, 0L, true)
                } else {
                    player?.pause()
                    isPlaying = false
                    syncAddedAudio(play = false)
                }
                delay(33)
                continue
            }

            positionUs = segmentOffset(activeSegment) + local
            vm.setVideoPlayhead(positionUs)

            // If a clip is selected, keep the action bar on the clip that is
            // actually playing instead of letting it fall behind.
            if (selectedClipId != null) {
                val (index, _) = vm.timelineToSource(positionUs)
                vm.videoClips.getOrNull(index)?.id?.let { selectedClipId = it }
            }

            // Start the soundtrack when playback reaches its own position,
            // and stop it when the playhead leaves the window.
            val audioClip = vm.audioClips.firstOrNull()
            if (audioClip != null) {
                val offset = vm.videoPlayheadUs - audioClip.effectiveTimelineStartUs
                val inside = offset >= 0L && offset < audioClip.durationUs
                val playingAudio = audioPlayer?.isPlaying == true
                if (inside && !playingAudio) {
                    syncAddedAudio(play = true, seek = true)
                } else if (!inside && playingAudio) {
                    syncAddedAudio(play = false)
                }
            }
            delay(33)
        }
    }

    // The ruler clock must keep moving even when the playback loop above is
    // restarted by a segment change or a stalled preview. Read MediaPlayer's
    // position directly and publish it on every tick.
    LaunchedEffect(isPlaying) {
        while (isPlaying) {
            delay(33L)
            val mp = player ?: continue
            val segment = vm.videoPreviewSegments.getOrNull(activeSegment) ?: continue
            val local = ((mp.currentPosition.toLong() * 1000L) - segment.startUs)
                .coerceAtLeast(0L)
            vm.setVideoPlayhead(segment.timelineStartUs + local)
            // If the engine pump has stopped producing frames (for example a
            // trim moved the clip into a new session that could not open),
            // uncover MediaPlayer's surface instead of showing one frame
            // forever. The audio and the clock keep running either way.
            if (playbackFrame != null &&
                System.currentTimeMillis() - lastPlaybackFrameMs > 300L
            ) {
                playbackFrame = null
            }
        }
    }

    // CapCraft's preview pump: one engine frame per display tick, the next
    // one prepared while the current is on screen, and a late frame skipped
    // rather than caught up on. Triple buffering keeps the shown bitmap
    // untouched while the next one is written.
    LaunchedEffect(isPlaying, previewLongSidePx, videoAspect, vm.videoPreviewSegments) {
        if (!isPlaying) {
            playbackFrame = null
            return@LaunchedEffect
        }
        // CapCraft caps at 1080 on its short side, but this phone renders a
        // 1080x1920 engine frame in ~159 ms (6 fps). 540x960 measured ~30 ms,
        // which is the difference between a smooth preview and a slideshow.
        val short = previewLongSidePx.coerceAtMost(540).coerceAtLeast(2)
        val rawW = if (videoAspect >= 1f) (short * videoAspect).toInt() else short
        val rawH = if (videoAspect >= 1f) short else (short / videoAspect).toInt()
        val frameW = (rawW / 2 * 2).coerceAtLeast(2)
        val frameH = (rawH / 2 * 2).coerceAtLeast(2)
        val buffers = arrayOfNulls<android.graphics.Bitmap>(3)
        var next = 0
        fun take(): android.graphics.Bitmap? = buffers[next]
        fun put(bitmap: android.graphics.Bitmap) {
            buffers[next] = bitmap
            next = (next + 1) % buffers.size
        }

        var session: MobileSession? = null
        var sessionKey = ""
        suspend fun sessionFor(seg: EditorViewModel.VideoPreviewSegment): MobileSession {
            val key = "play|${seg.path}|${seg.startUs}|${seg.durationUs}|" +
                "${seg.effectId}|${seg.effectIntensity}"
            if (session != null && key == sessionKey) return session!!
            val opened = withContext(Dispatchers.IO) {
                EngineRenderer.sessionFor(
                    context, key, seg.path, seg.startUs, seg.durationUs, 30,
                    seg.effectId, seg.effectIntensityKey, seg.effectIntensity,
                )
            }
            session = opened
            sessionKey = key
            return opened
        }

        var lastCost = 0L
        suspend fun make(s: MobileSession, frame: Long): android.graphics.Bitmap? =
            withContext(decoderDispatcher) {
                // A quarter into the frame: the engine returns the frame
                // nearest the time asked for, and the exact middle was a tie
                // that came back as the previous one too often.
                val at = (4L * frame + 1L) * 1_000_000L / 120L
                val started = System.currentTimeMillis()
                val made = runCatching {
                    EngineRenderer.frameInto(s, at, frameW, frameH, Motion.PLAYING, take())
                }.getOrNull()
                lastCost = System.currentTimeMillis() - started
                made?.also { put(it) }
            }

        var shown = -1L
        var ready: android.graphics.Bitmap? = null
        var readyFrame = -1L
        withContext(AndroidUiDispatcher.Main) {
            while (isActive && isPlaying) {
                withFrameNanos { }
                val (index, local) = vm.timelineToSource(vm.videoPlayheadUs)
                val seg = vm.videoPreviewSegments.getOrNull(index) ?: continue
                // A trim changes the clip's source window and therefore its
                // session key. A failure here must not kill the pump and
                // freeze the last picture on screen.
                val s = runCatching { sessionFor(seg) }.getOrNull() ?: continue
                val frame = local * 30L / 1_000_000L
                if (frame == shown) continue
                val bitmap = (if (frame == readyFrame) ready else null) ?: make(s, frame) ?: break
                playbackFrame = bitmap.asImageBitmap()
                lastPlaybackFrameMs = System.currentTimeMillis()
                shown = frame
                // Pre-roll the next frame only when there is time for it.
                // Otherwise skip straight to the frame the clock is on, so
                // a slow engine never makes the picture lag the audio.
                if (lastCost < 20L) {
                    readyFrame = frame + 1
                    ready = make(s, readyFrame) ?: break
                } else {
                    readyFrame = -1L
                    ready = null
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CapPalette.EditorTop)
    ) {
        // --- top bar: CapCraft's 50dp dark chrome with a cyan save action
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .background(CapPalette.Chrome)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NamedActionIconButton(
                name = "Back to videos",
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                onClick = { vm.closeVideoEditor() },
                tint = CapPalette.DockText,
                contentDescription = "Back to videos"
            )
            Column(modifier = Modifier.weight(1f)) {
                Text("Video editor", style = CapType.Title, color = CapPalette.Text)
                Text(
                    uri?.lastPathSegment ?: "",
                    style = CapType.Tiny,
                    color = CapPalette.TextSecondary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            NamedActionIconButton(name = "Undo", icon = Icons.AutoMirrored.Filled.Undo,
                onClick = vm::undoVideoEdit, enabled = vm.canVideoUndo,
                tint = CapPalette.DockText, contentDescription = "Undo")
            NamedActionIconButton(name = "Redo", icon = Icons.AutoMirrored.Filled.Redo,
                onClick = vm::redoVideoEdit, enabled = vm.canVideoRedo,
                tint = CapPalette.DockText, contentDescription = "Redo")

            // CapCraft's export affordance: a compact cyan chip, not a
            // Material tonal button. The two save options stay in its menu.
            Box {
                Box(
                    modifier = Modifier
                        .size(width = 65.dp, height = 32.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(CapPalette.Accent)
                        .clickable { saveMenuOpen = true }
                        .semantics { contentDescription = "Save options" },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("SAVE", style = CapType.BodyStrong.copy(color = CapPalette.OnAccent))
                }
                DropdownMenu(
                    expanded = saveMenuOpen,
                    onDismissRequest = { saveMenuOpen = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("Save video to gallery") },
                        enabled = !vm.isSavingVideo,
                        onClick = {
                            saveMenuOpen = false
                            requestSave()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Save draft") },
                        onClick = {
                            saveMenuOpen = false
                            vm.saveVideoDraftNow()
                        }
                    )
                }
            }
        }

        // Saving runs in a foreground service. Staying here shows live progress
        // and a rotating tip; leaving the app shows the same progress in the
        // notification.
        if (vm.isSavingVideo) {
            var tipIndex by remember { mutableStateOf(0) }
            LaunchedEffect(Unit) {
                while (true) {
                    delay(4500)
                    tipIndex = (tipIndex + 1) % SAVING_TIPS.size
                }
            }
            val pulse by rememberInfiniteTransition(label = "savingPulse").animateFloat(
                initialValue = 0.35f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(850), RepeatMode.Reverse),
                label = "pulse"
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(CapPalette.Card)
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(CapPalette.Accent.copy(alpha = pulse))
                    )
                    Spacer(Modifier.width(9.dp))
                    Text(
                        "Saving your video…",
                        style = CapType.BodyStrong,
                        color = CapPalette.DockText
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        "${(vm.saveProgress * 100).roundToInt()}%",
                        style = CapType.BodyStrong,
                        color = CapPalette.DockText
                    )
                }
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { vm.saveProgress.coerceIn(0f, 1f) },
                    color = CapPalette.Accent,
                    trackColor = CapPalette.DockText.copy(alpha = 0.2f),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    SAVING_TIPS[tipIndex],
                    style = CapType.Small,
                    color = CapPalette.DockText
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "You can close the app — we'll notify you when it's saved.",
                    style = CapType.Tiny,
                    color = CapPalette.DockText.copy(alpha = 0.75f)
                )
                Spacer(Modifier.height(6.dp))
                TextButton(
                    onClick = { vm.cancelVideoExport() },
                    modifier = Modifier.height(32.dp)
                ) {
                    Text(
                        "Cancel save",
                        style = CapType.Tiny,
                        color = CapPalette.Danger
                    )
                }
            }
        }

        // --- monitor
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .heightIn(min = 180.dp)
                .background(CapPalette.Black),
            contentAlignment = Alignment.Center
        ) {
            when {
                vm.videoPreviewSegments.isEmpty() -> {
                    if (vm.isPreparingPreview) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = CapPalette.Accent)
                            Spacer(Modifier.height(8.dp))
                            Text("Preparing preview…", color = Color.White,
                                style = CapType.Tiny)
                        }
                    } else {
                        Text("No video open", color = Color.White)
                    }
                }
                failed -> Text("This video could not be opened here.", color = Color.White,
                    textAlign = TextAlign.Center, modifier = Modifier.padding(32.dp))
                else -> {
                    // Fit the frame inside the monitor instead of forcing a
                    // 16:9 box that gets cropped or squashed on tall videos.
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        val fittedW: androidx.compose.ui.unit.Dp
                        val fittedH: androidx.compose.ui.unit.Dp
                        if (maxWidth / maxHeight > videoAspect) {
                            fittedH = maxHeight
                            fittedW = maxHeight * videoAspect
                        } else {
                            fittedW = maxWidth
                            fittedH = maxWidth / videoAspect
                        }
                        val density = LocalDensity.current.density
                        LaunchedEffect(fittedW, fittedH, density) {
                            previewLongSidePx = maxOf(
                                fittedW.value * density, fittedH.value * density
                            ).roundToInt()
                        }
                        AndroidView(
                            factory = { ctx ->
                                SurfaceView(ctx).apply {
                                    this.holder.addCallback(object : SurfaceHolder.Callback {
                                        override fun surfaceCreated(h: SurfaceHolder) {
                                            surfaceHolder = h
                                            player?.setSurface(h.surface)
                                        }
                                        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) = Unit
                                        override fun surfaceDestroyed(h: SurfaceHolder) {
                                            player?.setSurface(null)
                                        }
                                    })
                                }
                            },
                            modifier = Modifier
                                .width(fittedW)
                                .height(fittedH)
                                .alpha(if (isPlaying && playbackFrame != null) 0f else 1f)
                        )
                        // CapCraft-style monitor: a persistent bitmap stays on
                        // screen until a new frame replaces it. No black gap.
                        val frame: ImageBitmap? = if (isPlaying) {
                            playbackFrame
                        } else {
                            scrubFrame?.asImageBitmap()
                        }
                        if (frame != null) {
                            Image(
                                frame,
                                null,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .width(fittedW)
                                    .height(fittedH)
                            )
                        }
                    }
                    Box(
                        modifier = Modifier.fillMaxSize().clickable {
                            val mp = player ?: return@clickable
                            if (mp.isPlaying) {
                                mp.pause(); isPlaying = false
                                syncAddedAudio(play = false)
                            } else {
                                if (vm.videoPlayheadUs >= vm.totalVideoDurationUs - 100_000L) {
                                    activeSegment = 0
                                    seekTimeline(0L)
                                }
                                mp.start(); isPlaying = true
                                syncAddedAudio(play = true, seek = true)
                            }
                        },
                        contentAlignment = Alignment.Center
                    ) {
                        if (!prepared) CircularProgressIndicator(color = CapPalette.Accent)
                        else if (!isPlaying) {
                            Box(
                                Modifier.size(72.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Filled.PlayArrow, "Play", tint = Color.White, modifier = Modifier.size(40.dp))
                            }
                        }
                    }
                }
            }
        }

        // --- extended, scrollable timeline. Each clip is drawn at its own
        // position and width, so moving one does not squash the others.
        Column(
            modifier = Modifier.fillMaxWidth().background(CapPalette.Timeline)
        ) {
            val selectedVideoClip = vm.videoClips.firstOrNull { it.id == selectedClipId }
            val selectedAudioClip = vm.audioClips.firstOrNull { it.id == selectedClipId }

            ExtendedTimeline(
                videoClips = vm.videoClips,
                audioClips = vm.audioClips,
                playheadUs = vm.videoPlayheadUs,
                totalUs = vm.totalVideoDurationUs,
                isPlaying = isPlaying,
                selectedClipId = selectedClipId,
                onSelectVideo = { clip, atUs ->
                    if (selectedClipId == clip.id) {
                        // Tapping the selected strip again closes its bar.
                        selectedClipId = null
                        clipActionHint = null
                    } else {
                        clipActionHint = null
                        selectedClipId = clip.id
                        // Selecting moves the playhead to the exact frame the
                        // user tapped, so the bar matches the preview.
                        if (isPlaying) {
                            player?.pause()
                            isPlaying = false
                            syncAddedAudio(play = false)
                        }
                        vm.setVideoPlayhead(atUs.coerceIn(
                            clip.effectiveTimelineStartUs,
                            clip.effectiveTimelineStartUs + clip.durationUs
                        ))
                        seekTimeline(vm.videoPlayheadUs)
                        scrubbing = false
                    }
                },
                onSelectAudio = { clip, _ ->
                    selectedClipId = if (selectedClipId == clip.id) null else clip.id
                    clipActionHint = null
                },
                onToggleMute = { id -> vm.toggleVideoClipMute(id) },
                onScrub = { us ->
                    // Scrolling the timeline is scrubbing: stop playback and
                    // leave it stopped until the user presses play again.
                    if (isPlaying) {
                        player?.pause()
                        isPlaying = false
                        syncAddedAudio(play = false)
                    }
                    scrubbing = true
                    vm.setVideoPlayhead(us)
                    // Render the exact frame straight to the scrub surface at
                    // ~30 fps. Source switches still happen on release only.
                    val segments = vm.videoPreviewSegments
                    var index = segments.lastIndex
                    for (i in segments.indices) {
                        val s = segments[i]
                        if (us < s.timelineStartUs + s.durationUs) {
                            index = i
                            break
                        }
                    }
                    val segment = segments.getOrNull(index)
                    if (segment != null) {
                        val local = (us - segment.timelineStartUs)
                            .coerceIn(0L, segment.durationUs)
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastScrubSeekMs >= 33L) {
                            val sourceUs = segment.startUs + local
                            if (index != scrubSegmentIndex) {
                                scrubSegmentIndex = index
                                // Keep the last frame on screen until the new
                                // clip's frame is decoded — no black flash.
                            }
                            // Always post. Freshness is decided by the request
                            // sequence number, never by an "already shown"
                            // marker set before decoding finishes.
                            postRender(
                                ScrubRenderRequest(
                                    path = segment.path,
                                    sourceUs = sourceUs,
                                    minUs = segment.startUs,
                                    maxUs = segment.startUs + segment.durationUs,
                                    effectId = segment.effectId,
                                    effectIntensity = segment.effectIntensity,
                                    effectIntensityKey = segment.effectIntensityKey
                                )
                            )
                            positionUs = us
                            lastScrubSeekMs = now
                        }
                    }
                },
                onScrubEnd = {
                    seekTimeline(vm.videoPlayheadUs)
                    // CapCraft-style rest: once the playhead stops, show the
                    // exact frame from the original file, not the scrub copy.
                    val segments = vm.videoPreviewSegments
                    var index = segments.lastIndex
                    for (i in segments.indices) {
                        val s = segments[i]
                        if (vm.videoPlayheadUs < s.timelineStartUs + s.durationUs) {
                            index = i
                            break
                        }
                    }
                    segments.getOrNull(index)?.let { s ->
                        val local = (vm.videoPlayheadUs - s.timelineStartUs)
                            .coerceIn(0L, s.durationUs)
                        postRender(
                            ScrubRenderRequest(
                                path = s.path,
                                sourceUs = s.startUs + local,
                                minUs = s.startUs,
                                maxUs = s.startUs + s.durationUs,
                                exact = true,
                                effectId = s.effectId,
                                effectIntensity = s.effectIntensity,
                                effectIntensityKey = s.effectIntensityKey
                            )
                        )
                    }
                    scrubbing = false
                },
                onMoveVideo = { id, start -> vm.moveVideoClip(id, start) },
                onTrimVideo = { id, fromStart, delta ->
                    vm.trimVideoClip(id, fromStart, delta)
                },
                onMoveAudio = { id, start -> vm.moveAudioClip(id, start) },
                onTrimAudio = { id, fromStart, delta ->
                    vm.trimAudioClip(id, fromStart, delta)
                },
                onAddVideo = onPickVideo,
                onAddAudio = onPickAudio,
                onStitch = vm::stitchVideoClips,
                canStitch = vm.videoClips.size > 1,
                isStitching = vm.isStitching
            )

            if (selectedVideoClip != null) {
                ClipActionBar(
                    title = "Video clip ${vm.videoClips.indexOf(selectedVideoClip) + 1} of ${vm.videoClips.size}",
                    hint = clipActionHint,
                    onDone = { selectedClipId = null; clipActionHint = null },
                    actions = listOf(
                        ClipAction(
                            "Split", Icons.Filled.ContentCut,
                            onClick = { vm.cutVideoAtPlayhead() }
                        ),
                        ClipAction(
                            if (selectedVideoClip.muted) "Unmute" else "Mute",
                            if (selectedVideoClip.muted) Icons.Filled.VolumeOff
                            else Icons.Filled.VolumeUp,
                            onClick = { vm.toggleVideoClipMute(selectedVideoClip.id) }
                        ),
                        ClipAction(
                            "Duplicate", Icons.Filled.ContentCopy,
                            onClick = { vm.duplicateVideoClip(selectedVideoClip.id) }
                        ),
                        ClipAction("Speed", Icons.Filled.Speed, comingNext("Speed"), ready = false),
                        ClipAction("Volume", Icons.Filled.VolumeUp, comingNext("Volume"), ready = false),
                        ClipAction("Fade", Icons.Filled.Gradient, comingNext("Fade"), ready = false),
                        ClipAction(
                            "Filters", Icons.Filled.AutoAwesome,
                            onClick = { filterPickerOpen = true }
                        ),
                        ClipAction("Adjust", Icons.Filled.Tune, comingNext("Adjust"), ready = false),
                        ClipAction("Mask", Icons.Filled.Visibility, comingNext("Mask"), ready = false),
                        ClipAction("Reverse", Icons.Filled.SwapHoriz, comingNext("Reverse"), ready = false),
                        ClipAction("Mirror", Icons.Filled.CompareArrows, comingNext("Mirror"), ready = false),
                        ClipAction("Freeze", Icons.Filled.AcUnit, comingNext("Freeze frame"), ready = false),
                        ClipAction("Extract audio", Icons.Filled.Audiotrack,
                            comingNext("Audio extraction"), ready = false),
                        ClipAction(
                            "Delete", Icons.Filled.Delete,
                            onClick = {
                                selectedClipId = null
                                vm.removeVideoClip(selectedVideoClip.id)
                            },
                            danger = true
                        )
                    )
                )
            } else if (selectedAudioClip != null) {
                ClipActionBar(
                    title = "Audio clip",
                    hint = clipActionHint,
                    onDone = { selectedClipId = null; clipActionHint = null },
                    actions = listOf(
                        ClipAction("Volume", Icons.Filled.VolumeUp, comingNext("Volume"), ready = false),
                        ClipAction("Fade", Icons.Filled.Gradient, comingNext("Fade"), ready = false),
                        ClipAction("Beats", Icons.Filled.GraphicEq, comingNext("Beats"), ready = false),
                        ClipAction("Ducking", Icons.Filled.VolumeDown, comingNext("Ducking"), ready = false),
                        ClipAction(
                            "Delete", Icons.Filled.Delete,
                            onClick = {
                                selectedClipId = null
                                vm.removeAudioClip(selectedAudioClip.id)
                            },
                            danger = true
                        )
                    )
                )
            }

            // Cut moved into the selected clip's action bar; the add/stitch
            // tools moved up into the timeline header.
        }

    }

    if (filterPickerOpen) {
        val selected = vm.videoClips.firstOrNull { it.id == selectedClipId }
        val current = selected?.effectId
        val chosenInfo = engineFilters.firstOrNull { it.id == current }
        // CapCraft's panel rises from the bottom over a dimmed editor; it is
        // not a dialog floating in the middle of the screen.
        Box(Modifier.fillMaxSize()) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color(0x99000000))
                    .clickable { filterPickerOpen = false },
            )
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                CapPanelFrame(
                    title = "Filters",
                    height = 380.dp,
                    onDone = { filterPickerOpen = false },
                ) {
                    CapTabs(listOf("Filters", "Looks"), filterTab) { filterTab = it }

                    if (engineError != null) {
                        Text(
                            "Engine did not load: $engineError",
                            style = CapType.Small.copy(color = CapPalette.Danger),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        )
                        TextButton(onClick = { loadFilters() }) {
                            Text("Retry", color = CapPalette.Text)
                        }
                    }

                    if (chosenInfo?.intensityKey != null) {
                        val value = selected?.effectIntensity ?: chosenInfo.default
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                            Text(
                                "INTENSITY: ${chosenInfo.name.uppercase()}",
                                style = CapType.Small.copy(color = CapPalette.Accent),
                            )
                            CapSlider(
                                value = value.coerceIn(chosenInfo.min, chosenInfo.max),
                                range = chosenInfo.min..chosenInfo.max,
                                label = { String.format("%.2f", it) },
                                onChange = { next ->
                                    selectedClipId?.let { id ->
                                        vm.setClipEffect(id, chosenInfo.id, next, chosenInfo.intensityKey)
                                    }
                                },
                                onDone = {},
                            )
                        }
                    }

                    TextButton(onClick = {
                        selectedClipId?.let { vm.setClipEffect(it, null) }
                        filterPickerOpen = false
                    }) {
                        Text(if (current == null) "None (current)" else "None", color = CapPalette.Text)
                    }

                    // CapCraft's own shelf rules: Adjust lives in its own panel,
                    // and cutout/colour/basic effect packages have other tools.
                    val shown = engineFilters.filter {
                        when (filterTab) {
                            0 -> it.kind == "filter" && it.id != "concat.adjust" &&
                                it.category != "Adjust"
                            else -> it.kind == "effect" &&
                                it.category !in setOf("Cutout", "Color", "Basic", "Text")
                        }
                    }
                    if (shown.isEmpty() && engineError == null) {
                        Text(
                            "Loading the engine catalogue...",
                            style = CapType.Small,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                    }
                    CapChoiceGrid(shown.size) { index ->
                        val filter = shown[index]
                        CapGridTile(
                            label = filter.name,
                            selected = filter.id == current,
                            onClick = {
                                selectedClipId?.let { id ->
                                    vm.setClipEffect(
                                        id, filter.id, filter.default, filter.intensityKey
                                    )
                                }
                            },
                        ) {
                            val tileAtUs = (vm.videoPlayheadUs / 500_000L) * 500_000L
                            val side = 216
                            val tileW: Int
                            val tileH: Int
                            if (videoAspect >= 1f) {
                                tileW = side
                                tileH = (side / videoAspect).toInt().coerceAtLeast(2)
                            } else {
                                tileH = side
                                tileW = (side * videoAspect).toInt().coerceAtLeast(2)
                            }
                            val picture = rememberEffectPreview(
                                tileSession, filter.id, tileAtUs, tileW, tileH
                            )
                            if (picture != null) {
                                CapTileImage(picture, filter.name)
                            } else {
                                CapTilePlaceholder(filter.id)
                            }
                        }
                    }
                }
            }
        }
    }
}
