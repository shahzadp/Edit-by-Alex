package io.github.artcraftandroid.capcraft

import android.content.Context
import android.system.Os
import io.github.artcraftandroid.capcraft.core.init
import java.io.File

/**
 * Starts the native engine once per process, without requiring the app to
 * use CapCraftApplication. Mirrors the bootstrap in that class.
 */
object CapCraftEngine {
    @Volatile
    private var started = false

    fun ensure(context: Context) {
        if (started) return
        synchronized(this) {
            if (started) return
            val app = context.applicationContext
            Os.setenv("TMPDIR", app.cacheDir.absolutePath, true)
            Os.setenv("HOME", app.filesDir.absolutePath, true)
            File(app.cacheDir, "exports").mkdirs()
            init(app.filesDir.absolutePath, app.cacheDir.absolutePath)
            NativeContext.start(app)
            started = true
        }
    }
}
