package io.github.artcraftandroid.capcraft

/**
 * The seam between the host app and this vendored editor.
 *
 * The host owns drafts, media storage and export; this module owns the
 * CapCraft timeline UI. Only plain JSON and a project path cross the seam,
 * so neither side imports the other's model classes.
 */
interface CapCraftEditorHost {
    /** Rebuild the engine project from the host app's draft JSON. */
    fun applyDraft(projectPath: String, draftJson: String)

    /** The engine document after a save; the host converts it to its draft. */
    fun onSaved(documentJson: String, projectPath: String)

    /** Start the host app's export from an engine document; returns a token. */
    fun startExport(
        documentJson: String,
        projectPath: String,
        timelineDurationUs: Long,
        resolution: Int?,
        fps: Int,
        bitrateKbps: Int?,
    ): String

    /** Cancel an export started above. */
    fun cancelExport(token: String)

    /** The editor activity is closing. */
    fun onClosed()
}

object CapCraftBridge {
    @Volatile
    var host: CapCraftEditorHost? = null
}
