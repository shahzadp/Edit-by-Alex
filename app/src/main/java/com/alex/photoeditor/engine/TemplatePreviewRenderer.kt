package com.alex.photoeditor.engine

import android.content.Context
import android.graphics.Bitmap
import com.alex.photoeditor.core.VideoDraft
import com.alex.photoeditor.core.templates.TemplateSpec
import io.github.artcraftandroid.capcraft.core.MobileSession
import io.github.artcraftandroid.capcraft.core.Motion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/**
 * Renders a template onto the bundled sample video.
 *
 * Grid thumbnails are a single engine frame; the detail tab plays engine
 * frames in a loop. Both are the composited timeline, so they actually show
 * the template instead of the untouched sample clip.
 */
object TemplatePreviewRenderer {
    private val json = Json { ignoreUnknownKeys = true }
    private val sessions = ConcurrentHashMap<String, MobileSession>()
    private var sample: java.io.File? = null

    @Synchronized
    fun sampleFile(context: Context): java.io.File {
        sample?.let { return it }
        val file = java.io.File(context.cacheDir, "template_preview_small.mp4")
        if (!file.exists()) {
            context.assets.open("templates/template_preview_small.mp4").use { input ->
                java.io.FileOutputStream(file).use { output -> input.copyTo(output) }
            }
        }
        sample = file
        return file
    }

    suspend fun frame(
        context: Context,
        template: TemplateSpec,
        timeUs: Long,
        width: Int,
        height: Int,
    ): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val session = sessions[template.id] ?: run {
                val draftJson = TemplateBuilder.build(
                    context,
                    template,
                    template.materials.filter { it.placeholder }
                        .associate { it.id to sampleFile(context).absolutePath },
                )
                val project = json.decodeFromString<VideoDraft>(draftJson).engineProjectPath
                    ?: return@runCatching null
                val opened = MobileSession.open(project)
                sessions[template.id] = opened
                opened
            }
            val picture = session.frame(timeUs, width.toUInt(), height.toUInt(), Motion.PLAYING)
            val w = picture.width.toInt()
            val h = picture.height.toInt()
            val pixels = IntArray(w * h)
            var i = 0
            var p = 0
            while (i < pixels.size) {
                val r = picture.rgba[p].toInt() and 0xff
                val g = picture.rgba[p + 1].toInt() and 0xff
                val b = picture.rgba[p + 2].toInt() and 0xff
                val a = picture.rgba[p + 3].toInt() and 0xff
                pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
                i++
                p += 4
            }
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                it.setPixels(pixels, 0, w, 0, 0, w, h)
            }
        }.getOrNull()
    }
}
