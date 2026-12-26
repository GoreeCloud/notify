package com.goreecloud.notify.ui

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.R
import com.goreecloud.notify.receive.ReceiverService
import com.goreecloud.notify.receive.ReceiverState
import com.goreecloud.ui.material3.GoreeAi
import com.goreecloud.ui.material3.GoreeAiProvider
import com.goreecloud.ui.material3.GoreeAiSettings
import com.goreecloud.ui.material3.GoreeAiText
import com.goreecloud.ui.material3.GoreeButtonVariant
import com.goreecloud.ui.material3.GoreeCloudTheme
import com.goreecloud.ui.material3.GoreeExpressiveButton
import com.goreecloud.ui.material3.GoreeScreenshotMode
import com.goreecloud.ui.material3.GoreeScreenshotSettings
import com.goreecloud.ui.material3.GoreeScreenshotText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A page inside the settings. All but Setup fill the screen, and the first two come from GoreeCloud UI. */
enum class SettingsPage { Ai, Screenshots, Setup, Help, Check }

/** The founder approved the drawing of these settings on December 25, 2026. */
@Composable
fun SettingsScreen(app: NotifyApp, onPage: (SettingsPage) -> Unit, onLeave: (Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by app.state.collectAsState()
    val ai by produceState<GoreeAi?>(null) { value = app.ai() }
    var receiving by remember { mutableStateOf(!app.session.paused) }
    var leaving by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp)) {
        ScreenTitle(stringResource(R.string.settings))
        Connection(app, state)

        Section(R.string.settings_alerts)
        SettingRow(
            R.drawable.gc_keyline_rounded_stroke_bell, stringResource(R.string.receive_alerts),
            Modifier.toggleable(receiving, role = Role.Switch) {
                receiving = it
                app.session.setPaused(!it)
                app.widgets.ask()
                if (it) ReceiverService.start(app) else ReceiverService.stop(app)
            },
        ) { Switch(receiving, onCheckedChange = null) }
        Line()
        SettingRow(
            R.drawable.gc_keyline_rounded_stroke_volume, stringResource(R.string.sounds),
            Modifier.clickable(role = Role.Button) {
                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            },
        ) { Next() }
        Line()
        QuietHoursSetting(app, offline = state == ReceiverState.Waiting)

        Section(R.string.settings_privacy)
        SettingRow(
            R.drawable.gc_keyline_rounded_stroke_sparkles, stringResource(R.string.ai),
            Modifier.clickable(role = Role.Button) { onPage(SettingsPage.Ai) },
            // Empty until the phone has opened the saved choice, so that it never says something wrong.
            value = ai?.let {
                stringResource(when (it.state.chosen) {
                    GoreeAiProvider.GoreeCloudAi -> R.string.ai_server
                    GoreeAiProvider.OpenRouter -> R.string.ai_openrouter
                    null -> R.string.ai_off
                })
            },
        ) { Next() }
        Line()
        SettingRow(
            R.drawable.gc_keyline_rounded_stroke_capture, stringResource(R.string.screenshots),
            Modifier.clickable(role = Role.Button) { onPage(SettingsPage.Screenshots) },
            value = stringResource(when (app.screenshots.choices.app) {
                GoreeScreenshotMode.Block -> R.string.screenshots_blocked
                GoreeScreenshotMode.UntilLeaving -> R.string.screenshots_until_leaving
                GoreeScreenshotMode.Always -> R.string.screenshots_allowed
            }),
        ) { Next() }

        Section(R.string.settings_help)
        SettingRow(
            R.drawable.gc_keyline_rounded_stroke_lightbulb, stringResource(R.string.setup_and_tips), Modifier.clickable(role = Role.Button) { onPage(SettingsPage.Setup) },
        ) { Next() }
        Line()
        SettingRow(R.drawable.gc_keyline_rounded_stroke_lifebuoy, stringResource(R.string.help), Modifier.testTag("help").clickable(role = Role.Button) { onPage(SettingsPage.Help) }) { Next() }

        Section(R.string.settings_account)
        SettingRow(R.drawable.gc_keyline_rounded_stroke_user, app.session.account ?: stringResource(R.string.account_unnamed)) {
            TextButton({ leaving = true }, Modifier.offset(x = 12.dp), enabled = !busy) {
                Text(stringResource(R.string.sign_out), style = MaterialTheme.typography.titleSmall)
            }
        }
    }
    if (leaving) Confirm(stringResource(R.string.sign_out_title), stringResource(R.string.sign_out_text), stringResource(R.string.sign_out), { leaving = false }) {
        leaving = false
        busy = true
        scope.launch { onLeave(withContext(Dispatchers.IO) { app.signOut() }) }
    }
}

@Composable
private fun Section(@StringRes title: Int) = Text(
    stringResource(title), Modifier.padding(top = 20.dp).semantics { heading() },
    color = colorResource(R.color.day), style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold),
)

@Composable
private fun Line() = HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

/** An icon, a name, perhaps a line about it, and on the right what it is set to. With large text that moves below the name. */
@Composable
internal fun SettingRow(
    @DrawableRes icon: Int, name: String, modifier: Modifier = Modifier, detail: String? = null,
    detailColor: Color = MaterialTheme.colorScheme.onSurfaceVariant, value: String? = null, end: @Composable RowScope.() -> Unit,
) = Row(
    modifier.fillMaxWidth().heightIn(min = if (detail == null) 58.dp else 68.dp).padding(vertical = 8.dp),
    horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically,
) {
    val large = LocalDensity.current.fontScale > 1.3f
    Glyph(icon, MaterialTheme.colorScheme.primary)
    Column(Modifier.weight(1f)) {
        Text(name, style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, letterSpacing = 0.sp))
        if (detail != null) Text(detail, color = detailColor, style = MaterialTheme.typography.bodyMedium)
        if (value != null && large) Value(value)
    }
    if (value != null && !large) Value(value)
    end()
}

@Composable
private fun Value(value: String) = Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

@Composable
private fun Next() =
    Icon(painterResource(R.drawable.gc_keyline_rounded_stroke_chevron_right), null, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurfaceVariant)

/** This phone, its server, and whether alerts get from one to the other. */
@Composable
private fun Connection(app: NotifyApp, state: ReceiverState) {
    var name by remember { mutableStateOf(app.session.deviceName) }
    var renaming by remember { mutableStateOf(false) }
    val server = app.session.server?.url.orEmpty().removePrefix("https://")
    val said = stringResource(when (state) {
        ReceiverState.Off -> R.string.receiver_off
        ReceiverState.Connecting -> R.string.receiver_connecting
        ReceiverState.Connected -> R.string.receiver_connected
        ReceiverState.Waiting -> R.string.settings_waiting
        ReceiverState.SignedOut -> R.string.receiver_signed_out
        ReceiverState.DeviceRemoved -> R.string.receiver_removed
        ReceiverState.TooManyDevices -> R.string.receiver_too_many
        ReceiverState.NotAllowed -> R.string.receiver_not_allowed
    })
    val trouble = state != ReceiverState.Connected && state != ReceiverState.Connecting && state != ReceiverState.Off
    val whole = stringResource(R.string.settings_connection, name, server, said)
    Row(Modifier.fillMaxWidth().padding(top = 16.dp).clearAndSetSemantics { contentDescription = whole }, verticalAlignment = Alignment.CenterVertically) {
        Stop(R.drawable.gc_keyline_rounded_stroke_smartphone, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary)
        Track(Modifier.weight(1f), whole = state != ReceiverState.Off)
        when (state) {
            ReceiverState.Connected -> Middle(R.drawable.gc_keyline_rounded_stroke_check, GoreeCloudTheme.colors.positive, GoreeCloudTheme.colors.onPositive)
            ReceiverState.Connecting -> CircularProgressIndicator(Modifier.padding(4.dp).size(26.dp), strokeWidth = 3.dp)
            ReceiverState.Off -> Middle(R.drawable.gc_keyline_rounded_stroke_pause, MaterialTheme.colorScheme.outline, MaterialTheme.colorScheme.surface)
            else -> Middle(R.drawable.gc_keyline_rounded_stroke_x, GoreeCloudTheme.colors.warning, GoreeCloudTheme.colors.onWarning)
        }
        Track(Modifier.weight(1f), whole = state == ReceiverState.Connected)
        Stop(R.drawable.gc_keyline_rounded_stroke_server, colorResource(R.color.info_ground), colorResource(R.color.day))
    }
    val strong = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        val rename = stringResource(R.string.rename_named, name)
        Box(Modifier.weight(1f)) {
            Row(
                Modifier.clickable(role = Role.Button) { renaming = true }.semantics(mergeDescendants = true) { contentDescription = rename }.heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(name, Modifier.weight(1f, fill = false).clearAndSetSemantics {}, style = strong)
                Icon(painterResource(R.drawable.gc_keyline_rounded_stroke_pen), null, Modifier.size(16.dp), MaterialTheme.colorScheme.primary)
            }
        }
        // The line above already says it to a screen reader.
        Text(server, Modifier.weight(1f).clearAndSetSemantics {}, style = strong, textAlign = TextAlign.End)
    }
    if (trouble || state == ReceiverState.Off) Text(
        said, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (trouble) GoreeCloudTheme.colors.warning else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
    )
    if (renaming) RenameDialog(app, name, { renaming = false }) { name = it; renaming = false }
}

@Composable
private fun Stop(@DrawableRes icon: Int, ground: Color, color: Color) =
    Box(Modifier.size(56.dp).background(ground, RoundedCornerShape(19.dp)), contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), null, Modifier.size(26.dp), color)
    }

@Composable
private fun Middle(@DrawableRes icon: Int, ground: Color, color: Color) =
    Box(Modifier.size(34.dp).background(ground, CircleShape), contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), null, Modifier.size(20.dp), color)
    }

/** A line while the way is open, and dots where it is not. */
@Composable
private fun Track(modifier: Modifier, whole: Boolean) {
    val color = if (whole) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier.height(4.dp)) {
        val width = 3.dp.toPx()
        val inset = if (whole) 0f else 8.dp.toPx()
        drawLine(
            color, Offset(inset, size.height / 2), Offset(size.width - inset, size.height / 2), width, if (whole) StrokeCap.Butt else StrokeCap.Round,
            if (whole) null else PathEffect.dashPathEffect(floatArrayOf(0.01f, 7.dp.toPx())),
        )
    }
}

@Composable
private fun RenameDialog(app: NotifyApp, now: String, onCancel: () -> Unit, onDone: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var typed by remember { mutableStateOf(TextFieldValue(now, TextRange(now.length))) }
    val focus = remember { FocusRequester() }
    var problem by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    val wanted = typed.text.trim()
    AlertDialog(
        onDismissRequest = onCancel, title = { Text(stringResource(R.string.device_name)) },
        text = {
            val label = stringResource(R.string.device_name)
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.device_name_help), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    typed, { if (it.text.length <= 60) { typed = it; problem = null } }, Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = label }, enabled = !busy, singleLine = true,
                    shape = RoundedCornerShape(16.dp), isError = problem != null, supportingText = problem?.let { { Text(stringResource(it)) } },
                )
                LaunchedEffect(Unit) { focus.requestFocus() }
            }
        },
        confirmButton = {
            GoreeExpressiveButton(stringResource(R.string.rename), {
                val device = app.session.device ?: return@GoreeExpressiveButton
                busy = true
                scope.launch {
                    when (val answer = ask { app.server().register(device, wanted) }) {
                        is Loaded.Failed -> { problem = answer.message; busy = false }
                        else -> { app.session.setDeviceName(wanted); onDone(wanted) }
                    }
                }
            }, enabled = !busy && wanted.isNotEmpty() && wanted != now)
        },
        dismissButton = { GoreeExpressiveButton(stringResource(R.string.cancel), onCancel, variant = GoreeButtonVariant.Quiet) },
    )
}

/** The shared AI page. Notify has no AI feature, so nothing here is ever sent a question. */
@Composable
fun AiPage(app: NotifyApp, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ai by produceState<GoreeAi?>(null) { value = app.ai() }
    val tablet = LocalConfiguration.current.smallestScreenWidthDp >= 600
    ai?.let { GoreeAiSettings(it, app.screenshots, onBack, hasAiFeature = false, text = if (tablet) GoreeAiText(device = "tablet") else GoreeAiText()) }
}

@Composable
fun ScreenshotsPage(app: NotifyApp, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, top = 8.dp, end = 24.dp, bottom = 24.dp)) {
            IconButton(onBack, Modifier.offset(x = (-12).dp)) {
                Glyph(R.drawable.gc_keyline_rounded_stroke_arrow_left, MaterialTheme.colorScheme.onBackground, stringResource(R.string.back))
            }
            ScreenTitle(stringResource(R.string.screenshots), Modifier.padding(top = 4.dp, bottom = 16.dp))
            GoreeScreenshotSettings(app.screenshots, hasSecretScreens = true, text = GoreeScreenshotText(heading = stringResource(R.string.screenshots_whole_app)))
        }
    }
}

/** The guide and the tips again, for whoever wants them. */
@Composable
fun SetupAndTipsPage(onSetup: () -> Unit, onTips: () -> Unit, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 8.dp)) {
        IconButton(onBack, Modifier.offset(x = (-12).dp)) {
            Glyph(R.drawable.gc_keyline_rounded_stroke_arrow_left, MaterialTheme.colorScheme.onBackground, stringResource(R.string.back))
        }
        ScreenTitle(stringResource(R.string.setup_and_tips), Modifier.padding(top = 4.dp))
        val rail = MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)
        Row(
            Modifier.fillMaxWidth().padding(vertical = 36.dp).drawBehind { drawLine(rail, Offset(27.dp.toPx(), size.height / 2), Offset(size.width - 27.dp.toPx(), size.height / 2), 3.dp.toPx()) },
            Arrangement.SpaceBetween,
        ) {
            for (icon in listOf(
                R.drawable.gc_keyline_rounded_stroke_smartphone, R.drawable.gc_keyline_rounded_stroke_bell, R.drawable.gc_keyline_rounded_stroke_radio, R.drawable.gc_keyline_rounded_stroke_moon,
            )) Box(Modifier.size(54.dp).background(colorResource(R.color.info_ground), CircleShape), contentAlignment = Alignment.Center) {
                Icon(painterResource(icon), null, Modifier.size(26.dp), colorResource(R.color.day))
            }
        }
        Text(stringResource(R.string.setup_and_tips_text), Modifier.padding(bottom = 14.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge.copy(letterSpacing = 0.sp))
        SettingRow(
            R.drawable.gc_keyline_rounded_stroke_rotate_ccw, stringResource(R.string.setup_again), Modifier.clickable(role = Role.Button, onClick = onSetup), stringResource(R.string.setup_again_text),
        ) { Next() }
        Line()
        SettingRow(
            R.drawable.gc_keyline_rounded_stroke_lightbulb, stringResource(R.string.tips_again), Modifier.clickable(role = Role.Button, onClick = onTips), stringResource(R.string.tips_again_text),
        ) { Next() }
    }
}
