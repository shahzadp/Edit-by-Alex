package com.alex.photoeditor.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** One tool in the selected-clip bar. "ready" false marks work still to come. */
data class ClipAction(
    val label: String,
    val icon: ImageVector,
    val onClick: () -> Unit,
    val ready: Boolean = true,
    val danger: Boolean = false
)

/**
 * The per-clip toolbar shown after tapping a clip. It mirrors LibreCuts'
 * video and audio editing toolbars; tools that need an encode pass are shown
 * greyed out until that pipeline lands, instead of silently doing nothing.
 */
@Composable
fun ClipActionBar(
    title: String,
    actions: List<ClipAction>,
    hint: String?,
    onDone: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onDone, modifier = Modifier.height(28.dp)) {
                Text("Done", style = MaterialTheme.typography.labelSmall)
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            actions.forEach { action ->
                val tint = when {
                    action.danger -> MaterialTheme.colorScheme.error
                    !action.ready -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                    else -> MaterialTheme.colorScheme.primary
                }
                Column(
                    modifier = Modifier
                        .width(62.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { action.onClick() }
                        .padding(vertical = 4.dp, horizontal = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        action.icon,
                        contentDescription = action.label,
                        tint = tint,
                        modifier = Modifier.size(22.dp)
                    )
                    Text(
                        action.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = tint,
                        textAlign = TextAlign.Center,
                        maxLines = 2
                    )
                }
            }
        }
        if (hint != null) {
            Text(
                hint,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
            )
        }
    }
}
