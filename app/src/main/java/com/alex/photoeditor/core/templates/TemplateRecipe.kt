package com.alex.photoeditor.core.templates

import kotlinx.serialization.Serializable

/**
 * A high-level template description made from reusable blocks.
 *
 * A recipe is compiled into a [TemplateSpec] by [RecipeCompiler], which owns
 * all the engine details (baked grids, clip timing, transitions, keyframes).
 * Adding a template therefore means describing its phases, not re-deriving
 * how CapCraft expresses a grid or a cut.
 */
@Serializable
data class TemplateRecipe(
    val id: String,
    val name: String,
    val description: String = "",
    val canvasWidth: Int = 1080,
    val canvasHeight: Int = 1920,
    val fps: Int = 30,
    /** Total length; no clip is allowed to run past this. */
    val durationUs: Long = 0L,
    /** Override the soundtrack length (transitions can extend the video). */
    val audioDurationUs: Long = 0L,
    val author: String = "",
    val sourceUrl: String? = null,
    val previewAsset: String? = null,
    val thumbAsset: String? = null,
    val audioAsset: String? = null,
    val materials: List<TemplateMaterial> = emptyList(),
    val blocks: List<RecipeBlock> = emptyList(),
)

/** One phase of a recipe. */
@Serializable
data class RecipeBlock(
    /** "grid", "sequence", "text" or "audio". */
    val kind: String,
    /** Material ids, in display order. */
    val materials: List<String> = emptyList(),
    val startUs: Long = 0L,
    /** Grid/audio: whole phase length. Sequence: length of each clip. */
    val durationUs: Long = 2_000_000L,
    /** Grid columns; rows are derived from the material count. */
    val columns: Int = 2,
    /** Split a grid into N baked clips so it can carry transitions. */
    val segments: Int = 1,
    /** Total scale increase across all grid segments (a slow push-in). */
    val pushIn: Double = 0.0,
    /** Transition into each grid segment after the first. */
    val transitionIn: TemplateTransition? = null,
    /** Transition into each clip of a sequence. */
    val transitions: List<TemplateTransition?> = emptyList(),
    val text: String? = null,
    /** Phrases for a "typing" block, revealed character by character. */
    val phrases: List<TypedPhrase> = emptyList(),
    /** Milliseconds between reveal steps. */
    val stepMs: Long = 200,
    /** Characters added per step; more than one keeps the document small. */
    val stepChars: Int = 1,
    /** Look for titles and typing blocks. */
    val look: TextLook? = null,
    /** Playback speed for every clip in the block. */
    val speed: Double = 1.0,
    /** Silence the clip's own sound (bundled soundtrack still plays). */
    val muted: Boolean = false,
    /** Filter applied to every picture clip in the block. */
    val effectId: String? = null,
    val effectParams: Map<String, Double> = emptyMap(),
    /** Extra effects applied to every picture clip in the block. */
    val effects: List<TemplateEffect> = emptyList(),
    val effectKeys: List<TemplateEffectKey> = emptyList(),
    /** Transform keyframes applied to every clip in the block. */
    val keys: List<TemplateKey> = emptyList(),
    /** Bundled audio file name. */
    val asset: String? = null,
)

/** One phrase of a typing block. */
@Serializable
data class TypedPhrase(
    val text: String,
    val startUs: Long,
    /** Total time the phrase stays on screen. */
    val durationUs: Long,
    /** Time spent revealing the characters; 0 means the whole duration. */
    val typingUs: Long = 0L,
    /** Overrides the block's characters-per-step for this phrase. */
    val stepChars: Int = 0,
    /** Per-phrase placement; falls back to the block's look. */
    val look: TextLook? = null,
)
