package com.alex.photoeditor.ui

/**
 * Which video editor the gallery opens.
 *
 * Phase 2 of the CapCraft module migration: the vendored editor is the
 * destination, while the original editor is kept compiled and reachable by
 * flipping this flag. Phase 5 removes the old editor entirely.
 */
object EditorFlavor {
    const val USE_CAPCRAFT_EDITOR = true
}
