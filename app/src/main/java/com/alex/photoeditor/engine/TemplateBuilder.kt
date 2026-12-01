package com.alex.photoeditor.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import androidx.exifinterface.media.ExifInterface
import com.alex.photoeditor.core.VideoDraft
import com.alex.photoeditor.core.templates.cropToCell
import com.alex.photoeditor.core.templates.TemplateClip
import com.alex.photoeditor.core.templates.TemplateSpec
import com.alex.photoeditor.core.templates.TemplateTrack
import io.github.artcraftandroid.capcraft.CapCraftEngine
import io.github.artcraftandroid.capcraft.core.MobileSession
import io.github.artcraftandroid.capcraft.core.RowKind
import io.github.artcraftandroid.capcraft.core.createProject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Compiles a [TemplateSpec] into CapCraft engine commands.
 *
 * The curated templates and, later, a link resolver both produce the same
 * spec; this builder is the only place that knows how to turn it into a
 * real, editable engine project.
 */
object TemplateBuilder {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun build(context: Context, spec: TemplateSpec, substitutions: Map<String, String>): String {
        CapCraftEngine.ensure(context)
        val project = createProject(
            "Template: ${spec.name}",
            spec.canvasWidth.toUInt(),
            spec.canvasHeight.toUInt(),
            spec.fps.toUInt(),
        ).path
        val session = MobileSession.open(project)
        try {
            val mediaIds = HashMap<String, String>()
            val mediaPaths = HashMap<String, String>()
            spec.materials.forEach { material ->
                val chosen = substitutions[material.id] ?: material.path
                // "asset:templates/x.mp4" points at a bundled file; stage it
                // into cache so the engine can import it like any other clip.
                val path = if (chosen?.startsWith("asset:") == true) {
                    val name = chosen.removePrefix("asset:")
                    val file = java.io.File(
                        context.cacheDir, "template_asset_" + name.replace('/', '_'),
                    )
                    if (!file.exists()) {
                        context.assets.open(name).use { input ->
                            java.io.FileOutputStream(file).use { output -> input.copyTo(output) }
                        }
                    }
                    file.absolutePath
                } else chosen
                if (path.isNullOrBlank()) return@forEach
                mediaPaths[material.id] = path
                // The engine letterboxes a still whose aspect differs from
                // the canvas. Centre-crop whatever the user actually picked
                // when it is a photo - even for a video slot - so photos fill
                // the frame while videos keep their motion (and stay muted).
                val imported = if (isStillImage(path)) {
                    fillToCanvas(context, spec, path) ?: path
                } else path
                runCatching { session.`import`(imported) }.getOrNull()?.let {
                    mediaIds[material.id] = it.id
                }
            }

            val mainTrack = session.view().rows
                .firstOrNull { it.kind == RowKind.MAIN }?.trackId
                ?: error("engine project has no main track")

            spec.tracks.forEach { track ->
                when (track.kind) {
                    "main" -> addOnTrack(session, track, mainTrack, mediaIds)
                    "text" -> addTexts(session, track)
                    "audio" -> addSounds(session, track, mediaIds)
                    // A grid of stills is composited into one image and placed
                    // on the main track. Overlay lanes + per-clip transforms
                    // proved unreliable for this: a single real media clip is
                    // rendered identically in preview and export.
                    "grid" -> addGrid(context, session, track, mainTrack, spec, mediaPaths)
                    "overlay" -> addOverlays(session, track, mediaIds)
                    else -> addOnTrack(session, track, mainTrack, mediaIds)
                }
            }

            // CapCraft templates carry their own soundtrack. Bundle it with
            // the template and lay it on an audio lane so it survives into
            // the draft and the export.
            spec.audioAsset?.let { asset ->
                runCatching {
                    val file = java.io.File(context.cacheDir, "template_audio_${spec.id}.m4a")
                    if (!file.exists()) {
                        context.assets.open("templates/$asset").use { input ->
                            java.io.FileOutputStream(file).use { output -> input.copyTo(output) }
                        }
                    }
                    val media = session.`import`(file.absolutePath)
                    val length = spec.audioDurationUs.takeIf { it > 0L }
                        ?: spec.durationUs.takeIf { it > 0L }
                        ?: spec.tracks.flatMap { it.clips }
                            .maxOfOrNull { it.startUs + it.durationUs } ?: 0L
                    // One clip cannot outlast its source, so lay copies end to
                    // end when transitions make the picture longer than audio.
                    var placed = 0L
                    while (placed < length) {
                        val view = session.addAudio(media.id, placed)
                        val clip = session.view().rows.flatMap { it.clips }
                            .firstOrNull { it.id == view.createdId } ?: break
                        val duration = minOf(clip.durationUs, length - placed)
                        if (duration <= 0L) break
                        trim(session, view.createdId, TemplateClip(durationUs = duration))
                        placed += duration
                    }
                }
            }

            session.save()
            return json.encodeToString(
                VideoDraft(
                    name = spec.name,
                    engineProjectPath = project,
                    engineDocument = session.document(),
                ),
            )
        } finally {
            session.close()
        }
    }

    private fun command(session: MobileSession, block: JsonObjectBuilder.() -> Unit) =
        runCatching { session.apply(json.encodeToString(buildJsonObject(block)), null) }.getOrNull()

    private fun addOnTrack(
        session: MobileSession,
        track: TemplateTrack,
        trackId: String,
        mediaIds: Map<String, String>,
    ) {
        track.clips.forEach { clip ->
            val mediaId = clip.materialId?.let { mediaIds[it] } ?: return@forEach
            val view = command(session) {
                put("op", "addClip")
                put("mediaId", mediaId)
                put("trackId", trackId)
                put("start", clip.startUs / 1_000_000.0)
                put("ripple", false)
            } ?: return@forEach
            val id = view.createdId
            trim(session, id, clip)
            decorate(session, id, clip)
        }
    }

    /** Composites the track's pictures into one canvas-sized grid image. */
    private fun addGrid(
        context: Context,
        session: MobileSession,
        track: TemplateTrack,
        mainTrack: String,
        spec: TemplateSpec,
        mediaPaths: Map<String, String>,
    ) {
        // Clips that begin together are one grid. Grouping here makes it
        // impossible to bake several time segments into one oversized grid,
        // whatever produced the spec.
        track.clips
            .filter { it.materialId != null && mediaPaths[it.materialId] != null }
            .groupBy { it.startUs }
            .values.forEach { clips ->
                val file = buildGridImage(context, spec, clips, track.columns, mediaPaths)
                    ?: return@forEach
                val media = runCatching { session.`import`(file.absolutePath) }.getOrNull()
                    ?: return@forEach
                val start = clips.minOf { it.startUs }
                val end = clips.maxOf { it.startUs + it.durationUs }
                val view = command(session) {
                    put("op", "addClip")
                    put("mediaId", media.id)
                    put("trackId", mainTrack)
                    put("start", start / 1_000_000.0)
                    put("ripple", false)
                } ?: return@forEach
                trim(session, view.createdId, TemplateClip(durationUs = end - start))
                // The baked grid can still animate as a whole (a slow
                // push-in) and carry a transition into the next segment.
                decorate(session, view.createdId, clips.first())
            }
    }

    /**
     * Picked media is staged under a ".media" name, so the extension cannot
     * say whether it is a photo. A bounds-only decode answers without
     * loading the whole picture.
     */
    private fun isStillImage(path: String): Boolean = runCatching {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, options)
        options.outWidth > 0 && options.outHeight > 0
    }.getOrDefault(false)

    /** Centre-crops a still to the canvas so the engine fills the frame. */
    private fun fillToCanvas(context: Context, spec: TemplateSpec, path: String): String? {
        val source = loadPicture(path) ?: return null
        val crop = cropToCell(
            source.width, source.height,
            spec.canvasWidth.toFloat(), spec.canvasHeight.toFloat(),
        )
        val cropped = Bitmap.createBitmap(source, crop.left, crop.top, crop.width, crop.height)
        val fitted = Bitmap.createScaledBitmap(
            cropped, spec.canvasWidth, spec.canvasHeight, true,
        )
        val file = java.io.File(
            context.cacheDir, "template_fill_${spec.id}_${path.hashCode()}.jpg",
        )
        java.io.FileOutputStream(file).use {
            fitted.compress(Bitmap.CompressFormat.JPEG, 92, it)
        }
        if (fitted !== cropped) fitted.recycle()
        if (cropped !== source) cropped.recycle()
        source.recycle()
        return file.absolutePath
    }

    private fun buildGridImage(
        context: Context,
        spec: TemplateSpec,
        clips: List<TemplateClip>,
        columns: Int,
        mediaPaths: Map<String, String>,
    ): java.io.File? {
        val cols = columns.coerceIn(1, clips.size.coerceAtLeast(1))
        val rows = (clips.size + cols - 1) / cols
        val w = spec.canvasWidth
        val h = spec.canvasHeight
        val picture = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(picture)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val cellW = w.toFloat() / cols
        val cellH = h.toFloat() / rows
        clips.forEachIndexed { index, clip ->
            val path = mediaPaths[clip.materialId] ?: return@forEachIndexed
            val source = loadPicture(path) ?: return@forEachIndexed
            val crop = cropToCell(source.width, source.height, cellW, cellH)
            val left = (index % cols) * cellW
            val top = (index / cols) * cellH
            // Extract the centred crop first, then draw exactly that into
            // the cell. Nothing outside the crop can reach the canvas.
            val cropped = Bitmap.createBitmap(source, crop.left, crop.top, crop.width, crop.height)
            canvas.save()
            canvas.clipRect(left, top, left + cellW, top + cellH)
            canvas.drawBitmap(
                cropped,
                null,
                RectF(left, top, left + cellW, top + cellH),
                paint,
            )
            canvas.restore()
            if (cropped !== source) cropped.recycle()
            source.recycle()
        }
        val file = java.io.File(
            context.cacheDir,
            "template_grid_${spec.id}_${clips.minOf { it.startUs }}.png",
        )
        java.io.FileOutputStream(file).use { picture.compress(Bitmap.CompressFormat.PNG, 92, it) }
        picture.recycle()
        return file
    }

    private fun loadPicture(path: String): Bitmap? {
        val isVideo = listOf(".mp4", ".mov", ".m4v", ".3gp", ".webm")
            .any { path.endsWith(it, ignoreCase = true) }
        val raw = if (isVideo) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(path)
                retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } catch (_: Throwable) {
                null
            } finally {
                retriever.release()
            }
        } else {
            runCatching { BitmapFactory.decodeFile(path) }.getOrNull()
        } ?: return null
        return upright(raw, path, isVideo)
    }

    /**
     * Gallery photos carry their rotation in EXIF, not in the decoded
     * pixels. Without this the crop is measured on the stored orientation
     * and a rotated picture sits lopsided in its cell.
     */
    private fun upright(raw: Bitmap, path: String, isVideo: Boolean): Bitmap {
        val matrix = Matrix()
        if (isVideo) {
            val retriever = MediaMetadataRetriever()
            val degrees = try {
                retriever.setDataSource(path)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
            } catch (_: Throwable) {
                0
            } finally {
                retriever.release()
            }
            if (degrees != 0) matrix.postRotate(degrees.toFloat())
        } else {
            val orientation = runCatching {
                ExifInterface(path).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(-90f)
                    matrix.postScale(-1f, 1f)
                }
                else -> Unit
            }
        }
        if (matrix.isIdentity) return raw
        val fixed = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        if (fixed !== raw) raw.recycle()
        return fixed
    }

    private fun addOverlays(
        session: MobileSession,
        track: TemplateTrack,
        mediaIds: Map<String, String>,
    ) {
        track.clips.forEach { clip ->
            val mediaId = clip.materialId?.let { mediaIds[it] } ?: return@forEach
            val view = runCatching { session.addOverlay(mediaId, clip.startUs) }.getOrNull()
                ?: return@forEach
            val id = view.createdId
            trim(session, id, clip)
            decorate(session, id, clip)
        }
    }

    private fun addSounds(
        session: MobileSession,
        track: TemplateTrack,
        mediaIds: Map<String, String>,
    ) {
        track.clips.forEach { clip ->
            val mediaId = clip.materialId?.let { mediaIds[it] } ?: return@forEach
            val view = runCatching { session.addAudio(mediaId, clip.startUs) }.getOrNull()
                ?: return@forEach
            trim(session, view.createdId, clip)
        }
    }

    private fun addTexts(session: MobileSession, track: TemplateTrack) {
        if (track.clips.isEmpty()) return
        val created = command(session) {
            put("op", "addTrack")
            put("bottom", false)
        } ?: return
        val trackId = created.createdId
        track.clips.forEach { clip ->
            val look = clip.textLook
            val style = buildJsonObject {
                put("content", clip.text ?: "")
                put("fontFamily", look?.fontFamily ?: "Inter")
                put("fontSize", look?.fontSize ?: 0.06)
                put("fontWeight", look?.fontWeight ?: 700)
                put("color", look?.color ?: "#ffffff")
                put("align", look?.align ?: "center")
                put("shadow", false)
            }
            command(session) {
                put("op", "addTextClip")
                put("trackId", trackId)
                put("above", true)
                put("start", clip.startUs / 1_000_000.0)
                put("duration", clip.durationUs / 1_000_000.0)
                put("style", style)
                if (look != null) put("offsetY", look.offsetY)
            }
        }
    }

    private fun trim(session: MobileSession, clipId: String, clip: TemplateClip) {
        var current = session.view().rows.flatMap { it.clips }
            .firstOrNull { it.id == clipId } ?: return
        val head = (clip.sourceStartUs - current.sourceStartUs) / 1_000_000.0
        if (kotlin.math.abs(head) > 0.001) {
            command(session) {
                put("op", "trimClip")
                put("clipId", clipId)
                put("edge", "start")
                put("delta", head)
                put("ripple", false)
            } ?: return
        }
        current = session.view().rows.flatMap { it.clips }
            .firstOrNull { it.id == clipId } ?: return
        val tail = (clip.durationUs - current.durationUs) / 1_000_000.0
        if (kotlin.math.abs(tail) > 0.001) {
            command(session) {
                put("op", "trimClip")
                put("clipId", clipId)
                put("edge", "end")
                put("delta", tail)
                put("ripple", false)
            }
        }
    }

    private fun decorate(session: MobileSession, clipId: String, clip: TemplateClip) {
        if (kotlin.math.abs(clip.speed - 1.0) > 0.001) {
            command(session) {
                put("op", "setClipSpeed")
                put("clipId", clipId)
                put("speed", clip.speed)
                put("ripple", false)
            }
        }
        // Placement is a separate engine command: ClipPatch has no transform
        // fields, so putting them there was silently ignored.
        if (clip.scale != 1.0 || clip.offsetX != 0.0 || clip.offsetY != 0.0 ||
            clip.rotation != 0.0
        ) {
            val transform = buildJsonObject {
                put("op", "setClipTransform")
                put("clipId", clipId)
                if (clip.scale != 1.0) put("scale", clip.scale)
                if (clip.offsetX != 0.0) put("offsetX", clip.offsetX)
                if (clip.offsetY != 0.0) put("offsetY", clip.offsetY)
                if (clip.rotation != 0.0) put("rotation", clip.rotation)
            }
            runCatching { session.apply(json.encodeToString(transform), null) }
        }

        val allEffects = clip.effects + listOfNotNull(
            clip.effectId?.let { com.alex.photoeditor.core.templates.TemplateEffect(
                id = it, params = clip.effectParams,
            ) },
        )
        if (clip.muted || allEffects.isNotEmpty() || clip.opacity != 1.0 ||
            clip.transitionIn != null
        ) {
            val patch = buildJsonObject {
                if (clip.muted) put("muted", true)
                if (clip.opacity != 1.0) put("opacity", clip.opacity)
                clip.transitionIn?.let { transition ->
                    put("transitionIn", buildJsonObject {
                        put("id", transition.id)
                        put("duration", transition.duration)
                    })
                }
                if (allEffects.isNotEmpty()) {
                    put("videoEffects", kotlinx.serialization.json.JsonArray(
                        allEffects.map { effect ->
                            buildJsonObject {
                                put("id", effect.id)
                                put("params", buildJsonObject {
                                    effect.params.forEach { (key, value) -> put(key, value) }
                                })
                                put("enabled", true)
                            }
                        },
                    ))
                }
            }
            command(session) {
                put("op", "updateClip")
                put("clipId", clipId)
                put("patch", patch)
            }
        }
        clip.keys.forEach { key ->
            command(session) {
                put("op", "setClipKey")
                put("clipId", clipId)
                put("property", key.property)
                put("at", key.at)
                put("value", key.value)
            }
        }
        clip.effectKeys.forEach { key ->
            command(session) {
                put("op", "setEffectKey")
                put("clipId", clipId)
                put("entry", key.entry)
                put("key", key.key)
                put("at", key.at)
                put("value", key.value)
            }
        }
    }
}

private typealias JsonObjectBuilder = kotlinx.serialization.json.JsonObjectBuilder
