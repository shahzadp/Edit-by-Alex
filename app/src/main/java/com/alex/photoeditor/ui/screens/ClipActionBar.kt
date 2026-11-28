package com.alex.photoeditor.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alex.photoeditor.ui.capcraft.CapPalette
import com.alex.photoeditor.ui.capcraft.CapType

/** One tool in the selected-clip bar. "ready" false marks work still to come. */
data class ClipAction(
    val label: String,
    val icon: ImageVector,
    val onClick: () -> Unit,
    val ready: Boolean = true,
    val danger: Boolean = false,
    /** Draws a 1dp divider in CapCraft's dock, between tool groups. */
    val divider: Boolean = false,
)

/**
 * The selected-clip tool dock, laid out like CapCraft's Dock.kt: a 70dp
 * raised bar on Palette.DockSelected, a back button that deselects, and 60dp
 * tool items with 23dp icons and 10sp two-line labels. The timeline above
 * it is ours and untouched.
 */
@Composable
fun ClipActionBar(
    title: String,
    actions: List<ClipAction>,
    hint: String?,
    onDone: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().background(CapPalette.DockSelected)) {
        Row(
            Modifier.fillMaxWidth().height(70.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // CapCraft's back button on a selected clip clears the selection.
            Box(
                Modifier
                    .padding(start = 10.dp, end = 2.dp)
                    .size(32.dp, 58.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(CapPalette.DockBack)
                    .clickable(onClick = onDone),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = CapPalette.DockText,
                    modifier = Modifier.size(22.dp),
                )
            }
            LazyRow(
                Modifier.weight(1f).fillMaxHeight(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(actions.size, key = { it }) { index ->
                    CapToolItem(actions[index])
                }
            }
        }
        if (hint != null) {
            Text(
                hint,
                style = CapType.Tiny.copy(color = CapPalette.TextSecondary),
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun CapToolItem(action: ClipAction) {
    if (action.divider) {
        Box(
            Modifier
                .padding(horizontal = 6.dp)
                .size(1.dp, 22.dp)
                .background(CapPalette.DockBack),
        )
        return
    }
    Column(
        Modifier
            .width(60.dp)
            .fillMaxHeight()
            .clickable(enabled = true, onClick = action.onClick)
            .padding(top = 13.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val tint = when {
            action.danger -> CapPalette.Danger
            !action.ready -> CapPalette.Disabled
            else -> CapPalette.DockText
        }
        Icon(
            action.icon,
            contentDescription = action.label,
            tint = tint,
            modifier = Modifier.size(23.dp),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            action.label,
            style = CapType.DockLabel.copy(color = tint, textAlign = TextAlign.Center),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
    }
}
