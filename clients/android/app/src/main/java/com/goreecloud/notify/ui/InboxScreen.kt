package com.goreecloud.notify.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.R
import com.goreecloud.notify.data.AlertLevel
import com.goreecloud.notify.data.AlertText
import com.goreecloud.notify.data.StoredAlert
import com.goreecloud.notify.data.byDay
import com.goreecloud.notify.data.happened
import com.goreecloud.notify.data.readableTopic
import com.goreecloud.notify.receive.ReceiverState
import com.goreecloud.notify.signin.SignInStep
import com.goreecloud.ui.material3.GoreeButtonVariant
import com.goreecloud.ui.material3.GoreeCloudTheme
import com.goreecloud.ui.material3.GoreeExpressiveButton
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The inbox is a timeline: the time on the left, a line through the day, and what happened on the right. */
@Composable
fun InboxScreen(app: NotifyApp, onOpen: (UUID) -> Unit, onSources: () -> Unit, onLeave: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val state by app.state.collectAsState()
    val changes by app.alerts.changes.collectAsState()
    // Asked again whenever the screen returns, because the day or the time zone may have changed.
    var visit by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        visit++
        onPauseOrDispose {}
    }
    val alerts by produceState<List<StoredAlert>?>(null, changes) { value = withContext(Dispatchers.IO) { app.alerts.newest() } }
    val shown = alerts ?: return
    val zone = remember(visit) { ZoneId.systemDefault() }
    val today = remember(visit, changes) { LocalDate.now(zone) }
    val days = remember(shown, zone) { byDay(shown, zone) }
    val unread = shown.count { !it.read }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item("title") {
            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    ScreenTitle(stringResource(R.string.inbox))
                    StateLine(state, unread)
                }
                if (unread > 0) IconButton({
                    scope.launch(Dispatchers.IO) { app.alerts.markAllRead(); shown.forEach { app.announcer.dismiss(it.alert.id.toString()) } }
                }, Modifier.size(48.dp)) {
                    Glyph(R.drawable.notify_all_read, MaterialTheme.colorScheme.primary, stringResource(R.string.mark_all_read))
                }
            }
        }
        if (state.needsPerson) item("stopped") { Stopped(app, state, onLeave) }
        item("permissions") { Permissions() }
        if (shown.isEmpty() && !state.needsPerson) item("empty") { AllQuiet(onSources) }
        days.forEach { day ->
            item("day ${day.date}") { DayTitle(day.date, today) }
            itemsIndexed(day.alerts, { _, it -> it.alert.id.toString() }) { place, stored ->
                Moment(stored, first = place == 0, last = place == day.alerts.lastIndex) { onOpen(stored.alert.id) }
            }
        }
    }
}

@Composable
private fun StateLine(state: ReceiverState, unread: Int) {
    val text = when (state) {
        ReceiverState.Off -> stringResource(R.string.receiver_off)
        ReceiverState.Connecting -> stringResource(R.string.receiver_connecting)
        ReceiverState.Connected -> if (unread == 0) stringResource(R.string.receiver_connected) else pluralStringResource(R.plurals.receiver_connected_unread, unread, unread)
        ReceiverState.Waiting -> stringResource(R.string.receiver_waiting)
        ReceiverState.NotAllowed -> stringResource(R.string.receiver_not_allowed)
        ReceiverState.SignedOut -> stringResource(R.string.signed_out)
        ReceiverState.DeviceRemoved, ReceiverState.TooManyDevices -> stringResource(R.string.not_receiving)
    }
    val color = when (state) {
        ReceiverState.Connected -> GoreeCloudTheme.colors.positive
        ReceiverState.Off, ReceiverState.Connecting -> MaterialTheme.colorScheme.outline
        else -> GoreeCloudTheme.colors.warning
    }
    Row(Modifier.semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Alerts can't reach this phone until the person does something, so that comes before everything else. */
@Composable
private fun Stopped(app: NotifyApp, state: ReceiverState, onLeave: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val step by app.signIn.step.collectAsState()
    val text = when (state) {
        ReceiverState.SignedOut -> when (val now = step) {
            is SignInStep.Failed -> now.message
            SignInStep.InBrowser -> R.string.continue_in_browser
            SignInStep.Working -> R.string.connecting
            SignInStep.Idle -> R.string.receiver_signed_out
        }
        ReceiverState.DeviceRemoved -> R.string.receiver_removed
        else -> R.string.receiver_too_many
    }
    Column(
        Modifier.fillMaxWidth().padding(top = 16.dp).background(look(AlertLevel.Warning).ground).padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Mark(look(AlertLevel.Warning), 40.dp, description = null)
            Text(stringResource(R.string.stopped_heading), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        }
        Text(stringResource(text), style = MaterialTheme.typography.bodyLarge)
        // The same person can go on where they were. Their alerts and this device stay.
        if (state == ReceiverState.SignedOut) GoreeExpressiveButton(stringResource(R.string.sign_in_again), {
            app.session.server?.let { app.signIn.start(context, it, app.session.deviceName) }
        }, Modifier.fillMaxWidth())
        else GoreeExpressiveButton(stringResource(R.string.start_over), { scope.launch { onLeave(withContext(Dispatchers.IO) { app.signOut() }) } }, Modifier.fillMaxWidth())
    }
}

/** Nothing arrived yet. The picture is the app's own icon, with everything in order. */
@Composable
private fun AllQuiet(onSources: () -> Unit) = Column(
    Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
) {
    Image(painterResource(R.drawable.notify_all_quiet), null, Modifier.size(176.dp))
    Text(stringResource(R.string.inbox_empty), Modifier.padding(top = 12.dp).semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.inbox_empty_help), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    GoreeExpressiveButton(stringResource(R.string.choose_sources), onSources, Modifier.padding(top = 4.dp), GoreeButtonVariant.Tonal)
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
    if (allowed && unrestricted) return
    Column(Modifier.padding(top = 12.dp)) {
        if (!allowed) Attention(stringResource(R.string.allow_notifications), stringResource(R.string.allow_notifications_action)) {
            if (Build.VERSION.SDK_INT >= 33) ask.launch(Manifest.permission.POST_NOTIFICATIONS) else settings()
        }
        if (!unrestricted) Attention(stringResource(R.string.allow_background), stringResource(R.string.allow_background_action)) {
            context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri()))
        }
    }
}

@Composable
private fun DayTitle(date: LocalDate, today: LocalDate) {
    val context = LocalContext.current
    val name = when (date) {
        today -> stringResource(R.string.today)
        today.minusDays(1) -> stringResource(R.string.yesterday)
        else -> DateUtils.formatDateTime(
            context, date.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(), DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE,
        )
    }
    Text(
        name, Modifier.padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 12.dp).semantics { heading() },
        style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 28.sp), fontWeight = FontWeight.Bold, color = colorResource(R.color.day),
    )
}

/** One alert on the line. With very large text the time moves above the source, so that the words keep their room. */
@Composable
private fun Moment(stored: StoredAlert, first: Boolean, last: Boolean, onClick: () -> Unit) {
    val alert = stored.alert
    val text = remember(alert) { AlertText.of(alert) }
    val look = look(text.level)
    val source = alert.publisherName ?: stringResource(R.string.unnamed_source)
    val clock = DateFormat.getTimeFormat(LocalContext.current).format(Date.from(alert.created))
    val problem = text.level != AlertLevel.Info
    val new = stringResource(R.string.unread)
    val scale = LocalDensity.current.fontScale
    val beside = scale <= 1.3f
    val clockWidth = if (beside) 62.dp * scale.coerceAtLeast(1f) else 0.dp
    val start = if (beside) 16.dp else 24.dp
    val gap = 10.dp
    val center = start + clockWidth + (if (beside) gap else 0.dp) + NODE / 2
    val rail = MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).drawBehind {
            val x = if (layoutDirection == LayoutDirection.Ltr) center.toPx() else size.width - center.toPx()
            // A day with one alert needs no line.
            if (!first || !last) drawLine(rail, Offset(x, if (first) (NODE / 2).toPx() else 0f), Offset(x, size.height - if (last) SPACE.toPx() else 0f), 2.dp.toPx())
        }.padding(start = start, end = 24.dp, bottom = SPACE),
    ) {
        if (beside) {
            Box(Modifier.width(clockWidth).heightIn(min = NODE), contentAlignment = Alignment.CenterEnd) {
                Text(clock, style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, letterSpacing = 0.sp, fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            Spacer(Modifier.width(gap))
        }
        Box(Modifier.size(NODE), contentAlignment = Alignment.Center) {
            if (problem) Mark(look, NODE, filled = !stored.read, description = if (stored.read) look.name else stringResource(R.string.level_unread, look.name.orEmpty()))
            else Box(
                Modifier.size(14.dp).background(if (stored.read) MaterialTheme.colorScheme.background else look.color, CircleShape).border(3.dp, look.color, CircleShape)
                    .then(if (stored.read) Modifier else Modifier.semantics { contentDescription = new }),
            )
        }
        Spacer(Modifier.width(gap))
        Column(Modifier.weight(1f).padding(top = 5.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text.title ?: readableTopic(alert.topic),
                style = if (problem) MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, lineHeight = 25.sp) else MaterialTheme.typography.titleMedium,
                fontWeight = if (stored.read) FontWeight.Normal else FontWeight.Bold, color = if (problem) look.color else MaterialTheme.colorScheme.onBackground,
                maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
            text.body?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onBackground) }
            Text(
                if (beside) source else stringResource(R.string.source_and_time, source, clock),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val NODE = 34.dp
private val SPACE = 24.dp

@Composable
fun AlertScreen(app: NotifyApp, id: UUID, onSources: () -> Unit, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val changes by app.alerts.changes.collectAsState()
    val stored by produceState<Loaded<StoredAlert?>>(Loaded.Loading, id, changes) { value = ask { app.alerts.find(id) } }
    LaunchedEffect(id) {
        withContext(Dispatchers.IO) { app.alerts.markRead(id) }
        app.announcer.dismiss(id.toString())
    }
    val alert = (stored as? Loaded.Ready)?.value?.alert
    val text = remember(alert) { alert?.let(AlertText::of) }
    val look = look(text?.level ?: AlertLevel.Info)
    val sides = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        // The color reaches under the status bar. The words do not.
        Column(
            Modifier.fillMaxWidth().background(look.ground).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)).windowInsetsPadding(sides)
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            IconButton(onBack, Modifier.offset(x = (-12).dp).size(48.dp)) { Glyph(R.drawable.gc_keyline_rounded_stroke_arrow_left, MaterialTheme.colorScheme.onBackground, stringResource(R.string.back)) }
            if (alert != null && text != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Mark(look, 48.dp, description = null)
                    Column {
                        look.name?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                        Text(
                            stringResource(R.string.source_and_time, alert.publisherName ?: stringResource(R.string.unnamed_source), ago(alert.created)),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                ScreenTitle(text.title ?: readableTopic(alert.topic))
            }
        }
        if (alert == null || text == null) return@Column
        Column(Modifier.windowInsetsPadding(sides).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)).padding(horizontal = 24.dp, vertical = 22.dp)) {
            SelectionContainer {
                Column {
                    Text(text.body ?: stringResource(R.string.no_text), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp, lineHeight = 26.sp))
                    Text(stringResource(R.string.details), Modifier.padding(top = 28.dp, bottom = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                    val zone = ZoneId.systemDefault()
                    val since = text.details.firstOrNull { it.first == "happened" }?.let { happened(it.second, zone) }
                    // Senders name the minute. Two times that are practically the same say nothing more than one.
                    val soon = since != null && Duration.between(since, alert.created).abs() < Duration.ofMinutes(2)
                    val facts = listOf(
                        stringResource(R.string.detail_received) to moment(alert.created, zone), stringResource(R.string.detail_topic) to readableTopic(alert.topic),
                        stringResource(R.string.detail_source) to (alert.publisherName ?: stringResource(R.string.unnamed_source)),
                    ) + text.details.filterNot { soon && it.first == "happened" }.map { (name, value) ->
                        name.replace('_', ' ').replaceFirstChar { it.uppercase() } to if (name == "happened" && since != null) moment(since, zone) else value
                    }
                    facts.forEach { (name, value) -> Fact(name, value) }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
            GoreeExpressiveButton(stringResource(R.string.source_settings), onSources, Modifier.offset(x = (-12).dp).padding(top = 16.dp), GoreeButtonVariant.Quiet)
        }
    }
}

/** In the phone's own time, however the sender writes it. */
@Composable
private fun moment(time: Instant, zone: ZoneId): String {
    val context = LocalContext.current
    return if (time.atZone(zone).toLocalDate() == LocalDate.now(zone)) stringResource(R.string.today_at, DateFormat.getTimeFormat(context).format(Date.from(time)))
    else DateUtils.formatDateTime(context, time.toEpochMilli(), DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)
}

/** A name and its value. Side by side when both are short, one above the other when not. */
@Composable
private fun Fact(name: String, value: String) {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    FlowRow(Modifier.fillMaxWidth().padding(vertical = 13.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(name, Modifier.padding(end = 16.dp), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp), fontWeight = FontWeight.Medium)
    }
}
