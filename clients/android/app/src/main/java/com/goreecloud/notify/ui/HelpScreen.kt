package com.goreecloud.notify.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import com.goreecloud.notify.BuildConfig
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.R
import com.goreecloud.notify.net.QuietHours
import com.goreecloud.notify.net.RefusedException
import com.goreecloud.notify.net.Source
import com.goreecloud.notify.receive.ReceiverService
import com.goreecloud.notify.receive.ReceiverState
import com.goreecloud.notify.widget.isQuietAt
import com.goreecloud.ui.material3.GoreeButtonVariant
import com.goreecloud.ui.material3.GoreeCloudTheme
import com.goreecloud.ui.material3.GoreeExpressiveButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.time.Instant
import java.util.UUID

private const val GUIDE = "https://github.com/GoreeCloud/notify/blob/main/docs/GUIDE.md"
/** Only the makers can read what is sent there. */
private const val SECURITY = "https://github.com/GoreeCloud/notify/security/advisories/new"
private const val PATIENCE_MS = 30_000L

/**
 * The founder approved the drawing of these two pages on December 25, 2026. It also has "Report a problem".
 * That belongs to GoreeCloud Support and comes once Support can receive a report.
 */
@Composable
fun HelpPage(onCheck: () -> Unit, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    var problem by remember { mutableStateOf(false) }
    val open: (String) -> Unit = {
        problem = try {
            context.startActivity(Intent(Intent.ACTION_VIEW, it.toUri()))
            false
        } catch (_: ActivityNotFoundException) {
            true
        }
    }
    Page(
        colorResource(R.color.quiet_ground), 0.3f,
        top = {
            Box(Modifier.fillMaxSize()) {
                SetupArt(Scene.Help, Modifier.fillMaxSize())
                Leave(onBack)
            }
        },
        bottom = { Version(context) },
    ) {
        Title(R.string.help)
        HelpLine(R.drawable.gc_keyline_rounded_stroke_smartphone, R.string.help_check, R.string.help_check_text, false, onCheck)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        HelpLine(R.drawable.gc_keyline_rounded_stroke_book_open_text, R.string.help_guide, R.string.help_guide_text, true) { open(GUIDE) }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        HelpLine(R.drawable.gc_keyline_rounded_stroke_shield_lock, R.string.help_security, R.string.help_security_text, true) { open(SECURITY) }
        if (problem) Trouble(R.string.help_no_browser, Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun Leave(onBack: () -> Unit) = IconButton(
    onBack, Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).padding(start = 12.dp, top = 4.dp).size(48.dp),
) { Glyph(R.drawable.gc_keyline_rounded_stroke_arrow_left, colorResource(R.color.day), stringResource(R.string.back)) }

@Composable
private fun HelpLine(@DrawableRes icon: Int, @StringRes name: Int, @StringRes text: Int, outside: Boolean, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 76.dp).padding(vertical = 10.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
) {
    Icon(painterResource(icon), null, Modifier.size(26.dp), MaterialTheme.colorScheme.primary)
    Column(Modifier.weight(1f)) { NameAndText(stringResource(name), stringResource(text)) }
    Icon(
        painterResource(if (outside) R.drawable.gc_keyline_rounded_stroke_arrow_up_right else R.drawable.gc_keyline_rounded_stroke_chevron_right),
        if (outside) stringResource(R.string.help_outside) else null, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun NameAndText(name: String, text: String, trouble: Boolean = false) {
    Text(name, style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, lineHeight = 24.sp, letterSpacing = 0.sp), fontWeight = FontWeight.SemiBold)
    Text(
        text, color = if (trouble) GoreeCloudTheme.colors.warning else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp),
    )
}

@Composable
private fun Version(context: Context) = Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    val version = stringResource(R.string.help_version, BuildConfig.VERSION_NAME)
    val copied = stringResource(R.string.help_copied)
    Column(Modifier.weight(1f)) {
        Text(version, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        Text(stringResource(R.string.help_licence), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
    IconButton({
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(version, version))
        // Newer versions of Android say it themselves.
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
    }, Modifier.size(48.dp)) { Glyph(R.drawable.gc_keyline_rounded_stroke_copy, colorResource(R.color.day), stringResource(R.string.help_copy)) }
}

/** What one line of the check found. Unknown means that something else has to work first. */
internal enum class Finding { Good, Bad, Asking, Unknown }

internal fun findingOf(state: ReceiverState): Finding = when (state) {
    ReceiverState.Connected -> Finding.Good
    ReceiverState.Connecting -> Finding.Asking
    else -> Finding.Bad
}

/** What the page says at the top: [bad] things that hold alerts back, or null while that is not certain. */
internal fun held(findings: List<Finding>): Int? = findings.count { it == Finding.Bad }.takeIf { it > 0 || findings.all { one -> one == Finding.Good } }

/** Why there is no test alert. A server from before this feature does not know the question. */
@StringRes
internal fun explainTest(e: IOException): Int = when ((e as? RefusedException)?.status) {
    429 -> R.string.test_too_often
    404, 405 -> R.string.test_old_server
    else -> explain(e)
}

private class CheckLine(val name: String, val finding: Finding, val text: String, @param:StringRes val action: Int? = null, val onAction: () -> Unit = {})

private sealed interface Test {
    data object None : Test
    data object Sending : Test
    data class Sent(val alert: UUID) : Test
    data object Arrived : Test
    data class Failed(@param:StringRes val message: Int) : Test
}

/** Everything an alert has to pass on its way to this phone, in one line each, and a real alert to prove it. */
@Composable
fun CheckPage(app: NotifyApp, onSources: () -> Unit, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    val state by app.state.collectAsState()
    val now = rememberPermissions(thenSettings = true)
    var attempt by remember { mutableIntStateOf(0) }
    var sources by remember { mutableStateOf<Loaded<List<Source>>>(Loaded.Loading) }
    var quiet by remember { mutableStateOf<Loaded<QuietHours?>>(Loaded.Loading) }
    var test by remember { mutableStateOf<Test>(Test.None) }
    val connected = state == ReceiverState.Connected
    LaunchedEffect(attempt, connected) {
        sources = Loaded.Loading
        quiet = Loaded.Loading
        sources = ask { app.server().sources() }
        quiet = ask { app.server().quietHours() }
    }
    // The alert counts once this phone has stored it, the same as any other alert.
    LaunchedEffect(test) {
        val sent = test as? Test.Sent ?: return@LaunchedEffect
        val arrived = withTimeoutOrNull(PATIENCE_MS) { app.alerts.changes.first { withContext(Dispatchers.IO) { app.alerts.find(sent.alert) != null } } }
        test = if (arrived != null) Test.Arrived else Test.Failed(R.string.test_late)
    }
    val lines = listOf(notifications(now), sleep(now), server(app, state), sources(sources, onSources), quiet(quiet))
    val held = held(lines.map { it.finding })
    val rail = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f).compositeOver(MaterialTheme.colorScheme.background)
    val color = MaterialTheme.colorScheme.primary
    Page(
        colorResource(R.color.quiet_ground), null,
        top = {
            Leave(onBack)
            Row(
                Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).align(Alignment.CenterHorizontally).widthIn(max = 480.dp).fillMaxWidth().heightIn(min = 126.dp).drawBehind {
                    val x = if (layoutDirection == LayoutDirection.Ltr) RAIL.toPx() else size.width - RAIL.toPx()
                    drawLine(color, Offset(x, size.height / 2), Offset(x, size.height), 4.dp.toPx())
                }.padding(start = 18.dp, end = 24.dp, top = 6.dp, bottom = 14.dp),
                Arrangement.spacedBy(18.dp), Alignment.CenterVertically,
            ) {
                SetupArt(if ((held ?: 0) > 0) Scene.SmallTrouble else Scene.Small, Modifier.size(52.dp, 87.dp))
                ScreenTitle(
                    when {
                        held == 0 -> stringResource(R.string.check_good)
                        held != null -> pluralStringResource(R.plurals.check_held, held, held)
                        lines.any { it.finding == Finding.Asking } -> stringResource(R.string.check_asking)
                        else -> stringResource(R.string.check_unsure)
                    },
                    Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        },
        bottom = {
            if (held == 0) SendTest(test) {
                test = Test.Sending
                scope.launch {
                    test = withContext(Dispatchers.IO) {
                        try {
                            Test.Sent(app.server().sendTestAlert())
                        } catch (e: IOException) {
                            Test.Failed(explainTest(e))
                        }
                    }
                }
            } else Action(stringResource(R.string.check_again), { now.refresh(); attempt++ }, Modifier.testTag("check-again"), enabled = held != null || lines.none { it.finding == Finding.Asking })
        },
    ) {
        lines.forEachIndexed { place, line ->
            Row(Modifier.fillMaxWidth().rail(rail, first = place == 0, last = place == lines.lastIndex).heightIn(min = 76.dp).padding(vertical = 8.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
                Box(Modifier.width(40.dp), Alignment.Center) { Found(line.finding) }
                Column(Modifier.weight(1f)) { NameAndText(line.name, line.text, trouble = line.finding == Finding.Bad) }
                if (line.action != null) {
                    val label = stringResource(line.action)
                    val whole = stringResource(R.string.setup_action_for, line.name, label)
                    GoreeExpressiveButton(label, line.onAction, Modifier.semantics { contentDescription = whole }, GoreeButtonVariant.Tonal)
                }
            }
        }
    }
}

@Composable
private fun notifications(now: Permissions) = stringResource(R.string.setup_notifications).let {
    if (now.notifications) CheckLine(it, Finding.Good, stringResource(R.string.setup_allowed))
    else CheckLine(it, Finding.Bad, stringResource(R.string.setup_notifications_off), R.string.allow_background_action, now.allowNotifications)
}

@Composable
private fun sleep(now: Permissions) = stringResource(R.string.check_sleep).let {
    if (now.asleep) CheckLine(it, Finding.Good, stringResource(R.string.check_sleep_good))
    else CheckLine(it, Finding.Bad, stringResource(R.string.check_sleep_bad), R.string.allow_background_action, now.allowAsleep)
}

@Composable
private fun server(app: NotifyApp, state: ReceiverState): CheckLine {
    val address = app.session.server?.url.orEmpty().removePrefix("https://")
    val text = when (state) {
        ReceiverState.Connected -> stringResource(R.string.setup_ready_connected, address)
        ReceiverState.Connecting -> stringResource(R.string.receiver_connecting)
        ReceiverState.Off -> stringResource(R.string.receiver_off)
        ReceiverState.Waiting -> stringResource(R.string.check_no_server, address)
        ReceiverState.SignedOut -> stringResource(R.string.check_signed_out)
        ReceiverState.DeviceRemoved -> stringResource(R.string.receiver_removed)
        ReceiverState.TooManyDevices -> stringResource(R.string.receiver_too_many)
        ReceiverState.NotAllowed -> stringResource(R.string.receiver_not_allowed)
    }
    val name = stringResource(R.string.check_server)
    return if (state != ReceiverState.Off) CheckLine(name, findingOf(state), text) else CheckLine(name, Finding.Bad, text, R.string.allow_notifications_action) {
        app.session.setPaused(false)
        app.widgets.ask()
        ReceiverService.start(app)
    }
}

@Composable
private fun sources(loaded: Loaded<List<Source>>, onSources: () -> Unit): CheckLine {
    val name = stringResource(R.string.sources)
    return when (loaded) {
        Loaded.Loading -> CheckLine(name, Finding.Asking, stringResource(R.string.widget_loading))
        is Loaded.Failed -> CheckLine(name, Finding.Unknown, stringResource(R.string.check_later))
        is Loaded.Ready -> {
            val on = loaded.value.count { it.enabled }
            val all = loaded.value.count { it.enabled || it.canEnable }
            if (on > 0) CheckLine(name, Finding.Good, pluralStringResource(R.plurals.check_sources, all, on, all))
            else CheckLine(name, Finding.Bad, stringResource(R.string.setup_ready_no_sources), R.string.check_choose, onSources)
        }
    }
}

@Composable
private fun quiet(loaded: Loaded<QuietHours?>): CheckLine {
    val context = LocalContext.current
    val name = stringResource(R.string.quiet_hours)
    return when (loaded) {
        Loaded.Loading -> CheckLine(name, Finding.Asking, stringResource(R.string.widget_loading))
        is Loaded.Failed -> CheckLine(name, Finding.Unknown, stringResource(R.string.check_later))
        is Loaded.Ready -> loaded.value.let {
            when {
                it == null -> CheckLine(name, Finding.Good, stringResource(R.string.check_quiet_off))
                // Wanted by the person, and still the reason why an alert is late.
                it.isQuietAt(Instant.now()) -> CheckLine(name, Finding.Bad, stringResource(R.string.check_quiet_now, clock(context, it.end)))
                else -> CheckLine(name, Finding.Good, stringResource(R.string.check_quiet_on, clock(context, it.start), clock(context, it.end)))
            }
        }
    }
}

/** The sign stands on the line, so its ground hides the line in any case. */
@Composable
private fun Found(finding: Finding) = when (finding) {
    Finding.Good -> Done(34, stringResource(R.string.check_line_good))
    Finding.Bad -> Box(Modifier.size(34.dp).background(GoreeCloudTheme.colors.warning, CircleShape), Alignment.Center) {
        Icon(painterResource(R.drawable.gc_keyline_rounded_stroke_x), stringResource(R.string.check_line_bad), Modifier.size(20.dp), GoreeCloudTheme.colors.onWarning)
    }
    Finding.Asking -> Box(Modifier.size(34.dp).background(MaterialTheme.colorScheme.background, CircleShape), Alignment.Center) { CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 3.dp) }
    Finding.Unknown -> Box(Modifier.size(26.dp).background(MaterialTheme.colorScheme.background, CircleShape).border(4.dp, MaterialTheme.colorScheme.outline, CircleShape))
}

@Composable
private fun SendTest(test: Test, onSend: () -> Unit) {
    val busy = test == Test.Sending || test is Test.Sent
    Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        if (test == Test.Arrived) Done(24, null)
        Text(
            stringResource(when (test) {
                Test.Arrived -> R.string.test_arrived
                is Test.Failed -> test.message
                else -> R.string.test_text
            }),
            Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            color = if (test is Test.Failed) GoreeCloudTheme.colors.warning else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp),
        )
    }
    Action(stringResource(R.string.test_send), onSend, Modifier.testTag("send-test"), busyLabel = if (busy) stringResource(R.string.test_waiting) else null)
}
