package com.goreecloud.notify.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.goreecloud.notify.R
import com.goreecloud.notify.data.StoredAlert
import com.goreecloud.notify.net.Alert
import com.goreecloud.notify.notify
import com.goreecloud.notify.ui.ScreenTitle
import com.goreecloud.ui.material3.GoreeCloudExpressiveTheme
import com.goreecloud.ui.material3.GoreeExpressiveButton
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Asks what a widget may show, because other people can see a home screen. Android opens this when an alert
 * widget is added, and again when the person edits it. The careful choice is made beforehand.
 */
class WidgetSetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val widget = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val answer = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widget)
        // Leaving without an answer adds no widget.
        setResult(RESULT_CANCELED, answer)
        val kind = AppWidgetManager.getInstance(this)?.getAppWidgetInfo(widget)?.provider?.takeIf { it.packageName == packageName }?.className
        if (kind != LatestAlertsWidget::class.java.name && kind != AtAGlanceWidget::class.java.name) {
            finish()
            return
        }
        enableEdgeToEdge()
        // Nothing may lie over the question while it is answered.
        window.decorView.filterTouchesWhenObscured = true
        val latest = kind == LatestAlertsWidget::class.java.name
        val store = notify.widgets.store
        val still = Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        setContent {
            GoreeCloudExpressiveTheme(customAccent = Color(getColor(R.color.brand)), reduceMotion = still) {
                var details by rememberSaveable { mutableStateOf(store.details(widget)) }
                Question(latest, details, new = !store.chosen(widget), onChoose = { details = it }) {
                    store.setDetails(widget, details)
                    val app = notify
                    thread { app.widgets.draw(if (latest) LatestAlertsWidget::class.java else AtAGlanceWidget::class.java, intArrayOf(widget)) }
                    setResult(RESULT_OK, answer)
                    finish()
                }
            }
        }
    }
}

@Composable
private fun Question(latest: Boolean, details: Boolean, new: Boolean, onChoose: (Boolean) -> Unit, onDone: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Box(Modifier.fillMaxWidth().background(colorResource(R.color.widget_news)).statusBarsPadding().padding(horizontal = 24.dp, vertical = 52.dp), contentAlignment = Alignment.Center) {
                    Example(latest, details)
                }
                Column(Modifier.padding(horizontal = 24.dp, vertical = 26.dp)) {
                    ScreenTitle(stringResource(R.string.widget_setup_title))
                    Text(stringResource(R.string.widget_setup_help), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))
                    Column(Modifier.selectableGroup()) {
                        Choice(
                            !details, stringResource(R.string.widget_setup_private),
                            stringResource(R.string.widget_setup_private_example, stringResource(R.string.widget_critical_alert), stringResource(R.string.widget_sample_source_1)),
                        ) { onChoose(false) }
                        Choice(details, stringResource(R.string.widget_setup_details), stringResource(R.string.widget_setup_details_example, stringResource(R.string.widget_sample_title_1))) { onChoose(true) }
                    }
                }
            }
            GoreeExpressiveButton(
                stringResource(if (new) R.string.widget_setup_add else R.string.widget_setup_save), onDone,
                Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 24.dp, end = 24.dp, bottom = 24.dp, top = 8.dp).heightIn(min = 56.dp),
            )
        }
    }
}

@Composable
private fun Choice(chosen: Boolean, name: String, example: String, onChoose: () -> Unit) =
    Row(
        Modifier.fillMaxWidth().selectable(chosen, role = Role.RadioButton, onClick = onChoose).padding(vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        RadioButton(chosen, null)
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, lineHeight = 24.sp))
            Text(example, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 21.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

/** Keeps every touch, so that a widget inside it only shows. */
private class Still(context: Context) : FrameLayout(context) {
    init {
        // The choices say the same in words. A screen reader should not read made-up alerts.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    override fun onInterceptTouchEvent(event: MotionEvent) = true
}

/** The real widget with made-up alerts, so that the choice can be seen at once. */
@Composable
private fun Example(latest: Boolean, details: Boolean) = AndroidView(
    factory = { Still(it) },
    // A picture of a widget. Its buttons do nothing here, and the choices below say the same in words.
    modifier = Modifier.widthIn(max = 342.dp).fillMaxWidth().height(164.dp).clearAndSetSemantics { },
    update = { place ->
        val context = place.context
        val faces = Faces(context)
        val facts = AlertFacts(Mood.Fine, null, exampleAlerts(context))
        val room = Room(342, 164)
        val views = if (latest) faces.latest(facts, room, details) else faces.atAGlance(facts, room, details)
        place.removeAllViews()
        place.addView(views.apply(context, place))
    },
)

/** The alerts of the approved drawing. */
fun exampleAlerts(context: Context, day: LocalDate = LocalDate.now()): List<StoredAlert> {
    fun alert(place: Long, time: LocalTime, source: Int, title: Int, text: Int, level: String) = StoredAlert(
        Alert(
            UUID.nameUUIDFromBytes("example $place".toByteArray()), place, "servers/example",
            JSONObject().put("title", context.getString(title)).put("body", context.getString(text)).put("level", level),
            day.atTime(time).atZone(ZoneId.systemDefault()).toInstant(), UUID.nameUUIDFromBytes("source $source".toByteArray()), context.getString(source),
        ),
        false,
    )
    return listOf(
        alert(3, LocalTime.of(13, 42), R.string.widget_sample_source_1, R.string.widget_sample_title_1, R.string.widget_sample_text_1, "critical"),
        alert(2, LocalTime.of(12, 39), R.string.widget_sample_source_2, R.string.widget_sample_title_2, R.string.widget_sample_text_2, "info"),
        alert(1, LocalTime.of(4, 31), R.string.widget_sample_source_2, R.string.widget_sample_title_3, R.string.widget_sample_text_3, "warning"),
    )
}
