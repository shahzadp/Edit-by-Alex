package com.alex.photoeditor.ui.components

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.ViewGroup
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.alex.photoeditor.core.MediaItem
import com.alex.photoeditor.core.MediaKind
import com.alex.photoeditor.core.MediaStoreRepository
import com.alex.photoeditor.ui.components.NamedActionIconButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Fullscreen, dark-room media viewer.
 *
 * Mirrors what a gallery app opens into: swipe between items of the same tab,
 * pinch-zoom photos, play videos and audio in place. The top bar carries the
 * three honest actions Ã¢â‚¬â€ Share, Edit (hands images to the photo editor and
 * videos to the video editor) and Info; a close action is Back.
 *
 * Video and audio play through the platform player rather than a bundled one:
 * every format the device can play is playable here for free.
 */
@Composable
fun MediaViewer(
    items: List<MediaItem>,
    initialIndex: Int,
    onDismiss: () -> Unit,
    onEditPhoto: (Uri) -> Unit,
    onEditVideo: (Uri) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(
        initialPage = initialIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
    ) { items.size }

    var showInfo by remember { mutableStateOf(false) }
    var transientMessage by remember { mutableStateOf<String?>(null) }
    // Measured chrome height: the media stage starts below it, so tall
    // portrait photos/videos are fitted into the clear area and can never
    // slide under the title or the top buttons.
    var topBarHeight by remember { mutableStateOf(0.dp) }
    val density = LocalDensity.current

    // The viewer owns the back gesture while it is up: leaving should land on
    // the grid, not on whatever the editor had underneath.
    BackHandler(onBack = onDismiss)

    val current = items.getOrNull(pagerState.currentPage)

    // Photo pages handle their own gestures in one place: a side drag moves
    // between photos, a pinch zooms, and a zoomed picture pans. The pager is
    // left in charge of the other kinds, where it works without conflict.
    fun changePage(direction: Int) {
        val target = pagerState.currentPage + direction
        if (target in 0 until items.size) {
            scope.launch { pagerState.animateScrollToPage(target) }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        HorizontalPager(
            state = pagerState,
            userScrollEnabled = current?.kind != MediaKind.IMAGE,
            modifier = Modifier
                .fillMaxSize()
                .padding(top = topBarHeight)
                .clipToBounds()
        ) { page ->
            val item = items[page]
            val isCurrent = pagerState.currentPage == page
            when (item.kind) {
                MediaKind.IMAGE -> PhotoPage(
                    item,
                    onPageChange = ::changePage,
                    onOpenWith = { openWith(context, item)?.let { transientMessage = it } }
                )
                MediaKind.VIDEO -> VideoPage(item, isCurrent, onOpenWith = {
                    openWith(context, item)?.let { transientMessage = it }
                })
                MediaKind.AUDIO -> AudioPage(item, isCurrent, onOpenWith = {
                    openWith(context, item)?.let { transientMessage = it }
                })
                MediaKind.DOCUMENT, MediaKind.APK -> DocumentPage(item, onOpenWith = {
                    openWith(context, item)?.let { transientMessage = it }
                })
            }
        }

        // The top chrome owns its own strip; the pager below is inset by this
        // exact measured height so tall images never reach the title/buttons.
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(Color.Black)
                .onGloballyPositioned { topBarHeight = with(density) { it.size.height.toDp() } }
                .statusBarsPadding()
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NamedActionIconButton(
                name = "Back",
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                onClick = onDismiss,
                tint = Color.White,
                contentDescription = "Close viewer"
            )

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    current?.displayName ?: "",
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "${pagerState.currentPage + 1} of ${items.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.7f)
                )
            }

            current?.let { item ->
                if (item.kind == MediaKind.IMAGE && !MediaStoreRepository.isSvgItem(item)) {
                    NamedActionIconButton(
                        name = "Edit in editor",
                        icon = Icons.Filled.Edit,
                        onClick = { onEditPhoto(item.uri) },
                        tint = Color.White
                    )
                }
                if (item.kind == MediaKind.VIDEO) {
                    NamedActionIconButton(
                        name = "Edit video",
                        icon = Icons.Filled.Edit,
                        onClick = { onEditVideo(item.uri) },
                        tint = Color.White
                    )
                }
                NamedActionIconButton(
                    name = "Share",
                    icon = Icons.Filled.Share,
                    onClick = { shareMedia(context, item) },
                    tint = Color.White
                )
                NamedActionIconButton(
                    name = "Details",
                    icon = Icons.Filled.Info,
                    onClick = { showInfo = true },
                    tint = Color.White
                )
            }
        }

        // A one-shot message pill, used when an "open with" intent finds no
        // handler. Not a snackbar: it lives over the black stage, not the
        // editor's chrome.
        transientMessage?.let { message ->
            LaunchedEffect(message) {
                delay(2600)
                transientMessage = null
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 48.dp, start = 32.dp, end = 32.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xE6222228))
                    .padding(horizontal = 18.dp, vertical = 10.dp)
            ) {
                Text(message, color = Color.White, style = MaterialTheme.typography.bodySmall)
            }
        }

        if (showInfo && current != null) {
            MediaInfoDialog(item = current, onClose = { showInfo = false })
        }
    }
}

// ---------------------------------------------------------------- photo page

/** Result of the full-image decode, so failure never looks like a spinner. */
private sealed interface PhotoLoadState {
    data object Loading : PhotoLoadState
    data object Failed : PhotoLoadState
    data class Ready(val bitmap: Bitmap) : PhotoLoadState
}

@Composable
private fun PhotoPage(
    item: MediaItem,
    onPageChange: (Int) -> Unit,
    onOpenWith: () -> Unit
) {
    val context = LocalContext.current
    // Loading and failure are different states on purpose: a file the
    // platform cannot decode used to leave the spinner up forever, which is
    // indistinguishable from "the app froze".
    val gifDrawable by produceState<android.graphics.drawable.Drawable?>(
        initialValue = null, item.uri
    ) {
        value = withContext(Dispatchers.IO) {
            MediaStoreRepository.loadAnimatedGif(context, item)
        }
    }
    val state by produceState<PhotoLoadState>(PhotoLoadState.Loading, item.uri) {
        if (MediaStoreRepository.isGifItem(item)) return@produceState
        value = runCatching { MediaStoreRepository.loadFullImage(context, item) }
            .fold(
                onSuccess = { bmp -> if (bmp != null) PhotoLoadState.Ready(bmp) else PhotoLoadState.Failed },
                onFailure = { PhotoLoadState.Failed }
            )
    }

    var scale by remember(item.id) { mutableStateOf(1f) }
    var offset by remember(item.id) { mutableStateOf(Offset.Zero) }

    if (state is PhotoLoadState.Failed && gifDrawable == null) {
        PlaybackFailure(
            message = "This image could not be opened.",
            onOpenWith = onOpenWith
        )
        return
    }

    // The bitmap's fitted rectangle, not the whole cell: pinching in the
    // letterboxed black area must not drive the zoom.
    val density = LocalDensity.current
    val bmp = (state as? PhotoLoadState.Ready)?.bitmap
    val imageAspect = if (bmp != null && bmp.height > 0) {
        bmp.width.toFloat() / bmp.height
    } else {
        val d = gifDrawable
        if (d != null && d.intrinsicHeight > 0) {
            d.intrinsicWidth.toFloat() / d.intrinsicHeight
        } else 1f
    }
    var cellSize by remember(item.id) { mutableStateOf(androidx.compose.ui.geometry.Size.Zero) }
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { cellSize = androidx.compose.ui.geometry.Size(
                it.size.width.toFloat(), it.size.height.toFloat()
            ) }
            .photoGestures(
                currentScale = { scale },
                currentOffset = { offset },
                imageRect = {
                    val w = cellSize.width.coerceAtLeast(1f)
                    val h = cellSize.height.coerceAtLeast(1f)
                    val fittedW = if (imageAspect > w / h) w else h * imageAspect
                    val fittedH = if (imageAspect > w / h) w / imageAspect else h
                    Rect(
                        (w - fittedW) / 2f,
                        (h - fittedH) / 2f,
                        (w + fittedW) / 2f,
                        (h + fittedH) / 2f,
                    )
                },
                onTransform = { newScale, newOffset ->
                    scale = newScale
                    offset = newOffset
                },
                onPageChange = onPageChange,
            ),
    ) {
        val cellW = with(density) { maxWidth.toPx() }
        val cellH = with(density) { maxHeight.toPx() }
        val fittedW = if (imageAspect > cellW / cellH) cellW else cellH * imageAspect
        val fittedH = if (imageAspect > cellW / cellH) cellW / imageAspect else cellH
        val pictureRect = Rect(
            (cellW - fittedW) / 2f,
            (cellH - fittedH) / 2f,
            (cellW + fittedW) / 2f,
            (cellH + fittedH) / 2f,
        )
        // Draw inside the picture's own rectangle, clipped, so zoom never
        // reaches the black letterbox around it.
        Box(
            modifier = Modifier
                .offset(
                    x = with(density) { pictureRect.left.toDp() },
                    y = with(density) { pictureRect.top.toDp() },
                )
                .size(
                    with(density) { fittedW.toDp() },
                    with(density) { fittedH.toDp() },
                ),
        ) {
            val transform = Modifier.graphicsLayer {
                transformOrigin = TransformOrigin(0f, 0f)
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            }
            val gif = gifDrawable
            if (gif != null) {
                AndroidView(
                    factory = { ctx ->
                        android.widget.ImageView(ctx).apply {
                            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                            setImageDrawable(gif)
                        }
                    },
                    modifier = transform.fillMaxSize(),
                )
            } else {
                val bitmap = (state as? PhotoLoadState.Ready)?.bitmap
                if (bitmap == null) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                } else {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = item.displayName,
                        contentScale = ContentScale.FillBounds,
                        modifier = transform.fillMaxSize(),
                    )
                }
            }
        }
    }
}

/**
 * All photo gestures in one detector. Single-finger drags are owned here so
 * the pager can never steal a pinch mid-gesture: at 1x they move between
 * photos, while zoomed they pan the picture (and advance at its edges).
 */
private fun Modifier.photoGestures(
    currentScale: () -> Float,
    currentOffset: () -> Offset,
    /** The real, non-letterboxed picture rectangle inside the pager cell. */
    imageRect: () -> Rect,
    onTransform: (Float, Offset) -> Unit,
    onPageChange: (Int) -> Unit,
): Modifier =
    pointerInput(Unit) {
        awaitEachGesture {
            val first = awaitFirstDown(requireUnconsumed = false)
            var pinching = false
            var prevDistance = 1f
            var prevScale = 1f
            var prevOffset = Offset.Zero
            var prevCentre = Offset.Zero
            var lastSingle = first.position
            var justEndedPinch = false
            var edgeDrag = 0f
            var edgeReported = false
            val dragStart = first.position
            var dragEnd = first.position
            var singleConsumed = false

            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val down = event.changes.filter { it.pressed }
                when {
                    down.size >= 2 -> {
                        pinching = true
                        val a = down[0].position
                        val b = down[1].position
                        val distance = (a - b).getDistance().coerceAtLeast(1f)
                        val centre = (a + b) / 2f
                        if (prevDistance == 1f) {
                            prevDistance = distance
                            prevScale = currentScale().coerceAtLeast(0.01f)
                            prevOffset = currentOffset()
                            prevCentre = centre
                        }
                        val scale = (prevScale * distance / prevDistance).coerceIn(1f, 6f)
                        val rect = imageRect()
                        // Work in the picture's own coordinates, not the
                        // letterboxed cell, and keep the focal point on the
                        // pixels the user actually touched.
                        val focalX = ((prevCentre.x - rect.left - prevOffset.x) / prevScale)
                            .coerceIn(0f, rect.width)
                        val focalY = ((prevCentre.y - rect.top - prevOffset.y) / prevScale)
                            .coerceIn(0f, rect.height)
                        val wanted = if (scale > 1f) {
                            Offset(
                                centre.x - rect.left - focalX * scale,
                                centre.y - rect.top - focalY * scale,
                            )
                        } else Offset.Zero
                        val applied = wanted
                        onTransform(scale, applied)
                        prevDistance = distance
                        prevScale = scale
                        prevOffset = applied
                        prevCentre = centre
                        down.forEach { it.consume() }
                        justEndedPinch = true
                    }

                    down.size == 1 -> {
                        val change = down[0]
                        dragEnd = change.position
                        if (justEndedPinch) {
                            // One finger lifted: continue panning from that
                            // finger, not from the old two-finger midpoint.
                            lastSingle = change.position
                            justEndedPinch = false
                            change.consume()
                        } else if (currentScale() > 1.01f) {
                            // Pan freely while zoomed; there are no corner
                            // limits now that the pinch handoff is exact.
                            val delta = change.position - lastSingle
                            lastSingle = change.position
                            val scale = currentScale()
                            val rect = imageRect()
                            val wanted = Offset(
                                currentOffset().x + delta.x,
                                currentOffset().y + delta.y,
                            )
                            val clamped = kotlin.math.abs(wanted.x) > rect.width * (scale - 1f)
                            if (clamped && kotlin.math.abs(delta.x) > 0.5f) edgeDrag += delta.x
                            else if (!clamped) edgeDrag = 0f
                            onTransform(scale, wanted)
                            change.consume()
                            singleConsumed = true
                            if (!edgeReported && kotlin.math.abs(edgeDrag) > 80f) {
                                edgeReported = true
                                onPageChange(if (edgeDrag > 0) -1 else 1)
                                break
                            }
                        } else {
                            // At 1x the drag is a page swipe; track it here.
                            lastSingle = change.position
                        }
                    }

                    down.isEmpty() -> break
                }
            }

            if (!pinching && !singleConsumed &&
                kotlin.math.abs(dragEnd.x - dragStart.x) > 80f
            ) {
                onPageChange(if (dragEnd.x < dragStart.x) 1 else -1)
            }
        }
    }

// ---------------------------------------------------------------- video page

@Composable
private fun VideoPage(
    item: MediaItem,
    isCurrent: Boolean,
    onOpenWith: () -> Unit
) {
    val context = LocalContext.current
    var videoView by remember(item.id) { mutableStateOf<VideoView?>(null) }
    var prepared by remember(item.id) { mutableStateOf(false) }
    var failed by remember(item.id) { mutableStateOf(false) }
    var isPlaying by remember(item.id) { mutableStateOf(false) }
    var position by remember(item.id) { mutableStateOf(0L) }
    var duration by remember(item.id) { mutableStateOf(0L) }
    var aspect by remember(item.id) { mutableStateOf(16f / 9f) }
    var scrubbing by remember(item.id) { mutableStateOf(false) }
    var videoRotation by remember(item.id) { mutableStateOf(0) }
    var mediaPlayer by remember(item.id) { mutableStateOf<MediaPlayer?>(null) }
    var lastScrubTime by remember(item.id) { mutableStateOf(0L) }

    // SEEK_CLOSEST decodes to the requested frame instead of snapping to the
    // two or three keyframes a short clip has. The editor already uses this.
    fun seekPrecise(targetMs: Long) {
        val mp = mediaPlayer ?: return
        val ms = targetMs.coerceAtLeast(0L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { mp.seekTo(ms, MediaPlayer.SEEK_CLOSEST) }
        } else {
            @Suppress("DEPRECATION")
            runCatching { mp.seekTo(ms.toInt()) }
        }
    }

    var seekSettleUntil by remember(item.id) { mutableStateOf(0L) }
    var seekTarget by remember(item.id) { mutableStateOf<Long?>(null) }

    // Poll position only while playing; a sleeping Compose screen should not
    // burn frames reading a player it is not watching.
    LaunchedEffect(isPlaying, videoView) {
        while (isPlaying) {
            videoView?.let { view ->
                if (!scrubbing && System.currentTimeMillis() >= seekSettleUntil) {
                    val actual = view.currentPosition.toLong()
                    val target = seekTarget
                    if (target == null || kotlin.math.abs(actual - target) <= 400L) {
                        position = actual
                        seekTarget = null
                    }
                }
            }
            delay(200)
        }
    }

    // Swiping the pager away pauses: audio bleeding out of an invisible video
    // is the classic viewer bug.
    LaunchedEffect(isCurrent) {
        if (!isCurrent) {
            videoView?.pause()
            isPlaying = false
        }
    }

    DisposableEffect(item.id) {
        onDispose {
            videoView?.stopPlayback()
            videoView = null
        }
    }

    if (failed) {
        PlaybackFailure(
            message = "This video could not be played.",
            onOpenWith = onOpenWith
        )
        return
    }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // Fit the frame to the *actual* pager cell, not the screen width.
        // Using displayMetrics here is what squeezed tall videos and only
        // corrected itself after the activity was recreated.
        BoxWithConstraints(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val fittedW: androidx.compose.ui.unit.Dp
            val fittedH: androidx.compose.ui.unit.Dp
            if (maxWidth / maxHeight > aspect) {
                fittedH = maxHeight
                fittedW = maxHeight * aspect
            } else {
                fittedW = maxWidth
                fittedH = maxWidth / aspect
            }
            val density = LocalDensity.current
            val fittedWpx = with(density) { fittedW.roundToPx() }
            val fittedHpx = with(density) { fittedH.roundToPx() }
            AndroidView(
                factory = { ctx ->
                    VideoView(ctx).apply {
                        setVideoURI(item.uri)
                        setOnPreparedListener { mp ->
                            prepared = true
                            mediaPlayer = mp
                            duration = mp.duration.toLong()
                            mp.isLooping = false
                            // Never stretch the picture to fill our box.
                            mp.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                        // Opening a video is a request to watch it: start
                        // immediately rather than waiting for a tap.
                        mp.start()
                        isPlaying = true
                        val videoW = mp.videoWidth
                        val videoH = mp.videoHeight
                        if (videoW > 0 && videoH > 0) {
                            // MediaPlayer reports the *encoded* dimensions.
                            // A portrait video shot with a rotation flag is
                            // encoded landscape, so without this the frame is
                            // fitted into a wide box and looks squeezed.
                            val rotation = runCatching {
                                val retriever = MediaMetadataRetriever()
                                try {
                                    retriever.setDataSource(context, item.uri)
                                    retriever.extractMetadata(
                                        MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
                                    )?.toIntOrNull() ?: 0
                                } finally {
                                    retriever.release()
                                }
                            }.getOrDefault(0)
                            videoRotation = rotation
                            aspect = if (rotation == 90 || rotation == 270) {
                                videoH.toFloat() / videoW.toFloat()
                            } else {
                                videoW.toFloat() / videoH.toFloat()
                            }
                        }
                    }
                    setOnCompletionListener {
                        isPlaying = false
                        position = duration
                    }
                    setOnErrorListener { _, _, _ ->
                        failed = true
                        true
                    }
                    videoView = this
                }
                },
                update = { view ->
                    view.layoutParams = ViewGroup.LayoutParams(fittedWpx, fittedHpx)
                    view.requestLayout()
                },
                modifier = Modifier.width(fittedW).height(fittedH)
            )

        }

        // Tap the frame toggles playback; the controls stay out of the way
        // otherwise.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable {
                    val view = videoView ?: return@clickable
                    if (view.isPlaying) {
                        view.pause()
                        isPlaying = false
                    } else {
                        // Tapping again after the video finished replays from
                        // the start instead of sitting at the last frame.
                        if (duration > 0 && position >= duration - 500) {
                            view.seekTo(0)
                            position = 0
                        }
                        view.start()
                        isPlaying = true
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            if (!prepared) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            } else if (!isPlaying) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.PlayArrow,
                        contentDescription = "Play",
                        tint = Color.White,
                        modifier = Modifier.size(40.dp)
                    )
                }
            }
        }

        if (prepared) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color.Black.copy(alpha = 0.7f))
                        )
                    )
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Text(
                    formatDuration(position),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White
                )
                StrictSeekBar(
                    positionMs = position,
                    durationMs = duration,
                    onSeek = { target ->
                        seekPrecise(target)
                        position = target
                        seekTarget = target
                        seekSettleUntil = System.currentTimeMillis() + 200
                        scrubbing = false
                    },
                    onScrub = { target ->
                        scrubbing = true
                        val now = System.currentTimeMillis()
                        if (now - lastScrubTime >= 60L) {
                            lastScrubTime = now
                            seekPrecise(target)
                            position = target
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 8.dp)
                )
                Text(
                    formatDuration(duration),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.8f)
                )
            }
        }
    }
}

/**
 * Seek bar that lands exactly where the finger was released. Material's Slider
 * insets the thumb and can fire its finished callback after the position poller
 * has already written the old time back, so the thumb drifted away from the
 * release point. Here the fraction is taken straight from the pointer position
 * and the poller is suppressed while the player applies the seek.
 */
@Composable
private fun StrictSeekBar(
    positionMs: Long,
    durationMs: Long,
    onSeek: (Long) -> Unit,
    onScrub: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val duration = durationMs.coerceAtLeast(1L)
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var lastCommit by remember { mutableStateOf(0L) }
    val fraction = if (dragging) {
        dragFraction
    } else {
        (positionMs.toFloat() / duration).coerceIn(0f, 1f)
    }

    fun commit(value: Float) {
        val target = (value * duration).toLong().coerceIn(0L, duration)
        // A tap and the end of a tiny drag can both fire; commit once.
        val now = System.currentTimeMillis()
        if (now - lastCommit < 150L) return
        lastCommit = now
        onSeek(target)
    }

    Box(
        modifier = modifier
            .height(30.dp)
            // One gesture detector handles both taps and drags. Two separate
            // pointerInput modifiers cannot work here: the first consumes the
            // down event, so the drag detector never starts and no frames are
            // shown while moving the playhead.
            .pointerInput(duration) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var value = (down.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    dragging = true
                    dragFraction = value
                    onScrub((value * duration).toLong().coerceIn(0L, duration))
                    while (true) {
                        // awaitPointerEvent is a member of AwaitPointerEventScope.
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        value = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        dragFraction = value
                        onScrub((value * duration).toLong().coerceIn(0L, duration))
                        change.consume()
                        if (!change.pressed) break
                    }
                    dragging = false
                    commit(value)
                }
            },
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Color.White.copy(alpha = 0.3f))
        )
        Box(
            Modifier
                .fillMaxWidth(fraction)
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.primary)
        )
        Box(Modifier.fillMaxWidth(fraction)) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(Color.White)
            )
        }
    }
}

// ---------------------------------------------------------------- audio page

/** Fallback page for document/APK items that reach the media viewer. */
@Composable
private fun DocumentPage(item: MediaItem, onOpenWith: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            Icons.AutoMirrored.Filled.InsertDriveFile,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(72.dp)
        )
        Spacer(Modifier.height(16.dp))
        Text(item.displayName, color = Color.White, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        OutlinedButton(onClick = onOpenWith) { Text("Open with another app") }
    }
}

@Composable
private fun AudioPage(
    item: MediaItem,
    isCurrent: Boolean,
    onOpenWith: () -> Unit
) {
    val context = LocalContext.current
    var player by remember(item.id) { mutableStateOf<MediaPlayer?>(null) }
    var prepared by remember(item.id) { mutableStateOf(false) }
    var failed by remember(item.id) { mutableStateOf(false) }
    var isPlaying by remember(item.id) { mutableStateOf(false) }
    var position by remember(item.id) { mutableStateOf(0L) }
    var duration by remember(item.id) { mutableStateOf(0L) }
    var seekSettleUntil by remember(item.id) { mutableStateOf(0L) }
    var seekTarget by remember(item.id) { mutableStateOf<Long?>(null) }

    val art by produceState<Bitmap?>(initialValue = null, item.id) {
        value = MediaStoreRepository.loadThumbnail(context, item, 512)
    }

    // One MediaPlayer per audio page, released the moment the page goes away.
    DisposableEffect(item.id) {
        val mp = runCatching {
            MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                setDataSource(context, item.uri)
                setOnPreparedListener { preparedMp ->
                    prepared = true
                    duration = preparedMp.duration.toLong().coerceAtLeast(0)
                    preparedMp.start()
                    isPlaying = true
                }
                setOnCompletionListener {
                    isPlaying = false
                    position = duration
                }
                setOnErrorListener { _, _, _ ->
                    failed = true
                    true
                }
                prepareAsync()
            }
        }.getOrElse {
            Log.w("MediaViewer", "Could not open audio: ${it.message}")
            null
        }
        if (mp == null) failed = true
        player = mp
        onDispose {
            mp?.runCatching { stop() }
            mp?.release()
            player = null
        }
    }

    LaunchedEffect(isPlaying, player) {
        while (isPlaying) {
            player?.let { mp ->
                if (System.currentTimeMillis() >= seekSettleUntil) {
                    val actual = runCatching { mp.currentPosition.toLong() }.getOrDefault(position)
                    val target = seekTarget
                    if (target == null || kotlin.math.abs(actual - target) <= 400L) {
                        position = actual
                        seekTarget = null
                    }
                }
            }
            delay(400)
        }
    }

    LaunchedEffect(isCurrent) {
        if (!isCurrent) {
            player?.pause()
            isPlaying = false
        }
    }

    if (failed) {
        PlaybackFailure(
            message = "This audio could not be played.",
            onOpenWith = onOpenWith
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        val artBitmap = art
        Box(
            modifier = Modifier
                .size(220.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(Color(0xFF1E1E26)),
            contentAlignment = Alignment.Center
        ) {
            if (artBitmap != null) {
                Image(
                    bitmap = artBitmap.asImageBitmap(),
                    contentDescription = item.album ?: item.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(28.dp))
                )
            } else {
                Icon(
                    Icons.Filled.MusicNote,
                    contentDescription = null,
                    tint = Color(0xFFB4B4C0),
                    modifier = Modifier.size(72.dp)
                )
            }
        }

        Spacer(Modifier.height(28.dp))

        Text(
            item.displayName,
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        val subtitle = listOfNotNull(
            item.artist?.takeIf { it.isNotBlank() && !it.equals("<unknown>", ignoreCase = true) },
            item.album?.takeIf { it.isNotBlank() && !it.equals("<unknown>", ignoreCase = true) }
        ).joinToString(" Ã‚Â· ")
        if (subtitle.isNotBlank()) {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.6f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(Modifier.height(20.dp))

        StrictSeekBar(
            positionMs = position,
            durationMs = duration,
            onSeek = { target ->
                player?.seekTo(target.toInt())
                position = target
                seekTarget = target
                seekSettleUntil = System.currentTimeMillis() + 300
            },
            onScrub = { },
            modifier = Modifier.fillMaxWidth()
        )
        Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                formatDuration(position),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.7f)
            )
            Spacer(Modifier.weight(1f))
            Text(
                formatDuration(duration),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.7f)
            )
        }

        Spacer(Modifier.height(12.dp))

        if (!prepared && !failed) {
            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        } else {
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
                    .clickable {
                        val mp = player ?: return@clickable
                        if (isPlaying) {
                            mp.pause()
                            isPlaying = false
                        } else {
                            // Replay from the start once finished.
                            if (duration > 0 && position >= duration - 500) {
                                mp.seekTo(0)
                                position = 0
                            }
                            mp.start()
                            isPlaying = true
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (isPlaying) {
                        Icons.Filled.Pause
                    } else {
                        Icons.Filled.PlayArrow
                    },
                    contentDescription = if (isPlaying) "Pause" else "Play",
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(36.dp)
                )
            }
        }
    }
}

// ------------------------------------------------------------- shared bits

@Composable
private fun PlaybackFailure(message: String, onOpenWith: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            Icons.Filled.ErrorOutline,
            contentDescription = null,
            tint = Color.White.copy(alpha = 0.7f),
            modifier = Modifier.size(48.dp)
        )
        Spacer(Modifier.height(12.dp))
        Text(message, color = Color.White, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = onOpenWith) {
            Text("Try another app")
        }
    }
}

@Composable
private fun MediaInfoDialog(item: MediaItem, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(item.displayName, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                InfoRow("Type", item.mimeType)
                InfoRow("Size", formatSize(item.sizeBytes))
                InfoRow("Added", formatDate(item.dateAdded))
                if (item.bucket != null) InfoRow("Folder", item.bucket)
                if (item.width != null && item.height != null) {
                    InfoRow("Dimensions", "${item.width} Ãƒâ€” ${item.height}")
                }
                item.durationMs?.let { InfoRow("Duration", formatDuration(it)) }
                if (item.kind == MediaKind.AUDIO) {
                    item.artist?.takeIf { it.isNotBlank() }?.let { InfoRow("Artist", it) }
                    item.album?.takeIf { it.isNotBlank() }?.let { InfoRow("Album", it) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onClose) { Text("Close") }
        }
    )
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(92.dp)
        )
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
    }
}

/** Hands a media file to whatever app can open it; null on success, a message on failure. */
private fun openWith(context: Context, item: MediaItem): String? {
    val view = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(item.uri, item.mimeType)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        clipData = ClipData.newUri(context.contentResolver, "media", item.uri)
    }
    return runCatching {
        context.startActivity(Intent.createChooser(view, "Open with"))
        null
    }.getOrDefault("No app on this device can open that file.")
}

private fun shareMedia(context: Context, item: MediaItem) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = item.mimeType
        putExtra(Intent.EXTRA_STREAM, item.uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        clipData = ClipData.newUri(context.contentResolver, "media", item.uri)
    }
    runCatching {
        context.startActivity(Intent.createChooser(send, "Share"))
    }
}
