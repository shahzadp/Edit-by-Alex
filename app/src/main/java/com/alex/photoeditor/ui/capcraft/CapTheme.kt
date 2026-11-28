package com.alex.photoeditor.ui.capcraft

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * CapCraft's palette, copied from its ui/Theme.kt. A black editor with one
 * cyan accent. Kept separate from the app's own theme so the editor can be
 * restyled without changing the gallery and other screens.
 */
object CapPalette {
    val Black = Color(0xFF000000)
    val Chrome = Color(0xFF0D0D0D)
    val Panel = Color(0xFF1A1A1A)
    val Card = Color(0xFF242424)
    val CardPressed = Color(0xFF2E2E2E)
    val Divider = Color(0xFF2A2A2A)
    val Accent = Color(0xFF00CAE0)
    val OnAccent = Color(0xFF1E2129)
    val EditorTop = Color(0xFF141414)
    val Timeline = Color(0xFF1C1C1C)
    val DockSelected = Color(0xFF262626)
    val DockBack = Color(0xFF3C3C3C)
    val DockText = Color(0xFFD4D4D4)
    val Chip = Color(0xFF292A2C)
    val HintRow = Color(0xFF262626)
    val HintIcon = Color(0xFF6B6B70)
    val Text = Color(0xFFFFFFFF)
    val TextSecondary = Color(0xFFA3A3A3)
    val TextTertiary = Color(0xFF6B6B6B)
    val Disabled = Color(0xFF4D4D4D)
    val TextClip = Color(0xFFE67300)
    val CaptionClip = Color(0xFFDA9208)
    val EffectClip = Color(0xFF7E61EE)
    val FilterClip = Color(0xFFE36BBF)
    val StickerClip = Color(0xFFDCB108)
    val AudioClip = Color(0xFF2A5256)
    val Beat = Color(0xFFFFD60A)
    val AudioWave = Color(0xFF00B2C2)
    val OverlayClip = Color(0xFF2B2B2B)
    val Danger = Color(0xFFFF4D4F)
}

object CapType {
    val Title = TextStyle(color = CapPalette.Text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    val Body = TextStyle(color = CapPalette.Text, fontSize = 14.sp)
    val BodyStrong = TextStyle(color = CapPalette.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    val Small = TextStyle(color = CapPalette.TextSecondary, fontSize = 12.sp)
    val Tiny = TextStyle(color = CapPalette.TextSecondary, fontSize = 10.sp)
    val DockLabel = TextStyle(color = CapPalette.Text, fontSize = 10.sp)
}
