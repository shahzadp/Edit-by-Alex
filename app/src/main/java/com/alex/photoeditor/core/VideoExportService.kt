package com.alex.photoeditor.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.alex.photoeditor.MainActivity
import com.alex.photoeditor.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Keeps a video export alive after the editor is closed or the screen is off.
 * The ongoing notification shows real frame-level progress; the terminal one
 * reports success or failure. UI still in the editor observes [state].
 */
class VideoExportService : Service() {

    data class State(
        val running: Boolean = false,
        val progress: Float = 0f,
        val completed: Boolean = false,
        val success: Boolean = false,
        val message: String? = null,
        /** Changes on every finished export so observers only react once. */
        val token: Long = 0L
    )

    companion object {
        private const val CHANNEL_ID = "video_export"
        private const val NOTIFICATION_ID = 7319
        private const val RESULT_NOTIFICATION_ID = 7320

        const val ACTION_START = "com.alex.photoeditor.action.EXPORT_VIDEO"
        const val EXTRA_CLIPS = "clips_json"

        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state.asStateFlow()
        private var nextToken = 0L

        /**
         * Posts the notification from the click handler itself. Waiting for the
         * service to be created meant a visible gap of several seconds, and on
         * aggressive firmwares the service could be frozen in that gap.
         */
        fun showPendingNotification(context: Context) {
            createChannel(context)
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Saving video")
                .setContentText("Preparing…")
                .setProgress(0, 0, true)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
            context.getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification)
        }

        private fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(NotificationManager::class.java)
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Video export",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = "Progress and result of background video saves" }
                manager.createNotificationChannel(channel)
            }
        }

        fun start(context: Context, clips: List<TimelineClip>): Boolean {
            if (clips.isEmpty()) return false
            showPendingNotification(context)
            val intent = Intent(context, VideoExportService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CLIPS, Json.encodeToString(clips))
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (t: Throwable) {
                android.util.Log.e("EBX-EXPORT", "could not start export service", t)
                false
            }
        }
    }

    // IO rather than Main: onStartCommand runs on the main thread, and an IO
    // dispatcher guarantees the export starts even if that thread is busy
    // tearing down the UI while the user is leaving the app.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(applicationContext)
        // Promote to foreground before parsing anything: on strict firmwares a
        // service that is not foreground immediately gets frozen in the background.
        val notification = notificationBuilder()
            .setContentTitle("Saving video")
            .setContentText("Preparing…")
            .setProgress(0, 0, true)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START) {
            val clips = runCatching {
                Json.decodeFromString<List<TimelineClip>>(
                    intent.getStringExtra(EXTRA_CLIPS).orEmpty()
                )
            }.getOrElse {
                android.util.Log.e("EBX-EXPORT", "bad export payload", it)
                null
            }
            if (clips.isNullOrEmpty()) stopSelf() else launch(clips)
        }
        return START_NOT_STICKY
    }

    private fun launch(clips: List<TimelineClip>) {
        _state.value = State(running = true, progress = 0f)
        showProgress(0f)
        scope.launch {
            val result = VideoExportJob.run(applicationContext, clips) { progress ->
                _state.value = _state.value.copy(progress = progress)
                showProgress(progress)
            }
            releaseWakeLock()
            nextToken++
            val success = result.isSuccess
            val detail = result.exceptionOrNull()?.message?.take(100) ?: "unknown error"
            val warning = VideoExportJob.lastWarning
            val message = if (success) {
                "Video saved to gallery" + (warning?.let { " · $it" } ?: "")
            } else {
                "Could not save the video: $detail"
            }
            _state.value = State(
                running = false,
                progress = if (success) 1f else _state.value.progress,
                completed = true,
                success = success,
                message = message,
                token = nextToken
            )
            showResult(message, success)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun acquireWakeLock() {
        // Without a partial wake lock the CPU can suspend as soon as the screen
        // goes off and the encoder appears frozen until the app is reopened.
        wakeLock = runCatching {
            getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EditByAlex:VideoExport")
                .apply {
                    setReferenceCounted(false)
                    acquire(6 * 60 * 60 * 1000L)
                }
        }.getOrElse {
            android.util.Log.w("EBX-EXPORT", "no wake lock: ${it.message}")
            null
        }
    }

    private fun notificationBuilder(): NotificationCompat.Builder {
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pending)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
    }

    private fun showProgress(progress: Float) {
        val percent = (progress * 100).toInt().coerceIn(0, 100)
        val notification = notificationBuilder()
            .setContentTitle("Saving video")
            .setContentText("$percent% — you can leave the app")
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        if (!foregroundStarted) {
            foregroundStarted = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14+ requires the type declared in the manifest.
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            // Repeating startForeground on every frame is throttled by some
            // firmwares; a normal notify still updates the same live row.
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { runCatching { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    private fun showResult(message: String, success: Boolean) {
        val notification = notificationBuilder()
            .setContentTitle(if (success) "Video saved" else "Video save failed")
            .setContentText(
                if (success) "Saved to your gallery — tap to open" else message
            )
            .setOngoing(false)
            .setAutoCancel(true)
            .setPriority(
                if (success) NotificationCompat.PRIORITY_DEFAULT
                else NotificationCompat.PRIORITY_HIGH
            )
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(RESULT_NOTIFICATION_ID, notification)
    }

    override fun onDestroy() {
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }
}
