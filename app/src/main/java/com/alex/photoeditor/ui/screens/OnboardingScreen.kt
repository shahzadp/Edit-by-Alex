package com.alex.photoeditor.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.GetApp
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.alex.photoeditor.R
import com.alex.photoeditor.ui.components.hasAllFilesAccess

/** One-time onboarding flag. Never shown again once marked done. */
object OnboardingPrefs {
    private const val PREFS = "edit_by_alex_onboarding"
    private const val KEY_DONE = "done_v1"
    private const val KEY_REFRESH = "permissions_refresh_v1"

    fun isDone(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_DONE, false)

    /** Existing installs see onboarding once more for the new permissions. */
    fun needsPermissionRefresh(context: Context): Boolean =
        isDone(context) && !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_REFRESH, false)

    fun markDone(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_DONE, true).putBoolean(KEY_REFRESH, true).apply()
    }
}

/** Android 8+ needs the "Install unknown apps" setting for APK installs. */
internal fun canInstallApks(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
        context.packageManager.canRequestPackageInstalls()

/**
 * One-time notification ask for devices that finished onboarding before this
 * permission existed. Marked before showing, so it is never shown twice.
 */
object NotificationAskPrefs {
    private const val KEY = "notifications_asked_once"

    fun asked(context: Context): Boolean =
        context.getSharedPreferences("edit_by_alex_onboarding", Context.MODE_PRIVATE)
            .getBoolean(KEY, false)

    fun markAsked(context: Context) {
        context.getSharedPreferences("edit_by_alex_onboarding", Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, true).apply()
    }
}

/** One-time battery-exemption ask for aggressive firmwares. */
object BatteryAskPrefs {
    private const val KEY = "battery_exemption_asked_once"

    fun asked(context: Context): Boolean =
        context.getSharedPreferences("edit_by_alex_onboarding", Context.MODE_PRIVATE)
            .getBoolean(KEY, false)

    fun markAsked(context: Context) {
        context.getSharedPreferences("edit_by_alex_onboarding", Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, true).apply()
    }
}

internal fun ignoresBatteryOptimizations(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
        context.getSystemService(android.os.PowerManager::class.java)
            .isIgnoringBatteryOptimizations(context.packageName)

/**
 * Some firmwares ignore ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS entirely.
 * Try the direct dialog, then the system list, then the app info page, so the
 * user always lands somewhere they can actually change the setting.
 */
internal fun openBatterySettings(context: Context) {
    val pkg = Uri.parse("package:${context.packageName}")
    val attempts = listOf(
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg),
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
    )
    for (intent in attempts) {
        if (intent.resolveActivity(context.packageManager) != null) {
            runCatching {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return
        }
    }
}

internal fun openAppInfo(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}")
    )
    runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/** Android 13+ gates notifications, which report background video saves. */
internal fun hasNotificationPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

/**
 * Shown on first launch only. Storage and install access open in system
 * settings; notifications use one runtime dialog. Statuses are re-checked when
 * the app returns to the foreground.
 */
@Composable
fun OnboardingScreen(onFinished: () -> Unit) {
    val context = LocalContext.current
    var storageGranted by remember { mutableStateOf(hasAllFilesAccess(context)) }
    var installGranted by remember { mutableStateOf(canInstallApks(context)) }
    var notificationsGranted by remember { mutableStateOf(hasNotificationPermission(context)) }
    var batteryGranted by remember { mutableStateOf(ignoresBatteryOptimizations(context)) }

    val legacyLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { result -> storageGranted = result }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { result -> notificationsGranted = result }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) {
                storageGranted = hasAllFilesAccess(context)
                installGranted = canInstallApks(context)
                notificationsGranted = hasNotificationPermission(context)
                batteryGranted = ignoresBatteryOptimizations(context)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    fun openStorageSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.fromParts("package", context.packageName, null)
            }
            runCatching { context.startActivity(intent) }
        } else {
            legacyLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    fun openInstallSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            )
            runCatching { context.startActivity(intent) }
        }
    }

    BackHandler { (context as? Activity)?.finish() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 28.dp, vertical = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Image(
                painter = androidx.compose.ui.res.painterResource(id = R.drawable.ic_brand),
                contentDescription = null,
                modifier = Modifier.width(88.dp).aspectRatio(1f),
                contentScale = ContentScale.Fit
            )
            Spacer(Modifier.height(18.dp))
            Text(
                stringResource(R.string.onboarding_welcome),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "These settings let the app browse your files, install APKs, report video saves and keep exporting in the background. You'll only be asked once.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(28.dp))

            PermissionCard(
                granted = storageGranted,
                icon = Icons.Filled.Storage,
                title = stringResource(R.string.onboarding_storage_title),
                description = "Needed to browse, organise and edit every file on this device.",
                buttonLabel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    "Enable in settings"
                } else {
                    "Grant access"
                },
                onClick = ::openStorageSettings
            )
            Spacer(Modifier.height(12.dp))
            PermissionCard(
                granted = installGranted,
                icon = Icons.Filled.GetApp,
                title = stringResource(R.string.onboarding_install_title),
                description = "Needed so APK files you tap can be installed with the system installer.",
                buttonLabel = "Allow in settings",
                onClick = ::openInstallSettings
            )
            Spacer(Modifier.height(12.dp))
            PermissionCard(
                granted = notificationsGranted,
                icon = Icons.Filled.Notifications,
                title = "Notifications",
                description = "Shows progress and the finished result while a video saves in the background. Optional.",
                buttonLabel = "Allow",
                onClick = {
                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            )
            Spacer(Modifier.height(12.dp))
            PermissionCard(
                granted = batteryGranted,
                icon = Icons.Filled.BatteryFull,
                title = "Background saving",
                description = "Stops your phone from pausing a video export when the app is closed. Strongly recommended.",
                buttonLabel = "Enable in settings",
                onClick = { openBatterySettings(context) }
            )
            Spacer(Modifier.height(28.dp))
            Button(
                onClick = {
                    if (!notificationsGranted) notificationsGranted = hasNotificationPermission(context)
                    if (!batteryGranted) batteryGranted = ignoresBatteryOptimizations(context)
                    OnboardingPrefs.markDone(context)
                    onFinished()
                },
                enabled = storageGranted && installGranted,
                modifier = Modifier.width(200.dp)
            ) {
                Text(stringResource(R.string.onboarding_start))
            }
            if (!storageGranted || !installGranted) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "Grant storage and install access to continue. Notifications and battery exemption are recommended.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun PermissionCard(
    granted: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String,
    buttonLabel: String,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(18.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(30.dp)
        )
        Spacer(Modifier.height(8.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(4.dp))
        Text(
            description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(12.dp))
        if (granted) {
            androidx.compose.material3.AssistChip(
                onClick = {},
                label = { Text("Allowed") },
                leadingIcon = {
                    Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                }
            )
        } else {
            OutlinedButton(onClick = onClick) { Text(buttonLabel) }
        }
    }
}
