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
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.R
import com.goreecloud.notify.net.QuietHours
import com.goreecloud.ui.material3.GoreeButtonVariant
import com.goreecloud.ui.material3.GoreeExpressiveButton
import com.goreecloud.ui.material3.GoreeExpressiveSwitch
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.ZoneId
import java.util.Calendar

/** The phone's time zone under the name that the server accepts. */
internal fun zoneName(id: String = ZoneId.systemDefault().id): String = if (id in setOf("GMT", "Z", "Zulu", "UCT", "Etc/UTC", "Etc/GMT")) "UTC" else id

/** As the phone's own clock shows it, with or without AM and PM. */
private fun clock(context: Context, time: LocalTime): String = DateFormat.getTimeFormat(context).format(
    Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, time.hour); set(Calendar.MINUTE, time.minute) }.time,
)

/**
 * The daily period in which alerts wait. The server keeps it and holds the alerts back, so it counts for
 * all of the person's devices. The screen changes only once the server has recorded the choice.
 */
@Composable
fun QuietHoursSetting(app: NotifyApp) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf<Loaded<QuietHours?>>(Loaded.Loading) }
    var problem by remember { mutableStateOf<Int?>(null) }
    var saving by remember { mutableStateOf(false) }
    // True for the beginning, false for the end.
    var picking by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(attempt) { loaded = ask { app.server().quietHours() } }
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
    val hours = (now as? Loaded.Ready)?.value
    Column {
        GoreeExpressiveSwitch(
            stringResource(R.string.quiet_hours), hours != null,
            { save(if (it) QuietHours(LocalTime.of(22, 0), LocalTime.of(7, 0), zoneName()) else null) },
            enabled = now is Loaded.Ready && !saving,
        )
        Text(
            stringResource(if (hours == null) R.string.quiet_hours_help else R.string.quiet_hours_on_help), Modifier.padding(bottom = 4.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val message = problem ?: (now as? Loaded.Failed)?.message
        if (message != null) {
            Text(
                stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
            )
            if (now is Loaded.Failed) GoreeExpressiveButton(stringResource(R.string.retry), { loaded = Loaded.Loading; attempt++ }, variant = GoreeButtonVariant.Quiet)
        }
        if (hours != null) {
            Time(R.string.quiet_hours_from, clock(context, hours.start), !saving) { picking = true }
            Time(R.string.quiet_hours_until, clock(context, hours.end), !saving) { picking = false }
            // Someone who travels keeps the old times until they decide otherwise.
            if (hours.timeZone != zoneName()) {
                Text(
                    stringResource(R.string.quiet_hours_zone, hours.timeZone, zoneName()), Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
                GoreeExpressiveButton(stringResource(R.string.quiet_hours_use_zone), { save(hours.copy(timeZone = zoneName())) }, variant = GoreeButtonVariant.Quiet, enabled = !saving)
            }
        }
    }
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
private fun TimeDialog(@StringRes title: Int, time: LocalTime, other: LocalTime, onCancel: () -> Unit, onSave: (LocalTime) -> Unit) {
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
