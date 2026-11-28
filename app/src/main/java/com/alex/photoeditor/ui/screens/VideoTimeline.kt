package com.alex.photoeditor.ui.screens

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import com.alex.photoeditor.ui.capcraft.CapPalette
import com.alex.photoeditor.ui.capcraft.CapType

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.alex.photoeditor.core.Filmstrip
import com.alex.photoeditor.core.TimelineClip
import com.alex.photoeditor.ui.components.NamedActionIconButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

private val RULER_HEIGHT: Dp = 22.dp
private val VIDEO_ROW_HEIGHT: Dp = 60.dp
private val AUDIO_ROW_HEIGHT: Dp = 40.dp
private val ROW_GAP: Dp = 4.dp
private val GUTTER_WIDTH: Dp = 30.dp
/** Short margin before 0:00: the first clip starts at the playhead. */
private val LEAD_IN: Dp = 24.dp

private const val MIN_ZOOM = 2f
private const val MAX_ZOOM = 200f
private const val DEFAULT_ZOOM = 12f

/**
 * CapCut-style timeline: the playhead sits close to the left edge and the
 * content scrolls underneath it (dragging the timeline *is* scrubbing). Two
 * fingers pinch to zoom. Playback never resumes by itself after a touch.
 */
@Composable
fun ExtendedTimeline(
    videoClips: List<TimelineClip>,
    audioClips: List<TimelineClip>,
    playheadUs: Long,
    totalUs: Long,
    isPlaying: Boolean,
    selectedClipId: String?,
    onSelectVideo: (TimelineClip, Long) -> Unit,
    onSelectAudio: (TimelineClip, Long) -> Unit,
    onScrub: (Long) -> Unit,
    onScrubEnd: () -> Unit,
    onMoveVideo: (String, Long) -> Unit,
    onTrimVideo: (String, Boolean, Long) -> Unit,
    onToggleMute: (String) -> Unit,
    onMoveAudio: (String, Long) -> Unit,
    onTrimAudio: (String, Boolean, Long) -> Unit,
    onAddVideo: () -> Unit,
    onAddAudio: () -> Unit,
    onStitch: () -> Unit,
    canStitch: Boolean,
    isStitching: Boolean
) {
    // dp per second: bigger means zoomed in.
    var zoom by remember { mutableStateOf(DEFAULT_ZOOM) }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    var flingJob by remember { mutableStateOf<Job?>(null) }

    val currentZoom = rememberUpdatedState(zoom)
    val currentPlayhead = rememberUpdatedState(playheadUs)
    val currentTotal = rememberUpdatedState(totalUs)
    val currentOnScrub = rememberUpdatedState(onScrub)
    val currentOnScrubEnd = rememberUpdatedState(onScrubEnd)

    // Playback scrolls are programmatic. Scrubbing is driven ONLY by explicit
    // touch gestures (see onPan below), never inferred from scroll changes â€”
    // inferring it used to pause playback as soon as preview started.
    fun follow(us: Long) {
        val target = (us / 1_000_000f * currentZoom.value * density.density)
            .roundToInt().coerceIn(0, scroll.maxValue)
        scroll.dispatchRawDelta((target - scroll.value).toFloat())
    }

    fun timeAt(scrollPx: Int): Long =
        pxToUs(scrollPx.toFloat(), density, currentZoom.value)
            .coerceIn(0L, currentTotal.value)

    // While preview plays, advance the content under the fixed playhead.
    LaunchedEffect(isPlaying) {
        if (!isPlaying) return@LaunchedEffect
        while (true) {
            follow(currentPlayhead.value)
            delay(16L)
        }
    }

    // Zooming keeps the same instant under the playhead. Re-run after a zoom
    // so the playhead cannot stay stranded at an old scroll offset.
    LaunchedEffect(zoom, totalUs) {
        follow(currentPlayhead.value)
    }

    val seconds = totalUs / 1_000_000f
    val naturalWidth = (seconds * zoom).dp

    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth()
            .background(CapPalette.Timeline)
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Column {
            // Time readout and the media/stitch tools that used to sit in a
            // separate bottom row. Zoom is a two-finger gesture now.
            Row(
                modifier = Modifier.fillMaxWidth().height(40.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    formatClock(playheadUs),
                    style = CapType.Tiny,
                    color = CapPalette.Accent
                )
                Text(
                    " / " + formatClock(totalUs),
                    style = CapType.Tiny,
                    color = CapPalette.TextSecondary
                )
                Spacer(Modifier.weight(1f))
                NamedActionIconButton(
                    name = "Add video clip",
                    icon = Icons.Filled.VideoFile,
                    onClick = onAddVideo,
                    size = 36.dp,
                    contentDescription = "Add video clip"
                )
                NamedActionIconButton(
                    name = "Add audio clip",
                    icon = Icons.Filled.AudioFile,
                    onClick = onAddAudio,
                    size = 36.dp,
                    contentDescription = "Add audio clip"
                )
                NamedActionIconButton(
                    name = "Stitch clips",
                    icon = Icons.Filled.Link,
                    onClick = onStitch,
                    enabled = canStitch && !isStitching,
                    tint = CapPalette.Accent,
                    size = 36.dp,
                    contentDescription = "Stitch clips"
                )
                if (isStitching) {
                    CircularProgressIndicator(
                        color = CapPalette.Accent,
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp
                    )
                }
            }

            Row(modifier = Modifier.fillMaxWidth()) {
                // Fixed track labels.
                Column(modifier = Modifier.width(GUTTER_WIDTH)) {
                    Spacer(Modifier.height(RULER_HEIGHT + ROW_GAP))
                    TrackLabel("V1", VIDEO_ROW_HEIGHT)
                    Spacer(Modifier.height(ROW_GAP))
                    TrackLabel("A1", AUDIO_ROW_HEIGHT)
                }

                BoxWithConstraints(
                    modifier = Modifier.weight(1f).height(
                        RULER_HEIGHT + ROW_GAP + VIDEO_ROW_HEIGHT +
                            ROW_GAP + AUDIO_ROW_HEIGHT
                    )
                ) {
                    var trimLockId by remember { mutableStateOf<String?>(null) }
                    /** Live tail-trim delta while the white grip is held. */
                    var liveTrimPx by remember { mutableStateOf(0f) }

                    // Trailing space lets the last frame reach the playhead.
                    val contentWidth = maxWidth + naturalWidth

                    // The content is moved by the gesture handler below, which
                    // arbitrates between panning and clip manipulation.
                    // Measurement only: this gives ScrollState its maxValue so
                    // the strip can be panned past the viewport. Input is
                    // handled by our own detector below.
                    Box(
                        Modifier.fillMaxSize()
                            .clip(RoundedCornerShape(4.dp))
                            .horizontalScroll(scroll, enabled = false)
                    ) {
                        Column(modifier = Modifier.width(contentWidth)) {
                            TimelineScale(
                                leftPad = LEAD_IN,
                                totalUs = totalUs,
                                zoom = zoom,
                                onSeek = { us ->
                                    // Bring the tapped instant to the fixed
                                    // playhead, then update preview once.
                                    follow(us)
                                    currentOnScrub.value(us)
                                    currentOnScrubEnd.value()
                                }
                            )
                            Spacer(Modifier.height(ROW_GAP))
                            VideoRow(
                                clips = videoClips,
                                leftPad = LEAD_IN,
                                zoom = zoom,
                                selectedId = selectedClipId,
                                trimLockedId = trimLockId,
                                liveTailPx = liveTrimPx,
                                onMove = onMoveVideo,
                                onTrim = onTrimVideo
                            )
                            Spacer(Modifier.height(ROW_GAP))
                            AudioRow(
                                clips = audioClips,
                                leftPad = LEAD_IN,
                                zoom = zoom,
                                selectedId = selectedClipId,
                                trimLockedId = trimLockId,
                                liveTailPx = liveTrimPx,
                                onMove = onMoveAudio,
                                onTrim = onTrimAudio
                            )
                        }
                    }

                    // One playhead across ruler and both tracks, close to the
                    // start so there is no big blank before 0:00.
                    Box(
                        modifier = Modifier
                            .offset(x = LEAD_IN)
                            .width(2.dp)
                            .fillMaxHeight()
                            .background(CapPalette.Accent)
                    )
                    Box(
                        modifier = Modifier
                            .offset(x = LEAD_IN - 18.dp, y = (-2).dp)
                            .background(
                                CapPalette.Accent,
                                RoundedCornerShape(3.dp)
                            )
                            .padding(horizontal = 4.dp)
                    ) {
                        Text(
                            formatClock(playheadUs),
                            style = CapType.Tiny,
                            color = CapPalette.OnAccent
                        )
                    }

                    // Hit-test taps here rather than relying on the clip's
                    // clickable, which a pan gesture can cancel.
                    val leadInPx = with(density) { LEAD_IN.toPx() }
                    val videoTop = with(density) { (RULER_HEIGHT + ROW_GAP).toPx() }
                    val videoBottom = videoTop + with(density) { VIDEO_ROW_HEIGHT.toPx() }
                    val audioTop = videoBottom + with(density) { ROW_GAP.toPx() }
                    val audioBottom = audioTop + with(density) { AUDIO_ROW_HEIGHT.toPx() }

                    fun selectAt(x: Float, y: Float) {
                        val contentX = x + scroll.value
                        val atUs = ((contentX - leadInPx) /
                            (zoom * density.density) * 1_000_000f).toLong()
                        val muteEdge = with(density) { 20.dp.toPx() }
                        when (y) {
                            in videoTop..videoBottom -> videoClips.firstOrNull {
                                atUs in it.effectiveTimelineStartUs..
                                    (it.effectiveTimelineStartUs + it.durationUs)
                            }?.let { clip ->
                                val localX = contentX - leadInPx -
                                    clip.effectiveTimelineStartUs / 1_000_000f *
                                    zoom * density.density
                                if (localX in 0f..muteEdge && y - videoTop <= muteEdge) {
                                    onToggleMute(clip.id)
                                } else {
                                    onSelectVideo(clip, atUs)
                                }
                            }
                            in audioTop..audioBottom -> audioClips.firstOrNull {
                                atUs in it.effectiveTimelineStartUs..
                                    (it.effectiveTimelineStartUs + it.durationUs)
                            }?.let { onSelectAudio(it, atUs) }
                            else -> Unit
                        }
                    }
                    val currentSelectAt = rememberUpdatedState { x: Float, y: Float ->
                        selectAt(x, y)
                    }

                    // The trim handles are children of the strip, but this
                    // full-size detector normally owns every gesture. Let a
                    // press inside either handle through untouched, the way
                    // CapCraft's single canvas switches mode by hit-testing.
                    // The edge under a point, as (clipId, isHead), using the
                    // same 14dp zones CapCraft hit-tests on its canvas.
                    val trimHandleAt = { pos: androidx.compose.ui.geometry.Offset ->
                        val clip = (videoClips + audioClips)
                            .firstOrNull { it.id == selectedClipId }
                        if (clip == null) {
                            null
                        } else {
                            val xStart = with(density) { LEAD_IN.toPx() } +
                                clip.effectiveTimelineStartUs / 1_000_000f *
                                zoom * density.density - scroll.value
                            val xEnd = xStart + clip.durationUs / 1_000_000f *
                                zoom * density.density
                            val half = with(density) { 14.dp.toPx() }
                            val videoTop = with(density) { (RULER_HEIGHT + ROW_GAP).toPx() }
                            val videoBottom = videoTop + with(density) { VIDEO_ROW_HEIGHT.toPx() }
                            val audioTop = videoBottom + with(density) { ROW_GAP.toPx() }
                            val audioBottom = audioTop + with(density) { AUDIO_ROW_HEIGHT.toPx() }
                            val inRow = pos.y in videoTop..videoBottom || pos.y in audioTop..audioBottom
                            // Tail only: trimming from the head of a clip is
                            // disabled; the single grip trims the end.
                            val nearEnd = kotlin.math.abs(pos.x - xEnd) <= half
                            if (inRow && nearEnd) clip.id to false else null
                        }
                    }
                    // One finger pans (that is scrubbing), two fingers zoom.
                    Box(
                        modifier = Modifier.fillMaxSize().pointerInput(Unit) {
                            detectTimelineGestures(
                                currentZoom = { currentZoom.value },
                                onZoom = { absolute ->
                                    zoom = if (absolute.isNaN() || absolute <= 0f) {
                                        DEFAULT_ZOOM
                                    } else {
                                        absolute.coerceIn(MIN_ZOOM, MAX_ZOOM)
                                    }
                                },
                                onPan = { delta ->
                                    scroll.dispatchRawDelta(delta)
                                    currentOnScrub.value(timeAt(scroll.value))
                                },
                                onPanEnd = { currentOnScrubEnd.value() },
                                onTap = { x, y -> currentSelectAt.value(x, y) },
                                onGestureStart = {
                                    flingJob?.cancel()
                                    flingJob = null
                                },
                                onFling = { velocity ->
                                    flingJob = scope.launch {
                                        var last = 0f
                                        AnimationState(0f, -velocity).animateDecay(
                                            exponentialDecay(frictionMultiplier = 1.6f)
                                        ) {
                                            val delta = value - last
                                            last = value
                                            // No magnetic pull at the ends:
                                            // stop the glide when it reaches a
                                            // boundary instead of grinding there.
                                            val next = scroll.value + delta
                                            if (next < 0f || next > scroll.maxValue) {
                                                flingJob?.cancel()
                                                return@animateDecay
                                            }
                                            scroll.dispatchRawDelta(delta)
                                            currentOnScrub.value(timeAt(scroll.value))
                                        }
                                        currentOnScrubEnd.value()
                                        flingJob = null
                                    }
                                },
                                ignoreAt = { trimHandleAt(it) != null }
                            )
                        }
                    )

                    // CapCraft draws its grips on the timeline canvas, not
                    // inside the clipped clip: solid white, full row height,
                    // with the tail tab sitting outside the strip.
                    val selected = (videoClips + audioClips)
                        .firstOrNull { it.id == selectedClipId }
                    if (selected != null) {
                        val xStart = with(density) { LEAD_IN.toPx() } +
                            selected.effectiveTimelineStartUs / 1_000_000f *
                            zoom * density.density - scroll.value
                        val xEnd = xStart + selected.durationUs / 1_000_000f *
                            zoom * density.density
                        val videoRow = videoClips.any { it.id == selected.id }
                        val rowTop = RULER_HEIGHT + ROW_GAP +
                            if (videoRow) 0.dp else VIDEO_ROW_HEIGHT + ROW_GAP
                        val rowH = if (videoRow) VIDEO_ROW_HEIGHT else AUDIO_ROW_HEIGHT

                        fun commitTrim(movedPx: Float) {
                            val delta = pxToUs(movedPx, density, zoom)
                                .coerceAtLeast(100_000L - selected.durationUs)
                            if (delta == 0L) return
                            if (videoRow) onTrimVideo(selected.id, false, delta)
                            else onTrimAudio(selected.id, false, delta)
                        }

                        @Composable
                        fun Grip(x: Float) {
                            val shownX = x + liveTrimPx
                            Box(
                                Modifier
                                    .offset(x = with(density) { shownX.toDp() } - 7.dp, y = rowTop)
                                    .width(14.dp)
                                    .height(rowH)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(Color.White)
                                    .pointerInput(selected.id) {
                                        var moved = 0f
                                        // The grip can never show a clip shorter
                                        // than the engine's minimum length.
                                        val minPx = (100_000L - selected.durationUs) /
                                            1_000_000f * zoom * density.density
                                        detectDragGestures(
                                            onDragStart = { trimLockId = selected.id },
                                            onDrag = { change, amount ->
                                                moved = (moved + amount.x).coerceAtLeast(minPx)
                                                liveTrimPx = moved
                                                change.consume()
                                            },
                                            onDragEnd = {
                                                commitTrim(moved)
                                                trimLockId = null
                                                liveTrimPx = 0f
                                            },
                                            onDragCancel = {
                                                trimLockId = null
                                                liveTrimPx = 0f
                                            },
                                        )
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    Icons.Filled.ArrowBack,
                                    contentDescription = "Trim end",
                                    tint = Color.Black,
                                    modifier = Modifier.size(10.dp),
                                )
                                // CapCraft's live duration tag above the grip.
                                if (liveTrimPx != 0f) {
                                    Box(
                                        Modifier
                                            .align(Alignment.TopCenter)
                                            .offset(y = (-18).dp)
                                            .clip(RoundedCornerShape(3.dp))
                                            .background(Color.Black)
                                            .padding(horizontal = 4.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            formatClock(
                                                selected.durationUs +
                                                    pxToUs(liveTrimPx, density, zoom)
                                            ),
                                            style = CapType.Tiny,
                                            color = Color.White,
                                        )
                                    }
                                }
                            }
                        }


                        Grip(xEnd)
                    }
                }
            }
        }
    }
}

@Composable
private fun TrackLabel(text: String, height: Dp) {
    Text(
        text,
        style = CapType.Tiny,
        color = CapPalette.TextSecondary,
        modifier = Modifier.height(height).padding(top = 2.dp)
    )
}

/** Ruler with second ticks whose spacing follows the zoom level. */
@Composable
private fun TimelineScale(
    leftPad: Dp,
    totalUs: Long,
    zoom: Float,
    onSeek: (Long) -> Unit
) {
    val density = LocalDensity.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(RULER_HEIGHT)
            .clip(RoundedCornerShape(4.dp))
            .background(CapPalette.HintRow)
            .pointerInput(leftPad, totalUs, zoom) {
                detectTapGestures { pos ->
                    val local = pos.x - with(density) { leftPad.toPx() }
                    val us = (local / density.density / zoom * 1_000_000f)
                        .toLong().coerceIn(0L, totalUs)
                    onSeek(us)
                }
            }
    ) {
        val tickColor = CapPalette.TextSecondary.copy(alpha = 0.45f)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val stepSeconds = when {
                zoom >= 90f -> 1
                zoom >= 36f -> 2
                zoom >= 14f -> 5
                else -> 10
            }
            val stepPx = stepSeconds * zoom * density.density
            val origin = with(density) { leftPad.toPx() }
            var seconds = 0
            while (stepPx > 0 && origin + seconds * stepPx <= size.width) {
                val x = origin + seconds * stepPx
                val tall = seconds % (stepSeconds * 5) == 0
                drawLine(
                    color = tickColor,
                    start = Offset(x, if (tall) 2f else size.height / 2f),
                    end = Offset(x, size.height),
                    strokeWidth = 1f
                )
                seconds++
            }
        }
    }
}

@Composable
private fun VideoRow(
    clips: List<TimelineClip>,
    leftPad: Dp,
    zoom: Float,
    selectedId: String?,
    trimLockedId: String? = null,
    liveTailPx: Float = 0f,
    onMove: (String, Long) -> Unit,
    onTrim: (String, Boolean, Long) -> Unit
) {
    val density = LocalDensity.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(VIDEO_ROW_HEIGHT)
            .clip(RoundedCornerShape(6.dp))
            .background(CapPalette.HintRow)
    ) {
        if (clips.isEmpty()) {
            Text(
                "No video",
                style = CapType.Tiny,
                color = CapPalette.TextSecondary,
                modifier = Modifier.align(Alignment.Center)
            )
        }
        clips.forEach { clip ->
            key(clip.id) {
                val fullWidth = (clip.durationUs / 1_000_000f * zoom).dp
                var dragPx by remember(clip.id) { mutableFloatStateOf(0f) }
                var leftTrimPx by remember(clip.id) { mutableFloatStateOf(0f) }
                var rightTrimPx by remember(clip.id) { mutableFloatStateOf(0f) }
                // CapCraft routes one gesture to either a move or a trim by
                // where it starts. The handle sets this so the clip's own drag
                // cannot move the clip while its edge is being pulled.
                var trimming by remember(clip.id) { mutableStateOf(false) }
                val dragDp = with(density) { dragPx.toDp() }
                val leftTrimDp = with(density) { leftTrimPx.toDp() }
                val visibleWidth = (fullWidth -
                    with(density) { (leftTrimPx + rightTrimPx).toDp() } +
                    with(density) { liveTailPx.toDp() })
                    .coerceAtLeast(16.dp)

                Box(
                    modifier = Modifier
                        .offset(x = leftPad +
                            (clip.effectiveTimelineStartUs / 1_000_000f * zoom).dp +
                            dragDp + leftTrimDp)
                        .width(visibleWidth)
                        .height(VIDEO_ROW_HEIGHT)
                        .clip(RoundedCornerShape(4.dp))
                        .border(
                            width = if (clip.id == selectedId) 2.dp else 1.dp,
                            color = if (clip.id == selectedId) {
                                CapPalette.Accent
                            } else {
                                CapPalette.TextSecondary.copy(alpha = 0.5f)
                            }
                        )
                        .pointerInput(clip.id, zoom) {
                            detectDragGestures(
                                onDragEnd = {
                                    if (!trimming && trimLockedId != clip.id) {
                                        val deltaUs = pxToUs(dragPx, density, zoom)
                                        dragPx = 0f
                                        if (deltaUs != 0L) {
                                            onMove(clip.id, clip.effectiveTimelineStartUs + deltaUs)
                                        }
                                    }
                                },
                                onDrag = { change, amount ->
                                    if (trimming || trimLockedId == clip.id) {
                                        change.consume()
                                    } else {
                                        dragPx += amount.x
                                        change.consume()
                                    }
                                }
                            )
                        }
                ) {
                    // CapCraft's filmstrip: one bitmap of `tiles` frames, built
                    // by seeking to each tile's keyframe, so the whole strip
                    // arrives in one go a fraction of a second after the clip
                    // appears. Quantised tile counts keep a pinch from
                    // rebuilding the strip on every pixel of zoom.
                    val stripHeightPx = with(density) { VIDEO_ROW_HEIGHT.toPx() }.roundToInt()
                    val needed = (visibleWidth / 48.dp).toInt().coerceAtLeast(1)
                    val tileCount = when {
                        needed <= 4 -> 4
                        needed <= 8 -> 8
                        needed <= 16 -> 16
                        else -> 32
                    }
                    val strip by produceState<Bitmap?>(
                        initialValue = null,
                        clip.sourcePath,
                        clip.startUs,
                        clip.endUs,
                        tileCount,
                        stripHeightPx
                    ) {
                        value = withContext(Dispatchers.IO) {
                            Filmstrip.strip(
                                clip.sourcePath,
                                clip.startUs,
                                clip.endUs,
                                tileCount,
                                stripHeightPx
                            )
                        }
                    }
                    val stripBitmap = strip
                    if (stripBitmap != null) {
                        val image = stripBitmap.asImageBitmap()
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val srcTileW = image.width.toFloat() / tileCount
                            val srcTileH = image.height.toFloat()
                            val destW = size.width / tileCount
                            val destH = size.height
                            // Crop each tile to fill instead of stretching it.
                            val destAspect = destW / destH
                            val srcAspect = srcTileW / srcTileH
                            val cropW: Float
                            val cropH: Float
                            if (srcAspect > destAspect) {
                                cropW = srcTileH * destAspect
                                cropH = srcTileH
                            } else {
                                cropW = srcTileW
                                cropH = srcTileW / destAspect
                            }
                            val offX = (srcTileW - cropW) / 2f
                            val offY = (srcTileH - cropH) / 2f
                            for (i in 0 until tileCount) {
                                drawImage(
                                    image,
                                    srcOffset = IntOffset(
                                        (i * srcTileW + offX).roundToInt(),
                                        offY.roundToInt()
                                    ),
                                    srcSize = IntSize(
                                        cropW.roundToInt().coerceAtLeast(1),
                                        cropH.roundToInt().coerceAtLeast(1)
                                    ),
                                    dstOffset = IntOffset((i * destW).roundToInt(), 0),
                                    dstSize = IntSize(
                                        destW.roundToInt().coerceAtLeast(1),
                                        destH.roundToInt().coerceAtLeast(1)
                                    )
                                )
                            }
                        }
                    } else {
                        Box(Modifier.fillMaxSize()
                            .background(CapPalette.OverlayClip))
                    }
                    Text(
                        formatClock(clip.durationUs),
                        style = CapType.Tiny,
                        color = Color.White,
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(2.dp)
                            .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(3.dp))
                            .padding(horizontal = 3.dp)
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .size(20.dp)
                            .clip(CircleShape)
                            .background(
                                if (clip.muted) Color.Black.copy(alpha = 0.8f)
                                else Color.Transparent
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (clip.muted) Icons.Filled.VolumeOff
                            else Icons.Filled.VolumeUp,
                            contentDescription = if (clip.muted) "Muted clip"
                            else "Clip with sound",
                            tint = if (clip.muted) CapPalette.Danger else Color.White,
                            modifier = Modifier.size(14.dp)
                        )
                    }


                }
            }
        }
    }
}

@Composable
private fun AudioRow(
    clips: List<TimelineClip>,
    leftPad: Dp,
    zoom: Float,
    selectedId: String?,
    trimLockedId: String? = null,
    liveTailPx: Float = 0f,
    onMove: (String, Long) -> Unit,
    onTrim: (String, Boolean, Long) -> Unit
) {
    val density = LocalDensity.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(AUDIO_ROW_HEIGHT)
            .clip(RoundedCornerShape(6.dp))
            .background(CapPalette.HintRow)
    ) {
        if (clips.isEmpty()) {
            Text(
                "No audio",
                style = CapType.Tiny,
                color = CapPalette.TextSecondary,
                modifier = Modifier.align(Alignment.Center)
            )
        }
        clips.forEach { clip ->
            key(clip.id) {
                val baseX = leftPad +
                    (clip.effectiveTimelineStartUs / 1_000_000f * zoom).dp
                val fullWidth = (clip.durationUs / 1_000_000f * zoom).dp
                var dragPx by remember(clip.id) { mutableFloatStateOf(0f) }
                var leftTrimPx by remember(clip.id) { mutableFloatStateOf(0f) }
                var rightTrimPx by remember(clip.id) { mutableFloatStateOf(0f) }
                var trimming by remember(clip.id) { mutableStateOf(false) }
                val dragDp = with(density) { dragPx.toDp() }
                val visibleWidth = (
                    fullWidth - with(density) { leftTrimPx.toDp() } -
                        with(density) { rightTrimPx.toDp() } +
                        with(density) { liveTailPx.toDp() }
                    ).coerceAtLeast(16.dp)

                Box(
                    modifier = Modifier
                        .offset(x = baseX + dragDp + with(density) { leftTrimPx.toDp() })
                        .width(visibleWidth)
                        .height(AUDIO_ROW_HEIGHT - 4.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(CapPalette.HintRow)
                        .border(
                            width = if (clip.id == selectedId) 2.dp else 1.dp,
                            color = if (clip.id == selectedId) {
                                CapPalette.Accent
                            } else {
                                CapPalette.TextSecondary.copy(alpha = 0.5f)
                            },
                            shape = RoundedCornerShape(4.dp)
                        )
                        .pointerInput(clip.id, zoom) {
                            detectDragGestures(
                                onDragEnd = {
                                    if (!trimming && trimLockedId != clip.id) {
                                        val deltaUs = pxToUs(dragPx, density, zoom)
                                        dragPx = 0f
                                        if (deltaUs != 0L) {
                                            onMove(
                                                clip.id,
                                                clip.effectiveTimelineStartUs + deltaUs
                                            )
                                        }
                                    }
                                },
                                onDrag = { change, amount ->
                                    if (trimming || trimLockedId == clip.id) {
                                        change.consume()
                                    } else {
                                        dragPx += amount.x
                                        change.consume()
                                    }
                                }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.AudioFile,
                        null,
                        tint = CapPalette.DockText,
                        modifier = Modifier.size(16.dp)
                    )


                }
            }
        }
    }
}

/**
 * Timeline gestures, observed in the Final pass so child clip gestures get
 * first refusal:
 * - two fingers always pinch to zoom;
 * - one finger that no clip consumed pans the timeline (scrubbing).
 */
private suspend fun PointerInputScope.detectTimelineGestures(
    currentZoom: () -> Float,
    onZoom: (Float) -> Unit,
    onPan: (Float) -> Unit,
    onPanEnd: () -> Unit,
    onTap: (Float, Float) -> Unit,
    onFling: (Float) -> Unit,
    onGestureStart: () -> Unit,
    /** True when the press landed on a selected clip's white trim grip. */
    ignoreAt: (androidx.compose.ui.geometry.Offset) -> Boolean
) {
    awaitPointerEventScope {
        val tracker = VelocityTracker()
        var pinchSpan = 0f
        var pinchZoom = 1f
        var lastX = 0f
        var lastY = 0f
        var downX = 0f
        var panning = false
        var tracking = false
        // Fingers used for a pinch are not allowed to turn into a scrub when
        // the other finger lifts â€” that would pause playback unexpectedly.
        val pinchedIds = mutableSetOf<Long>()
        while (true) {
            // Final pass: clips have already had their chance to consume.
            val event = awaitPointerEvent(PointerEventPass.Final)
            val pointers = event.changes.filter { it.pressed }
            when {
                pointers.size >= 2 -> {
                    val first = pointers[0].position
                    val second = pointers[1].position
                    val distance = hypot(first.x - second.x, first.y - second.y)
                    // CapCraft: zoom is anchored to the span and zoom at the
                    // start of the pinch, not accumulated per event.
                    if (pinchSpan == 0f) {
                        pinchSpan = distance
                        pinchZoom = currentZoom()
                    }
                    if (pinchSpan > 0f && distance > 0f) {
                        onZoom(pinchZoom * distance / pinchSpan)
                    }
                    pointers.forEach { pinchedIds.add(it.id.value) }
                    tracking = false
                    panning = false
                }
                pointers.size == 1 -> {
                    pinchSpan = 0f
                    val change = pointers[0]
                    val x = change.position.x
                    lastY = change.position.y
                    if (change.id.value in pinchedIds) {
                        // Leftover finger from a pinch: ignore it completely.
                        tracking = false
                        panning = false
                        lastX = x
                        lastY = change.position.y
                    } else if (!tracking) {
                        // The white grip owns this gesture; the timeline must
                        // not start a scrub or tap underneath it.
                        if (ignoreAt(change.position)) {
                            lastX = x
                            lastY = change.position.y
                        } else {
                            tracking = true
                            panning = false
                            onGestureStart()
                            tracker.resetTracking()
                            tracker.addPointerInputChange(change)
                            downX = x
                            lastX = x
                            lastY = change.position.y
                        }
                    } else {
                        tracker.addPointerInputChange(change)
                        val dx = x - lastX
                        // Touch slop: a small movement is a tap, not a drag.
                        // Without this, every clip tap gets cancelled.
                        if (!panning && abs(x - downX) < 8f) {
                            lastX = x
                        } else if (!change.isConsumed) {
                            if (!panning) {
                                onPan(-(x - downX))
                                panning = true
                            } else if (dx != 0f) {
                                onPan(-dx)
                            }
                            lastX = x
                        } else {
                            // A clip consumed the pointer (drag/trim).
                            lastX = x
                        }
                    }
                }
                else -> {
                    pinchSpan = 0f
                    pinchedIds.clear()
                    if (panning) {
                        onPanEnd()
                        // CapCraft-style gravity: let go of a moving playhead
                        // and it keeps sliding for a moment.
                        val velocity = tracker.calculateVelocity().x
                        if (kotlin.math.abs(velocity) > 300f) onFling(velocity)
                    } else if (tracking) {
                        onTap(lastX, lastY)
                    }
                    tracker.resetTracking()
                    panning = false
                    tracking = false
                }
            }
        }
    }
}

private fun pxToUs(px: Float, density: Density, zoom: Float): Long =
    if (zoom <= 0f) 0L
    else (px / density.density / zoom * 1_000_000f).roundToInt().toLong()

private fun formatClock(us: Long): String {
    val total = (us.coerceAtLeast(0) / 1_000_000L).toInt()
    return "%d:%02d".format(total / 60, total % 60)
}
