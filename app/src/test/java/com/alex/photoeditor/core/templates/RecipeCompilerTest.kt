package com.alex.photoeditor.core.templates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards the mapping from recipe blocks to low-level tracks. */
class RecipeCompilerTest {

    private fun materials(count: Int) = (1..count).map { TemplateMaterial("p$it", "image") }

    @Test
    fun `grid segments each bake exactly the block's pictures`() {
        val ids = (1..4).map { "p$it" }
        val recipe = TemplateRecipe(
            id = "grid-test",
            name = "Grid",
            materials = materials(4),
            blocks = listOf(
                RecipeBlock(
                    kind = "grid",
                    materials = ids,
                    durationUs = 9_000_000L,
                    columns = 2,
                    segments = 2,
                    pushIn = 0.06,
                    transitionIn = TemplateTransition("capcraft.diamond", 0.45),
                ),
            ),
        )

        val grids = RecipeCompiler.compile(recipe).tracks.filter { it.kind == "grid" }

        // A regression made one track of 8 clips, which baked a 2x4 grid.
        assertEquals(2, grids.size)
        grids.forEach { track ->
            assertEquals(4, track.clips.size)
            assertEquals(2, track.columns)
        }
        assertEquals(0L, grids[0].clips.first().startUs)
        assertEquals(4_500_000L, grids[1].clips.first().startUs)
        assertNull(grids[0].clips.first().transitionIn)
        assertEquals("capcraft.diamond", grids[1].clips.first().transitionIn?.id)
    }

    @Test
    fun `typing phrase reveals fully and stays inside its window`() {
        val recipe = TemplateRecipe(
            id = "typing-test",
            name = "Typing",
            blocks = listOf(
                RecipeBlock(
                    kind = "typing",
                    stepMs = 120,
                    phrases = listOf(
                        TypedPhrase("ABCD", 200_000L, 3_000_000L, 2_000_000L),
                    ),
                ),
            ),
        )

        val clips = RecipeCompiler.compile(recipe).tracks.single().clips

        assertEquals("A", clips.first().text)
        assertEquals("ABCD", clips.last().text)
        assertEquals(200_000L, clips.first().startUs)
        assertTrue(clips.last().startUs + clips.last().durationUs <= 3_200_000L)
    }

    @Test
    fun `sequence block places clips and transitions in order`() {
        val ids = (1..4).map { "p$it" }
        val recipe = TemplateRecipe(
            id = "sequence-test",
            name = "Sequence",
            materials = materials(4),
            blocks = listOf(
                RecipeBlock(
                    kind = "sequence",
                    materials = ids,
                    startUs = 9_000_000L,
                    durationUs = 2_000_000L,
                    transitions = listOf(
                        TemplateTransition("capcraft.fade-white", 0.5),
                        TemplateTransition("capcraft.split"),
                        null,
                        TemplateTransition("concat.glitch-warp"),
                    ),
                ),
            ),
        )

        val clips = RecipeCompiler.compile(recipe).tracks.single().clips

        assertEquals(4, clips.size)
        assertEquals(9_000_000L, clips[0].startUs)
        assertEquals(15_000_000L, clips[3].startUs)
        assertEquals("capcraft.fade-white", clips[0].transitionIn?.id)
        assertNull(clips[2].transitionIn)
        assertEquals("concat.glitch-warp", clips[3].transitionIn?.id)
    }
}
