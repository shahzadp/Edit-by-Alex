package com.alex.photoeditor.core.templates

import kotlin.math.roundToInt

/** An integer-aligned centre crop of a picture to a grid cell. */
data class GridCrop(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)

/**
 * Centre-crops [sourceWidth]x[sourceHeight] to [cellWidth]/[cellHeight].
 *
 * Kept free of Android types so the geometry can be unit tested. The
 * offsets use integer division, so the margins on opposite sides differ by
 * at most one pixel — a wide picture is centred horizontally, not merely
 * clipped toward one edge.
 */
fun cropToCell(
    sourceWidth: Int,
    sourceHeight: Int,
    cellWidth: Float,
    cellHeight: Float,
): GridCrop {
    val target = cellWidth / cellHeight
    val wide = sourceWidth.toFloat() / sourceHeight > target
    val cropWidth = if (wide) {
        (sourceHeight * target).roundToInt().coerceIn(1, sourceWidth)
    } else {
        sourceWidth
    }
    val cropHeight = if (wide) {
        sourceHeight
    } else {
        (sourceWidth / target).roundToInt().coerceIn(1, sourceHeight)
    }
    return GridCrop(
        left = if (wide) (sourceWidth - cropWidth) / 2 else 0,
        top = if (wide) 0 else (sourceHeight - cropHeight) / 2,
        width = cropWidth,
        height = cropHeight,
    )
}
