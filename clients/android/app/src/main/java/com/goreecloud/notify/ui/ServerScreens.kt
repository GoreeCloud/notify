package com.goreecloud.notify.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.R
import com.goreecloud.notify.data.readableTopic
import com.goreecloud.notify.net.Device
import com.goreecloud.notify.net.NotifyApi
import com.goreecloud.notify.net.Refusal
import com.goreecloud.notify.net.RefusedException
import com.goreecloud.notify.net.Source
import com.goreecloud.notify.receive.ReceiverService
import com.goreecloud.ui.material3.GoreeButtonVariant
import com.goreecloud.ui.material3.GoreeExpressiveButton
import com.goreecloud.ui.material3.GoreeExpressiveSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun NotifyApp.server(): NotifyApi = api() ?: throw RefusedException(Refusal.SignedOut)

@Composable
fun SourcesScreen(app: NotifyApp) {
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf<Loaded<List<Source>>>(Loaded.Loading) }
    var changing by remember { mutableStateOf<Source?>(null) }
    var problem by remember { mutableStateOf<Int?>(null) }
    var quietHours by remember { mutableStateOf(false) }
    LaunchedEffect(attempt) { loaded = ask { app.server().sources() } }
    // The extra choice only means something while quiet hours are on.
    LaunchedEffect(attempt) { quietHours = (ask { app.server().quietHours() } as? Loaded.Ready)?.value != null }

    fun change(source: Source, enabled: Boolean, duringQuietHours: Boolean? = null) {
        changing = source
        problem = null
        scope.launch {
            // The switch moves only once the server has recorded the choice.
            when (val answer = ask { app.server().setSource(source.publisherId, source.topic, enabled, duringQuietHours) }) {
                is Loaded.Ready -> (loaded as? Loaded.Ready)?.let { now ->
                    loaded = Loaded.Ready(now.value.map { if (it.publisherId == source.publisherId && it.topic == source.topic) it.copy(enabled = answer.value.enabled, duringQuietHours = answer.value.duringQuietHours) else it })
                }
                is Loaded.Failed -> problem = answer.message
                Loaded.Loading -> Unit
            }
            changing = null
        }
    }

    LazyColumn(Modifier.fillMaxSize()) {
        item { ScreenTitle(stringResource(R.string.sources), Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp)) }
        item {
            Text(
                stringResource(R.string.sources_help), Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        problem?.let { item { Problem(it) { problem = null; attempt++ } } }
        when (val now = loaded) {
            Loaded.Loading -> item { Busy() }
            is Loaded.Failed -> item { Problem(now.message) { loaded = Loaded.Loading; attempt++ } }
            is Loaded.Ready -> {
                if (now.value.isEmpty()) item { Empty(stringResource(R.string.sources_empty), stringResource(R.string.sources_empty_help)) }
                now.value.groupBy { it.publisherId }.forEach { (_, topics) ->
                    item {
                        Text(
                            topics.first().publisherName ?: stringResource(R.string.unnamed_source),
                            Modifier.padding(start = 24.dp, end = 24.dp, top = 20.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    items(topics) { source ->
                        Column(Modifier.padding(horizontal = 24.dp)) {
                            // Turning off always works, even for a source that is gone.
                            GoreeExpressiveSwitch(
                                readableTopic(source.topic), source.enabled, { change(source, it) },
                                enabled = changing == null && (source.enabled || source.canEnable),
                            )
                            // Every source has this switch, so a screen reader also hears which one it belongs to.
                            val duringQuietHours = stringResource(R.string.during_quiet_hours_named, readableTopic(source.topic))
                            if (quietHours && source.enabled) GoreeExpressiveSwitch(
                                stringResource(R.string.during_quiet_hours), source.duringQuietHours, { change(source, true, it) },
                                Modifier.padding(start = 24.dp).semantics { contentDescription = duringQuietHours }, enabled = changing == null,
                            )
                            if (!source.canEnable) Text(
                                stringResource(if (source.publisherName == null) R.string.source_unnamed else R.string.source_unavailable),
                                Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun DevicesScreen(app: NotifyApp) {
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf<Loaded<List<Device>>>(Loaded.Loading) }
    var removing by remember { mutableStateOf<Device?>(null) }
    LaunchedEffect(attempt) { loaded = ask { app.server().devices() } }
    LazyColumn(Modifier.fillMaxSize()) {
        item { ScreenTitle(stringResource(R.string.devices), Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 8.dp)) }
        when (val now = loaded) {
            Loaded.Loading -> item { Busy() }
            is Loaded.Failed -> item { Problem(now.message) { loaded = Loaded.Loading; attempt++ } }
            is Loaded.Ready -> items(now.value, { it.id.toString() }) { device ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 24.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    val own = device.id == app.session.device
                    Glyph(R.drawable.gc_keyline_rounded_stroke_smartphone, if (own) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.weight(1f)) {
                        Text(device.name, style = MaterialTheme.typography.titleMedium)
                        val seen = device.lastSeen
                        val status = when {
                            device.connected -> stringResource(R.string.device_connected)
                            seen != null -> stringResource(R.string.device_last_seen, ago(seen))
                            else -> stringResource(R.string.device_never_seen)
                        }
                        Text(
                            if (own) stringResource(R.string.source_and_time, stringResource(R.string.this_device), status) else status,
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // This phone leaves through Sign out, which also clears what it stored.
                    val removeThis = stringResource(R.string.remove_named, device.name)
                    if (!own) GoreeExpressiveButton(
                        stringResource(R.string.remove), { removing = device }, Modifier.semantics { contentDescription = removeThis }, GoreeButtonVariant.Quiet,
                    )
                }
                HorizontalDivider(Modifier.padding(start = 60.dp), color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
    removing?.let { device ->
        Confirm(stringResource(R.string.remove_title, device.name), stringResource(R.string.remove_text), stringResource(R.string.remove), { removing = null }) {
            removing = null
            scope.launch {
                val answer = ask { app.server().remove(device.id) }
                if (answer is Loaded.Failed) loaded = answer else attempt++
            }
        }
    }
}

@Composable
fun SettingsScreen(app: NotifyApp, onLeave: (Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var receiving by remember { mutableStateOf(!app.session.paused) }
    var name by remember { mutableStateOf(app.session.deviceName) }
    var saved by remember { mutableStateOf(app.session.deviceName) }
    var problem by remember { mutableStateOf<Int?>(null) }
    var leaving by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle(stringResource(R.string.settings))
        GoreeExpressiveSwitch(stringResource(R.string.receive_alerts), receiving, {
            receiving = it
            app.session.setPaused(!it)
            app.widgets.ask()
            if (it) ReceiverService.start(app) else ReceiverService.stop(app)
        })
        Text(
            stringResource(R.string.notification_settings),
            Modifier.fillMaxWidth().clickable {
                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }.heightIn(min = 48.dp).padding(vertical = 12.dp),
        )
        QuietHoursSetting(app)
        OutlinedTextField(
            name, { name = it.take(60) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.device_name)) },
            isError = problem != null, supportingText = problem?.let { { Text(stringResource(it)) } },
        )
        if (name.isNotBlank() && name.trim() != saved) GoreeExpressiveButton(stringResource(R.string.rename), {
            scope.launch {
                val device = app.session.device ?: return@launch
                val wanted = name.trim()
                when (val answer = ask { app.server().register(device, wanted) }) {
                    is Loaded.Failed -> problem = answer.message
                    else -> { app.session.setDeviceName(wanted); saved = wanted; name = wanted; problem = null }
                }
            }
        }, variant = GoreeButtonVariant.Tonal)
        Column(Modifier.padding(vertical = 4.dp)) {
            Text(stringResource(R.string.server), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(app.session.server?.url.orEmpty(), style = MaterialTheme.typography.bodyLarge)
        }
        app.session.account?.let { account ->
            Column(Modifier.padding(vertical = 4.dp)) {
                Text(stringResource(R.string.account), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(account, style = MaterialTheme.typography.bodyLarge)
            }
        }
        GoreeExpressiveButton(stringResource(R.string.sign_out), { leaving = true }, variant = GoreeButtonVariant.Outline, enabled = !busy)
    }
    if (leaving) Confirm(stringResource(R.string.sign_out_title), stringResource(R.string.sign_out_text), stringResource(R.string.sign_out), { leaving = false }) {
        leaving = false
        busy = true
        scope.launch { onLeave(withContext(Dispatchers.IO) { app.signOut() }) }
    }
}

@Composable
private fun Confirm(title: String, text: String, action: String, onCancel: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onCancel, title = { Text(title) }, text = { Text(text) },
    confirmButton = { GoreeExpressiveButton(action, onConfirm, variant = GoreeButtonVariant.Destructive) },
    dismissButton = { GoreeExpressiveButton(stringResource(R.string.cancel), onCancel, variant = GoreeButtonVariant.Quiet) },
)
