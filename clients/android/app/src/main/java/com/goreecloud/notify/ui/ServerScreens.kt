package com.goreecloud.notify.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.R
import com.goreecloud.notify.data.readableTopic
import com.goreecloud.notify.net.Device
import com.goreecloud.notify.net.NotifyApi
import com.goreecloud.notify.net.Refusal
import com.goreecloud.notify.net.RefusedException
import com.goreecloud.notify.net.Source
import com.goreecloud.ui.material3.GoreeButtonVariant
import com.goreecloud.ui.material3.GoreeExpressiveButton
import com.goreecloud.ui.material3.GoreeExpressiveSwitch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal fun NotifyApp.server(): NotifyApi = api() ?: throw RefusedException(Refusal.SignedOut)

/** The person's sources. The page and the setup guide show the same list. */
class SourcesModel(private val app: NotifyApp) {
    var loaded by mutableStateOf<Loaded<List<Source>>>(Loaded.Loading)
        private set
    var changing by mutableStateOf<Source?>(null)
        private set
    var problem by mutableStateOf<Int?>(null)
        private set

    suspend fun load() {
        problem = null
        loaded = ask { app.server().sources() }
    }

    suspend fun retry() {
        loaded = Loaded.Loading
        load()
    }

    fun change(scope: CoroutineScope, source: Source, enabled: Boolean, duringQuietHours: Boolean? = null) {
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
}

/** The first source on the page that could be let through quiet hours. None while nothing is on, or once somebody has done it. */
internal fun firstForNight(sources: List<Source>): Source? {
    val on = sources.filter { it.enabled }
    if (on.any { it.duringQuietHours }) return null
    // The page puts the sources of one sender together.
    return sources.groupBy { it.publisherId }.values.flatten().firstOrNull { it.enabled }
}

@Composable
fun rememberSources(app: NotifyApp): SourcesModel = remember(app) { SourcesModel(app) }

@Composable
fun SourcesScreen(app: NotifyApp, tips: Tips) {
    val scope = rememberCoroutineScope()
    val model = rememberSources(app)
    var attempt by remember { mutableIntStateOf(0) }
    var quietHours by remember { mutableStateOf(false) }
    LaunchedEffect(attempt) { if (model.loaded is Loaded.Failed) model.retry() else model.load() }
    // The extra choice only means something while quiet hours are on.
    LaunchedEffect(attempt) { quietHours = (ask { app.server().quietHours() } as? Loaded.Ready)?.value != null }
    val changing = model.changing
    val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
    // The middle of a switch at the end of its row.
    val middle = with(LocalDensity.current) { 26.dp.toPx() }
    // The tip about it stands at the first of them, as long as nobody has used one.
    val nightly = if (quietHours) firstForNight((model.loaded as? Loaded.Ready)?.value.orEmpty()) else null

    LazyColumn(Modifier.fillMaxSize()) {
        item { ScreenTitle(stringResource(R.string.sources), Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp)) }
        item {
            Text(
                stringResource(R.string.sources_help), Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        model.problem?.let { item { Problem(it) { attempt++ } } }
        when (val now = model.loaded) {
            Loaded.Loading -> item { Busy() }
            is Loaded.Failed -> item { Problem(now.message) { attempt++ } }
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
                                readableTopic(source.topic), source.enabled, { model.change(scope, source, it) },
                                enabled = changing == null && (source.enabled || source.canEnable),
                            )
                            // Every source has this switch, so a screen reader also hears which one it belongs to.
                            val duringQuietHours = stringResource(R.string.during_quiet_hours_named, readableTopic(source.topic))
                            if (quietHours && source.enabled) GoreeExpressiveSwitch(
                                stringResource(R.string.during_quiet_hours), source.duringQuietHours, { tips.done(Tip.Night); model.change(scope, source, true, it) },
                                Modifier.padding(start = 24.dp).then(if (source == nightly) Modifier.tipTarget(tips, Tip.Night) { if (ltr) it.right - middle else it.left + middle } else Modifier).semantics { contentDescription = duringQuietHours }, enabled = changing == null,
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
internal fun Confirm(title: String, text: String, action: String, onCancel: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onCancel, title = { Text(title) }, text = { Text(text) },
    confirmButton = { GoreeExpressiveButton(action, onConfirm, variant = GoreeButtonVariant.Destructive) },
    dismissButton = { GoreeExpressiveButton(stringResource(R.string.cancel), onCancel, variant = GoreeButtonVariant.Quiet) },
)
