package com.alex.photoeditor.ui.capcraft

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * CapCraft's panel widgets, copied from ui/editor/panels/PanelHost.kt.
 * Only the viewmodel-specific bits were removed; the drawing, timing and
 * interaction are theirs.
 */

@Composable
fun CapPanelFrame(
    title: String,
    height: Dp = 230.dp,
    onDone: () -> Unit,
    header: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val bar: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().height(50.dp).padding(horizontal = if (header != null) 0.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (header != null) {
                Box(Modifier.weight(1f)) { header() }
            } else {
                Box(Modifier.weight(1f)) {
                    Text(title, style = CapType.BodyStrong.copy(fontSize = 16.sp, color = CapPalette.DockText))
                }
            }
            Box(
                Modifier.then(if (header != null) Modifier.padding(end = 12.dp) else Modifier.weight(1f)),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Box(
                    Modifier.size(44.dp).clickable(onClick = onDone),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Check,
                        contentDescription = "Done",
                        tint = CapPalette.DockText,
                        modifier = Modifier.size(26.dp),
                    )
                }
            }
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))
            .background(CapPalette.DockSelected)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
    ) {
        Column(Modifier.fillMaxWidth().height(height - 50.5.dp)) { content() }
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(Color(0xFF3C3C3C)))
        bar()
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun CapSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    label: ((Float) -> String)?,
    onChange: (Float) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    track: Brush? = null,
    filled: Boolean = true,
) {
    val span = (range.endInclusive - range.start).takeIf { it > 0f } ?: 1f
    val fraction = ((value - range.start) / span).coerceIn(0f, 1f)
    val centred = range.start < 0f && range.endInclusive > 0f
    val zero = if (centred) -range.start / span else 0f
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val dragged by touch.collectIsDraggedAsState()
    val held = pressed || dragged
    val shown by animateFloatAsState(
        if (held) 1f else 0f,
        if (held) tween(80) else tween(400, delayMillis = 700),
        label = "slider-value",
    )
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val thumb = 18.dp
        val travel = maxWidth - thumb
        Column(Modifier.fillMaxWidth()) {
            if (label != null) {
                Box(Modifier.fillMaxWidth().height(20.dp)) {
                    Text(
                        label(value),
                        style = CapType.Small.copy(
                            color = CapPalette.Text,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        modifier = Modifier
                            .padding(start = (travel * fraction + thumb / 2 - 16.dp).coerceAtLeast(0.dp))
                            .width(32.dp)
                            .graphicsLayer { alpha = shown },
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            Slider(
                value = value,
                onValueChange = onChange,
                onValueChangeFinished = onDone,
                valueRange = range,
                interactionSource = touch,
                modifier = Modifier.fillMaxWidth().height(32.dp),
                thumb = {
                    Box(
                        Modifier
                            .size(thumb)
                            .clip(CircleShape)
                            .background(if (filled) Color.White else CapPalette.DockSelected)
                            .border(2.dp, Color.White, CircleShape),
                    )
                },
                track = { _ ->
                    Canvas(Modifier.fillMaxWidth().height(2.dp)) {
                        val y = size.height / 2
                        if (track != null) {
                            drawLine(track, Offset(0f, y), Offset(size.width, y), 3.dp.toPx(), cap = StrokeCap.Round)
                            return@Canvas
                        }
                        drawLine(
                            Color(0xFF4A4A4A), Offset(0f, y), Offset(size.width, y),
                            size.height, cap = StrokeCap.Round,
                        )
                        drawLine(
                            CapPalette.Accent, Offset(size.width * zero, y), Offset(size.width * fraction, y),
                            size.height, cap = StrokeCap.Round,
                        )
                        if (centred) {
                            val x = size.width * zero
                            drawLine(CapPalette.Accent, Offset(x, y - 5.dp.toPx()), Offset(x, y + 5.dp.toPx()), 1.5.dp.toPx())
                        }
                    }
                },
            )
        }
    }
}

/** A shelf of choices four across, the way CapCraft lays out its libraries. */
@Composable
fun CapChoiceGrid(count: Int, modifier: Modifier = Modifier, item: @Composable (Int) -> Unit) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(4),
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
    ) {
        items(count) { item(it) }
    }
}

/** One square of a [CapChoiceGrid]: ringed white when chosen, name under it. */
@Composable
fun CapGridTile(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF333333))
                .then(if (selected) Modifier.border(2.dp, Color.White, RoundedCornerShape(8.dp)) else Modifier),
            contentAlignment = Alignment.Center,
            content = content,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            label,
            style = CapType.Small.copy(fontSize = 12.sp, color = if (selected) CapPalette.Text else CapPalette.TextSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A row of text tabs, the selected one white and underlined. */
@Composable
fun CapTabs(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp),
    ) {
        labels.forEachIndexed { i, label ->
            Column(
                Modifier.clickable { onSelect(i) }.padding(horizontal = 10.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    label,
                    style = CapType.Body.copy(
                        color = if (i == selected) CapPalette.Text else CapPalette.TextSecondary,
                        fontWeight = if (i == selected) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                )
                Spacer(Modifier.height(4.dp))
                Box(
                    Modifier.size(24.dp, 2.dp)
                        .background(if (i == selected) CapPalette.Accent else Color.Transparent),
                )
            }
        }
    }
}
