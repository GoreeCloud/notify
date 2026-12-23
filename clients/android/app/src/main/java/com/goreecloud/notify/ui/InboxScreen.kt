package com.goreecloud.notify.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.R
import com.goreecloud.notify.data.AlertLevel
import com.goreecloud.notify.data.AlertText
import com.goreecloud.notify.data.StoredAlert
import com.goreecloud.notify.data.readableTopic
import com.goreecloud.notify.receive.ReceiverState
import com.goreecloud.notify.signin.SignInStep
import com.goreecloud.ui.material3.GoreeButtonVariant
import com.goreecloud.ui.material3.GoreeCloudTheme
import com.goreecloud.ui.material3.GoreeExpressiveButton
import com.goreecloud.ui.material3.GoreeExpressiveIconButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

@Composable
fun InboxScreen(app: NotifyApp, onOpen: (UUID) -> Unit, onSources: () -> Unit, onLeave: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val state by app.state.collectAsState()
    val changes by app.alerts.changes.collectAsState()
    val alerts by produceState<List<StoredAlert>?>(null, changes) { value = withContext(Dispatchers.IO) { app.alerts.newest() } }
    val shown = alerts ?: return

    LazyColumn(Modifier.fillMaxSize()) {
        item("title") {
            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                ScreenTitle(stringResource(R.string.inbox), Modifier.weight(1f))
                if (shown.any { !it.read }) GoreeExpressiveButton(
                    stringResource(R.string.mark_all_read),
                    { scope.launch(Dispatchers.IO) { app.alerts.markAllRead(); shown.forEach { app.announcer.dismiss(it.alert.id.toString()) } } },
                    variant = GoreeButtonVariant.Quiet,
                )
            }
        }
        item("state") { StateLine(app, state, onLeave) }
        item("permissions") { Permissions() }
        if (shown.isEmpty()) item("empty") {
            Empty(stringResource(R.string.inbox_empty), stringResource(R.string.inbox_empty_help), stringResource(R.string.choose_sources), onSources)
        }
        items(shown, { it.alert.id.toString() }) { stored ->
            AlertRow(stored) { onOpen(stored.alert.id) }
            HorizontalDivider(Modifier.padding(start = 60.dp), color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun StateLine(app: NotifyApp, state: ReceiverState, onLeave: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val text = stringResource(
        when (state) {
            ReceiverState.Off -> R.string.receiver_off
            ReceiverState.Connecting -> R.string.receiver_connecting
            ReceiverState.Connected -> R.string.receiver_connected
            ReceiverState.Waiting -> R.string.receiver_waiting
            ReceiverState.SignedOut -> R.string.receiver_signed_out
            ReceiverState.DeviceRemoved -> R.string.receiver_removed
            ReceiverState.TooManyDevices -> R.string.receiver_too_many
            ReceiverState.NotAllowed -> R.string.receiver_not_allowed
        },
    )
    if (state == ReceiverState.SignedOut) {
        SignInAgain(app)
        return
    }
    if (state.needsPerson) {
        Attention(text, stringResource(R.string.start_over)) { scope.launch { onLeave(withContext(Dispatchers.IO) { app.signOut() }) } }
        return
    }
    val color = when (state) {
        ReceiverState.Connected -> GoreeCloudTheme.colors.positive
        ReceiverState.Waiting, ReceiverState.NotAllowed -> GoreeCloudTheme.colors.warning
        else -> MaterialTheme.colorScheme.outline
    }
    Row(
        Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The same person can go on where they were. Their alerts and this device stay. */
@Composable
private fun SignInAgain(app: NotifyApp) {
    val context = LocalContext.current
    val step by app.signIn.step.collectAsState()
    val text = when (val now = step) {
        is SignInStep.Failed -> now.message
        SignInStep.InBrowser -> R.string.continue_in_browser
        SignInStep.Working -> R.string.connecting
        SignInStep.Idle -> R.string.receiver_signed_out
    }
    Attention(stringResource(text), stringResource(R.string.sign_in_again)) {
        app.session.server?.let { app.signIn.start(context, it, app.session.deviceName) }
    }
}

/** The two things that make alerts late or silent on Android, shown only while they apply. */
@SuppressLint("BatteryLife")
@Composable
private fun Permissions() {
    val context = LocalContext.current
    val notifications = context.getSystemService(android.app.NotificationManager::class.java)
    val power = context.getSystemService(PowerManager::class.java)
    var allowed by remember { mutableStateOf(true) }
    var unrestricted by remember { mutableStateOf(true) }
    var asked by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(asked) {
        allowed = notifications.areNotificationsEnabled()
        unrestricted = power.isIgnoringBatteryOptimizations(context.packageName)
        onPauseOrDispose {}
    }
    val settings = {
        context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
    }
    // Android stops showing its question after two refusals. Then only its settings page helps.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        asked++
        if (!granted) settings()
    }
    Column {
        if (!allowed) Attention(stringResource(R.string.allow_notifications), stringResource(R.string.allow_notifications_action)) {
            if (Build.VERSION.SDK_INT >= 33) ask.launch(Manifest.permission.POST_NOTIFICATIONS) else settings()
        }
        if (!unrestricted) Attention(stringResource(R.string.allow_background), stringResource(R.string.allow_background_action)) {
            context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri()))
        }
    }
}

@Composable
private fun LevelGlyph(level: AlertLevel) = when (level) {
    AlertLevel.Critical -> Glyph(R.drawable.gc_keyline_rounded_stroke_octagon_alert, GoreeCloudTheme.colors.negative, stringResource(R.string.level_critical))
    AlertLevel.Warning -> Glyph(R.drawable.gc_keyline_rounded_stroke_triangle_alert, GoreeCloudTheme.colors.warning, stringResource(R.string.level_warning))
    AlertLevel.Info -> Glyph(R.drawable.gc_keyline_rounded_stroke_bell, MaterialTheme.colorScheme.primary)
}

@Composable
private fun AlertRow(stored: StoredAlert, onClick: () -> Unit) {
    val text = remember(stored.alert) { AlertText.of(stored.alert) }
    val source = stored.alert.publisherName ?: stringResource(R.string.unnamed_source)
    val unread = stringResource(R.string.unread)
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LevelGlyph(text.level)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text.title ?: readableTopic(stored.alert.topic), style = MaterialTheme.typography.titleMedium,
                fontWeight = if (stored.read) FontWeight.Normal else FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            text.body?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurface)
            }
            Text(
                stringResource(R.string.source_and_time, source, ago(stored.alert.created)),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!stored.read) Box(
            Modifier.align(Alignment.CenterVertically).size(10.dp).background(MaterialTheme.colorScheme.primary, CircleShape)
                .semantics { contentDescription = unread },
        )
    }
}

@Composable
fun AlertScreen(app: NotifyApp, id: UUID, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val changes by app.alerts.changes.collectAsState()
    val stored by produceState<Loaded<StoredAlert?>>(Loaded.Loading, id, changes) { value = ask { app.alerts.find(id) } }
    LaunchedEffect(id) {
        withContext(Dispatchers.IO) { app.alerts.markRead(id) }
        app.announcer.dismiss(id.toString())
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GoreeExpressiveIconButton(stringResource(R.string.back), onBack) { Glyph(R.drawable.gc_keyline_rounded_stroke_arrow_left) }
        val alert = (stored as? Loaded.Ready)?.value?.alert ?: return@Column
        val text = remember(alert) { AlertText.of(alert) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            LevelGlyph(text.level)
            Text(
                stringResource(R.string.source_and_time, alert.publisherName ?: stringResource(R.string.unnamed_source), ago(alert.created)),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ScreenTitle(text.title ?: readableTopic(alert.topic))
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(text.body ?: stringResource(R.string.no_text), style = MaterialTheme.typography.bodyLarge)
                if (text.details.isNotEmpty()) {
                    Text(stringResource(R.string.details), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
                    text.details.forEach { (name, value) ->
                        Column {
                            Text(name, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(value, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        }
    }
}
