package com.alex.photoeditor.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Runs in its own process (`:export`) so closing or swiping away the app cannot
 * freeze the encode. Progress is delivered by explicit broadcasts and a shared
 * preferences snapshot, because a companion StateFlow is per-process.
 */
class VideoExportService : Service() {

    data class State(
        val running: Boolean = false,
        val progress: Float = 0f,
        val completed: Boolean = false,
        val success: Boolean = false,
        val message: String? = null,
        val token: Long = 0L
    )

    companion object {
        private const val CHANNEL_ID = "video_export"
        private const val NOTIFICATION_ID = 7319
        private const val RESULT_NOTIFICATION_ID = 7320
        private const val PREFS = "video_export_state"

        const val ACTION_START = "com.alex.photoeditor.action.EXPORT_VIDEO"
        const val ACTION_STATE = "com.alex.photoeditor.action.EXPORT_STATE"
        const val ACTION_QUERY = "com.alex.photoeditor.action.EXPORT_QUERY"
        const val ACTION_CANCEL = "com.alex.photoeditor.action.EXPORT_CANCEL"
        const val EXTRA_CLIPS = "clips_json"
        const val EXTRA_TOKEN = "token"

        private const val EXTRA_RUNNING = "running"
        private const val EXTRA_PROGRESS = "progress"
        private const val EXTRA_COMPLETED = "completed"
        private const val EXTRA_SUCCESS = "success"
        private const val EXTRA_MESSAGE = "message"

        /** Posted from the click handler, before the service exists. */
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
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Video export",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = "Progress and result of background video saves" }
                context.getSystemService(NotificationManager::class.java)
                    .createNotificationChannel(channel)
            }
        }

        fun start(context: Context, clips: List<TimelineClip>, token: Long): Boolean {
            if (clips.isEmpty()) return false
            showPendingNotification(context)
            saveSnapshot(context, State(running = true, token = token))
            val intent = Intent(context, VideoExportService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CLIPS, Json.encodeToString(clips))
                putExtra(EXTRA_TOKEN, token)
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (t: Throwable) {
                android.util.Log.e("EBX-EXPORT", "could not start export service", t)
                false
            }
        }

        /** Read on app startup to recover an export still running in :export. */
        fun snapshot(context: Context): State {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return State(
                running = p.getBoolean(EXTRA_RUNNING, false),
                progress = p.getFloat(EXTRA_PROGRESS, 0f),
                completed = p.getBoolean(EXTRA_COMPLETED, false),
                success = p.getBoolean(EXTRA_SUCCESS, false),
                message = p.getString(EXTRA_MESSAGE, null),
                token = p.getLong(EXTRA_TOKEN, 0L)
            )
        }

        private fun saveSnapshot(context: Context, state: State) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(EXTRA_RUNNING, state.running)
                .putFloat(EXTRA_PROGRESS, state.progress)
                .putBoolean(EXTRA_COMPLETED, state.completed)
                .putBoolean(EXTRA_SUCCESS, state.success)
                .putString(EXTRA_MESSAGE, state.message)
                .putLong(EXTRA_TOKEN, state.token)
                .apply()
        }

        fun stateFrom(intent: Intent): State = State(
            running = intent.getBooleanExtra(EXTRA_RUNNING, false),
            progress = intent.getFloatExtra(EXTRA_PROGRESS, 0f),
            completed = intent.getBooleanExtra(EXTRA_COMPLETED, false),
            success = intent.getBooleanExtra(EXTRA_SUCCESS, false),
            message = intent.getStringExtra(EXTRA_MESSAGE),
            token = intent.getLongExtra(EXTRA_TOKEN, 0L)
        )
    }

    // IO so the coroutine starts immediately even while the UI is being torn down.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false
    private var currentToken = 0L
    private var current = State()
    private var startedAt = 0L
    private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)

    private val queryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = publish(current)
    }

    private val cancelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            cancelled.set(true)
            val notification = notificationBuilder()
                .setContentTitle("Cancelling video export…")
                .setContentText("Finishing the current frame")
                .setProgress(0, 0, true)
                .setOngoing(true)
                .build()
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(applicationContext)
        // Foreground before parsing anything; a gap here used to get the
        // service frozen on strict firmwares.
        val notification = notificationBuilder()
            .setContentTitle("Saving video")
            .setContentText("Preparing…")
            .setProgress(0, 0, true)
            .setOngoing(true)
            .build()
        promoteToForeground(notification)
        ContextCompat.registerReceiver(
            this, queryReceiver, IntentFilter(ACTION_QUERY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ContextCompat.registerReceiver(
            this, cancelReceiver, IntentFilter(ACTION_CANCEL),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START) {
            startedAt = System.currentTimeMillis()
            currentToken = intent.getLongExtra(EXTRA_TOKEN, 0L)
            val clips = runCatching {
                Json.decodeFromString<List<TimelineClip>>(
                    intent.getStringExtra(EXTRA_CLIPS).orEmpty()
                )
            }.getOrElse {
                android.util.Log.e("EBX-EXPORT", "bad export payload", it)
                null
            }
            if (clips.isNullOrEmpty()) {
                stopSelf()
            } else {
                publish(State(running = true, token = currentToken))
                launch(clips)
            }
        }
        return START_NOT_STICKY
    }

    private fun launch(clips: List<TimelineClip>) {
        cancelled.set(false)
        scope.launch {
            // Some firmwares throttle notification updates from a background
            // process. Refreshing on a timer keeps the row alive and shows the
            // elapsed seconds so a real freeze is obvious.
            val heartbeat = launch {
                while (current.running) {
                    kotlinx.coroutines.delay(20_000)
                    if (!current.running) break
                    showProgress(current.progress)
                    wakeLock?.let { lock ->
                        if (!lock.isHeld) runCatching { lock.acquire(6 * 60 * 60 * 1000L) }
                    }
                }
            }

            val attempted = runCatching {
                VideoExportJob.run(applicationContext, clips) { progress ->
                    if (cancelled.get()) throw ExportCancelled()
                    publish(current.copy(progress = progress))
                }
            }
            heartbeat.cancel()

            val wasCancelled = cancelled.get() ||
                attempted.exceptionOrNull() is ExportCancelled
            val result = attempted.getOrNull()
            val success: Boolean
            val message: String
            when {
                wasCancelled -> {
                    success = false
                    message = "Export cancelled"
                }
                result?.isSuccess == true -> {
                    success = true
                    val warning = VideoExportJob.lastWarning
                    message = "Video saved to gallery" +
                        (warning?.let { " · $it" } ?: "")
                }
                else -> {
                    success = false
                    val detail = (result?.exceptionOrNull() ?: attempted.exceptionOrNull())
                        ?.message?.take(100) ?: "unknown error"
                    message = "Could not save the video: $detail"
                }
            }
            publish(
                State(
                    running = false,
                    progress = if (success) 1f else current.progress,
                    completed = true,
                    success = success,
                    message = message,
                    token = currentToken
                )
            )
            showResult(
                if (wasCancelled) "Export cancelled" else if (success) "Video saved" else "Video save failed",
                message, success
            )
            wakeLock?.let { runCatching { if (it.isHeld) it.release() } }
            wakeLock = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** Persists state for a later app process, broadcasts it, updates the row. */
    private fun publish(state: State) {
        current = state
        saveSnapshot(applicationContext, state)
        val broadcast = Intent(ACTION_STATE).setPackage(packageName)
            .putExtra(EXTRA_RUNNING, state.running)
            .putExtra(EXTRA_PROGRESS, state.progress)
            .putExtra(EXTRA_COMPLETED, state.completed)
            .putExtra(EXTRA_SUCCESS, state.success)
            .putExtra(EXTRA_MESSAGE, state.message)
            .putExtra(EXTRA_TOKEN, state.token)
        sendBroadcast(broadcast)
        if (state.running) showProgress(state.progress)
    }

    private fun promoteToForeground(notification: android.app.Notification) {
        foregroundStarted = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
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
            .setContentText(
                "$percent% · ${(System.currentTimeMillis() - startedAt) / 1000}s elapsed"
            )
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                android.R.drawable.ic_delete,
                "Cancel",
                PendingIntent.getBroadcast(
                    this, 2, Intent(ACTION_CANCEL).setPackage(packageName),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
        if (!foregroundStarted) {
            promoteToForeground(notification)
        } else {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification)
        }
    }

    private fun showResult(title: String, message: String, success: Boolean) {
        val notification = notificationBuilder()
            .setContentTitle(title)
            .setContentText(if (success) "Saved to your gallery — tap to open" else message)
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
        runCatching { unregisterReceiver(queryReceiver) }
        runCatching { unregisterReceiver(cancelReceiver) }
        wakeLock?.let { runCatching { if (it.isHeld) it.release() } }
        wakeLock = null
        scope.cancel()
        super.onDestroy()
    }
}
