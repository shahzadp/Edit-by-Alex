package com.alex.photoeditor.core.templates

import kotlinx.serialization.Serializable

/**
 * A declarative video template.
 *
 * This is the "template engine" input: a small JSON description of tracks,
 * materials and clips that [com.alex.photoeditor.engine.TemplateBuilder]
 * compiles into CapCraft engine commands. Curated templates are bundled in
 * assets/templates; later a link resolver can produce the same format.
 */
@Serializable
data class TemplateSpec(
    val id: String,
    val name: String,
    val description: String = "",
    val canvasWidth: Int = 1080,
    val canvasHeight: Int = 1920,
    val fps: Int = 30,
    val durationUs: Long = 0L,
    val audioDurationUs: Long = 0L,
    val tracks: List<TemplateTrack> = emptyList(),
    val materials: List<TemplateMaterial> = emptyList(),
    /** Official preview/cover bundled with a resolved CapCut template. */
    val previewAsset: String? = null,
    val thumbAsset: String? = null,
    /** Bundled soundtrack taken from the original template preview. */
    val audioAsset: String? = null,
    val sourceUrl: String? = null,
    val author: String = "",
)

@Serializable
data class TemplateTrack(
    /** main, overlay, text, grid or audio. */
    val kind: String = "main",
    val clips: List<TemplateClip> = emptyList(),
    /** Grid columns; rows are derived from the clip count. */
    val columns: Int = 2,
)

@Serializable
data class TemplateClip(
    val materialId: String? = null,
    val text: String? = null,
    val startUs: Long = 0L,
    val durationUs: Long = 2_000_000L,
    val sourceStartUs: Long = 0L,
    val speed: Double = 1.0,
    val volume: Double = 1.0,
    val muted: Boolean = false,
    val effectId: String? = null,
    val effectParams: Map<String, Double> = emptyMap(),
    /** Additional engine effects, applied in order. */
    val effects: List<TemplateEffect> = emptyList(),
    /** Animated effect parameters; `at` is a fraction of the clip. */
    val effectKeys: List<TemplateEffectKey> = emptyList(),
    val scale: Double = 1.0,
    val offsetX: Double = 0.0,
    val offsetY: Double = 0.0,
    val rotation: Double = 0.0,
    val opacity: Double = 1.0,
    /** Engine transition preset applied at the clip's head. */
    val transitionIn: TemplateTransition? = null,
    val textLook: TextLook? = null,
    val keys: List<TemplateKey> = emptyList(),
)

/** One animated parameter of an effect link. */
@Serializable
data class TemplateEffectKey(
    /** Index into the clip's effects. */
    val entry: Int = 0,
    val key: String,
    /** Fraction through the clip, 0..1. */
    val at: Double,
    val value: Double,
)

/** One engine effect and its catalogue knobs. */
@Serializable
data class TemplateEffect(
    val id: String,
    val params: Map<String, Double> = emptyMap(),
)

/** How generated title text looks and where it sits on the frame. */
@Serializable
data class TextLook(
    /** Bundled or system font family name. */
    val fontFamily: String = "Inter",
    /** Cap height as a fraction of frame height. */
    val fontSize: Double = 0.06,
    val fontWeight: Int = 700,
    val color: String = "#ffffff",
    /** left, center or right. */
    val align: String = "left",
    /** Vertical placement as a frame-height fraction. */
    val offsetY: Double = 0.0,
)

/** A CapCraft transition: package id and its length in seconds. */
@Serializable
data class TemplateTransition(
    val id: String,
    val duration: Double = 0.4,
)

@Serializable
data class TemplateMaterial(
    val id: String,
    /** video, image or audio. */
    val kind: String = "video",
    /** Present for fixed assets; absent for user placeholders. */
    val path: String? = null,
    val placeholder: Boolean = path.isNullOrBlank(),
    val label: String = "",
    val durationUs: Long = 0L,
)

@Serializable
data class TemplateKey(
    /** Engine property name, e.g. scale, offsetX, opacity. */
    val property: String,
    /** Fraction of the clip, 0..1. */
    val at: Double,
    val value: Double,
)
