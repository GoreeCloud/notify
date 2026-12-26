package com.goreecloud.notify.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.net.QuietHours
import com.goreecloud.notify.net.Refusal
import com.goreecloud.notify.net.RefusedException
import com.goreecloud.notify.notify
import com.goreecloud.notify.receive.ReceiverState
import com.goreecloud.notify.ui.zoneName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.IOException
import java.time.Instant
import kotlin.concurrent.thread

/** Keeps the widgets on the home screen in step with the app. Does nothing while there are none. */
class Widgets(private val app: NotifyApp) {
    val store = WidgetStore(app)
    private val manager: AppWidgetManager? by lazy { AppWidgetManager.getInstance(app) }
    private val faces = Faces(app)
    private val wishes = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var reachable = true
    @Volatile private var wanted: Boolean? = null

    /** Held from reading the facts until the picture is with Android. Never while the server is asked. */
    private val drawing = Any()

    fun follow(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            for (wish in wishes) {
                refresh()
                // Many alerts at once become one new picture.
                delay(500)
            }
        }
        scope.launch(Dispatchers.IO) { app.alerts.changes.collectLatest { ask() } }
        scope.launch(Dispatchers.IO) {
            app.state.collectLatest { state ->
                val connected = state == ReceiverState.Connected
                store.connected(connected, System.currentTimeMillis())
                ask()
                if (connected) {
                    if (!reachable || !store.quietKnown) loadQuietHours()
                } else {
                    delay(PATIENCE_MS + 1_000)
                    ask()
                }
            }
        }
    }

    /** Asks for new pictures soon. From any thread. */
    fun ask() {
        wishes.trySend(Unit)
    }

    private fun placed(kind: Class<out NotifyWidget>): IntArray = manager?.getAppWidgetIds(ComponentName(app, kind)) ?: IntArray(0)

    /** Not for the main thread: reads the stored alerts. */
    fun refresh() = KINDS.forEach { kind -> placed(kind).takeIf { it.isNotEmpty() }?.let { draw(kind, it) } }

    private fun mood() = moodOf(app.session.active, app.session.paused, app.state.value, store.awaySince, System.currentTimeMillis())

    /**
     * Android and the app ask for pictures at the same time. One at a time, or a picture from before an alert could
     * replace the one that shows it, and say "All quiet" until the next change.
     */
    fun draw(kind: Class<out NotifyWidget>, widgets: IntArray) = synchronized(drawing) { drawNow(kind, widgets) }

    private fun drawNow(kind: Class<out NotifyWidget>, widgets: IntArray) {
        if (kind == QuietHoursWidget::class.java) {
            val facts = QuietFacts(mood(), store.quietKnown, store.quietHours, store.lastQuietHours, reachable, wanted)
            widgets.forEach { put(it) { room -> faces.quietHours(facts, room, zone = zoneName()) } }
            facts.hours?.let(::wakeAtNextChange)
            return
        }
        val facts = AlertFacts(mood(), store.awaySince, if (app.session.active) app.alerts.newest() else emptyList())
        widgets.forEach { widget ->
            val details = store.details(widget)
            put(widget) { room -> if (kind == LatestAlertsWidget::class.java) faces.latest(facts, room, details) else faces.atAGlance(facts, room, details) }
        }
    }

    /** Android gives two sizes: one for each way of holding the phone. */
    private fun put(widget: Int, picture: (Room) -> RemoteViews) {
        val manager = manager ?: return
        val options = manager.getAppWidgetOptions(widget)
        fun size(name: String, usual: Int) = options.getInt(name).takeIf { it > 0 } ?: usual
        val upright = Room(size(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 320), size(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 164))
        val sideways = Room(size(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, upright.width), size(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, upright.height))
        val views = if (upright == sideways) picture(upright) else RemoteViews(picture(sideways), picture(upright))
        manager.updateAppWidget(widget, views)
    }

    /** What the app's own settings screen just heard from the server. */
    fun heard(hours: QuietHours?) {
        reachable = true
        store.keepQuiet(hours)
        ask()
    }

    /** Quiet hours can be changed on another device, so ask now and then. Not for the main thread. */
    fun loadQuietHours() {
        if (placed(QuietHoursWidget::class.java).isEmpty() || !app.session.active) return
        try {
            val hours = app.api()?.quietHours()
            // Not in the middle of a change that was made here.
            if (wanted == null) heard(hours)
        } catch (e: IOException) {
            unheard(e)
        }
    }

    /** The widget's switch. It shows the new state only once the server has recorded it. Not for the main thread. */
    @Synchronized
    fun switchQuietHours(on: Boolean) {
        if (!app.session.active || (store.quietKnown && (store.quietHours != null) == on)) return refresh()
        wanted = on
        refresh()
        try {
            val hours = if (on) store.lastQuietHours ?: usualHours(zoneName()) else null
            val answer = app.api()?.setQuietHours(hours)
            wanted = null
            heard(answer)
        } catch (e: IOException) {
            wanted = null
            unheard(e)
        }
        refresh()
    }

    private fun unheard(e: IOException) {
        // The server is there, but the sign-in is being renewed or refused. The receiver deals with that.
        reachable = (e as? RefusedException)?.refusal == Refusal.SignedOut && reachable
        ask()
    }

    /** At ten the widget says "Quiet now", also when nothing else happens. It does not wake the phone for that. */
    private fun wakeAtNextChange(hours: QuietHours) {
        val at = hours.nextChange(Instant.now()).toEpochMilli() + 1_000
        app.getSystemService(AlarmManager::class.java).set(
            AlarmManager.RTC, at,
            PendingIntent.getBroadcast(app, 2, Intent(app, QuietHoursWidget::class.java).setAction(QuietHoursWidget.TIME), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
        )
    }

    fun forget() {
        store.forget()
        ask()
    }

    private companion object {
        val KINDS = listOf(LatestAlertsWidget::class.java, AtAGlanceWidget::class.java, QuietHoursWidget::class.java)
    }
}

/** Android asks for a picture when a widget is placed or resized, and every half hour. */
abstract class NotifyWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, widgets: IntArray) = later { context.notify.widgets.draw(javaClass, widgets) }
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, widget: Int, options: Bundle) =
        later { context.notify.widgets.draw(javaClass, intArrayOf(widget)) }
    override fun onDeleted(context: Context, widgets: IntArray) = context.notify.widgets.store.remove(widgets)
    override fun onRestored(context: Context, old: IntArray, new: IntArray) = context.notify.widgets.store.rename(old, new)

    /** Off the main thread, while Android keeps the app awake. */
    protected fun later(work: () -> Unit) {
        val pending: BroadcastReceiver.PendingResult? = goAsync()
        thread {
            try {
                work()
            } finally {
                pending?.finish()
            }
        }
    }
}

class LatestAlertsWidget : NotifyWidget()
class AtAGlanceWidget : NotifyWidget()

class QuietHoursWidget : NotifyWidget() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, widgets: IntArray) = later {
        context.notify.widgets.draw(javaClass, widgets)
        context.notify.widgets.loadQuietHours()
        context.notify.widgets.draw(javaClass, widgets)
    }

    override fun onReceive(context: Context, intent: Intent) = when (intent.action) {
        TIME -> context.notify.widgets.ask()
        SWITCH -> later { context.notify.widgets.switchQuietHours(intent.getBooleanExtra(ON, false)) }
        else -> super.onReceive(context, intent)
    }

    companion object {
        const val TIME = "time"
        private const val SWITCH = "switch"
        private const val ON = "on"

        fun switching(context: Context, on: Boolean): PendingIntent = PendingIntent.getBroadcast(
            context, if (on) 1 else 0, Intent(context, QuietHoursWidget::class.java).setAction(SWITCH).putExtra(ON, on),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
