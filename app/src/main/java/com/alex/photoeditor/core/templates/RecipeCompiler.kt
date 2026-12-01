package com.alex.photoeditor.core.templates

/**
 * Turns a [TemplateRecipe] into the low-level [TemplateSpec] the engine
 * builder already understands. This is the single place that knows how a
 * phase becomes clips, so new templates never have to spell out engine
 * commands, durations arithmetic or transform details.
 */
object RecipeCompiler {

    fun compile(recipe: TemplateRecipe): TemplateSpec {
        val tracks = mutableListOf<TemplateTrack>()
        var audioAsset = recipe.audioAsset
        recipe.blocks.forEach { block ->
            when (block.kind) {
                "grid" -> tracks.addAll(compileGrids(block))
                "sequence" -> tracks.add(compileSequence(block))
                "text" -> tracks.add(compileText(block))
                "typing" -> tracks.add(compileTyping(block))
                "audio" -> block.asset?.let { audioAsset = it }
            }
        }
        return TemplateSpec(
            id = recipe.id,
            name = recipe.name,
            description = recipe.description,
            canvasWidth = recipe.canvasWidth,
            canvasHeight = recipe.canvasHeight,
            fps = recipe.fps,
            durationUs = recipe.durationUs,
            audioDurationUs = recipe.audioDurationUs,
            tracks = if (recipe.durationUs > 0L) {
                tracks.map { track ->
                    track.copy(
                        clips = track.clips
                            .filter { it.startUs < recipe.durationUs }
                            .map { clip ->
                                clip.copy(
                                    durationUs = minOf(
                                        clip.durationUs,
                                        recipe.durationUs - clip.startUs,
                                    ).coerceAtLeast(1L),
                                )
                            },
                    )
                }
            } else tracks,
            materials = recipe.materials,
            previewAsset = recipe.previewAsset,
            thumbAsset = recipe.thumbAsset,
            audioAsset = audioAsset,
            sourceUrl = recipe.sourceUrl,
            author = recipe.author,
        )
    }

    /**
     * One track per time segment, each holding exactly the block's
     * materials. Baking a segment's clips produces a grid of just those
     * pictures — never materials x segments cells.
     */
    private fun compileGrids(block: RecipeBlock): List<TemplateTrack> {
        val count = block.segments.coerceAtLeast(1)
        val segmentUs = block.durationUs / count
        return (0 until count).map { segment ->
            val from = 1.0 + block.pushIn * segment / count
            val to = 1.0 + block.pushIn * (segment + 1) / count
            val clips = block.materials.mapIndexed { index, material ->
                TemplateClip(
                    materialId = material,
                    startUs = block.startUs + segment * segmentUs,
                    durationUs = segmentUs,
                    // Only the first clip carries decoration: the builder
                    // applies it to the baked grid image as a whole.
                    transitionIn = if (segment > 0 && index == 0) block.transitionIn else null,
                    muted = block.muted,
                    effectId = if (index == 0) block.effectId else null,
                    effectParams = if (index == 0) block.effectParams else emptyMap(),
                    effects = if (index == 0) block.effects else emptyList(),
                    keys = if (index == 0 && block.pushIn != 0.0) listOf(
                        TemplateKey("scale", 0.0, from),
                        TemplateKey("scale", 1.0, to),
                    ) else emptyList(),
                )
            }
            TemplateTrack(
                kind = "grid",
                clips = clips,
                columns = block.columns,
            )
        }
    }

    private fun compileSequence(block: RecipeBlock): TemplateTrack =
        TemplateTrack(
            kind = "main",
            clips = block.materials.mapIndexed { index, material ->
                TemplateClip(
                    materialId = material,
                    startUs = block.startUs + index * block.durationUs,
                    // The engine divides a clip's source window by its speed
                    // to get the on-screen length. Scale the window here so
                    // durationUs stays the intended timeline length.
                    durationUs = (block.durationUs * block.speed).toLong()
                        .coerceAtLeast(1L),
                    transitionIn = block.transitions.getOrNull(index),
                    speed = block.speed,
                    muted = block.muted,
                    effectId = block.effectId,
                    effectParams = block.effectParams,
                    effects = block.effects,
                    effectKeys = block.effectKeys,
                    keys = block.keys,
                )
            }.toList(),
        )

    private fun compileText(block: RecipeBlock): TemplateTrack =
        TemplateTrack(
            kind = "text",
            clips = listOf(
                TemplateClip(
                    text = block.text.orEmpty(),
                    startUs = block.startUs,
                    durationUs = block.durationUs,
                    textLook = block.look,
                ),
            ),
        )

    /**
     * A phrase typed out one character at a time: each step replaces the
     * previous clip with the same text plus the next character, the way
     * the CapCut template reveals its captions.
     */
    private fun compileTyping(block: RecipeBlock): TemplateTrack {
        val clips = mutableListOf<TemplateClip>()
        block.phrases.forEach { phrase ->
            val look = phrase.look ?: block.look
            val characters = phrase.text.toList()
            // Never let a typed phrase overrun its window: the reveal speed
            // adapts so the last character lands by the phrase's end.
            val perStep = phrase.stepChars.takeIf { it > 0 }
                ?: block.stepChars.coerceAtLeast(1)
            val steps = (characters.size + perStep - 1) / perStep
            val revealUs = phrase.typingUs.takeIf { it > 0L } ?: phrase.durationUs
            // Spread the reveal over the whole typing window: fewer, larger
            // steps must not make the words appear all at once.
            val stepUs = revealUs / steps.coerceAtLeast(1)
            (0 until steps).forEach { step ->
                clips.add(
                    TemplateClip(
                        text = characters.take((step + 1) * perStep).joinToString(""),
                        startUs = phrase.startUs + step * stepUs,
                        durationUs = stepUs,
                        textLook = look,
                    ),
                )
            }
            val typedUs = steps * stepUs
            if (typedUs < phrase.durationUs) {
                clips.add(
                    TemplateClip(
                        text = phrase.text,
                        startUs = phrase.startUs + typedUs,
                        durationUs = phrase.durationUs - typedUs,
                        textLook = look,
                    ),
                )
            }
        }
        return TemplateTrack(kind = "text", clips = clips)
    }
}
