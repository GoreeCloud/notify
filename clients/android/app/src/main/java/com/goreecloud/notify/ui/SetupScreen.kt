package com.goreecloud.notify.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.R
import com.goreecloud.notify.data.AlertLevel
import com.goreecloud.notify.data.readableTopic
import com.goreecloud.notify.net.QuietHours
import com.goreecloud.notify.net.ServerAddress
import com.goreecloud.notify.net.Source
import com.goreecloud.notify.receive.ReceiverState
import com.goreecloud.notify.signin.SignInStep
import com.goreecloud.ui.material3.GoreeButtonVariant
import com.goreecloud.ui.material3.GoreeCloudTheme
import com.goreecloud.ui.material3.GoreeExpressiveButton
import kotlinx.coroutines.launch
import java.time.LocalTime

/** The steps of the guide, in order. Between the first and the last page, the person sees them as 1 to 4. */
object SetupStep {
    const val WELCOME = 0
    const val CONNECT = 1
    const val ALLOW = 2
    const val CHOOSE = 3
    const val QUIET = 4
    const val READY = 5
}

/**
 * From nothing to alerts that arrive. The founder approved the drawings on December 25, 2026. The same
 * guide can be opened again from the settings: then it starts from today's choices and changes nothing
 * by itself. [onExit] is only there in that case.
 */
@Composable
fun SetupGuide(app: NotifyApp, step: Int, onStep: (Int) -> Unit, notice: Int?, onDone: () -> Unit, onExit: (() -> Unit)? = null) {
    val active = app.session.active
    val sources = rememberSources(app)
    var quiet by remember { mutableStateOf<Loaded<QuietHours?>>(Loaded.Loading) }
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        sources.load()
        quiet = ask { app.server().quietHours() }
    }
    val back: (() -> Unit)? = when {
        step > SetupStep.WELCOME -> { { if (!active) app.signIn.cancel(); onStep(step - 1) } }
        else -> onExit
    }
    BackHandler(back != null) { back?.invoke() }
    val next = { onStep(step + 1) }
    // Every page starts at its top.
    key(step) {
        when (step) {
            SetupStep.WELCOME -> Welcome(notice, back, next)
            SetupStep.CONNECT -> if (active) Connected(app, back, next) else Connect(app, back)
            SetupStep.ALLOW -> Allow(back, next)
            SetupStep.CHOOSE -> Choose(sources, back, next)
            SetupStep.QUIET -> Quiet(app, quiet, { quiet = it }, back, next)
            else -> Ready(app, (sources.loaded as? Loaded.Ready)?.value, (quiet as? Loaded.Ready)?.value, onDone)
        }
    }
}

/**
 * One page: a picture that fills the top without an edge, the words, and what to do at the bottom.
 * [share] is the picture's part of the height, or null when
 * the top is only as high as what is in it.
 */
@Composable
internal fun Page(
    ground: Color, share: Float?, top: @Composable ColumnScope.() -> Unit, bottom: @Composable ColumnScope.() -> Unit, words: @Composable ColumnScope.() -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    // Large words need the room more than the picture does.
    val high = share?.let { maxHeight * it * (if (LocalDensity.current.fontScale > 1.3f) 0.72f else 1f) }
    // The button stays in sight under a long list. Very large words, and a very low window, need all the room to scroll.
    val fixed = LocalDensity.current.fontScale <= 1.3f && maxHeight >= 560.dp
    val sides = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
    val picture: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth()) {
            // The color reaches under the status bar. What stands on it does not.
            Column(Modifier.fillMaxWidth().background(ground).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)).then(if (high != null) Modifier.height(high) else Modifier), content = top)
            Column(Modifier.windowInsetsPadding(sides).align(Alignment.CenterHorizontally).widthIn(max = 480.dp).fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 24.dp), content = words)
        }
    }
    val actions: @Composable (Dp) -> Unit = { above ->
        Box(Modifier.fillMaxWidth(), Alignment.TopCenter) {
            Column(
                Modifier.windowInsetsPadding(sides).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                    .widthIn(max = 480.dp).fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = above, bottom = 16.dp),
                content = bottom,
            )
        }
    }
    val scroll = rememberScrollState()
    if (fixed) Column(Modifier.fillMaxSize().imePadding()) {
        Box(Modifier.weight(1f).verticalScroll(scroll)) { picture() }
        // Only while there is more below.
        HorizontalDivider(color = if (scroll.canScrollForward) MaterialTheme.colorScheme.outlineVariant else Color.Transparent)
        actions(12.dp)
    } else BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
        Column(Modifier.fillMaxWidth().verticalScroll(scroll).heightIn(min = maxHeight), Arrangement.SpaceBetween) {
            picture()
            actions(24.dp)
        }
    }
}

/** The way back, and where the person is. */
@Composable
private fun Header(step: Int, back: (() -> Unit)?, night: Boolean = false) = Row(
    Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).padding(start = 12.dp, end = 24.dp, top = 4.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
) {
    val color = if (night) Color(0xFFF4F4F4) else colorResource(R.color.day)
    IconButton({ back?.invoke() }, Modifier.size(48.dp)) { Glyph(R.drawable.gc_keyline_rounded_stroke_arrow_left, color, stringResource(R.string.back)) }
    val name = stringResource(when (step) {
        SetupStep.CONNECT -> R.string.setup_connect
        SetupStep.ALLOW -> R.string.setup_allow
        SetupStep.CHOOSE -> R.string.setup_choose
        else -> R.string.quiet_hours
    })
    val scheme = MaterialTheme.colorScheme
    Progress(
        step, stringResource(R.string.setup_progress, step, name), Modifier.weight(1f), if (night) MOONLIGHT else scheme.primary, if (night) Color(0xFF2B1B5C) else scheme.onPrimary,
        if (night) Color(0xFF5D4E8A) else scheme.primary.copy(alpha = 0.3f), if (night) NIGHT else colorResource(R.color.quiet_ground),
    )
    // The line already says it to a screen reader.
    Text(stringResource(R.string.setup_count, step), Modifier.clearAndSetSemantics {}, color = color, style = MaterialTheme.typography.titleSmall)
}

@Composable
internal fun Title(@StringRes text: Int) = ScreenTitle(stringResource(text))

@Composable
private fun Words(@StringRes text: Int, modifier: Modifier = Modifier) =
    Text(stringResource(text), modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge.copy(letterSpacing = 0.sp))

@Composable
internal fun Trouble(@StringRes text: Int, modifier: Modifier = Modifier) = Text(
    stringResource(text), modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
)

/** The shared button with the larger label of the drawings. */
@Composable
internal fun LargeLabels(content: @Composable () -> Unit) {
    val type = MaterialTheme.typography
    MaterialTheme(typography = type.copy(labelLarge = type.labelLarge.copy(fontSize = 17.sp, lineHeight = 24.sp, letterSpacing = 0.sp, fontWeight = FontWeight.SemiBold)), content = content)
}

@Composable
internal fun Action(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, variant: GoreeButtonVariant = GoreeButtonVariant.Primary, enabled: Boolean = true, busyLabel: String? = null) = LargeLabels {
    GoreeExpressiveButton(label, onClick, modifier.fillMaxWidth().heightIn(min = if (variant == GoreeButtonVariant.Primary) 60.dp else 48.dp), variant, enabled, busyLabel)
}

@Composable
private fun Welcome(notice: Int?, back: (() -> Unit)?, next: () -> Unit) = Page(
    colorResource(R.color.quiet_ground), 0.57f,
    top = {
        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = 52.dp), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.app_name), color = colorResource(R.color.day), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            if (back != null) IconButton(back, Modifier.align(Alignment.CenterStart).size(48.dp)) { Glyph(R.drawable.gc_keyline_rounded_stroke_arrow_left, colorResource(R.color.day), stringResource(R.string.back)) }
        }
        SetupArt(Scene.Welcome, Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp))
    },
    bottom = { Action(stringResource(R.string.setup_start), next, Modifier.testTag("start")) },
) {
    Text(stringResource(R.string.tagline), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineLarge.copy(fontSize = 31.sp, lineHeight = 38.sp), fontWeight = FontWeight.Bold)
    Words(R.string.setup_welcome_text)
    if (notice != null) Trouble(notice, Modifier.padding(top = 12.dp))
}

@Composable
private fun Connect(app: NotifyApp, back: (() -> Unit)?) {
    val context = LocalContext.current
    val signing by app.signIn.step.collectAsState()
    var address by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf(Build.MODEL.take(60)) }
    var badAddress by remember { mutableStateOf(false) }
    val waiting = signing == SignInStep.Working || signing == SignInStep.InBrowser
    val failure = (signing as? SignInStep.Failed)?.message
    // These two are about the address, so they stand below it.
    val away = failure == R.string.error_unreachable
    val wrong = away || failure == R.string.error_no_sign_in
    Page(
        colorResource(R.color.quiet_ground), 0.32f,
        top = {
            Header(SetupStep.CONNECT, back)
            SetupArt(if (wrong) Scene.NoServer else Scene.Connect, Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp))
        },
        bottom = {
            Action(
                stringResource(if (failure != null) R.string.retry else R.string.sign_in), {
                    val server = ServerAddress.parse(address)
                    badAddress = server == null
                    if (server != null) app.signIn.start(context, server, name.trim())
                }, Modifier.testTag("sign-in"), enabled = address.isNotBlank() && name.isNotBlank(),
                busyLabel = when (signing) {
                    SignInStep.Working -> stringResource(R.string.connecting)
                    SignInStep.InBrowser -> stringResource(R.string.continue_in_browser)
                    else -> null
                },
            )
            if (waiting) Action(stringResource(R.string.cancel), app.signIn::cancel, variant = GoreeButtonVariant.Quiet)
            Text(
                stringResource(R.string.sign_in_help), Modifier.fillMaxWidth().padding(top = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
            )
        },
    ) {
        Title(R.string.setup_title)
        val below = when {
            badAddress -> R.string.server_address_error
            away -> R.string.setup_unreachable
            wrong -> R.string.error_no_sign_in
            else -> R.string.server_address_help
        }
        OutlinedTextField(
            address, { address = it; badAddress = false }, Modifier.fillMaxWidth().padding(top = 12.dp).testTag("address"), enabled = !waiting, singleLine = true,
            shape = RoundedCornerShape(18.dp), label = { Text(stringResource(R.string.server_address)) }, isError = badAddress || wrong,
            supportingText = { Text(stringResource(below), Modifier.semantics { if (badAddress || wrong) liveRegion = LiveRegionMode.Polite }) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        )
        PhoneName(name, { name = it }, !waiting, Modifier.padding(top = 12.dp))
        if (failure != null && !wrong) Trouble(failure, Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun PhoneName(name: String, onChange: (String) -> Unit, enabled: Boolean, modifier: Modifier) = OutlinedTextField(
    name, { onChange(it.take(60)) }, modifier.fillMaxWidth().testTag("name"), enabled = enabled, singleLine = true, shape = RoundedCornerShape(18.dp),
    label = { Text(stringResource(R.string.device_name)) }, supportingText = { Text(stringResource(R.string.device_name_help)) },
)

/** The same step for somebody who is signed in. Only the name can change here. */
@Composable
private fun Connected(app: NotifyApp, back: (() -> Unit)?, next: () -> Unit) {
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf(app.session.deviceName) }
    var problem by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    val wanted = name.trim()
    Page(
        colorResource(R.color.quiet_ground), 0.32f,
        top = {
            Header(SetupStep.CONNECT, back)
            SetupArt(Scene.Connect, Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp))
        },
        bottom = {
            Action(stringResource(R.string.setup_continue), {
                val device = app.session.device
                if (wanted == app.session.deviceName || device == null) next() else {
                    busy = true
                    problem = null
                    scope.launch {
                        when (val answer = ask { app.server().register(device, wanted) }) {
                            is Loaded.Failed -> { problem = answer.message; busy = false }
                            else -> { app.session.setDeviceName(wanted); next() }
                        }
                    }
                }
            }, Modifier.testTag("next"), enabled = wanted.isNotEmpty(), busyLabel = if (busy) stringResource(R.string.connecting) else null)
        },
    ) {
        Title(R.string.setup_connected)
        OutlinedTextField(
            app.session.server?.url.orEmpty().removePrefix("https://"), {}, Modifier.fillMaxWidth().padding(top = 12.dp), readOnly = true, singleLine = true, shape = RoundedCornerShape(18.dp),
            label = { Text(stringResource(R.string.server_address)) }, supportingText = { Text(stringResource(R.string.setup_other_server)) },
        )
        PhoneName(name, { name = it; problem = null }, !busy, Modifier.padding(top = 12.dp))
        problem?.let { Trouble(it, Modifier.padding(top = 8.dp)) }
    }
}

@Composable
private fun Allow(back: (() -> Unit)?, next: () -> Unit) {
    val now = rememberPermissions(thenSettings = false)
    val refused = now.refused && !now.notifications
    Page(
        colorResource(R.color.quiet_ground), 0.33f,
        top = {
            Header(SetupStep.ALLOW, back)
            SetupArt(if (refused) Scene.Refused else Scene.Allow, Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp))
        },
        bottom = { Action(stringResource(if (refused) R.string.setup_continue_anyway else R.string.setup_continue), next, Modifier.testTag("next")) },
    ) {
        Title(if (refused) R.string.setup_refused_title else R.string.setup_allow_title)
        Words(if (refused) R.string.setup_refused_text else R.string.setup_allow_text)
        Permission(
            R.string.setup_notifications, if (refused) R.string.setup_notifications_off else R.string.setup_notifications_text, now.notifications, "allow-notifications", trouble = refused,
            action = if (refused) R.string.settings else R.string.allow_background_action, onAction = if (refused) now.openSettings else now.allowNotifications,
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Permission(R.string.setup_sleep, R.string.setup_sleep_text, now.asleep, "allow-sleep", action = R.string.allow_background_action, onAction = now.allowAsleep)
    }
}

@Composable
private fun Permission(@StringRes name: Int, @StringRes text: Int, allowed: Boolean, tag: String, trouble: Boolean = false, @StringRes action: Int, onAction: () -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 80.dp).padding(vertical = 14.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
        Text(stringResource(name), style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, letterSpacing = 0.sp), fontWeight = FontWeight.SemiBold)
        Text(stringResource(text), color = if (trouble) GoreeCloudTheme.colors.warning else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp))
    }
    if (allowed) Done(34, stringResource(R.string.setup_allowed)) else {
        // Two buttons say "Allow", so a screen reader also hears what for.
        val whole = stringResource(R.string.setup_action_for, stringResource(name), stringResource(action))
        GoreeExpressiveButton(stringResource(action), onAction, Modifier.testTag(tag).semantics { contentDescription = whole }, GoreeButtonVariant.Tonal)
    }
}

@Composable
internal fun Done(size: Int, description: String?) = Box(Modifier.size(size.dp).background(GoreeCloudTheme.colors.positive, CircleShape), Alignment.Center) {
    Icon(painterResource(R.drawable.gc_keyline_rounded_stroke_check), description, Modifier.size((size * 0.62f).dp), GoreeCloudTheme.colors.onPositive)
}

/** Every source stands on one line that leads to the phone. */
@Composable
private fun Choose(model: SourcesModel, back: (() -> Unit)?, next: () -> Unit) {
    val scope = rememberCoroutineScope()
    val color = MaterialTheme.colorScheme.primary
    val rail = color.copy(alpha = 0.28f).compositeOver(MaterialTheme.colorScheme.background)
    // What can no longer send needs no choice, unless it is still on.
    val shown = (model.loaded as? Loaded.Ready)?.value.orEmpty().filter { it.enabled || it.canEnable }
    val on = shown.count { it.enabled }
    Page(
        colorResource(R.color.quiet_ground), null,
        top = {
            Header(SetupStep.CHOOSE, back)
            Row(
                Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).align(Alignment.CenterHorizontally).widthIn(max = 480.dp).fillMaxWidth().heightIn(min = 126.dp).drawBehind {
                    if (shown.isEmpty()) return@drawBehind
                    val x = if (layoutDirection == LayoutDirection.Ltr) RAIL.toPx() else size.width - RAIL.toPx()
                    drawLine(color, Offset(x, size.height / 2), Offset(x, size.height), 4.dp.toPx())
                }.padding(start = 18.dp, end = 24.dp, top = 6.dp, bottom = 14.dp),
                Arrangement.spacedBy(18.dp), Alignment.CenterVertically,
            ) {
                SetupArt(Scene.Small, Modifier.size(52.dp, 87.dp))
                Box(Modifier.weight(1f)) { Title(R.string.setup_choose_title) }
            }
        },
        bottom = {
            model.problem?.let { Trouble(it, Modifier.padding(bottom = 12.dp)) }
            Text(stringResource(R.string.setup_choose_text), Modifier.padding(bottom = 14.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp))
            Action(if (on > 0) pluralStringResource(R.plurals.setup_continue_with, on, on) else stringResource(R.string.setup_continue_without), next, Modifier.testTag("next"), enabled = model.changing == null)
        },
    ) {
        when (val now = model.loaded) {
            Loaded.Loading -> Busy()
            is Loaded.Failed -> {
                Trouble(now.message)
                GoreeExpressiveButton(stringResource(R.string.retry), { scope.launch { model.retry() } }, Modifier.padding(top = 8.dp), GoreeButtonVariant.Tonal)
            }
            is Loaded.Ready -> {
                if (shown.isEmpty()) {
                    Text(stringResource(R.string.sources_empty), style = MaterialTheme.typography.titleLarge)
                    Words(R.string.sources_empty_help)
                }
                shown.groupBy { it.publisherId }.values.let { groups ->
                    groups.forEachIndexed { place, group ->
                        Text(
                            group.first().publisherName ?: stringResource(R.string.unnamed_source), Modifier.fillMaxWidth().rail(rail, first = place == 0).padding(start = 56.dp, top = if (place == 0) 0.dp else 14.dp, bottom = 4.dp).semantics { heading() },
                            color = colorResource(R.color.day), style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp), fontWeight = FontWeight.Bold,
                        )
                        group.forEach { source -> Choice(source, model.changing == null, rail, last = place == groups.size - 1 && source == group.last()) { model.change(scope, source, it) } }
                    }
                }
            }
        }
    }
}

/** From the edge of the screen. The words of a page begin 24 dp from it. */
internal val RAIL = 44.dp
private val INSIDE = RAIL - 24.dp

internal fun Modifier.rail(color: Color, first: Boolean = false, last: Boolean = false) = drawBehind {
    val x = if (layoutDirection == LayoutDirection.Ltr) INSIDE.toPx() else size.width - INSIDE.toPx()
    // The first row begins 24 dp below the picture.
    drawLine(color, Offset(x, if (first) -24.dp.toPx() else 0f), Offset(x, if (last) size.height / 2 else size.height), 4.dp.toPx())
}

@Composable
private fun Choice(source: Source, enabled: Boolean, rail: Color, last: Boolean, onChange: (Boolean) -> Unit) {
    val color = MaterialTheme.colorScheme.primary
    val edge = MaterialTheme.colorScheme.outline
    val ground = MaterialTheme.colorScheme.background
    Row(
        Modifier.fillMaxWidth().rail(rail, last = last).toggleable(source.enabled, enabled = enabled && (source.enabled || source.canEnable), role = Role.Switch, onValueChange = onChange)
            .drawBehind {
                val at = Offset(if (layoutDirection == LayoutDirection.Ltr) INSIDE.toPx() else size.width - INSIDE.toPx(), size.height / 2)
                if (source.enabled) drawCircle(color, 10.dp.toPx(), at) else { drawCircle(edge, 7.dp.toPx(), at); drawCircle(ground, 4.dp.toPx(), at) }
            }.heightIn(min = 56.dp).padding(start = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(readableTopic(source.topic), Modifier.weight(1f).padding(end = 12.dp), style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, letterSpacing = 0.sp), fontWeight = if (source.enabled) FontWeight.SemiBold else FontWeight.Normal)
        Switch(source.enabled, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun Quiet(app: NotifyApp, loaded: Loaded<QuietHours?>, onChange: (Loaded<QuietHours?>) -> Unit, back: (() -> Unit)?, next: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LightStatusBar()
    val now = (loaded as? Loaded.Ready)?.value
    // The same start as in the settings, until the server has said what it knows.
    var start by remember(now) { mutableStateOf(now?.start ?: LocalTime.of(22, 0)) }
    var end by remember(now) { mutableStateOf(now?.end ?: LocalTime.of(7, 0)) }
    var picking by remember { mutableStateOf<Boolean?>(null) }
    var saving by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Int?>(null) }
    fun save(hours: QuietHours?) {
        saving = true
        problem = null
        scope.launch {
            when (val answer = ask { app.server().setQuietHours(hours) }) {
                is Loaded.Ready -> { app.widgets.heard(answer.value); onChange(answer); next() }
                is Loaded.Failed -> problem = if (answer.message == R.string.error_invalid) R.string.quiet_hours_refused else answer.message
                Loaded.Loading -> Unit
            }
            saving = false
        }
    }
    val same = now != null && now.start == start && now.end == end
    Page(
        NIGHT, 0.385f,
        top = {
            Header(SetupStep.QUIET, back, night = true)
            SetupArt(Scene.Quiet, Modifier.fillMaxWidth().weight(1f).padding(top = 4.dp))
        },
        bottom = {
            (problem ?: (loaded as? Loaded.Failed)?.message)?.let { Trouble(it, Modifier.padding(bottom = 12.dp)) }
            Action(
                stringResource(if (same) R.string.setup_continue else if (now != null) R.string.setup_quiet_save else R.string.setup_quiet_on),
                { if (same) next() else save(QuietHours(start, end, now?.timeZone ?: zoneName())) }, Modifier.testTag("next"),
                enabled = loaded !is Loaded.Loading, busyLabel = if (saving) stringResource(R.string.connecting) else null,
            )
            if (now != null) Action(stringResource(R.string.setup_quiet_off), { save(null) }, Modifier.testTag("skip"), GoreeButtonVariant.Quiet, enabled = !saving)
            else Action(stringResource(R.string.setup_skip), next, Modifier.testTag("skip"), GoreeButtonVariant.Quiet, enabled = !saving)
        },
    ) {
        Title(R.string.setup_quiet_title)
        Words(R.string.setup_quiet_text)
        HorizontalDivider(Modifier.padding(top = 18.dp), color = MaterialTheme.colorScheme.outlineVariant)
        FlowRow(Modifier.fillMaxWidth().padding(vertical = 8.dp), Arrangement.spacedBy(28.dp)) {
            TimeButton(R.string.quiet_hours_from, clock(context, start), !saving) { picking = true }
            TimeButton(R.string.quiet_hours_until, clock(context, end), !saving) { picking = false }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
    val which = picking
    if (which != null) TimeDialog(if (which) R.string.quiet_hours_from else R.string.quiet_hours_until, if (which) start else end, if (which) end else start, { picking = null }) {
        picking = null
        if (which) start = it else end = it
    }
}

@Composable
private fun TimeButton(@StringRes label: Int, value: String, enabled: Boolean, onClick: () -> Unit) {
    val whole = stringResource(R.string.setup_quiet_time, stringResource(label), value)
    Column(Modifier.clickable(enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = whole }.heightIn(min = 64.dp).padding(vertical = 4.dp)) {
        Text(stringResource(label), Modifier.clearAndSetSemantics {}, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(value, Modifier.clearAndSetSemantics {}, color = colorResource(R.color.day), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Icon(painterResource(R.drawable.gc_keyline_rounded_stroke_pen), null, Modifier.size(20.dp), MaterialTheme.colorScheme.primary)
        }
    }
}

/** What is really set up, and what is not. */
@Composable
private fun Ready(app: NotifyApp, sources: List<Source>?, quiet: QuietHours?, onDone: () -> Unit) {
    val context = LocalContext.current
    val state by app.state.collectAsState()
    val server = app.session.server?.url.orEmpty().removePrefix("https://")
    val notifications = rememberPermissions(thenSettings = false).notifications
    val on = sources?.count { it.enabled }
    val facts = buildList {
        add(stringResource(if (state == ReceiverState.Connected) R.string.setup_ready_connected else R.string.setup_ready_signed_in, server) to true)
        if (!notifications) add(stringResource(R.string.allow_notifications) to false)
        if (on != null) add((if (on > 0) pluralStringResource(R.plurals.setup_ready_sources, on, on) else stringResource(R.string.setup_ready_no_sources)) to (on > 0))
        if (quiet != null) add(stringResource(R.string.setup_ready_quiet, clock(context, quiet.start), clock(context, quiet.end)) to true)
    }
    val rail = MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)
    Page(
        colorResource(R.color.quiet_ground), 0.46f,
        top = { SetupArt(Scene.Ready, Modifier.fillMaxWidth().weight(1f).padding(top = 32.dp)) },
        bottom = { Action(stringResource(R.string.setup_open_inbox), onDone, Modifier.testTag("next")) },
    ) {
        Title(R.string.setup_ready_title)
        Column(Modifier.padding(top = 10.dp)) {
            facts.forEachIndexed { place, (text, good) ->
                Row(
                    Modifier.fillMaxWidth().drawBehind {
                        if (place == facts.lastIndex) return@drawBehind
                        val x = if (layoutDirection == LayoutDirection.Ltr) 12.dp.toPx() else size.width - 12.dp.toPx()
                        drawLine(rail, Offset(x, size.height / 2), Offset(x, size.height * 1.5f), 2.dp.toPx())
                    }.heightIn(min = 44.dp).padding(vertical = 4.dp),
                    Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
                ) {
                    if (good) Done(24, null) else Mark(look(AlertLevel.Warning), 24.dp, description = null)
                    Text(text, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp, lineHeight = 23.sp, letterSpacing = 0.sp))
                }
            }
        }
    }
}
