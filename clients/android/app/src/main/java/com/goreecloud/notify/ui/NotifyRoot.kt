package com.goreecloud.notify.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.R
import com.goreecloud.notify.data.Session
import com.goreecloud.notify.signin.SignInStep
import com.goreecloud.ui.material3.GoreeAdaptiveNavigation
import com.goreecloud.ui.material3.GoreeDestination
import java.util.UUID

@Composable
fun NotifyRoot(app: NotifyApp, opened: UUID?, onOpen: (UUID?) -> Unit) {
    // Counts sign-outs, and the flow counts sign-ins, so that no screen keeps showing another person's data.
    val people by app.signIn.people.collectAsState()
    var left by remember { mutableIntStateOf(0) }
    val sessions = people + left
    val active = remember(sessions) { app.session.active }
    var page by rememberSaveable { mutableStateOf("inbox") }
    var inside by rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    var notice by remember { mutableStateOf<Int?>(null) }
    // The setup guide: before signing in, after it, and opened again from the settings.
    val signing by app.signIn.step.collectAsState()
    var begun by rememberSaveable { mutableIntStateOf(SetupStep.WELCOME) }
    var reached by remember(sessions) { mutableIntStateOf(app.session.setupStep) }
    var again by rememberSaveable { mutableIntStateOf(Session.SETUP_DONE) }
    val tips = remember(sessions) { Tips(app.session) }
    LaunchedEffect(opened) { if (opened != null) tips.done(Tip.Open) }
    // Lets interface tests find fields without depending on translated text.
    Surface(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }, color = MaterialTheme.colorScheme.background) {
        if (!active) {
            // Whoever comes back from the browser, or from a failed try, continues where they were.
            SetupGuide(app, if (signing == SignInStep.Idle) begun else SetupStep.CONNECT, { begun = it }, notice, onDone = {})
            return@Surface
        }
        if (opened != null) {
            AlertScreen(app, opened, onSources = { onOpen(null); page = "sources" }) { onOpen(null) }
            return@Surface
        }
        if (reached != Session.SETUP_DONE) {
            val go: (Int) -> Unit = { reached = it; app.session.setSetupStep(it) }
            SetupGuide(app, reached, go, notice = null, onDone = { go(Session.SETUP_DONE); page = "inbox" })
            return@Surface
        }
        if (again != Session.SETUP_DONE) {
            SetupGuide(app, again, { again = it }, notice = null, onDone = { again = Session.SETUP_DONE; inside = null; page = "inbox" }, onExit = { again = Session.SETUP_DONE })
            return@Surface
        }
        when (inside) {
            SettingsPage.Ai -> { AiPage(app) { inside = null }; return@Surface }
            SettingsPage.Screenshots -> { ScreenshotsPage(app) { inside = null }; return@Surface }
            SettingsPage.Help -> { HelpPage({ inside = SettingsPage.Check }) { inside = null }; return@Surface }
            SettingsPage.Check -> { CheckPage(app, { inside = null; page = "sources" }) { inside = SettingsPage.Help }; return@Surface }
            SettingsPage.Setup, null -> Unit
        }
        val leave: (Boolean) -> Unit = { told ->
            notice = if (told) null else R.string.sign_out_untold
            onOpen(null)
            page = "inbox"
            begun = SetupStep.WELCOME
            again = Session.SETUP_DONE
            app.signIn.cancel()
            left++
        }
        GoreeAdaptiveNavigation(
            destinations = listOf(
                GoreeDestination("inbox", stringResource(R.string.inbox)) { TabGlyph(R.drawable.gc_keyline_rounded_stroke_inbox) },
                GoreeDestination("sources", stringResource(R.string.sources)) { TabGlyph(R.drawable.gc_keyline_rounded_stroke_radio) },
                GoreeDestination("devices", stringResource(R.string.devices)) { TabGlyph(R.drawable.gc_keyline_rounded_stroke_laptop_smartphone) },
                GoreeDestination("settings", stringResource(R.string.settings)) { TabGlyph(R.drawable.gc_keyline_rounded_stroke_settings) },
            ),
            selectedId = page, onDestinationSelected = { page = it; inside = null },
        ) {
            when (page) {
                "sources" -> SourcesScreen(app, tips)
                "devices" -> DevicesScreen(app)
                "settings" -> if (inside == SettingsPage.Setup) SetupAndTipsPage(
                    onSetup = { again = SetupStep.WELCOME }, onTips = { tips.again(); inside = null; page = "inbox" }, onBack = { inside = null },
                ) else SettingsScreen(app, { inside = it }, leave)
                else -> InboxScreen(app, tips, onOpen, onSources = { page = "sources" }, onLeave = leave)
            }
        }
        TipLayer(tips)
    }
}

@Composable
private fun TabGlyph(icon: Int) = Glyph(icon, androidx.compose.material3.LocalContentColor.current)
