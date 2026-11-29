package com.alex.photoeditor.engine

import android.content.Context
import android.content.Intent
import com.alex.photoeditor.core.VideoExportRequest
import com.alex.photoeditor.core.VideoExportService
import com.alex.photoeditor.core.TimelineClip
import com.alex.photoeditor.core.TimelineClipKind
import com.alex.photoeditor.core.VideoDraft
import com.alex.photoeditor.core.VideoDraftStore
import io.github.artcraftandroid.capcraft.CapCraftBridge
import io.github.artcraftandroid.capcraft.CapCraftEditorHost
import io.github.artcraftandroid.capcraft.core.MobileSession
import io.github.artcraftandroid.capcraft.core.RowKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Host-side implementation of the CapCraft editor seam.
 *
 * It owns your draft model and media paths; the vendored module owns the
 * timeline UI. Only JSON and a project path cross the bridge.
 */
object CapCraftEditorBridge : CapCraftEditorHost {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(Dispatchers.IO)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var currentDraftId: String? = null

    @Volatile
    private var currentProjectPath: String? = null

    /** Reads the CapCraft project path from a draft without depending on its model here. */
    fun projectPathFor(draftJson: String): String {
        val obj = runCatching { json.parseToJsonElement(draftJson) as? JsonObject }.getOrNull()
        return (obj?.get("engineProjectPath") as? JsonPrimitive)?.content.orEmpty()
    }

    fun attach(context: Context) {
        appContext = context.applicationContext
        EngineRenderer.init(appContext!!)
        CapCraftBridge.host = this
    }

    // ------------------------------------------------------------------ in

    override fun applyDraft(projectPath: String, draftJson: String) {
        val context = appContext ?: return
        val draft = runCatching { json.decodeFromString<VideoDraft>(draftJson) }.getOrNull()
            ?: return
        currentDraftId = draft.id
        currentProjectPath = projectPath

        // A draft opened in the CapCraft editor keeps the engine document
        // itself: that is the only lossless way to restore titles, overlays,
        // body effects and everything else the engine can express. Media paths
        // in that document are absolute, so copy the old project's media and
        // rewrite them onto the new project before handing it to the engine.
        if (!draft.engineDocument.isNullOrBlank() &&
            !draft.engineProjectPath.isNullOrBlank()
        ) {
            val oldProject = java.io.File(draft.engineProjectPath)
            var document = draft.engineDocument
            val sameProject = oldProject.absolutePath == projectPath
            if (oldProject.exists() && !sameProject) {
                copyTree(java.io.File(oldProject, "media"), java.io.File(projectPath, "media"))
                copyTree(java.io.File(oldProject, "cache"), java.io.File(projectPath, "cache"))
                copyTree(java.io.File(oldProject, "titles"), java.io.File(projectPath, "titles"))
                document = document.replace(oldProject.absolutePath, projectPath)
            }
            // Reopening the original project needs no copying at all: its
            // media and generated effect files are already in place. Copying
            // a folder into itself would recurse and corrupt the overlay.
            runCatching {
                java.io.File(projectPath, "concat.json").writeText(document)
            }
            return
        }

        val session = runCatching { MobileSession.open(projectPath) }.getOrNull() ?: return
        try {
            val rows = session.view().rows
            val mainTrack = rows.firstOrNull { it.kind == RowKind.MAIN }?.trackId ?: return

            draft.videoClips.sortedBy { it.effectiveTimelineStartUs }.forEach { clip ->
                val media = runCatching { session.`import`(clip.sourcePath) }.getOrNull() ?: return@forEach
                val view = applyCommand(
                    session,
                    buildJsonObject {
                        put("op", "addClip")
                        put("mediaId", media.id)
                        put("trackId", mainTrack)
                        put("start", clip.effectiveTimelineStartUs / 1_000_000.0)
                        put("ripple", false)
                    },
                ) ?: return@forEach
                trimCreated(
                    session,
                    view.createdId,
                    clip.startUs,
                    clip.durationUs,
                )
                patchClip(session, view.createdId, clip)
            }

            draft.audioClips.sortedBy { it.effectiveTimelineStartUs }.forEach { clip ->
                val media = runCatching { session.`import`(clip.sourcePath) }.getOrNull() ?: return@forEach
                val view = runCatching {
                    session.addAudio(media.id, clip.effectiveTimelineStartUs)
                }.getOrNull() ?: return@forEach
                trimCreated(
                    session,
                    view.createdId,
                    clip.startUs,
                    clip.durationUs,
                )
            }
            session.save()
        } finally {
            session.close()
        }
    }

    private fun copyTree(from: java.io.File, to: java.io.File) {
        if (!from.exists() || !from.isDirectory) return
        to.mkdirs()
        from.listFiles()?.forEach { child ->
            val target = java.io.File(to, child.name)
            if (child.isDirectory) copyTree(child, target)
            else runCatching { child.copyTo(target, overwrite = true) }
        }
    }

    private fun applyCommand(session: MobileSession, command: JsonObject) =
        runCatching { session.apply(json.encodeToString(command), null) }.getOrNull()

    /** Moves the freshly added clip's in-point and length onto our cut. */
    private fun trimCreated(
        session: MobileSession,
        clipId: String,
        sourceStartUs: Long,
        durationUs: Long,
    ) {
        var clip = session.view().rows.flatMap { it.clips }
            .firstOrNull { it.id == clipId } ?: return
        val head = (sourceStartUs - clip.startUs) / 1_000_000.0
        if (kotlin.math.abs(head) > 0.001) {
            applyCommand(
                session,
                buildJsonObject {
                    put("op", "trimClip")
                    put("clipId", clipId)
                    put("edge", "start")
                    put("delta", head)
                    put("ripple", false)
                },
            ) ?: return
        }
        clip = session.view().rows.flatMap { it.clips }
            .firstOrNull { it.id == clipId } ?: return
        val tail = (durationUs - clip.durationUs) / 1_000_000.0
        if (kotlin.math.abs(tail) > 0.001) {
            applyCommand(
                session,
                buildJsonObject {
                    put("op", "trimClip")
                    put("clipId", clipId)
                    put("edge", "end")
                    put("delta", tail)
                    put("ripple", false)
                },
            )
        }
    }

    private fun patchClip(session: MobileSession, clipId: String, clip: TimelineClip) {
        if (!clip.muted && clip.effectId == null) return
        val patch = buildJsonObject {
            if (clip.muted) put("muted", true)
            if (clip.effectId != null) {
                val params = buildJsonObject {
                    if (clip.effectIntensityKey != null && clip.effectIntensity != null) {
                        put(clip.effectIntensityKey, clip.effectIntensity)
                    }
                }
                val effect = buildJsonObject {
                    put("id", clip.effectId)
                    put("params", params)
                    put("enabled", true)
                }
                put("videoEffects", JsonArray(listOf(effect)))
            }
        }
        applyCommand(
            session,
            buildJsonObject {
                put("op", "updateClip")
                put("clipId", clipId)
                put("patch", patch)
            },
        )
    }

    // --------------------------------------------------------------- export

    override fun startExport(
        documentJson: String,
        projectPath: String,
        timelineDurationUs: Long,
        resolution: Int?,
        fps: Int,
        bitrateKbps: Int?,
    ): String {
        val context = appContext ?: return ""
        if (documentJson.isBlank()) return ""
        val (video, audio) = clipsOf(documentJson)
        if (video.isEmpty()) return ""
        val root = runCatching { json.parseToJsonElement(documentJson) as? JsonObject }.getOrNull()
        val canvas = root?.get("video") as? JsonObject
        val canvasW = (canvas?.get("width") as? JsonPrimitive)?.content?.toIntOrNull()
        val canvasH = (canvas?.get("height") as? JsonPrimitive)?.content?.toIntOrNull()
        val token = System.currentTimeMillis()
        val started = VideoExportService.start(
            context,
            VideoExportRequest(
                videoClips = video,
                audioClips = audio,
                exportResolution = resolution,
                exportFps = fps,
                exportBitrateKbps = bitrateKbps,
                engineProjectPath = projectPath,
                timelineDurationUs = timelineDurationUs,
                exportWidth = canvasW,
                exportHeight = canvasH,
            ),
            token,
        )
        return if (started) token.toString() else ""
    }

    override fun cancelExport(token: String) {
        val context = appContext ?: return
        runCatching {
            context.sendBroadcast(
                Intent(VideoExportService.ACTION_CANCEL).setPackage(context.packageName),
            )
        }
    }

    /** Extracts our clip model from an engine document. */
    private fun clipsOf(documentJson: String): Pair<List<TimelineClip>, List<TimelineClip>> {
        val root = json.parseToJsonElement(documentJson) as? JsonObject
            ?: return emptyList<TimelineClip>() to emptyList()
        val mediaPaths = (root["media"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .associate { obj ->
                (obj["id"] as? JsonPrimitive)?.content.orEmpty() to
                    (obj["path"] as? JsonPrimitive)?.content.orEmpty()
            }
        val videoClips = mutableListOf<TimelineClip>()
        val audioClips = mutableListOf<TimelineClip>()
        (root["clips"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .forEach { obj ->
                val path = mediaPaths[(obj["mediaId"] as? JsonPrimitive)?.content.orEmpty()]
                    .orEmpty()
                if (path.isEmpty()) return@forEach
                val kind = (obj["kind"] as? JsonPrimitive)?.content.orEmpty()
                val start = (obj["start"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0
                val duration = (obj["duration"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0
                val source = (obj["sourceStart"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0
                val muted = (obj["muted"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
                val effect = (obj["videoEffects"] as? JsonArray)
                    ?.mapNotNull { it as? JsonObject }
                    ?.firstOrNull()
                val firstParam = (effect?.get("params") as? JsonObject)?.entries?.firstOrNull()
                val clip = TimelineClip(
                    sourcePath = path,
                    kind = if (kind == "audio") TimelineClipKind.AUDIO else TimelineClipKind.VIDEO,
                    startUs = (source * 1_000_000L).toLong(),
                    endUs = ((source + duration) * 1_000_000L).toLong(),
                    muted = muted,
                    timelineStartUs = (start * 1_000_000L).toLong(),
                    effectId = (effect?.get("id") as? JsonPrimitive)?.content,
                    effectIntensity = (firstParam?.value as? JsonPrimitive)?.content?.toFloatOrNull(),
                    effectIntensityKey = firstParam?.key,
                )
                when (kind) {
                    "audio" -> audioClips += clip
                    "video", "image" -> videoClips += clip
                    else -> Unit // layers, titles, effects and shapes are engine-only
                }
            }
        return videoClips to audioClips
    }

    // ----------------------------------------------------------------- out

    override fun onSaved(documentJson: String, projectPath: String) {
        val context = appContext ?: return
        if (documentJson.isBlank()) return
        currentProjectPath = projectPath
        scope.launch {
            runCatching {
                val root = json.parseToJsonElement(documentJson) as? JsonObject ?: return@launch
                val mediaPaths = (root["media"] as? JsonArray).orEmpty()
                    .mapNotNull { it as? JsonObject }
                    .associate { obj ->
                        val id = (obj["id"] as? JsonPrimitive)?.content.orEmpty()
                        val path = (obj["path"] as? JsonPrimitive)?.content.orEmpty()
                        id to path
                    }
                val videoClips = mutableListOf<TimelineClip>()
                val audioClips = mutableListOf<TimelineClip>()

                (root["clips"] as? JsonArray).orEmpty()
                    .mapNotNull { it as? JsonObject }
                    .forEach { obj ->
                        val mediaId = (obj["mediaId"] as? JsonPrimitive)?.content.orEmpty()
                        val path = mediaPaths[mediaId].orEmpty()
                        if (path.isEmpty()) return@forEach
                        val kind = (obj["kind"] as? JsonPrimitive)?.content.orEmpty()
                        val start = (obj["start"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0
                        val duration = (obj["duration"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0
                        val source = (obj["sourceStart"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0
                        val muted = (obj["muted"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
                        val effect = (obj["videoEffects"] as? JsonArray)
                            ?.mapNotNull { it as? JsonObject }
                            ?.firstOrNull()
                        val effectId = (effect?.get("id") as? JsonPrimitive)?.content
                        val effectKey: String?
                        val effectValue: Float?
                        val params = effect?.get("params") as? JsonObject
                        val firstParam = params?.entries?.firstOrNull()
                        effectKey = firstParam?.key
                        effectValue = (firstParam?.value as? JsonPrimitive)?.content?.toFloatOrNull()

                        val clip = TimelineClip(
                            sourcePath = path,
                            kind = if (kind == "audio") TimelineClipKind.AUDIO else TimelineClipKind.VIDEO,
                            startUs = (source * 1_000_000L).toLong(),
                            endUs = ((source + duration) * 1_000_000L).toLong(),
                            muted = muted,
                            timelineStartUs = (start * 1_000_000L).toLong(),
                            effectId = effectId,
                            effectIntensity = effectValue,
                            effectIntensityKey = effectKey,
                        )
                        when (kind) {
                    "audio" -> audioClips += clip
                    "video", "image" -> videoClips += clip
                    else -> Unit // layers, titles, effects and shapes are engine-only
                }
                    }

                val draft = VideoDraft(
                    id = currentDraftId ?: java.util.UUID.randomUUID().toString(),
                    name = (root["name"] as? JsonPrimitive)?.content ?: "CapCraft edit",
                    videoClips = videoClips,
                    audioClips = audioClips,
                    engineProjectPath = projectPath,
                    engineDocument = documentJson,
                )
                VideoDraftStore.save(context, draft)
            }.onFailure { it.printStackTrace() }
        }
    }

    override fun onClosed() {
        CapCraftBridge.host = null
    }
}
