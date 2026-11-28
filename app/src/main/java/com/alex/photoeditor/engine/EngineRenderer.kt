package com.alex.photoeditor.engine

import android.content.Context
import android.graphics.Bitmap
import io.github.artcraftandroid.capcraft.core.MobileSession
import io.github.artcraftandroid.capcraft.core.Motion
import java.io.File

/**
 * The narrow bridge to CapCraft's native renderer.
 *
 * Everything else in the editor stays as it is: the timeline, its gestures,
 * drafts, audio mixdown and foreground export service. This class only
 * opens an engine session for one source clip and turns an engine frame
 * into a Bitmap the app can draw.
 *
 * Sessions are cached by the clip they describe, because opening a project
 * and seeking a file costs about two seconds on the first frame and only
 * tens of milliseconds afterwards.
 */
object EngineRenderer {
    private val sessions = HashMap<String, MobileSession>()
    private var ready = false

    /** Must be called once, before any session is opened. */
    fun init(context: Context) {
        if (ready) return
        io.github.artcraftandroid.capcraft.core.`init`(
            context.filesDir.absolutePath,
            context.cacheDir.absolutePath,
        )
        ready = true
    }

    data class FilterInfo(
        val id: String,
        val name: String,
        val kind: String,
        val category: String,
        /** Catalogue key of the parameter the intensity slider moves, if any. */
        val intensityKey: String?,
        val min: Float,
        val max: Float,
        val default: Float,
    )

    /** The engine's built-in looks, for the filter picker. */
    fun filters(): List<FilterInfo> {
        check(ready) { "EngineRenderer.init() was not called" }
        return (io.github.artcraftandroid.capcraft.core.packages("filter") +
            io.github.artcraftandroid.capcraft.core.packages("effect"))
            .map { info ->
                val param = info.params.firstOrNull { it.key == info.intensity }
                FilterInfo(
                    id = info.id,
                    name = info.name,
                    kind = info.kind,
                    category = info.category,
                    intensityKey = info.intensity.takeIf { it.isNotEmpty() && param != null },
                    min = (param?.min ?: 0.0).toFloat(),
                    max = (param?.max ?: 1.0).toFloat(),
                    default = (param?.default ?: 1.0).toFloat(),
                )
            }
            .distinctBy { it.id }
    }

    /**
     * A session holding exactly one clip: [sourcePath] trimmed to
     * [sourceStartUs]..[sourceStartUs + durationUs], with [effectId] laid
     * over it when set.
     */
    fun sessionFor(
        context: Context,
        key: String,
        sourcePath: String,
        sourceStartUs: Long,
        durationUs: Long,
        fps: Int,
        effectId: String?,
        intensityKey: String? = null,
        intensity: Float? = null,
    ): MobileSession {
        init(context)
        sessions[key]?.let { return it }

        val project = File(context.filesDir, "engine-projects/$key")
        project.mkdirs()
        val session = MobileSession.open(project.absolutePath)

        val media = session.`import`(sourcePath)
        check(media.kind == "video" || media.kind == "image") {
            "engine cannot render ${media.kind}"
        }
        session.setCanvas(media.width, media.height)
        session.setFps(fps.toUInt())
        session.addToMain(listOf(media.id), 0L)

        var clip = session.view().rows.firstOrNull()?.clips?.firstOrNull()
            ?: error("engine did not place the clip")
        if (sourceStartUs > 0L) {
            session.trim(clip.id, true, sourceStartUs)
        }
        clip = session.view().rows.first().clips.first()
        val delta = durationUs - clip.durationUs
        if (kotlin.math.abs(delta) > 1_000L) {
            session.trim(clip.id, false, delta)
        }

        if (effectId != null) {
            val params = if (intensityKey != null && intensity != null) {
                "{\"$intensityKey\":${intensity}}"
            } else "{}"
            val command = "{\"op\":\"updateClip\",\"clipId\":\"${clip.id}\"," +
                "\"patch\":{\"videoEffects\":[{\"id\":\"$effectId\"," +
                "\"params\":$params,\"enabled\":true}]}}"
            session.apply(command, null)
        }

        sessions[key] = session
        return session
    }

    /** Drop sessions for clips that no longer exist, to bound memory. */
    fun retain(keys: Collection<String>) {
        val dead = sessions.keys - keys.toSet()
        dead.forEach { sessions.remove(it)?.close() }
    }

    /**
     * A picker tile: the current frame with one catalogue look laid over it,
     * exactly the way CapCraft's PreviewTile asks the engine for a thumbnail.
     */
    fun thumbnail(
        session: MobileSession,
        effectId: String,
        timeUs: Long,
        width: Int,
        height: Int,
    ): Bitmap {
        // The engine rounds both dimensions to even pixels. Its own Picture
        // carries the real size; assuming the requested one reads past the
        // buffer on odd dimensions and makes every tile fail silently.
        val picture = session.frameWith(timeUs, effectId, width.toUInt(), height.toUInt())
        return bitmapOf(
            picture.rgba,
            picture.width.toInt(),
            picture.height.toInt(),
        )
    }

    /**
     * CapCraft's playback path writes consecutive frames into three rotating
     * bitmaps, so a picture already on screen is never reallocated or drawn
     * into while it is being shown.
     */
    fun frameInto(
        session: MobileSession,
        timeUs: Long,
        width: Int,
        height: Int,
        motion: Motion,
        reuse: Bitmap?,
    ): Bitmap {
        val picture = session.frame(timeUs, width.toUInt(), height.toUInt(), motion)
        val w = picture.width.toInt()
        val h = picture.height.toInt()
        val bitmap = if (reuse != null && reuse.width == w && reuse.height == h) {
            reuse
        } else {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }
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
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        return bitmap
    }

    private fun bitmapOf(rgba: ByteArray, width: Int, height: Int): Bitmap {
        val pixels = IntArray(width * height)
        var i = 0
        var p = 0
        while (i < pixels.size) {
            val r = rgba[p].toInt() and 0xff
            val g = rgba[p + 1].toInt() and 0xff
            val b = rgba[p + 2].toInt() and 0xff
            val a = rgba[p + 3].toInt() and 0xff
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            i++
            p += 4
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }

    /** Render one composited frame as an ARGB_8888 bitmap. */
    fun frame(session: MobileSession, timeUs: Long, width: Int, height: Int, motion: Motion): Bitmap {
        val picture = session.frame(timeUs, width.toUInt(), height.toUInt(), motion)
        return bitmapOf(picture.rgba, picture.width.toInt(), picture.height.toInt())
    }

    /** Raw RGBA, for the export path that already packs frames for MediaCodec. */
    fun rgba(session: MobileSession, timeUs: Long, width: Int, height: Int): ByteArray =
        session.frame(timeUs, width.toUInt(), height.toUInt(), Motion.PLAYING).rgba
}
