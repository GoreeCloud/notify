package com.goreecloud.notify.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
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
    // Lets interface tests find fields without depending on translated text.
    Surface(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }, color = MaterialTheme.colorScheme.background) {
        if (!active) {
            Box(Modifier.safeDrawingPadding()) {
                SetupScreen(app, notice)
            }
            return@Surface
        }
        if (opened != null) {
            AlertScreen(app, opened, onSources = { onOpen(null); page = "sources" }) { onOpen(null) }
            return@Surface
        }
        when (inside) {
            SettingsPage.Ai -> { AiPage(app) { inside = null }; return@Surface }
            SettingsPage.Screenshots -> { ScreenshotsPage(app) { inside = null }; return@Surface }
            null -> Unit
        }
        val leave: (Boolean) -> Unit = { told ->
            notice = if (told) null else R.string.sign_out_untold
            onOpen(null)
            page = "inbox"
            left++
        }
        GoreeAdaptiveNavigation(
            destinations = listOf(
                GoreeDestination("inbox", stringResource(R.string.inbox)) { TabGlyph(R.drawable.gc_keyline_rounded_stroke_inbox) },
                GoreeDestination("sources", stringResource(R.string.sources)) { TabGlyph(R.drawable.gc_keyline_rounded_stroke_radio) },
                GoreeDestination("devices", stringResource(R.string.devices)) { TabGlyph(R.drawable.gc_keyline_rounded_stroke_laptop_smartphone) },
                GoreeDestination("settings", stringResource(R.string.settings)) { TabGlyph(R.drawable.gc_keyline_rounded_stroke_settings) },
            ),
            selectedId = page, onDestinationSelected = { page = it },
        ) {
            when (page) {
                "sources" -> SourcesScreen(app)
                "devices" -> DevicesScreen(app)
                "settings" -> SettingsScreen(app, { inside = it }, leave)
                else -> InboxScreen(app, onOpen, onSources = { page = "sources" }, onLeave = leave)
            }
        }
    }
}

@Composable
private fun TabGlyph(icon: Int) = Glyph(icon, androidx.compose.material3.LocalContentColor.current)
