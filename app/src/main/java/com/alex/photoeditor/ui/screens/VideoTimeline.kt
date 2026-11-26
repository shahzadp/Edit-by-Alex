package com.alex.photoeditor.ui.screens

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.alex.photoeditor.core.TimelineClip
import com.alex.photoeditor.ui.components.NamedActionIconButton
import kotlinx.coroutines.Dispatchers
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

private const val MIN_ZOOM = 6f
private const val MAX_ZOOM = 200f
private const val DEFAULT_ZOOM = 12f
private const val FRAME_INTERVAL_US = 5_000_000L
private const val MAX_STRIP_FRAMES = 12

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
    val density = LocalDensity.current

    val currentZoom = rememberUpdatedState(zoom)
    val currentPlayhead = rememberUpdatedState(playheadUs)
    val currentTotal = rememberUpdatedState(totalUs)
    val currentOnScrub = rememberUpdatedState(onScrub)
    val currentOnScrubEnd = rememberUpdatedState(onScrubEnd)

    // Playback scrolls are programmatic. Scrubbing is driven ONLY by explicit
    // touch gestures (see onPan below), never inferred from scroll changes —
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
            .background(MaterialTheme.colorScheme.surface)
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
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    " / " + formatClock(totalUs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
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
                    tint = MaterialTheme.colorScheme.primary,
                    size = 36.dp,
                    contentDescription = "Stitch clips"
                )
                if (isStitching) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.primary,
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
                                onMove = onMoveVideo,
                                onTrim = onTrimVideo
                            )
                            Spacer(Modifier.height(ROW_GAP))
                            AudioRow(
                                clips = audioClips,
                                leftPad = LEAD_IN,
                                zoom = zoom,
                                selectedId = selectedClipId,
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
                            .background(MaterialTheme.colorScheme.primary)
                    )
                    Box(
                        modifier = Modifier
                            .offset(x = LEAD_IN - 18.dp, y = (-2).dp)
                            .background(
                                MaterialTheme.colorScheme.primary,
                                RoundedCornerShape(3.dp)
                            )
                            .padding(horizontal = 4.dp)
                    ) {
                        Text(
                            formatClock(playheadUs),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimary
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

                    // One finger pans (that is scrubbing), two fingers zoom.
                    Box(
                        modifier = Modifier.fillMaxSize().pointerInput(Unit) {
                            detectTimelineGestures(
                                onZoom = { factor ->
                                    val next = zoom * factor
                                    zoom = if (next.isNaN() || next <= 0f) {
                                        DEFAULT_ZOOM
                                    } else {
                                        next.coerceIn(MIN_ZOOM, MAX_ZOOM)
                                    }
                                },
                                onPan = { delta ->
                                    scroll.dispatchRawDelta(delta)
                                    currentOnScrub.value(timeAt(scroll.value))
                                },
                                onPanEnd = { currentOnScrubEnd.value() },
                                onTap = { x, y -> currentSelectAt.value(x, y) }
                            )
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun TrackLabel(text: String, height: Dp) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .pointerInput(leftPad, totalUs, zoom) {
                detectTapGestures { pos ->
                    val local = pos.x - with(density) { leftPad.toPx() }
                    val us = (local / density.density / zoom * 1_000_000f)
                        .toLong().coerceIn(0L, totalUs)
                    onSeek(us)
                }
            }
    ) {
        val tickColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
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
    onMove: (String, Long) -> Unit,
    onTrim: (String, Boolean, Long) -> Unit
) {
    val density = LocalDensity.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(VIDEO_ROW_HEIGHT)
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
    ) {
        if (clips.isEmpty()) {
            Text(
                "No video",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.Center)
            )
        }
        clips.forEach { clip ->
            key(clip.id) {
                val baseX = leftPad +
                    (clip.effectiveTimelineStartUs / 1_000_000f * zoom).dp
                val fullWidth = (clip.durationUs / 1_000_000f * zoom).dp
                var dragPx by remember(clip.id) { mutableFloatStateOf(0f) }
                var rightTrimPx by remember(clip.id) { mutableFloatStateOf(0f) }
                val dragDp = with(density) { dragPx.toDp() }
                val visibleWidth = (fullWidth - with(density) { rightTrimPx.toDp() })
                    .coerceAtLeast(16.dp)

                Box(
                    modifier = Modifier
                        .offset(x = baseX + dragDp)
                        .width(visibleWidth)
                        .height(VIDEO_ROW_HEIGHT)
                        .clip(RoundedCornerShape(4.dp))
                        .border(
                            width = if (clip.id == selectedId) 2.dp else 1.dp,
                            color = if (clip.id == selectedId) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            }
                        )
                        .pointerInput(clip.id, zoom) {
                            detectDragGestures(
                                onDragEnd = {
                                    val deltaUs = pxToUs(dragPx, density, zoom)
                                    dragPx = 0f
                                    if (deltaUs != 0L) {
                                        onMove(clip.id, clip.effectiveTimelineStartUs + deltaUs)
                                    }
                                },
                                onDrag = { change, amount ->
                                    dragPx += amount.x
                                    change.consume()
                                }
                            )
                        }
                ) {
                    // One frame per second, drawn at its real position along
                    // the strip, so the filmstrip matches the preview time.
                    val frames by produceState<List<Bitmap>>(
                        initialValue = emptyList(),
                        clip.sourcePath,
                        clip.startUs,
                        clip.endUs
                    ) {
                        value = withContext(Dispatchers.IO) {
                            framesAt(clip, FRAME_INTERVAL_US, MAX_STRIP_FRAMES)
                        }
                    }
                    if (frames.isNotEmpty()) {
                        val stepDp = (FRAME_INTERVAL_US / 1_000_000f * zoom).dp
                        frames.forEachIndexed { index, bitmap ->
                            Image(
                                bitmap.asImageBitmap(),
                                null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .offset(x = stepDp * index)
                                    .width(stepDp)
                                    .fillMaxHeight()
                            )
                        }
                    } else {
                        Box(Modifier.fillMaxSize()
                            .background(MaterialTheme.colorScheme.surfaceVariant))
                    }
                    Text(
                        formatClock(clip.durationUs),
                        style = MaterialTheme.typography.labelSmall,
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
                            tint = if (clip.muted) MaterialTheme.colorScheme.error else Color.White,
                            modifier = Modifier.size(14.dp)
                        )
                    }

                    // Right-edge trim: drag left to shorten this clip.
                    if (visibleWidth > 36.dp) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .width(16.dp)
                                .fillMaxHeight()
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.55f))
                                .pointerInput(clip.id, zoom) {
                                    detectDragGestures(
                                        onDragEnd = {
                                            val deltaUs = pxToUs(rightTrimPx, density, zoom)
                                            rightTrimPx = 0f
                                            if (deltaUs != 0L) {
                                                onTrim(clip.id, false, deltaUs)
                                            }
                                        },
                                        onDrag = { change, amount ->
                                            rightTrimPx += amount.x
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

@Composable
private fun AudioRow(
    clips: List<TimelineClip>,
    leftPad: Dp,
    zoom: Float,
    selectedId: String?,
    onMove: (String, Long) -> Unit,
    onTrim: (String, Boolean, Long) -> Unit
) {
    val density = LocalDensity.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(AUDIO_ROW_HEIGHT)
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
    ) {
        if (clips.isEmpty()) {
            Text(
                "No audio",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                val dragDp = with(density) { dragPx.toDp() }
                val visibleWidth = (
                    fullWidth - with(density) { leftTrimPx.toDp() } -
                        with(density) { rightTrimPx.toDp() }
                    ).coerceAtLeast(16.dp)

                Box(
                    modifier = Modifier
                        .offset(x = baseX + dragDp + with(density) { leftTrimPx.toDp() })
                        .width(visibleWidth)
                        .height(AUDIO_ROW_HEIGHT - 4.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(MaterialTheme.colorScheme.tertiaryContainer)
                        .border(
                            width = if (clip.id == selectedId) 2.dp else 1.dp,
                            color = if (clip.id == selectedId) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            },
                            shape = RoundedCornerShape(4.dp)
                        )
                        .pointerInput(clip.id, zoom) {
                            detectDragGestures(
                                onDragEnd = {
                                    val deltaUs = pxToUs(dragPx, density, zoom)
                                    dragPx = 0f
                                    if (deltaUs != 0L) {
                                        onMove(
                                            clip.id,
                                            clip.effectiveTimelineStartUs + deltaUs
                                        )
                                    }
                                },
                                onDrag = { change, amount ->
                                    dragPx += amount.x
                                    change.consume()
                                }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.AudioFile,
                        null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.size(16.dp)
                    )

                    if (fullWidth > 40.dp) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .width(14.dp)
                                .fillMaxHeight()
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.55f))
                                .pointerInput(clip.id, zoom) {
                                    detectDragGestures(
                                        onDragEnd = {
                                            val deltaUs = pxToUs(leftTrimPx, density, zoom)
                                            leftTrimPx = 0f
                                            if (deltaUs != 0L) onTrim(clip.id, true, deltaUs)
                                        },
                                        onDrag = { change, amount ->
                                            leftTrimPx += amount.x
                                            change.consume()
                                        }
                                    )
                                }
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .width(14.dp)
                                .fillMaxHeight()
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.55f))
                                .pointerInput(clip.id, zoom) {
                                    detectDragGestures(
                                        onDragEnd = {
                                            val deltaUs = pxToUs(rightTrimPx, density, zoom)
                                            rightTrimPx = 0f
                                            if (deltaUs != 0L) onTrim(clip.id, false, deltaUs)
                                        },
                                        onDrag = { change, amount ->
                                            rightTrimPx += amount.x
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

/**
 * Timeline gestures, observed in the Final pass so child clip gestures get
 * first refusal:
 * - two fingers always pinch to zoom;
 * - one finger that no clip consumed pans the timeline (scrubbing).
 */
private suspend fun PointerInputScope.detectTimelineGestures(
    onZoom: (Float) -> Unit,
    onPan: (Float) -> Unit,
    onPanEnd: () -> Unit,
    onTap: (Float, Float) -> Unit
) {
    awaitPointerEventScope {
        var previousDistance = 0f
        var lastX = 0f
        var lastY = 0f
        var downX = 0f
        var panning = false
        var tracking = false
        // Fingers used for a pinch are not allowed to turn into a scrub when
        // the other finger lifts — that would pause playback unexpectedly.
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
                    if (previousDistance > 0f && distance > 0f) {
                        onZoom(distance / previousDistance)
                    }
                    previousDistance = distance
                    pointers.forEach { pinchedIds.add(it.id.value) }
                    tracking = false
                    panning = false
                }
                pointers.size == 1 -> {
                    previousDistance = 0f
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
                        tracking = true
                        panning = false
                        downX = x
                        lastX = x
                        lastY = change.position.y
                    } else {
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
                    previousDistance = 0f
                    pinchedIds.clear()
                    if (panning) onPanEnd()
                    else if (tracking) onTap(lastX, lastY)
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

/** Samples the clip at its own source times so each strip frame matches what the preview shows there. */
private fun framesAt(clip: TimelineClip, intervalUs: Long, maxFrames: Int): List<Bitmap> {
    val retriever = MediaMetadataRetriever()
    val frames = mutableListOf<Bitmap>()
    return try {
        retriever.setDataSource(clip.sourcePath)
        val count = minOf(
            maxFrames,
            ((clip.durationUs + intervalUs - 1) / intervalUs).toInt().coerceAtLeast(1)
        )
        for (i in 0 until count) {
            val at = (clip.startUs + i * intervalUs).coerceAtMost(clip.endUs - 1L)
            val frame = retriever.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: continue
            val height = 64
            val width = (height.toFloat() * frame.width / frame.height)
                .roundToInt().coerceAtLeast(1)
            val thumb = Bitmap.createScaledBitmap(frame, width, height, true)
            if (thumb !== frame) frame.recycle()
            frames.add(thumb)
        }
        frames
    } catch (_: Throwable) {
        frames
    } finally {
        retriever.release()
    }
}

private fun formatClock(us: Long): String {
    val total = (us.coerceAtLeast(0) / 1_000_000L).toInt()
    return "%d:%02d".format(total / 60, total % 60)
}
