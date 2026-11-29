package com.alex.photoeditor.ui

import android.app.Application
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.alex.photoeditor.core.ColorGrade
import com.alex.photoeditor.core.CurveChannel
import com.alex.photoeditor.core.HslAdjustments
import com.alex.photoeditor.core.Levels
import com.alex.photoeditor.core.SelectiveColor
import com.alex.photoeditor.core.SelectiveRange
import com.alex.photoeditor.core.Adjustments
import com.alex.photoeditor.core.AdjustmentKind
import com.alex.photoeditor.core.AspectPreset
import com.alex.photoeditor.core.CropRect
import com.alex.photoeditor.core.CutoutComposer
import com.alex.photoeditor.core.CutoutState
import com.alex.photoeditor.core.DrawBrushes
import com.alex.photoeditor.core.DrawFill
import com.alex.photoeditor.core.DrawStroke
import com.alex.photoeditor.core.EditState
import com.alex.photoeditor.core.EditorRepository
import com.alex.photoeditor.core.ExportFormat
import com.alex.photoeditor.core.ExportSettings
import com.alex.photoeditor.core.Exporter
import com.alex.photoeditor.core.FlipAxis
import com.alex.photoeditor.core.ImageLayer
import com.alex.photoeditor.core.PreviewState
import com.alex.photoeditor.core.ProjectStore
import com.alex.photoeditor.core.ProjectSummary
import com.alex.photoeditor.core.ScrubCopy
import com.alex.photoeditor.core.StrokePoint
import com.alex.photoeditor.core.TapSelectEngine
import com.alex.photoeditor.core.TimelineClip
import com.alex.photoeditor.core.TimelineClipKind
import com.alex.photoeditor.core.VideoDraft
import com.alex.photoeditor.core.VideoDraftStore
import com.alex.photoeditor.engine.CapCraftEditorBridge
import io.github.artcraftandroid.capcraft.CapCraftEditorActivity
import com.alex.photoeditor.core.VideoExportJob
import com.alex.photoeditor.core.VideoExportRequest
import com.alex.photoeditor.core.VideoExportService
import com.alex.photoeditor.core.VideoStore
import com.alex.photoeditor.core.VideoTranscoder
import com.alex.photoeditor.ui.components.CropSelection
import com.alex.photoeditor.ui.components.toCropRect
import com.alex.photoeditor.ui.components.toSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/** Which tool panel is showing. */
enum class EditorTool(val label: String) {
    ADJUST("Adjust"),
    COLOR("Colour"),
    FILTERS("Filters"),
    CROP("Crop"),
    TRANSFORM("Transform"),
    TAP_SELECT("Cutout"),
    LAYERS("Add image"),
    TEXT("Text"),
    DRAW("Draw"),
    INFO("Info")
}

/**
 * How long editing must settle before the session is written to disk.
 *
 * Long enough that a continuous slider drag produces one save rather than one
 * per frame, short enough that a crash loses well under a second of work.
 */
private const val AUTOSAVE_DELAY_MS = 800L

class EditorViewModel(app: Application) : AndroidViewModel(app) {

    /**
     * The repository is created here rather than by default construction
     * because the MediaPipe segmenter needs the application Context.
     */
    val repository = EditorRepository(
        cutoutComposer = CutoutComposer(TapSelectEngine(app))
    )

    /**
     * Compose-observable mirror of the repository's colour grade. The
     * repository field itself is a plain var, so reading it directly from a
     * composable never triggers recomposition — sliders then snapped back to
     * an old value and the selective-colour switch refused to turn on.
     */
    var colorGrade by mutableStateOf(repository.currentColorGrade())
        private set

    private fun syncColorGrade() {
        colorGrade = repository.currentColorGrade()
    }
    private val exporter = Exporter(app)

    init {
        // Autosave reacts to a single revision counter rather than to each
        // setter, so no state-mutating path can be left out of the backup.
        viewModelScope.launch {
            repository.revision.drop(1).collect { scheduleAutosave() }
        }
    }

    val preview: kotlinx.coroutines.flow.StateFlow<PreviewState> = repository.preview

    var activeTool by mutableStateOf(EditorTool.ADJUST)
        private set

    /**
     * True when the tool panel and rail are hidden for a larger preview.
     *
     * Deliberately remembered in the ViewModel rather than in Compose state so
     * it survives switching tools: collapsing is a way of looking at the photo,
     * not a property of whichever panel happens to be open.
     */
    var panelCollapsed by mutableStateOf(false)
        private set

    fun togglePanelCollapsed() {
        panelCollapsed = !panelCollapsed
    }

    var activeAdjustment by mutableStateOf(AdjustmentKind.EXPOSURE)
        private set

    /** Which colour panel is showing: 0 levels, 1 HSL, 2 selective. */
    var activeColorTab by mutableStateOf(0)
        private set

    fun selectColorTab(tab: Int) {
        activeColorTab = tab.coerceIn(0, 2)
    }

    var activeColorChannel by mutableStateOf(CurveChannel.RED)
        private set

    fun selectColorChannel(channel: CurveChannel) {
        activeColorChannel = channel
    }

    /** Which of Photoshop's nine Selective Color ranges is showing. */
    var activeSelectiveRange by mutableStateOf(SelectiveRange.REDS)
        private set

    fun selectSelectiveRange(range: SelectiveRange) {
        activeSelectiveRange = range
    }

    var activeFilterId by mutableStateOf("original")
        private set

    /** Compose-observable mirror of the repository's filter strength. */
    var filterStrength by mutableStateOf(1f)
        private set

    var showExportSheet by mutableStateOf(false)
        private set

    var exportFormat by mutableStateOf(ExportFormat.JPEG)
        private set

    var exportQuality by mutableStateOf(92)
        private set

    var statusMessage by mutableStateOf<String?>(null)
        private set

    /** True while the user holds the compare button. */
    var isComparing by mutableStateOf(false)
        private set

    var isExporting by mutableStateOf(false)
        private set

    /** True while the projects sheet is showing. */
    var showProjects by mutableStateOf(false)
        private set

    /** Saved projects, newest first. */
    var projects by mutableStateOf<List<ProjectSummary>>(emptyList())
        private set

    var isLoadingProjects by mutableStateOf(false)
        private set

    /** True while the "new project" chooser is showing. */
    var showNewProject by mutableStateOf(false)
        private set

    /**
     * True while the storage gallery is showing.
     *
     * The gallery is the app's primary first tab, so the app lands here on
     * launch rather than on the editor.
     */
    var showGallery by mutableStateOf(true)
    /** The Templates tab is a peer of Gallery and Editor. */
    var showTemplates by mutableStateOf(false)
        private set
    var templatePreviewOpen by mutableStateOf(false)
        private set
    var selectedTemplateId by mutableStateOf<String?>(null)
        private set

    fun openGallery() {
        showGallery = true
        showTemplates = false
    }

    fun openTemplatePreview(id: String) {
        templatePreviewOpen = true
        selectedTemplateId = id
    }

    fun closeTemplatePreview() {
        templatePreviewOpen = false
        selectedTemplateId = null
    }

    fun openEditor() {
        showTemplates = false
        templatePreviewOpen = false
        showGallery = false
    }

    fun openTemplates() {
        showTemplates = true
        templatePreviewOpen = false
        selectedTemplateId = null
        showGallery = false
        showVideoEditor = false
    }

    fun closeTemplates() {
        showTemplates = false
        templatePreviewOpen = false
        selectedTemplateId = null
        showGallery = true
    }

    /** Opens our own gallery and asks it to land on a specific tab. */
    fun openGalleryAt(tab: GalleryTab) {
        galleryStartTab = tab
        showGallery = true
    }

    var galleryStartTab by mutableStateOf<GalleryTab?>(null)
        private set

    fun consumeGalleryStartTab() {
        galleryStartTab = null
    }

    fun closeGallery() {
        showGallery = false
    }

    // ------------------------------------------------------------ video editor

    var showVideoEditor by mutableStateOf(false)
    /** Set instead of [showVideoEditor] when the CapCraft editor will open. */
    var capcraftLaunchDraft by mutableStateOf<String?>(null)
        private set

    var videoUri by mutableStateOf<Uri?>(null)
        private set
    var videoSourcePath by mutableStateOf<String?>(null)
        private set

    var videoClips by mutableStateOf<List<TimelineClip>>(emptyList())
        private set
    var audioClips by mutableStateOf<List<TimelineClip>>(emptyList())
        private set

    var videoDurationUs by mutableStateOf(0L)
        private set
    var videoPlayheadUs by mutableStateOf(0L)
        private set
    var canVideoUndo by mutableStateOf(false)
        private set
    var canVideoRedo by mutableStateOf(false)
        private set
    var isStitching by mutableStateOf(false)
        private set
    var videoDraftId by mutableStateOf<String?>(null)
    /** Engine-backed fields of the loaded draft; kept so a CapCraft draft
     * reopened from Projects still carries its overlays and effects. */
    private var videoEngineProjectPath by mutableStateOf<String?>(null)
    private var videoEngineDocument by mutableStateOf<String?>(null)
        private set

    /**
     * A single playable file representing the current timeline. Playing one
     * continuous render instead of stepping between source files removes the
     * gaps, speed-ups and silent handovers between clips.
     */
    data class VideoPreviewSegment(
        val path: String,
        /** Where this clip starts in [path], in microseconds. */
        val startUs: Long,
        val durationUs: Long,
        val muted: Boolean = false,
        /** Where this clip begins on the timeline, in microseconds. */
        val timelineStartUs: Long = 0L,
        /** Engine catalogue id when this clip renders through CapCraft. */
        val effectId: String? = null,
        val effectIntensity: Float? = null,
        val effectIntensityKey: String? = null
    )

    /**
     * Segments point straight at the original source files with a seek
     * offset, so no intermediate render is needed: edits are instant and
     * every file is one the platform can already play.
     */
    var videoPreviewSegments by mutableStateOf<List<VideoPreviewSegment>>(emptyList())
        private set
    var isPreparingPreview by mutableStateOf(false)
        private set

    private val scrubBuilding = mutableSetOf<String>()

    /**
     * Starts (or adopts) the scrub copy for a source file at import time.
     * No UI waits for this: the copy is used as soon as its frames exist and
     * keeps filling in the background. This is the component that makes
     * scrubbing buttery — do not gate the editor on it.
     */
    fun ensureScrubCopy(path: String, durationUs: Long) {
        if (durationUs <= 0L || path in scrubBuilding) return
        val app = getApplication<Application>()
        if (ScrubCopy.existing(app, path, durationUs) != null) return
        scrubBuilding.add(path)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { ScrubCopy.build(app, path, durationUs) }
            scrubBuilding.remove(path)
        }
    }

    private var previewJob: Job? = null
    private var previewGeneration = 0

    private data class VideoSnapshot(
        val video: List<TimelineClip>,
        val audio: List<TimelineClip>,
        val durationUs: Long,
        val sourcePath: String?
    )

    private val videoUndo = ArrayDeque<VideoSnapshot>()
    private val videoRedo = ArrayDeque<VideoSnapshot>()
    private var videoAutosaveJob: Job? = null

    fun openVideo(uri: Uri) {
        viewModelScope.launch {
            // Import and measure BEFORE navigating. Opening the editor first
            // left it with a half-initialised player, which is why the frame
            // looked squeezed unless you waited a few seconds in the gallery.
            statusMessage = "Preparing video…"
            val file = runCatching { VideoStore.import(getApplication(), uri) }
                .getOrElse {
                    statusMessage = "Could not open that video"
                    return@launch
                }
            videoSourcePath = file.absolutePath
            videoUri = Uri.fromFile(file)
            videoDraftId = null
            videoEngineProjectPath = null
            videoEngineDocument = null
            val durationUs = VideoStore.durationUs(file)
            if (!EditorFlavor.USE_CAPCRAFT_EDITOR) ensureScrubCopy(file.absolutePath, durationUs)
            initVideoTimeline(durationUs)
            statusMessage = null
            showGallery = false
            showTemplates = false
            if (EditorFlavor.USE_CAPCRAFT_EDITOR) {
                val draft = Json.encodeToString(currentVideoDraft())
                CapCraftEditorBridge.attach(getApplication())
                CapCraftEditorActivity.launch(getApplication(), draft, "", CapCraftEditorBridge.projectPathFor(draft))
            } else {
                showVideoEditor = true
            }
        }
    }

    /** Returns to the gallery's Videos tab, keeping the draft for later. */
    fun closeVideoEditor() {
        flushVideoDraft()
        previewJob?.cancel()
        previewGeneration++
        showVideoEditor = false
        videoUri = null
        videoSourcePath = null
        videoClips = emptyList()
        audioClips = emptyList()
        videoDurationUs = 0L
        videoPlayheadUs = 0L
        videoPreviewSegments = emptyList()
        isPreparingPreview = false
        videoDraftId = null
        videoEngineProjectPath = null
        videoEngineDocument = null
        videoUndo.clear()
        videoRedo.clear()
        updateVideoHistoryFlags()
        galleryStartTab = GalleryTab.VIDEOS
        showGallery = true
    }

    fun initVideoTimeline(durationUs: Long) {
        if (durationUs <= 0L) return
        val path = videoSourcePath ?: return
        videoDurationUs = durationUs
        videoClips = listOf(
            TimelineClip(
                sourcePath = path,
                startUs = 0L,
                endUs = durationUs,
                timelineStartUs = 0L
            )
        )
        videoPlayheadUs = 0L
        videoUndo.clear()
        videoRedo.clear()
        updateVideoHistoryFlags()
        rebuildPreview()
    }

    /**
     * Lays clips end to end from zero. Timeline positions stay explicit so the
     * UI can draw every clip at its own offset; keeping the sequence gapless
     * means preview and export remain exactly one continuous stream.
     */
    private fun packVideoClips(clips: List<TimelineClip>): List<TimelineClip> {
        var cursor = 0L
        return clips.map { clip ->
            val positioned = clip.copy(timelineStartUs = cursor)
            cursor += clip.durationUs
            positioned
        }
    }

    /** Keeps soundtrack positions in range and fills legacy unset values. */
    private fun normalizeAudioClips(clips: List<TimelineClip>): List<TimelineClip> {
        var cursor = 0L
        return clips.map { clip ->
            val proposed = if (clip.timelineStartUs >= 0L) clip.timelineStartUs else cursor
            val start = proposed.coerceIn(
                0L,
                (totalVideoDurationUs - clip.durationUs).coerceAtLeast(0L)
            )
            cursor = start + clip.durationUs
            clip.copy(timelineStartUs = start)
        }
    }

    /**
     * Publishes the new segment layout instantly. Segments reference the
     * original files with a seek offset, so nothing has to be encoded before
     * playback can follow an edit.
     */
    private fun rebuildPreview(delayMs: Long = 0L) {
        val clips = videoClips
        if (clips.isEmpty()) return
        val ordered = if (clips.all { it.timelineStartUs >= 0L }) {
            clips.sortedBy { it.timelineStartUs }
        } else clips
        videoPreviewSegments = ordered.map {
            VideoPreviewSegment(
                path = it.sourcePath,
                startUs = it.startUs,
                durationUs = it.durationUs,
                muted = it.muted,
                timelineStartUs = it.effectiveTimelineStartUs,
                effectId = it.effectId,
                effectIntensity = it.effectIntensity,
                effectIntensityKey = it.effectIntensityKey
            )
        }
        isPreparingPreview = false
    }

    /** Total length of the timeline, honouring each clip's own position. */
    val totalVideoDurationUs: Long get() =
        videoClips.maxOfOrNull {
            it.effectiveTimelineStartUs + it.durationUs
        } ?: 0L

    fun setVideoPlayhead(us: Long) {
        videoPlayheadUs = us.coerceIn(0L, totalVideoDurationUs)
    }

    /**
     * Converts a position on the timeline to a clip index and a position in
     * that clip's source file. This is what makes reordering meaningful: the
     * playhead is timeline time, so the same position maps to a different
     * source frame after clips are moved.
     */
    fun timelineToSource(timelineUs: Long): Pair<Int, Long> {
        videoClips.forEachIndexed { index, clip ->
            val start = clip.effectiveTimelineStartUs
            if (timelineUs < start + clip.durationUs || index == videoClips.lastIndex) {
                val local = (timelineUs - start).coerceIn(0L, clip.durationUs)
                return index to (clip.startUs + local).coerceIn(clip.startUs, clip.endUs)
            }
        }
        return 0 to 0L
    }

    /** Timeline position where a clip begins. */
    fun timelineOffsetOf(index: Int): Long =
        videoClips.getOrNull(index)?.effectiveTimelineStartUs ?: 0L

    private fun snapshot() =
        VideoSnapshot(videoClips, audioClips, videoDurationUs, videoSourcePath)

    private fun pushVideoHistory() {
        videoUndo.addLast(snapshot())
        while (videoUndo.size > 50) videoUndo.removeFirst()
        videoRedo.clear()
        updateVideoHistoryFlags()
        scheduleVideoAutosave()
    }

    private fun restoreVideoSnapshot(s: VideoSnapshot) {
        videoClips = packVideoClips(s.video)
        audioClips = normalizeAudioClips(s.audio)
        videoSourcePath = s.sourcePath
        videoUri = s.sourcePath?.let { Uri.fromFile(File(it)) }
        videoDurationUs = videoClips.sumOf { it.durationUs }
        videoPlayheadUs = videoPlayheadUs.coerceIn(0L, videoDurationUs)
        scheduleVideoAutosave()
        rebuildPreview()
    }

    private fun updateVideoHistoryFlags() {
        canVideoUndo = videoUndo.isNotEmpty()
        canVideoRedo = videoRedo.isNotEmpty()
    }

    /** Splits the clip under the playhead (microsecond source time). */
    fun cutVideoAtPlayhead() {
        val (index, at) = timelineToSource(videoPlayheadUs)
        val clip = videoClips.getOrNull(index) ?: return
        if (at - clip.startUs < MIN_CLIP_US || clip.endUs - at < MIN_CLIP_US) return
        pushVideoHistory()
        videoClips = packVideoClips(
            videoClips.toMutableList().also {
                it[index] = clip.copy(endUs = at)
                it.add(index + 1, clip.copy(startUs = at, timelineStartUs = -1L))
            }
        )
        rebuildPreview(120L)
    }

    /**
     * Moves one clip to a new timeline position. Clips snap back into a
     * gapless sequence: the drop point decides the new order, which keeps the
     * preview and the export one continuous stream.
     */
    fun moveVideoClip(id: String, proposedStartUs: Long) {
        val from = videoClips.indexOfFirst { it.id == id }
        if (from < 0) return
        val moving = videoClips[from]
        val others = videoClips.filterNot { it.id == id }

        // Insertion point: the last slot whose midpoint is before the drop.
        var cursor = 0L
        var insert = others.size
        for ((i, clip) in others.withIndex()) {
            if (proposedStartUs < cursor + clip.durationUs / 2) {
                insert = i
                break
            }
            cursor += clip.durationUs
        }
        if (insert == from) return
        pushVideoHistory()
        val list = others.toMutableList()
        list.add(insert, moving)
        videoClips = packVideoClips(list)
        videoPlayheadUs = videoPlayheadUs.coerceIn(0L, totalVideoDurationUs)
        rebuildPreview(120L)
    }

    /**
     * Trims a video clip's source window from either edge. Negative [deltaUs]
     * extends the window back out, up to the source file's real length.
     */
    fun trimVideoClip(id: String, fromStart: Boolean, deltaUs: Long) {
        if (deltaUs == 0L) return
        val clip = videoClips.firstOrNull { it.id == id } ?: return
        val available = VideoStore.durationUs(File(clip.sourcePath))
            .takeIf { it > 0L } ?: clip.endUs
        var start = clip.startUs
        var end = clip.endUs
        if (fromStart) {
            start = (start + deltaUs).coerceIn(0L, end - MIN_CLIP_US)
        } else {
            end = (end + deltaUs).coerceIn(start + MIN_CLIP_US, available)
        }
        if (start == clip.startUs && end == clip.endUs) return
        pushVideoHistory()
        videoClips = packVideoClips(
            videoClips.map {
                if (it.id == id) it.copy(startUs = start, endUs = end) else it
            }
        )
        videoPlayheadUs = videoPlayheadUs.coerceIn(0L, totalVideoDurationUs)
        rebuildPreview(120L)
    }

    /** Removes a clip; the remaining clips close the gap. */
    fun removeVideoClip(id: String) {
        if (videoClips.size <= 1) {
            statusMessage = "Keep at least one clip on the timeline"
            return
        }
        if (videoClips.none { it.id == id }) return
        pushVideoHistory()
        videoClips = packVideoClips(videoClips.filterNot { it.id == id })
        videoPlayheadUs = videoPlayheadUs.coerceIn(0L, totalVideoDurationUs)
        rebuildPreview(120L)
    }

    /** Copies a clip in place so the same shot can be reused quickly. */
    fun duplicateVideoClip(id: String) {
        val index = videoClips.indexOfFirst { it.id == id }
        if (index < 0) return
        pushVideoHistory()
        val copy = videoClips[index].copy(
            id = java.util.UUID.randomUUID().toString(),
            timelineStartUs = -1L
        )
        val list = videoClips.toMutableList()
        list.add(index + 1, copy)
        videoClips = packVideoClips(list)
        rebuildPreview(120L)
    }

    /** Imports another video and appends it to the timeline. */
    fun addVideoClip(uri: Uri) {
        viewModelScope.launch {
            val file = VideoStore.import(getApplication(), uri)
            val length = VideoStore.durationUs(file)
            if (length <= 0L) {
                statusMessage = "That video could not be read"
                return@launch
            }
            ensureScrubCopy(file.absolutePath, length)
            pushVideoHistory()
            videoClips = packVideoClips(
                videoClips + TimelineClip(
                    sourcePath = file.absolutePath,
                    startUs = 0L,
                    endUs = length,
                    timelineStartUs = -1L
                )
            )
            videoDurationUs = videoClips.sumOf { it.durationUs }
            rebuildPreview()
        }
    }

    /** Imports an audio file to replace the source videos' own sound. */
    fun addAudioClip(uri: Uri) {
        viewModelScope.launch {
            val file = runCatching { VideoStore.import(getApplication(), uri) }
                .getOrElse {
                    statusMessage = "Could not add that audio file"
                    return@launch
                }
            val length = VideoStore.durationUs(file)
            val window = if (length > 0L) length else videoDurationUs
            pushVideoHistory()
            // A soundtrack replaces the source videos' sound. Per-clip flags
            // keep this reversible and let the user unmute one clip later.
            videoClips = videoClips.map { it.copy(muted = true) }
            audioClips = audioClips + TimelineClip(
                sourcePath = file.absolutePath,
                kind = TimelineClipKind.AUDIO,
                startUs = 0L,
                endUs = window.coerceAtLeast(MIN_CLIP_US * 2),
                timelineStartUs = 0L
            )
            // The video clips just became muted, so the preview segments must
            // pick that up immediately.
            rebuildPreview()
            statusMessage = if (window > videoDurationUs) {
                "Audio added — trim it to the video length if needed"
            } else {
                "Audio added — original video sound muted"
            }
        }
    }

    /** Toggles the sound of one video clip without touching added audio. */
    fun toggleVideoClipMute(id: String) {
        pushVideoHistory()
        videoClips = videoClips.map {
            if (it.id == id) it.copy(muted = !it.muted) else it
        }
        rebuildPreview()
    }

    /**
     * Applies or clears a CapCraft catalogue effect on one video clip.
     * Passing null returns the clip to the native renderer.
     */
    fun setClipEffect(
        id: String,
        effectId: String?,
        intensity: Float? = null,
        intensityKey: String? = null,
    ) {
        pushVideoHistory()
        videoClips = videoClips.map {
            if (it.id == id) {
                it.copy(
                    effectId = effectId,
                    effectIntensity = intensity,
                    effectIntensityKey = intensityKey,
                )
            } else it
        }
        rebuildPreview()
    }

    /** Shortens the added audio window from one side by [deltaUs]. */
    fun trimAudioClip(id: String, fromStart: Boolean, deltaUs: Long = 1_000_000L) {
        val clip = audioClips.firstOrNull { it.id == id } ?: return
        val available = VideoStore.durationUs(File(clip.sourcePath))
            .takeIf { it > 0L } ?: clip.endUs
        val minLength = MIN_CLIP_US * 2
        var start = clip.startUs
        var end = clip.endUs
        if (fromStart) {
            start = (start + deltaUs).coerceAtMost(end - minLength)
        } else {
            end = (end - deltaUs).coerceAtLeast(start + minLength)
        }
        start = start.coerceAtLeast(0L)
        end = end.coerceAtMost(available)
        if (start == clip.startUs && end == clip.endUs) return
        pushVideoHistory()
        audioClips = audioClips.map {
            if (it.id == id) it.copy(startUs = start, endUs = end) else it
        }
    }

    /** Moves an added soundtrack along the timeline, independently of video. */
    fun moveAudioClip(id: String, proposedStartUs: Long) {
        val clip = audioClips.firstOrNull { it.id == id } ?: return
        val maxStart = (totalVideoDurationUs - clip.durationUs).coerceAtLeast(0L)
        val start = proposedStartUs.coerceIn(0L, maxStart)
        if (start == clip.effectiveTimelineStartUs) return
        pushVideoHistory()
        audioClips = audioClips.map {
            if (it.id == id) it.copy(timelineStartUs = start) else it
        }
    }

    fun removeAudioClip(id: String) {
        if (audioClips.none { it.id == id }) return
        pushVideoHistory()
        audioClips = audioClips.filterNot { it.id == id }
    }

    fun undoVideoEdit() {
        val previous = videoUndo.removeLastOrNull() ?: return
        videoRedo.addLast(snapshot())
        restoreVideoSnapshot(previous)
        updateVideoHistoryFlags()
    }

    fun redoVideoEdit() {
        val next = videoRedo.removeLastOrNull() ?: return
        videoUndo.addLast(snapshot())
        restoreVideoSnapshot(next)
        updateVideoHistoryFlags()
    }

    fun stitchVideoClips() {
        if (isStitching || videoClips.size < 2) return
        // Stitch is just another undo step: keep the whole history so Undo
        // walks back through the pre-stitch cuts and reorders too.
        val before = snapshot()
        val history = videoUndo.toList()
        val future = videoRedo.toList()
        viewModelScope.launch {
            isStitching = true
            val app = getApplication<Application>()
            val out = File(app.cacheDir, "joined_${System.currentTimeMillis()}.mp4")
            val result = VideoTranscoder.stitch(app, videoClips, out)
            isStitching = false
            result.onSuccess {
                val file = it
                videoSourcePath = file.absolutePath
                videoUri = Uri.fromFile(file)
                val duration = VideoStore.durationUs(file)
                videoDurationUs = duration
                videoClips = listOf(
                    TimelineClip(
                        sourcePath = file.absolutePath,
                        startUs = 0L,
                        endUs = duration,
                        timelineStartUs = 0L
                    )
                )
                audioClips = emptyList()
                videoPlayheadUs = 0L
                // Rebuild the stack: every earlier edit stays undoable, with
                // the unstitched state as the newest entry.
                videoUndo.clear()
                videoUndo.addAll(history)
                videoUndo.addLast(before)
                videoRedo.clear()
                videoRedo.addAll(future)
                updateVideoHistoryFlags()
                // The stitched file IS the new preview; cancel any rebuild.
                previewJob?.cancel()
                previewGeneration++
                videoPreviewSegments = listOf(VideoPreviewSegment(file.absolutePath, 0L, duration))
                isPreparingPreview = false
                statusMessage = "Clips joined"
            }.onFailure { error ->
                statusMessage = "Could not join clips: ${error.message ?: "unsupported video"}"
            }
        }
    }

    var isSavingVideo by mutableStateOf(false)
        private set

    /** Incremented after a new media file is written so the gallery reloads. */
    var mediaRefreshToken by mutableStateOf(0)
        private set

    /** 0..1 while the transcoder is running, for the in-app progress panel. */
    var saveProgress by mutableStateOf(0f)
        private set

    private var exportToken = 0L

    init {
        // Service and UI now share one process: observe its state directly.
        viewModelScope.launch {
            VideoExportService.state.collect { state ->
                if (state.token != exportToken) return@collect
                if (state.running) {
                    isSavingVideo = true
                    saveProgress = state.progress
                } else if (state.completed) {
                    isSavingVideo = false
                    saveProgress = if (state.success) 1f else state.progress
                    if (state.success) mediaRefreshToken++
                    statusMessage = state.message
                }
            }
        }
    }

    /** Exports through the foreground service — there is no in-app fallback. */
    fun saveVideoToGallery() {
        if (isSavingVideo || videoClips.isEmpty()) return
        val app = getApplication<Application>()
        val request = VideoExportRequest(
            videoClips = videoClips.toList(),
            audioClips = audioClips.toList()
        )
        val token = System.currentTimeMillis()
        exportToken = token
        isSavingVideo = true
        saveProgress = 0f
        if (!VideoExportService.start(app, request, token)) {
            isSavingVideo = false
            statusMessage = "Could not start the background export service"
        }
    }

    /** Asks the foreground service to stop the current export. */
    fun cancelVideoExport() {
        val app = getApplication<Application>()
        runCatching {
            app.sendBroadcast(
                Intent(VideoExportService.ACTION_CANCEL).setPackage(app.packageName)
            )
        }
        isSavingVideo = false
        saveProgress = 0f
        statusMessage = "Export cancelled"
    }

    // ---------------------------------------------------------- video drafts

    /** Consumes the pending CapCraft editor launch, if any. */
    fun takeCapcraftLaunch(): String? {
        val draft = capcraftLaunchDraft ?: return null
        capcraftLaunchDraft = null
        return draft
    }
    /** Hands the current draft to the CapCraft editor bridge and leaves the gallery. */
    fun takeVideoEditorLaunch(): String? {
        if (!showVideoEditor) return null
        showVideoEditor = false
        return Json.encodeToString(currentVideoDraft())
    }
    private fun currentVideoDraft(): VideoDraft {
        val name = videoSourcePath?.let { File(it).nameWithoutExtension } ?: "Video"
        return VideoDraft(
            id = videoDraftId ?: java.util.UUID.randomUUID().toString(),
            name = name,
            videoClips = videoClips,
            audioClips = audioClips,
            engineProjectPath = videoEngineProjectPath,
            engineDocument = videoEngineDocument,
        )
    }

    private fun scheduleVideoAutosave() {
        if (videoClips.isEmpty()) return
        videoAutosaveJob?.cancel()
        videoAutosaveJob = viewModelScope.launch {
            delay(VIDEO_AUTOSAVE_DELAY_MS)
            val draft = currentVideoDraft()
            VideoDraftStore.save(getApplication(), draft)
            videoDraftId = draft.id
        }
    }

    fun flushVideoDraft() {
        videoAutosaveJob?.cancel()
        if (videoClips.isEmpty()) return
        viewModelScope.launch {
            val draft = currentVideoDraft()
            VideoDraftStore.save(getApplication(), draft)
            videoDraftId = draft.id
        }
    }

    fun saveVideoDraftNow() {
        flushVideoDraft()
        statusMessage = "Draft saved"
    }

    private companion object {
        const val MIN_CLIP_US = 150_000L
        const val VIDEO_AUTOSAVE_DELAY_MS = 800L
    }

    fun openNewProjectChooser() {
        showNewProject = true
    }

    fun closeNewProject() {
        showNewProject = false
    }

    /**
     * Starts a blank project on a solid canvas.
     *
     * The colour becomes a real image file on disk rather than a flag on the
     * state, so the project saves, restores and exports through exactly the
     * same path as a picked photo.
     */
    fun startBlankProject(colour: ProjectStore.BlankColour) {
        showNewProject = false
        showProjects = false
        viewModelScope.launch {
            val file = ProjectStore.createBlank(getApplication(), colour)
            val name = "${colour.label} canvas"
            // Deliberately not written to the projects grid yet: a blank canvas
            // has no edits, and autosave treats an unedited state as nothing
            // worth keeping. The project appears once the user actually
            // changes something, which is the behaviour they already expect
            // from undoing back to the original.
            repository.adoptBlankSource(getApplication(), file, name)
        }
    }

    /**
     * Debounced autosave.
     *
     * Every state change restarts a short timer rather than writing
     * immediately, so dragging an adjustment slider does not hammer the disk
     * with a JSON file per frame. A crash loses at most the last
     * [AUTOSAVE_DELAY_MS] of work instead of the whole session.
     */
    private var autosaveJob: Job? = null

    private fun scheduleAutosave() {
        if (repository.currentState().isDefault) return
        autosaveJob?.cancel()
        autosaveJob = viewModelScope.launch {
            delay(AUTOSAVE_DELAY_MS)
            repository.autosave(getApplication())
        }
    }

    /**
     * Writes any pending work immediately.
     *
     * Called when the editor is left, so closing the app deliberately does not
     * race the debounce timer.
     */
    fun flushAutosave() {
        autosaveJob?.cancel()
        autosaveJob = viewModelScope.launch {
            repository.autosave(getApplication())
        }
    }

    /** Stops a queued autosave from racing an in-place file overwrite. */
    private fun cancelPendingAutosave() {
        autosaveJob?.cancel()
        autosaveJob = null
    }

    var videoDrafts by mutableStateOf<List<VideoDraft>>(emptyList())
        private set

    private suspend fun refreshProjects() {
        isLoadingProjects = true
        projects = ProjectStore.list(getApplication())
        videoDrafts = VideoDraftStore.list(getApplication())
        isLoadingProjects = false
    }

    /** Reopens a video draft with all its cuts intact. */
    fun openVideoDraft(id: String) {
        viewModelScope.launch {
            val draft = videoDrafts.firstOrNull { it.id == id }
                ?: VideoDraftStore.list(getApplication()).firstOrNull { it.id == id }
                ?: return@launch
            val path = draft.videoClips.firstOrNull()?.sourcePath
            if (path == null || !File(path).exists()) {
                statusMessage = "That draft's source file is missing"
                return@launch
            }
            videoSourcePath = path
            videoUri = Uri.fromFile(File(path))
            videoClips = packVideoClips(draft.videoClips)
            // Re-adopt any cached scrub copies; start missing ones in background.
            if (!EditorFlavor.USE_CAPCRAFT_EDITOR) videoClips.map { it.sourcePath }.distinct().forEach { source ->
                val length = runCatching {
                    VideoStore.durationUs(File(source))
                }.getOrDefault(0L)
                if (length > 0L) ensureScrubCopy(source, length)
            }
            audioClips = normalizeAudioClips(draft.audioClips)
            videoDurationUs = draft.videoClips.sumOf { it.durationUs }
            videoPlayheadUs = 0L
            videoUndo.clear()
            videoRedo.clear()
            updateVideoHistoryFlags()
            videoDraftId = draft.id
            videoEngineProjectPath = draft.engineProjectPath
            videoEngineDocument = draft.engineDocument
            rebuildPreview()
            showProjects = false
            showGallery = false
            showTemplates = false
            if (EditorFlavor.USE_CAPCRAFT_EDITOR) {
                val draft = Json.encodeToString(currentVideoDraft())
                CapCraftEditorBridge.attach(getApplication())
                CapCraftEditorActivity.launch(getApplication(), draft, "", CapCraftEditorBridge.projectPathFor(draft))
            } else {
                showVideoEditor = true
            }
        }
    }

    /** Deletes a video draft. Files belonging to the open draft are kept. */
    fun deleteVideoDraft(id: String) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val draft = VideoDraftStore.list(app).firstOrNull { it.id == id }
            // Never pull the files out from under a session still using them.
            if (videoDraftId != id && draft != null) {
                (draft.videoClips.map { it.sourcePath } + draft.audioClips.map { it.sourcePath })
                    .distinct()
                    .forEach { runCatching { File(it).delete() } }
            }
            VideoDraftStore.delete(app, id)
            videoDrafts = VideoDraftStore.list(app)
            statusMessage = "Video draft deleted"
        }
    }

    fun openProjects() {
        showProjects = true
        viewModelScope.launch { refreshProjects() }
    }

    fun closeProjects() {
        showProjects = false
    }

    /** Opens a saved project, replacing whatever is currently open. */
    fun openProject(id: String) {
        viewModelScope.launch {
            val project = ProjectStore.load(getApplication(), id) ?: run {
                statusMessage = "That project could not be opened"
                refreshProjects()
                return@launch
            }
            if (!ProjectStore.sourceExists(project)) {
                statusMessage = "The original image for that project is missing"
                return@launch
            }
            showProjects = false
            repository.openProject(getApplication(), project)
            syncFilterState()
            syncColorGrade()
        }
    }

    fun deleteProject(id: String) {
        viewModelScope.launch {
            repository.deleteProject(getApplication(), id)
            refreshProjects()
        }
    }

    private val _shareRequest = MutableStateFlow<Uri?>(null)
    val shareRequest: kotlinx.coroutines.flow.StateFlow<Uri?> = _shareRequest

    // ---------------------------------------------------------- text layers

    /** Which text object the panel is editing, or null. */
    var activeTextId by mutableStateOf<String?>(null)
        private set

    /**
     * True while the stage is sampling a colour from the photo.
     *
     * Held here rather than in the panel because it changes what the *preview*
     * does, and the panel does not own the preview. Cleared whenever the
     * selected text changes, so switching objects never leaves the stage
     * armed for sampling when the user expects to be able to drag.
     */
    var eyedropperActive by mutableStateOf(false)
        private set

    fun setEyedropper(on: Boolean) {
        eyedropperActive = on
    }

    fun addText(): String? {
        val id = repository.addText()
        if (id != null) {
            activeTextId = id
            eyedropperActive = false
        }
        return id
    }

    fun selectText(id: String) {
        activeTextId = id
        eyedropperActive = false
    }

    fun setTextContent(id: String, text: String) = repository.setTextContent(id, text)
    fun setTextSize(id: String, f: Float) = repository.setTextSize(id, f)
    fun setTextOffset(id: String, x: Float, y: Float) = repository.setTextOffset(id, x, y)
    fun setTextRotation(id: String, d: Float) = repository.setTextRotation(id, d)
    fun setTextColor(id: String, argb: Long) = repository.setTextColor(id, argb)
    fun setTextFont(id: String, key: String) = repository.setTextFont(id, key)
    fun setTextBold(id: String, bold: Boolean) = repository.setTextStyle(id, bold = bold)
    fun setTextItalic(id: String, italic: Boolean) = repository.setTextStyle(id, italic = italic)
    fun setTextOpacity(id: String, o: Float) = repository.setTextOpacity(id, o)
    fun setTextVisible(id: String, visible: Boolean) = repository.setTextVisible(id, visible)
    fun resetText(id: String) = repository.resetText(id)

    /**
     * Live transform during a drag or pinch.
     *
     * Goes through the repository's no-history path, so a whole gesture costs
     * one undo step rather than one per pointer event.
     */
    fun setLayerTransformLive(id: String, x: Float, y: Float, scale: Float, deg: Float) =
        repository.setLayerTransformLive(id, x, y, scale, deg)

    fun setTextTransformLive(id: String, x: Float, y: Float, fraction: Float, deg: Float) =
        repository.setTextTransformLive(id, x, y, fraction, deg)

    fun endTransformGesture(label: String) = repository.endTransformGesture(label)

    fun removeText(id: String) {
        repository.removeText(id)
        if (activeTextId == id) activeTextId = null
    }

    // ------------------------------------------------------------------ draw

    /** The colour the brush and the fill both use. */
    var drawColor by mutableStateOf(0xFF000000L)
        private set

    var drawBrushKey by mutableStateOf(DrawBrushes.DEFAULT_KEY)
        private set

    /**
     * Brush width as a fraction of the image's shorter edge.
     *
     * Stored as a fraction rather than as dp so the stroke keeps its visual
     * weight on any photo size and at export resolution.
     */
    var drawWidthFraction by mutableStateOf(0.012f)
        private set

    /** True to erase instead of painting. */
    var drawErase by mutableStateOf(false)
        private set

    var drawOpacity by mutableStateOf(1f)
        private set

    /**
     * True while the fill tool is armed.
     *
     * A mode rather than a separate button because both write with the same
     * colour, and switching between them is exactly one tap.
     */
    var drawFillMode by mutableStateOf(false)
        private set

    /**
     * Separate from the text eyedropper.
     *
     * Both sample the same flattened preview, but they write to different
     * targets - a text colour and the brush colour - so sharing the flag
     * would mean arming one silently armed the other.
     */
    var drawEyedropperActive by mutableStateOf(false)
        private set

    /** Id of the stroke currently being drawn, while a gesture is in flight. */
    var liveStrokeId: String? = null
        private set

    val drawStrokeCount: Int get() = repository.strokeCount
    val hasDrawing: Boolean get() = repository.hasDrawing

    fun setBrushColor(argb: Long) {
        drawColor = argb
        // Repainting existing marks when the colour changes is what people
        // expect from a drawing app: pick a new colour, everything you drew
        // takes it.
        if (repository.hasDrawing) repository.recolourDrawing(argb)
    }

    fun setDrawBrush(key: String) {
        drawBrushKey = key
    }

    fun setDrawWidth(fraction: Float) {
        drawWidthFraction = fraction.coerceIn(0.0015f, 0.5f)
    }

    fun setErasing(on: Boolean) {
        drawErase = on
        if (on) drawFillMode = false
    }

    fun setFillArmed(on: Boolean) {
        drawFillMode = on
        if (on) {
            drawErase = false
            drawEyedropperActive = false
        }
    }

    fun setBrushOpacity(value: Float) {
        drawOpacity = value.coerceIn(0f, 1f)
    }

    fun setDrawEyedropper(on: Boolean) {
        drawEyedropperActive = on
        if (on) drawFillMode = false
    }

    fun clearDrawing() = repository.clearDrawing()

    /** Called once when a drawing gesture starts. */
    fun beginStroke(): String {
        val id = java.util.UUID.randomUUID().toString()
        liveStrokeId = id
        repository.addStroke(
            DrawStroke(
                id = id,
                color = drawColor,
                widthFraction = drawWidthFraction,
                brushKey = drawBrushKey,
                erase = drawErase,
                opacity = drawOpacity
            )
        )
        return id
    }

    fun extendStroke(id: String, points: List<StrokePoint>) =
        repository.appendStrokePoints(id, points)

    fun endStroke() {
        liveStrokeId = null
    }

    /** Fills the region around a normalised point in image space. */
    fun fillAt(x: Float, y: Float) {
        repository.addFill(
            DrawFill(
                id = java.util.UUID.randomUUID().toString(),
                x = x, y = y,
                color = drawColor,
                opacity = drawOpacity
            )
        )
    }

    /** Colour sampled from the preview by the draw eyedropper. */
    fun applyDrawSample(argb: Long) = setBrushColor(argb)

    private var exportBitmap: Bitmap? = null

    /**
     * Dimensions of the uncropped crop canvas (the frame the overlay sits on).
     * Used only to convert fractions to full-resolution pixels on commit.
     */
    private fun cropCanvasSize(): Pair<Int, Int>? {
        val bmp = preview.value.cropBase ?: return null
        return bmp.width to bmp.height
    }

    // ------------------------------------------------------------- actions

    /**
     * Set when the current image was opened via the gallery, so Back returns
     * to the gallery instead of the editor home screen.
     */
    private var returnToGalleryAfterClose = false

    /**
     * URI of the image the user was last viewing, or null. Set when the user
     * taps the gallery's edit action, so returning there reopens the viewer
     * on the exact image that was being edited rather than the grid.
     */
    var resumeViewerUri: Uri? = null
        private set

    /**
     * Opens [uri] in the editor. When [returnToGallery] is true, closing the
     * image (Back or the top bar's back arrow) lands back in the gallery
     * rather than the editor home screen.
     */
    fun openImage(uri: Uri, returnToGallery: Boolean = false) {
        // Opening a photo is always a request to see the editor, whichever
        // tab it came from — the share intent, the picker, or the gallery.
        showGallery = false
        returnToGalleryAfterClose = returnToGallery
        resumeViewerUri = if (returnToGallery) uri else null
        viewModelScope.launch {
            repository.open(getApplication(), uri)
            syncFilterState()
            syncColorGrade()
        }
    }

    /** Clears the one-shot viewer-resume signal consumed by the gallery. */
    fun clearResumeViewerUri() {
        resumeViewerUri = null
    }

    /** True when an image is open, so Back should return to the picker. */
    val hasImage: Boolean get() = preview.value.bitmap != null

    /** Closes the open image and returns to the empty picker screen. */
    fun closeImage() {
        cropSession = null
        showExportSheet = false
        isComparing = false
        // Write any debounced work out before the state is torn down, or the
        // last few seconds of edits are lost.
        flushAutosave()
        repository.close()
        syncFilterState()
        syncColorGrade()
        // If the user came from the gallery, go back to it rather than to the
        // editor's empty state — the gallery is a separate destination, not
        // a hidden route inside the editor.
        if (returnToGalleryAfterClose) {
            returnToGalleryAfterClose = false
            showGallery = true
        }
    }

    fun selectTool(tool: EditorTool) {
        activeTool = tool
        // A collapsed panel is a deliberate choice about viewing the photo, so
        // it survives switching tools rather than springing open every time.
        // Tells the renderer to produce the uncropped geometry render. Both
        // crop and tap-to-select need it: the crop overlay sits on it, and
        // taps are recorded against the full uncropped frame so a later crop
        // does not invalidate the selection.
        val needsUncropped = tool == EditorTool.CROP || tool == EditorTool.TAP_SELECT
        repository.activeToolIsCrop = needsUncropped
        if (needsUncropped) {
            // Re-render so cropBase becomes available.
            repository.refresh()
        }
        if (tool != EditorTool.CROP) {
            // Leaving crop mode ends the crop session.
            cropSession = null
        } else {
            // Entering crop mode seeds the session from the stored crop.
            cropSession = currentCropSelection()
        }
    }

    fun selectAdjustment(kind: AdjustmentKind) {
        activeAdjustment = kind
    }

    fun selectFilter(id: String) {
        activeFilterId = id
        repository.setFilter(id)
    }

    fun beginFilterStrengthEdit() = repository.beginFilterStrengthGesture()

    fun onFilterStrengthChange(v: Float) {
        val value = v.coerceIn(0f, 1f)
        repository.updateFilterStrengthLive(value)
        filterStrength = value
    }

    fun endFilterStrengthEdit() {
        repository.endFilterStrengthGesture()
        syncFilterState()
    }

    /** Re-reads filter fields after anything that can replace the edit state. */
    fun syncFilterState() {
        val s = repository.currentState()
        activeFilterId = s.filterId
        filterStrength = s.filterStrength
    }

    fun onSliderChange(kind: AdjustmentKind, value: Float) {
        repository.setAdjustment(kind, value)
    }

    fun onSliderRelease() {
        repository.commitAdjustmentGesture()
    }

    fun resetAdjustments() = repository.resetAdjustments()

    fun resetAll() {
        repository.resetAll()
        syncFilterState()
        syncColorGrade()
    }

    // ------------------------------------------------------- colour grading

    fun currentColorGrade(): ColorGrade = colorGrade

    fun beginColorEdit(label: String) = repository.beginColorGesture(label)

    fun endColorEdit() {
        repository.endColorGesture()
        syncColorGrade()
    }

    fun onLevelsChange(channel: CurveChannel, levels: Levels) {
        repository.updateLevelsLive(channel, levels)
        syncColorGrade()
    }

    fun onHslChange(adj: HslAdjustments) {
        repository.updateHslLive(adj)
        syncColorGrade()
    }

    fun onSelectiveChange(sc: SelectiveColor) {
        repository.updateSelectiveColorLive(sc)
        syncColorGrade()
    }

    fun resetColorGrade() {
        repository.resetColorGrade()
        syncColorGrade()
    }

    /** Press-and-hold compare against the untouched original. */
    fun toggleComparing(held: Boolean) {
        isComparing = held
    }

    fun rotateLeft() = repository.rotate(-1)
    fun rotateRight() = repository.rotate(1)
    fun flipHorizontal() = repository.flip(FlipAxis.HORIZONTAL)
    fun flipVertical() = repository.flip(FlipAxis.VERTICAL)

    fun setStraighten(deg: Float) = repository.setStraighten(deg)

    fun setAspect(preset: AspectPreset) {
        repository.setAspect(preset)
        // A preset replaces the crop outright, so the session must follow.
        cropSession = currentCropSelection()
    }

    // ---------------------------------------------------------- crop drags

    fun beginCrop() = repository.beginCropGesture()

    /**
     * Authoritative crop selection while the crop tool is open.
     *
     * The overlay used to round-trip every drag frame through the repository as
     * full-resolution pixels, then back to fractions. On a 4096px photo a
     * 6%-tall crop is only ~245px, so each round trip quantised the selection
     * and the frame visibly shrank as you tried to make it smaller.
     *
     * Holding the selection here as fractions — and only converting to pixels
     * when the user lets go — keeps the drag exact.
     */
    private var cropSession: CropSelection? = null

    /** The selection the crop overlay should display. */
    fun activeCropSelection(): CropSelection =
        cropSession ?: currentCropSelection()

    fun updateCrop(sel: CropSelection) {
        cropSession = sel
        val (w, h) = cropFullSize() ?: return
        repository.updateCropLive(sel.toCropRect(w, h))
    }

    fun commitCrop(sel: CropSelection) {
        cropSession = sel
        val (w, h) = cropFullSize() ?: return
        repository.updateCropLive(sel.toCropRect(w, h))
        repository.endCropGesture()
    }

    /**
     * The crop canvas in FULL-RESOLUTION pixels.
     *
     * The overlay works in fractions of the *downscaled* crop canvas, but the
     * stored rect is full-resolution — that is what the renderer and
     * `setAspect` assume, and what export needs.
     *
     * Converting fractions against the downscaled canvas instead stored a
     * 1440px-space rect into a field read as 4096px-space. The renderer then
     * rescaled it by 1440/4096, so the applied crop was a small region near the
     * origin, nowhere near the box the user had drawn.
     */
    private fun cropFullSize(): Pair<Int, Int>? {
        val (cw, ch) = cropCanvasSize() ?: return null
        if (cw <= 0 || ch <= 0) return null

        val fullW = repository.geometryWidthForCrop()
        if (fullW <= 0) return null

        val fullH = (fullW.toFloat() * ch.toFloat() / cw.toFloat()).roundToInt()
        if (fullH <= 0) return null
        return fullW to fullH
    }

    /**
     * Current crop as a fractional selection.
     *
     * The stored rect is in FULL-RESOLUTION pixels, while the overlay works in
     * fractions of the downscaled crop canvas. Dividing one by the other
     * directly produced values greater than 1, which fed an out-of-range
     * selection back into the drag maths and crashed the app.
     */
    fun currentCropSelection(): CropSelection {
        val (fullW, fullH) = cropFullSize() ?: return CropSelection.FULL
        val crop = repository.currentState().crop ?: return CropSelection.FULL
        return crop.toSelection(fullW, fullH)
    }

    fun resetCrop() {
        repository.update({ it.copy(crop = null) }, "Reset crop")
        cropSession = CropSelection.FULL
    }

    /**
     * Which aspect chip should look selected.
     *
     * Free when there is no crop, otherwise the preset whose ratio matches the
     * current crop within tolerance. A hand-dragged crop reports Free, since it
     * no longer corresponds to any preset.
     */
    fun activeAspectPreset(): AspectPreset {
        val (w, h) = cropCanvasSize() ?: return AspectPreset.FREE
        if (w <= 0 || h <= 0) return AspectPreset.FREE

        val crop = repository.currentState().crop ?: return AspectPreset.FREE
        // Compare the cropped pixel span against the canvas, not the source,
        // because the stored rect is in full-resolution pixels.
        val baseW = repository.geometryWidthForCrop()
        if (baseW <= 0) return AspectPreset.FREE

        val scale = baseW.toFloat() / w.toFloat()
        val croppedW = (crop.right - crop.left) * scale
        val croppedH = (crop.bottom - crop.top) * scale
        if (croppedW <= 0f || croppedH <= 0f) return AspectPreset.FREE

        val ratio = croppedW / croppedH
        return AspectPreset.entries.firstOrNull { p ->
            p.ratio != null && kotlin.math.abs(p.ratio - ratio) < 0.02f
        } ?: AspectPreset.FREE
    }

    fun undo() {
        repository.undo()
        syncFilterState()
        syncColorGrade()
    }

    fun redo() {
        repository.redo()
        syncFilterState()
        syncColorGrade()
    }

    // ---------------------------------------------------------- cutout taps

    /** Current background-removal selection. */
    fun currentCutout(): CutoutState = repository.currentState().cutout

    fun addTap(x: Float, y: Float) = repository.addTap(x, y)

    /** Starts a fresh selection from a single tap. */
    fun replaceTap(x: Float, y: Float) = repository.addTap(x, y, replace = true)

    /**
     * Handles a tap on the photo.
     *
     * A long press restarts the selection, a plain tap extends it, but the
     * first tap of a fresh selection always replaces so the user does not have
     * to clear before starting again.
     */
    fun selectAt(x: Float, y: Float, replace: Boolean) {
        val existing = repository.currentState().cutout
        if (replace || !existing.isActive) {
            replaceTap(x, y)
        } else {
            addTap(x, y)
        }
    }

    fun clearCutout() = repository.clearCutout()

    fun setKeepSubject(keep: Boolean) = repository.setCutoutKeepSubject(keep)

    fun setCutoutThreshold(v: Float) = repository.setCutoutThreshold(v)

    fun setCutoutFeather(v: Float) = repository.setCutoutFeather(v)

    // --------------------------------------------------------- image layers

    /** Which layer the panel is editing, or null when the stack is empty. */
    var activeLayerId by mutableStateOf<String?>(null)
        private set

    /**
     * The layer currently selected for editing, or null.
     *
     * Callers pass [ImageLayer] down as a composable parameter rather than
     * calling an accessor here. Reading `preview.value` inside a composable
     * does not register a snapshot read, so the UI silently stopped
     * recomposing; taking the stack from the collected state in
     * `EditorScreen` and passing it in is what makes the controls live.
     */
    fun setActiveLayer(id: String?) {
        activeLayerId = id
    }

    fun addLayer(uri: Uri) {
        viewModelScope.launch {
            repository.addLayer(getApplication(), uri)
            // Select whatever was just added so its transform is editable.
            activeLayerId = repository.currentLayers().lastOrNull()?.id
        }
    }

    fun selectLayer(id: String) {
        activeLayerId = id
    }

    fun setLayerScale(id: String, v: Float) = repository.setLayerScale(id, v)
    fun setLayerOffset(id: String, x: Float, y: Float) = repository.setLayerOffset(id, x, y)
    fun setLayerRotation(id: String, d: Float) = repository.setLayerRotation(id, d)
    fun setLayerOpacity(id: String, v: Float) = repository.setLayerOpacity(id, v)
    fun setLayerVisible(id: String, v: Boolean) = repository.setLayerVisible(id, v)
    fun resetLayer(id: String) = repository.resetLayer(id)
    fun removeLayer(id: String) {
        repository.removeLayer(id)
        if (activeLayerId == id) {
            activeLayerId = repository.currentLayers().lastOrNull()?.id
        }
    }

    fun bringLayerToFront(id: String) = repository.bringLayerToFront(id)
    fun sendLayerToBack(id: String) = repository.sendLayerToBack(id)

    fun currentAdjustments(): Adjustments = repository.currentState().adjustments

    fun currentState(): EditState = repository.currentState()

    // -------------------------------------------------------------- export

    fun openExportSheet() {
        showExportSheet = true
    }

    fun closeExportSheet() {
        showExportSheet = false
    }

    fun chooseExportFormat(format: ExportFormat) {
        exportFormat = format
    }

    fun chooseExportQuality(q: Int) {
        exportQuality = q.coerceIn(1, 100)
    }

    fun saveToGallery() {
        if (isExporting) return
        viewModelScope.launch {
            isExporting = true
            val bitmap = repository.renderForExport()
            if (bitmap == null) {
                statusMessage = "Nothing to export"
                isExporting = false
                return@launch
            }
            exportBitmap = bitmap
            val settings = ExportSettings(
                format = exportFormat,
                quality = exportQuality,
                fileName = preview.value.info?.displayName?.substringBeforeLast('.')
            )
            val uri = exporter.saveToGallery(bitmap, settings)
            isExporting = false
            showExportSheet = false
            statusMessage = if (uri != null) {
                "Saved to gallery"
            } else {
                "Could not write the file"
            }
        }
    }

    /**
     * Legacy projects were saved before we recorded the media URI. If the
     * display name is a real filename and matches exactly one gallery image,
     * that is a safe way back to the original file. Ambiguity means we do not
     * guess — overwriting the wrong photo would be much worse.
     */
    private fun findMediaUriByName(name: String?): Uri? {
        if (name == null || !name.contains('.')) return null
        val cursor = getApplication<Application>().contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.DISPLAY_NAME} = ?",
            arrayOf(name),
            null
        ) ?: return null
        return cursor.use {
            if (it.count != 1 || !it.moveToFirst()) return@use null
            val id = it.getLong(it.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
            ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
        }
    }

    /** Matches the source file's format so an overwrite never changes its type. */
    private fun sourceFormat(): ExportFormat {
        val name = preview.value.info?.displayName.orEmpty()
        val mime = preview.value.info?.mimeType.orEmpty()
        return when {
            name.endsWith(".png", true) || mime == "image/png" -> ExportFormat.PNG
            name.endsWith(".webp", true) || mime == "image/webp" -> ExportFormat.WEBP
            else -> ExportFormat.JPEG
        }
    }

    /**
     * Saves the edit back into its source: the image file for a photo, or the
     * saved project for one opened from Projects.
     */
    fun saveOver() {
        if (isExporting) return

        // A saved project has two files: its app-private copy (what a reopened
        // project loads) and the real gallery photo it came from. Overwrite
        // both, then flatten the session so the old edits are not re-applied.
        if (repository.projectId != null) {
            val projectFile = repository.currentSourceFile()
            if (projectFile == null) {
                statusMessage = "This project has no source file to overwrite"
                return
            }
            // Recorded when the photo was first opened, then carried through
            // every autosave — so it is still there on a later visit.
            val mediaUri = repository.currentSourceUri()?.let { raw ->
                runCatching { Uri.parse(raw) }.getOrNull()
            } ?: findMediaUriByName(preview.value.info?.displayName)
            cancelPendingAutosave()
            viewModelScope.launch {
                isExporting = true
                val bitmap = repository.renderForExport()
                if (bitmap == null) {
                    statusMessage = "Nothing to save"
                    isExporting = false
                    return@launch
                }
                val settings = ExportSettings(
                    format = sourceFormat(),
                    quality = exportQuality,
                    fileName = projectFile.nameWithoutExtension
                )

                // The private copy must always be written: it is the source a
                // reopened project actually loads.
                val copyOk = exporter.saveOver(Uri.fromFile(projectFile), bitmap, settings)
                val mediaOk = mediaUri?.let { exporter.saveOver(it, bitmap, settings) } == true

                if (copyOk) {
                    repository.flattenProjectSource(getApplication(), bitmap)
                    syncFilterState()
                    syncColorGrade()
                    statusMessage = if (mediaOk) {
                        "Saved over original"
                    } else {
                        "Saved over project copy — original path unknown"
                    }
                } else {
                    statusMessage = "Could not overwrite the source file"
                }
                isExporting = false
            }
            return
        }

        val uri = preview.value.sourceUri
            ?: repository.currentSourceFile()?.let { Uri.fromFile(it) }
        if (uri == null) {
            statusMessage = "This photo has no file to overwrite — use Save as Copy"
            return
        }
        viewModelScope.launch {
            isExporting = true
            val bitmap = repository.renderForExport()
            if (bitmap == null) {
                statusMessage = "Nothing to save"
                isExporting = false
                return@launch
            }
            val settings = ExportSettings(
                format = sourceFormat(),
                quality = exportQuality,
                fileName = preview.value.info?.displayName?.substringBeforeLast('.')
            )
            val ok = exporter.saveOver(uri, bitmap, settings)
            isExporting = false
            showExportSheet = false
            statusMessage = if (ok) "Saved over original" else "Could not overwrite the original"
        }
    }

    fun share() {
        if (isExporting) return
        viewModelScope.launch {
            isExporting = true
            val bitmap = repository.renderForExport()
            if (bitmap == null) {
                statusMessage = "Nothing to share"
                isExporting = false
                return@launch
            }
            exportBitmap = bitmap
            val settings = ExportSettings(
                format = exportFormat,
                quality = exportQuality,
                fileName = preview.value.info?.displayName?.substringBeforeLast('.')
            )
            val uri = exporter.createShareUri(bitmap, settings)
            isExporting = false
            showExportSheet = false
            if (uri != null) _shareRequest.value = uri
        }
    }

    fun consumeShareRequest() {
        _shareRequest.value = null
    }

    fun clearStatus() {
        statusMessage = null
    }

    override fun onCleared() {
        super.onCleared()
        repository.release()
        exportBitmap?.recycle()
        exportBitmap = null
    }
}
