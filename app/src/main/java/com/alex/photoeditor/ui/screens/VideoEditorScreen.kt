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
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.alex.photoeditor.core.TimelineClip
import com.alex.photoeditor.ui.EditorViewModel
import com.alex.photoeditor.ui.components.NamedActionIconButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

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
    var videoAspect by remember { mutableStateOf(16f / 9f) }
    var saveMenuOpen by remember { mutableStateOf(false) }
    var showBatteryPrompt by remember { mutableStateOf(false) }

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
        vm.videoPreviewSegments.take(index.coerceIn(0, vm.videoPreviewSegments.size))
            .sumOf { it.durationUs }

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
        if (play) {
            if (seek || !a.isPlaying) {
                val posMs = (vm.videoPlayheadUs / 1000L - clip.startUs / 1000L)
                    .coerceIn(0L, (clip.durationUs / 1000L).coerceAtLeast(0L))
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        a.seekTo(posMs, MediaPlayer.SEEK_CLOSEST)
                    } else {
                        @Suppress("DEPRECATION")
                        a.seekTo(posMs.toInt())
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
        var cursor = 0L
        var index = 0
        for (i in segments.indices) {
            if (timelineUs < cursor + segments[i].durationUs || i == segments.lastIndex) {
                index = i
                break
            }
            cursor += segments[i].durationUs
        }
        val local = (timelineUs - cursor).coerceIn(0L, segments[index].durationUs)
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

    // When segments change, map the playhead to the new layout and only open
    // a different source if it actually changed. Same source: keep playing.
    LaunchedEffect(vm.videoPreviewSegments) {
        val segments = vm.videoPreviewSegments
        if (segments.isEmpty()) return@LaunchedEffect
        var cursor = 0L
        var index = 0
        for (i in segments.indices) {
            if (vm.videoPlayheadUs < cursor + segments[i].durationUs || i == segments.lastIndex) {
                index = i
                break
            }
            cursor += segments[i].durationUs
        }
        val local = (vm.videoPlayheadUs - cursor).coerceIn(0L, segments[index].durationUs)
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
                }
                delay(33)
                continue
            }

            positionUs = segmentOffset(activeSegment) + local
            vm.setVideoPlayhead(positionUs)
            delay(33)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // --- top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NamedActionIconButton(
                name = "Back to videos",
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                onClick = { vm.closeVideoEditor() },
                contentDescription = "Back to videos"
            )
            Column(modifier = Modifier.weight(1f)) {
                Text("Video editor", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    uri?.lastPathSegment ?: "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            NamedActionIconButton(name = "Undo", icon = Icons.AutoMirrored.Filled.Undo,
                onClick = vm::undoVideoEdit, enabled = vm.canVideoUndo, contentDescription = "Undo")
            NamedActionIconButton(name = "Redo", icon = Icons.AutoMirrored.Filled.Redo,
                onClick = vm::redoVideoEdit, enabled = vm.canVideoRedo, contentDescription = "Redo")

            // Same save affordance as the photo editor: a full-size tonal
            // button with a chevron and a two-option menu.
            Box {
                FilledTonalIconButton(
                    onClick = { saveMenuOpen = true },
                    modifier = Modifier
                        .size(48.dp)
                        .semantics { contentDescription = "Save options" }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.Save,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(26.dp)
                        )
                        Icon(
                            Icons.Filled.ArrowDropDown,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .size(13.dp)
                                .align(Alignment.BottomEnd)
                        )
                    }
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
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = pulse))
                    )
                    Spacer(Modifier.width(9.dp))
                    Text(
                        "Saving your video…",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        "${(vm.saveProgress * 100).roundToInt()}%",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { vm.saveProgress.coerceIn(0f, 1f) },
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.2f),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    SAVING_TIPS[tipIndex],
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "You can close the app — we'll notify you when it's saved.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f)
                )
                Spacer(Modifier.height(6.dp))
                TextButton(
                    onClick = { vm.cancelVideoExport() },
                    modifier = Modifier.height(32.dp)
                ) {
                    Text(
                        "Cancel save",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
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
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            when {
                vm.videoPreviewSegments.isEmpty() -> {
                    if (vm.isPreparingPreview) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.height(8.dp))
                            Text("Preparing preview…", color = Color.White,
                                style = MaterialTheme.typography.labelSmall)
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
                            modifier = Modifier.width(fittedW).height(fittedH)
                        )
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
                        if (!prepared) CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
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

        // --- transport ruler. Both this and the strips below use the SAME
        // 26 dp gutter and the same width, and both draw the playhead as
        // `width * fraction`, so they cannot drift apart anywhere.
        BoxWithConstraints(
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 8.dp, vertical = 2.dp)
        ) {
            val trackWidth = maxWidth - 26.dp
            Column {
                Row(modifier = Modifier.fillMaxWidth()) {
                    Spacer(Modifier.width(26.dp))
                    Text(formatTime(vm.videoPlayheadUs), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.weight(1f))
                    Text(formatTime(vm.totalVideoDurationUs), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.width(26.dp))
                    TimelineRuler(
                        width = trackWidth,
                        playheadUs = vm.videoPlayheadUs,
                        totalUs = vm.totalVideoDurationUs,
                        onScrub = { us ->
                            scrubbing = true
                            vm.setVideoPlayhead(us)
                        },
                        onScrubEnd = {
                            seekTimeline(vm.videoPlayheadUs)
                            scrubbing = false
                        }
                    )
                }
            }
        }

        // --- compact timeline: labels in a narrow gutter, tracks beside them
        Column(
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                // Same gutter and width as the ruler above.
                val trackWidth = maxWidth - 26.dp
                // BoxWithConstraints is a Box scope: without this Column the
                // two tracks stack on top of each other and A1 paints over V1.
                Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("V1", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(26.dp))
                    Filmstrip(
                        clips = vm.videoClips,
                        playheadUs = vm.videoPlayheadUs,
                        totalUs = vm.totalVideoDurationUs,
                        width = trackWidth,
                        onSelect = { index -> vm.setVideoPlayhead(vm.timelineOffsetOf(index)) },
                        onMove = { from, to -> vm.moveVideoClip(from, to) },
                        onToggleMute = { id -> vm.toggleVideoClipMute(id) }
                    )
                }
                Spacer(Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("A1", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(26.dp))
                    AudioTrack(
                        clips = vm.audioClips,
                        totalUs = vm.totalVideoDurationUs,
                        width = trackWidth,
                        onTrim = { id, fromStart, delta -> vm.trimAudioClip(id, fromStart, delta) }
                    )
                }
                val longAudio = vm.audioClips.firstOrNull {
                    it.durationUs > vm.totalVideoDurationUs + 50_000L
                }
                if (longAudio != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 2.dp)
                    ) {
                        Spacer(Modifier.width(26.dp))
                        Text(
                            "Audio is longer than the video",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = {
                            vm.trimAudioClip(longAudio.id, fromStart = true)
                        }) { Text("◀ Trim start") }
                        TextButton(onClick = {
                            vm.trimAudioClip(longAudio.id, fromStart = false)
                        }) { Text("Trim end ▶") }
                    }
                }
                }
            }

            Spacer(Modifier.height(4.dp))

            // Three compact icon actions and one wide, clearly labelled button.
            // Four equal text buttons were unreadable on narrow screens.
            Row(verticalAlignment = Alignment.CenterVertically) {
                NamedActionIconButton(
                    name = "Cut at playhead",
                    icon = Icons.Filled.ContentCut,
                    onClick = { vm.cutVideoAtPlayhead() },
                    enabled = vm.videoClips.isNotEmpty(),
                    size = 40.dp,
                    contentDescription = "Cut at playhead"
                )
                NamedActionIconButton(
                    name = "Add video clip",
                    icon = Icons.Filled.VideoFile,
                    onClick = onPickVideo,
                    size = 40.dp,
                    contentDescription = "Add video clip"
                )
                NamedActionIconButton(
                    name = "Add audio clip",
                    icon = Icons.Filled.AudioFile,
                    onClick = onPickAudio,
                    size = 40.dp,
                    contentDescription = "Add audio clip"
                )
                NamedActionIconButton(
                    name = "Stitch clips",
                    icon = Icons.Filled.Link,
                    onClick = vm::stitchVideoClips,
                    enabled = vm.videoClips.size > 1 && !vm.isStitching,
                    size = 40.dp,
                    tint = MaterialTheme.colorScheme.primary,
                    contentDescription = "Stitch clips"
                )
                if (vm.isStitching) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp
                    )
                }
            }
        }
    }
}

/**
 * Scrub bar drawn with our own geometry so it is pixel-identical to the
 * filmstrip below it. No platform slider insets to guess at.
 */
@Composable
private fun TimelineRuler(
    width: androidx.compose.ui.unit.Dp,
    playheadUs: Long,
    totalUs: Long,
    onScrub: (Long) -> Unit,
    onScrubEnd: () -> Unit
) {
    Box(
        modifier = Modifier
            .width(width)
            .height(18.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .pointerInput(totalUs) {
                detectTapGestures { pos ->
                    onScrub(((pos.x / size.width).coerceIn(0f, 1f) * totalUs).toLong())
                    onScrubEnd()
                }
            }
            .pointerInput(totalUs) {
                detectHorizontalDragGestures(
                    onDragEnd = { onScrubEnd() },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        onScrub(((change.position.x / size.width).coerceIn(0f, 1f) * totalUs).toLong())
                    }
                )
            }
    ) {
        if (totalUs > 0) {
            Box(
                modifier = Modifier
                    .offset(x = width * (playheadUs.coerceIn(0, totalUs).toFloat() / totalUs))
                    .width(2.dp)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.primary)
            )
        }
    }
}

@Composable
private fun TrackLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Filmstrip(
    clips: List<TimelineClip>,
    playheadUs: Long,
    totalUs: Long,
    width: androidx.compose.ui.unit.Dp,
    onSelect: (Int) -> Unit,
    onMove: (Int, Int) -> Unit,
    onToggleMute: (String) -> Unit
) {
    // Average cell width in pixels, so a drag of one cell always means one
    // position — regardless of how wide this particular clip is.
    val density = LocalDensity.current
    val stripCellPx = with(density) { (width / clips.size.coerceAtLeast(1)).toPx() }

    // Use the same measured width the playhead maths uses.
    Box(modifier = Modifier.width(width).height(44.dp).clip(RoundedCornerShape(6.dp))) {
        Row(modifier = Modifier.fillMaxSize()) {
            clips.forEachIndexed { index, clip ->
                key(clip.id) {
                    val frame by produceState<Bitmap?>(initialValue = null, clip.id, clip.startUs, clip.endUs) {
                        value = withContext(Dispatchers.IO) { frameAt(clip) }
                    }
                    var dragX by remember { mutableFloatStateOf(0f) }
                    Box(
                        modifier = Modifier
                            .weight(clip.durationUs.coerceAtLeast(1L).toFloat())
                            .height(44.dp)
                            .offset(x = dragX.dp)
                            .border(1.dp, MaterialTheme.colorScheme.surface)
                            .pointerInput(clip.id) {
                                detectDragGestures(
                                    onDragEnd = {
                                        val shift = (dragX / stripCellPx).roundToInt()
                                        dragX = 0f
                                        if (shift != 0) onMove(index, index + shift)
                                    },
                                    onDrag = { change, amount -> dragX += amount.x; change.consume() }
                                )
                            }
                            .clickable { onSelect(index) },
                        contentAlignment = Alignment.Center
                    ) {
                        if (frame != null) {
                            Image(frame!!.asImageBitmap(), null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize())
                        } else {
                            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerHighest))
                        }
                        Text(
                            formatTime(clip.durationUs),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White,
                            modifier = Modifier
                                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                .padding(horizontal = 3.dp)
                        )
                        // Per-clip mute lives at the top-right corner so it
                        // only affects this clip, never added audio.
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .size(20.dp)
                                .clip(CircleShape)
                                .background(
                                    if (clip.muted) Color.Black.copy(alpha = 0.8f)
                                    else Color.Transparent
                                )
                                .clickable { onToggleMute(clip.id) },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (clip.muted) {
                                    Icons.Filled.VolumeOff
                                } else {
                                    Icons.Filled.VolumeUp
                                },
                                contentDescription = if (clip.muted) {
                                    "Unmute this clip"
                                } else {
                                    "Mute this clip"
                                },
                                tint = if (clip.muted) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    Color.White
                                },
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
        }
        // Playhead across the track.
        if (totalUs > 0) {
            val fraction = (playheadUs.coerceIn(0, totalUs).toFloat() / totalUs)
            Box(
                modifier = Modifier
                    .offset(x = width * fraction)
                    .width(2.dp)
                    .height(44.dp)
                    .background(MaterialTheme.colorScheme.primary)
            )
        }
    }
}

@Composable
private fun AudioTrack(
    clips: List<TimelineClip>,
    totalUs: Long,
    width: androidx.compose.ui.unit.Dp,
    onTrim: (String, Boolean, Long) -> Unit
) {
    val density = LocalDensity.current
    val trackPx = with(density) { width.toPx() }.coerceAtLeast(1f)
    Box(
        modifier = Modifier.width(width).height(28.dp).clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
    ) {
        if (clips.isEmpty()) {
            Text("No audio", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.Center))
        } else {
            Row(modifier = Modifier.fillMaxSize()) {
                clips.forEach { clip ->
                    var startDrag by remember { mutableFloatStateOf(0f) }
                    var endDrag by remember { mutableFloatStateOf(0f) }
                    Box(
                        modifier = Modifier.weight(clip.durationUs.coerceAtLeast(1L).toFloat())
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.tertiaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Filled.AudioFile, null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(16.dp))

                        // Dragging either edge resizes the audio window.
                        Box(
                            modifier = Modifier.align(Alignment.CenterStart)
                                .width(24.dp).fillMaxHeight()
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.55f))
                                .pointerInput(clip.id) {
                                    detectDragGestures(
                                        onDragEnd = {
                                            val us = (startDrag / trackPx * totalUs).toLong()
                                            if (us != 0L) onTrim(clip.id, true, us)
                                            startDrag = 0f
                                        },
                                        onDrag = { change, amount ->
                                            startDrag += amount.x
                                            change.consume()
                                        }
                                    )
                                }
                        )
                        Box(
                            modifier = Modifier.align(Alignment.CenterEnd)
                                .width(24.dp).fillMaxHeight()
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.55f))
                                .pointerInput(clip.id) {
                                    detectDragGestures(
                                        onDragEnd = {
                                            val us = (endDrag / trackPx * totalUs).toLong()
                                            if (us != 0L) onTrim(clip.id, false, us)
                                            endDrag = 0f
                                        },
                                        onDrag = { change, amount ->
                                            endDrag += amount.x
                                            change.consume()
                                        }
                                    )
                                }
                        )
                    }
                }
            }
        }
    }
}

private fun frameAt(clip: TimelineClip): Bitmap? {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(clip.sourcePath)
        val at = clip.startUs + clip.durationUs / 2
        retriever.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
    } catch (_: Throwable) {
        null
    } finally {
        retriever.release()
    }
}

private fun formatTime(us: Long): String {
    val total = (us.coerceAtLeast(0) / 1_000_000L).toInt()
    return "%d:%02d".format(total / 60, total % 60)
}
