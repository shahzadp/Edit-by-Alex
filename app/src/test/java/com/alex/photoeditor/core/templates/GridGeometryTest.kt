package com.alex.photoeditor.core.templates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Checks that every source shape lands centred in its grid cell. */
class GridGeometryTest {

    private fun assertCentred(sourceW: Int, sourceH: Int, cellW: Float, cellH: Float) {
        val crop = cropToCell(sourceW, sourceH, cellW, cellH)

        assertTrue("crop must fit the source", crop.left >= 0 && crop.top >= 0)
        assertTrue("crop must fit the source", crop.left + crop.width <= sourceW)
        assertTrue("crop must fit the source", crop.top + crop.height <= sourceH)

        val horizontalMargin = crop.left
        val verticalMargin = crop.top
        assertTrue(
            "wide source not centred: margins $horizontalMargin / ${sourceW - crop.left - crop.width}",
            kotlin.math.abs(horizontalMargin - (sourceW - crop.left - crop.width)) <= 1,
        )
        assertTrue(
            "tall source not centred: margins $verticalMargin / ${sourceH - crop.top - crop.height}",
            kotlin.math.abs(verticalMargin - (sourceH - crop.top - crop.height)) <= 1,
        )
        assertEquals(cellW / cellH, crop.width.toFloat() / crop.height, 0.01f)
    }

    @Test
    fun `wide landscape sources are centred horizontally`() {
        assertCentred(4000, 3000, 360f, 640f)
        assertCentred(1920, 1080, 360f, 640f)
        assertCentred(1280, 720, 360f, 640f)
    }

    @Test
    fun `tall and square sources are centred vertically`() {
        assertCentred(3000, 4000, 360f, 640f)
        assertCentred(1080, 1920, 360f, 640f)
        assertCentred(2000, 2000, 360f, 640f)
    }

    @Test
    fun `odd sized sources stay centred within a pixel`() {
        assertCentred(1921, 1081, 360f, 640f)
        assertCentred(1001, 1999, 360f, 640f)
    }
}
