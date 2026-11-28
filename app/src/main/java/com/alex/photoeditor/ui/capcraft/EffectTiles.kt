package com.alex.photoeditor.ui.capcraft

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.alex.photoeditor.engine.EngineRenderer
import io.github.artcraftandroid.capcraft.core.MobileSession
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * CapCraft's picker tile cache, copied from ui/editor/panels/Pickers.kt.
 * Two threads render tiles, a 32 MB cache keeps them across panel openings,
 * and a miss shows a colour derived from the id instead of a blank square.
 */
object EffectTiles {
    val dispatcher = Executors.newFixedThreadPool(2).asCoroutineDispatcher()

    private val cache = object : LruCache<String, Bitmap>(32 shl 20) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    @Synchronized
    fun get(key: String): Bitmap? = cache.get(key)

    @Synchronized
    fun put(key: String, bitmap: Bitmap) {
        cache.put(key, bitmap)
    }

    /** CapCraft's deterministic tile colour. */
    fun brush(id: String): Brush {
        val h = id.hashCode() and 0xffffff
        val hue = (h % 360).toFloat()
        return Brush.linearGradient(
            listOf(
                Color.hsv(hue, 0.45f, 0.55f),
                Color.hsv((hue + 40) % 360, 0.55f, 0.3f),
            ),
        )
    }
}

/** The placeholder CapCraft draws while a tile is being rendered. */
@Composable
fun CapTilePlaceholder(id: String) {
    Box(Modifier.fillMaxSize().background(EffectTiles.brush(id)))
}

/**
 * One tile: the frame at the playhead with [id] over it. Each grid slot
 * fetches independently, so no tile waits for the rest of the shelf.
 */
@Composable
fun rememberEffectPreview(
    session: MobileSession?,
    id: String,
    atUs: Long,
    width: Int,
    height: Int,
): Bitmap? {
    val key = "$id|$atUs|${width}x$height"
    val picture = remember(id) { mutableStateOf(EffectTiles.get(key)) }
    LaunchedEffect(key, session) {
        EffectTiles.get(key)?.let { picture.value = it; return@LaunchedEffect }
        if (session == null) return@LaunchedEffect
        val found = withContext(EffectTiles.dispatcher) {
            runCatching { EngineRenderer.thumbnail(session, id, atUs, width, height) }.getOrNull()
        }
        if (found != null) {
            EffectTiles.put(key, found)
            picture.value = found
        }
    }
    return picture.value
}

/** Draws a rendered tile with CapCraft's crop-to-fill. */
@Composable
fun CapTileImage(bitmap: Bitmap, label: String) {
    Image(
        bitmap.asImageBitmap(),
        contentDescription = label,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
    )
}
