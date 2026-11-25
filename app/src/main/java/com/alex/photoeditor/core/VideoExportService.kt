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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Foreground service for video export. Runs in the app's main process, like
 * LibreCuts' ExportService — secondary processes are frozen too readily on
 * some OEM firmware. The notification, wake lock and service type are put in
 * place before any work starts.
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

        const val ACTION_START = "com.alex.photoeditor.action.EXPORT_VIDEO"
        const val ACTION_CANCEL = "com.alex.photoeditor.action.EXPORT_CANCEL"
        const val EXTRA_REQUEST = "export_request_json"
        const val EXTRA_TOKEN = "token"

        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state.asStateFlow()

        /** Posted from the click handler so a notification appears immediately. */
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

        fun start(context: Context, request: VideoExportRequest, token: Long): Boolean {
            if (request.videoClips.isEmpty()) return false
            showPendingNotification(context)
            val intent = Intent(context, VideoExportService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_REQUEST, Json.encodeToString(request))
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
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false
    private var currentToken = 0L
    private var startedAt = 0L
    private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)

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
        ContextCompat.registerReceiver(
            this, cancelReceiver, IntentFilter(ACTION_CANCEL),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        // Wake lock before any work: the CPU must stay on while the screen is off.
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
        android.util.Log.w(
            "EBX-EXPORT", "onCreate wakeLock=${wakeLock?.isHeld ?: false}"
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START) {
            startedAt = System.currentTimeMillis()
            currentToken = intent.getLongExtra(EXTRA_TOKEN, 0L)

            // Android 14+: promote to foreground immediately, with the declared
            // service type, before any parsing or encoding.
            val initial = notificationBuilder()
                .setContentTitle("Saving video")
                .setContentText("Preparing…")
                .setProgress(0, 0, true)
                .setOngoing(true)
                .build()
            promoteToForeground(initial)

            val request = runCatching {
                Json.decodeFromString<VideoExportRequest>(
                    intent.getStringExtra(EXTRA_REQUEST).orEmpty()
                )
            }.getOrElse {
                android.util.Log.e("EBX-EXPORT", "bad export payload", it)
                null
            }
            if (request?.videoClips.isNullOrEmpty()) {
                stopSelf()
            } else {
                publish(State(running = true, token = currentToken))
                launch(request!!)
            }
        }
        return START_NOT_STICKY
    }

    private fun launch(request: VideoExportRequest) {
        cancelled.set(false)
        scope.launch {
            // Heartbeat only re-asserts the notification and wake lock; real
            // progress comes from the encoder via onProgress below.
            val heartbeat = launch {
                while (true) {
                    kotlinx.coroutines.delay(5_000)
                    showProgress(_state.value.progress, force = true)
                    wakeLock?.let { lock ->
                        if (!lock.isHeld) runCatching { lock.acquire(6 * 60 * 60 * 1000L) }
                    }
                }
            }

            val attempted = runCatching {
                VideoExportJob.run(applicationContext, request) { progress ->
                    if (cancelled.get()) throw ExportCancelled()
                    // Never let a lower value move the bar backwards.
                    if (progress > _state.value.progress) {
                        publish(_state.value.copy(progress = progress))
                    }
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
                    val saved = if (Exporter.lastSaveInfo.isNotBlank()) {
                        " · saved ${Exporter.lastSaveInfo}"
                    } else ""
                    message = "Video saved to gallery" + saved +
                        (warning?.let { " · $it" } ?: "")
                }
                else -> {
                    success = false
                    val detail = (result?.exceptionOrNull() ?: attempted.exceptionOrNull())
                        ?.message?.take(500) ?: "unknown error"
                    message = "Could not save the video: $detail"
                }
            }
            publish(
                State(
                    running = false,
                    progress = if (success) 1f else _state.value.progress,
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
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun publish(state: State) {
        _state.value = state
        if (state.running) showProgress(state.progress)
    }

    private fun promoteToForeground(notification: android.app.Notification) {
        foregroundStarted = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        android.util.Log.w("EBX-EXPORT", "startForeground ok type=${Build.VERSION.SDK_INT >= 34}")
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

    private fun showProgress(progress: Float, force: Boolean = false) {
        val percent = (progress * 100).toInt().coerceIn(0, 100)
        val hasRealProgress = progress > 0f
        val elapsedText = "${(System.currentTimeMillis() - startedAt) / 1000}s elapsed"
        val notification = notificationBuilder()
            .setContentTitle("Saving video")
            .setContentText(
                if (hasRealProgress) "$percent% · $elapsedText" else "Encoding… $elapsedText"
            )
            .setProgress(100, percent, !hasRealProgress)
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
        if (!foregroundStarted || force) {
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

    private fun releaseWakeLock() {
        wakeLock?.let { runCatching { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(cancelReceiver) }
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }
}
