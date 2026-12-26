package com.goreecloud.notify.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect

/** The two things that make alerts late or silent on Android, as they are now. */
class Permissions(
    val notifications: Boolean,
    /** The person said no to Android's question while this screen was open. */
    val refused: Boolean,
    val asleep: Boolean,
    val allowNotifications: () -> Unit,
    val openSettings: () -> Unit,
    val allowAsleep: () -> Unit,
    /** Looks again, for a button that says so. Coming back to the screen does it too. */
    val refresh: () -> Unit,
)

/** [thenSettings] opens Android's settings right after a refusal, for a screen that has no words of its own about it. */
@SuppressLint("BatteryLife")
@Composable
fun rememberPermissions(thenSettings: Boolean): Permissions {
    val context = LocalContext.current
    val manager = context.getSystemService(NotificationManager::class.java)
    val power = context.getSystemService(PowerManager::class.java)
    var notifications by remember { mutableStateOf(manager.areNotificationsEnabled()) }
    var asleep by remember { mutableStateOf(power.isIgnoringBatteryOptimizations(context.packageName)) }
    var refused by rememberSaveable { mutableStateOf(false) }
    var asked by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(asked) {
        notifications = manager.areNotificationsEnabled()
        asleep = power.isIgnoringBatteryOptimizations(context.packageName)
        onPauseOrDispose {}
    }
    val settings = {
        context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
    }
    // Android stops showing its question after two refusals. Then only its settings page helps.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        asked++
        refused = !granted
        if (!granted && thenSettings) settings()
    }
    return Permissions(
        notifications, refused, asleep,
        allowNotifications = { if (Build.VERSION.SDK_INT >= 33) ask.launch(Manifest.permission.POST_NOTIFICATIONS) else settings() },
        openSettings = settings,
        allowAsleep = { context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())) },
        refresh = { asked++ },
    )
}
