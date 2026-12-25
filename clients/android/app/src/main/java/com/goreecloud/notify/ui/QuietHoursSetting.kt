package com.goreecloud.notify.ui

import android.content.Context
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberTimePickerState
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.R
import com.goreecloud.notify.net.QuietHours
import com.goreecloud.ui.material3.GoreeButtonVariant
import com.goreecloud.ui.material3.GoreeExpressiveButton
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.ZoneId
import java.util.Calendar

/** The phone's time zone under the name that the server accepts. */
internal fun zoneName(id: String = ZoneId.systemDefault().id): String = if (id in setOf("GMT", "Z", "Zulu", "UCT", "Etc/UTC", "Etc/GMT")) "UTC" else id

/** As the phone's own clock shows it, with or without AM and PM. */
internal fun clock(context: Context, time: LocalTime): String = DateFormat.getTimeFormat(context).format(
    Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, time.hour); set(Calendar.MINUTE, time.minute) }.time,
)

/**
 * The daily period in which alerts wait. The server keeps it and holds the alerts back, so it counts for
 * all of the person's devices. The screen changes only once the server has recorded the choice.
 */
@Composable
fun QuietHoursSetting(app: NotifyApp, offline: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf<Loaded<QuietHours?>>(Loaded.Loading) }
    var problem by remember { mutableStateOf<Int?>(null) }
    var saving by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    // True for the beginning, false for the end.
    var picking by remember { mutableStateOf<Boolean?>(null) }
    // Asked again when the connection is back, because another device may have changed the times.
    LaunchedEffect(attempt, offline) { if (!offline) loaded = ask { app.server().quietHours() } }
    LaunchedEffect(loaded) { (loaded as? Loaded.Ready)?.let { app.widgets.heard(it.value) } }

    fun save(hours: QuietHours?) {
        saving = true
        problem = null
        scope.launch {
            when (val answer = ask { app.server().setQuietHours(hours) }) {
                is Loaded.Ready -> loaded = answer
                // The general text for this is about names.
                is Loaded.Failed -> problem = if (answer.message == R.string.error_invalid) R.string.quiet_hours_refused else answer.message
                Loaded.Loading -> Unit
            }
            saving = false
        }
    }

    val now = loaded
    val ready = now is Loaded.Ready && !offline
    val hours = (now as? Loaded.Ready)?.value
    val name = stringResource(R.string.quiet_hours)
    val detail = when {
        offline -> stringResource(R.string.quiet_hours_offline)
        now is Loaded.Loading -> stringResource(R.string.widget_loading)
        hours != null -> stringResource(R.string.widget_quiet_times, clock(context, hours.start), clock(context, hours.end))
        now is Loaded.Ready -> stringResource(R.string.widget_quiet_any_time)
        else -> null
    }
    SettingRow(
        R.drawable.gc_keyline_rounded_stroke_moon, name,
        if (ready && hours != null) Modifier.clickable(!saving, stringResource(R.string.quiet_hours_change), Role.Button) { choosing = true } else Modifier,
        detail, if (ready && hours != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        if (ready) Switch(
            hours != null, { save(if (it) QuietHours(LocalTime.of(22, 0), LocalTime.of(7, 0), zoneName()) else null) },
            Modifier.semantics { contentDescription = name }, enabled = !saving,
        )
    }
    val message = problem ?: (now as? Loaded.Failed)?.message
    if (message != null && !offline) {
        Text(
            stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
        )
        if (now is Loaded.Failed) GoreeExpressiveButton(stringResource(R.string.retry), { loaded = Loaded.Loading; attempt++ }, variant = GoreeButtonVariant.Quiet)
    }
    // Someone who travels keeps the old times until they decide otherwise.
    if (ready && hours != null && hours.timeZone != zoneName()) {
        Text(stringResource(R.string.quiet_hours_zone, hours.timeZone, zoneName()), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium)
        GoreeExpressiveButton(stringResource(R.string.quiet_hours_use_zone), { save(hours.copy(timeZone = zoneName())) }, variant = GoreeButtonVariant.Quiet, enabled = !saving)
    }
    if (choosing && hours != null) AlertDialog(
        onDismissRequest = { choosing = false }, title = { Text(name) },
        text = {
            Column {
                Text(stringResource(R.string.quiet_hours_on_help), Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodyMedium)
                Time(R.string.quiet_hours_from, clock(context, hours.start), !saving) { picking = true }
                Time(R.string.quiet_hours_until, clock(context, hours.end), !saving) { picking = false }
            }
        },
        confirmButton = { GoreeExpressiveButton(stringResource(R.string.done), { choosing = false }) },
    )
    val start = picking
    if (hours != null && start != null) TimeDialog(
        if (start) R.string.quiet_hours_from else R.string.quiet_hours_until, if (start) hours.start else hours.end, if (start) hours.end else hours.start,
        onCancel = { picking = null },
    ) {
        picking = null
        save(if (start) hours.copy(start = it) else hours.copy(end = it))
    }
}

@Composable
private fun Time(@StringRes label: Int, value: String, enabled: Boolean, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(enabled, role = Role.Button, onClick = onClick).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Text(stringResource(label), Modifier.weight(1f))
    Text(value, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TimeDialog(@StringRes title: Int, time: LocalTime, other: LocalTime, onCancel: () -> Unit, onSave: (LocalTime) -> Unit) {
    val state = rememberTimePickerState(time.hour, time.minute, DateFormat.is24HourFormat(LocalContext.current))
    val chosen = LocalTime.of(state.hour, state.minute)
    AlertDialog(
        onDismissRequest = onCancel, title = { Text(stringResource(title)) },
        text = {
            Column {
                TimeInput(state)
                if (chosen == other) Text(stringResource(R.string.quiet_hours_same), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = { GoreeExpressiveButton(stringResource(R.string.save), { onSave(chosen) }, enabled = chosen != other) },
        dismissButton = { GoreeExpressiveButton(stringResource(R.string.cancel), onCancel, variant = GoreeButtonVariant.Quiet) },
    )
}
