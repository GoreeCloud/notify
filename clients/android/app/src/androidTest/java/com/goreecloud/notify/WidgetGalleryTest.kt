package com.goreecloud.notify

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.goreecloud.notify.data.StoredAlert
import com.goreecloud.notify.net.Alert
import com.goreecloud.notify.net.QuietHours
import com.goreecloud.notify.widget.AlertFacts
import com.goreecloud.notify.widget.Faces
import com.goreecloud.notify.widget.Mood
import com.goreecloud.notify.widget.QuietFacts
import com.goreecloud.notify.widget.Room
import com.goreecloud.notify.widget.exampleAlerts
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

/** Every widget in every state, at the sizes of the approved drawing, to compare with it. No server needed. */
@RunWith(AndroidJUnit4::class)
class WidgetGalleryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as NotifyApp
    private val device = UiDevice.getInstance(instrumentation)
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.now(zone)
    private val problems = mutableListOf<String>()

    private val tall = Room(342, 332)
    private val wide = Room(342, 164)
    private val small = Room(164, 164)
    private val slim = Room(342, 76)
    /** As measured on a real phone with five columns: four of them, and all five. */
    private val four = Room(265, 151)
    private val five = Room(336, 151)
    private val night = QuietHours(LocalTime.of(22, 0), LocalTime.of(7, 0), zone.id)
    private val afternoon = today.atTime(17, 30).atZone(zone).toInstant()
    private val evening = today.atTime(23, 30).atZone(zone).toInstant()
    private val three = today.atTime(15, 10).atZone(zone).toInstant().toEpochMilli()

    private fun alerts(): List<StoredAlert> {
        val back = StoredAlert(
            Alert(
                UUID.randomUUID(), 2, "servers/example", JSONObject().put("title", "Home Server is back online").put("body", "It was offline for 6 minutes."),
                today.atTime(7, 12).atZone(zone).toInstant(), UUID.randomUUID(), "VPS Ecosystem",
            ),
            true,
        )
        return exampleAlerts(app).let { it.take(2) + back + it.drop(2) }
    }

    private fun read() = alerts().map { it.copy(read = true) }

    private class Item(val room: Room, val picture: (Faces) -> RemoteViews)

    private fun latest(room: Room, details: Boolean = true, mood: Mood = Mood.Fine, list: List<StoredAlert> = alerts()) =
        Item(room) { it.latest(AlertFacts(mood, three, list), room, details, zone, today) }
    private fun glance(room: Room, details: Boolean = true, mood: Mood = Mood.Fine, list: List<StoredAlert> = alerts()) =
        Item(room) { it.atAGlance(AlertFacts(mood, three, list), room, details) }
    private fun quiet(room: Room, facts: QuietFacts, late: Boolean = false) = Item(room) { it.quietHours(facts, room, if (late) evening else afternoon, zone.id) }

    private val on = QuietFacts(Mood.Fine, hours = night, last = night)
    private val off = QuietFacts(Mood.Fine, last = night)

    /** Lays the widgets out like the drawing and takes a picture. Also looks for text that is cut off. */
    private fun sheet(name: String, dark: Boolean, scale: Float, rows: List<List<Item>>) {
        val activity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val title = "$name${if (dark) "-dark" else ""}"
        lateinit var board: ViewGroup
        instrumentation.runOnMainSync {
            val settings = Configuration(activity.resources.configuration).apply { fontScale = scale }
            val context: Context = activity.createConfigurationContext(settings)
            val density = activity.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).toInt()
            board = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(Color.parseColor(if (dark) "#0F0D13" else "#E9E6F0"))
            }
            for (row in rows) {
                val line = LinearLayout(activity).apply { gravity = Gravity.CENTER }
                for (item in row) {
                    val place = FrameLayout(activity)
                    place.addView(item.picture(Faces(context)).apply(context, place))
                    line.addView(place, LinearLayout.LayoutParams(dp(item.room.width), dp(item.room.height)).apply { setMargins(dp(7), dp(7), dp(7), dp(7)) })
                }
                board.addView(line)
            }
            activity.setContentView(board)
        }
        instrumentation.waitForIdleSync()
        Thread.sleep(700)
        device.takeScreenshot(File(app.getExternalFilesDir(null), "widgets-$title.png"))
        instrumentation.runOnMainSync {
            texts(board).filter { it.isShown && it.text.isNotEmpty() }.forEach { view ->
                val layout = view.layout ?: return@forEach
                val cut = (0 until layout.lineCount).any { layout.getEllipsisCount(it) > 0 } || layout.lineCount > view.maxLines
                // What an alert says may be longer than any widget. Its title and all of our own words may not be cut.
                if (view.id == R.id.text && view.text.length > 30) return@forEach
                if (cut || layout.height > view.height + 2) problems += "$title: \"${view.text}\""
            }
            activity.finish()
        }
    }

    private fun texts(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    @Test fun everyWidgetInEveryState() {
        val sheets = listOf(
            "latest-1" to listOf(listOf(latest(tall)), listOf(latest(wide, mood = Mood.NotConnected)), listOf(latest(small), latest(small, details = false))),
            "latest-2" to listOf(listOf(latest(tall, details = false)), listOf(latest(wide, list = emptyList())), listOf(latest(small, list = emptyList()), latest(small, mood = Mood.SignedOut))),
            "latest-3" to listOf(listOf(latest(tall, list = read())), listOf(latest(wide, mood = Mood.SignedOut)), listOf(latest(wide, mood = Mood.Paused))),
            "latest-4" to listOf(listOf(latest(tall, list = emptyList())), listOf(latest(tall, mood = Mood.SignedOut))),
            "glance-1" to listOf(listOf(glance(wide)), listOf(glance(wide, details = false)), listOf(glance(wide, list = alerts().drop(1))), listOf(glance(wide, list = read()))),
            "glance-2" to listOf(
                listOf(glance(wide, list = alerts().filter { it.alert.payload.optString("level") == "info" })), listOf(glance(wide, mood = Mood.NotConnected, list = read())),
                listOf(glance(wide, mood = Mood.SignedOut)), listOf(glance(small, details = false), glance(small, list = alerts().drop(1))),
            ),
            "glance-3" to listOf(
                listOf(glance(small, list = read()), glance(small, mood = Mood.Paused, list = read())), listOf(glance(small, mood = Mood.Stopped), glance(small, mood = Mood.NotConnected, list = read())),
                listOf(glance(slim)), listOf(glance(slim, list = read())), listOf(glance(slim, mood = Mood.SignedOut)), listOf(glance(slim, mood = Mood.NotConnected, list = read())),
            ),
            "quiet-1" to listOf(listOf(quiet(wide, on)), listOf(quiet(wide, on, late = true)), listOf(quiet(wide, off)), listOf(quiet(wide, on.copy(reachable = false)))),
            "quiet-2" to listOf(
                listOf(quiet(small, on), quiet(small, on, late = true)), listOf(quiet(small, off), quiet(small, on.copy(mood = Mood.SignedOut))),
                listOf(quiet(small, on.copy(reachable = false)), quiet(small, off.copy(wanted = true))), listOf(quiet(wide, on.copy(mood = Mood.SignedOut))),
            ),
            "quiet-3" to listOf(
                listOf(quiet(slim, on)), listOf(quiet(slim, on, late = true)), listOf(quiet(slim, off)), listOf(quiet(slim, off.copy(wanted = true))),
                listOf(quiet(slim, on.copy(mood = Mood.SignedOut))), listOf(quiet(small, off.copy(known = false)), quiet(small, off.copy(known = false, reachable = false))),
            ),
        )
        val long = exampleAlerts(app).take(1).map {
            it.copy(alert = it.alert.copy(payload = JSONObject().put("title", "Home Server is almost out of memory").put("body", "Only 18% is free now. Nothing else is safe to stop.").put("level", "warning")))
        }
        val more = listOf(
            "columns-1" to listOf(listOf(latest(four)), listOf(latest(four, list = long)), listOf(glance(four, details = false)), listOf(glance(four, list = read())), listOf(quiet(four, on))),
            "columns-2" to listOf(listOf(quiet(four, on, late = true)), listOf(quiet(four, off)), listOf(quiet(four, on.copy(reachable = false))), listOf(quiet(four, on.copy(mood = Mood.SignedOut))), listOf(latest(four, mood = Mood.SignedOut))),
            "columns-3" to listOf(listOf(latest(five)), listOf(latest(five, list = long)), listOf(glance(five)), listOf(quiet(five, on)), listOf(glance(four, mood = Mood.NotConnected, list = read()))),
        )
        val dark = Build.VERSION.SDK_INT >= 30
        for (night in listOf(false, true).filter { dark || !it }) {
            if (dark) device.executeShellCommand("cmd uimode night ${if (night) "yes" else "no"}")
            Thread.sleep(1_500)
            (sheets + more).forEach { (name, rows) -> sheet(name, night, 1f, rows) }
        }
        if (dark) device.executeShellCommand("cmd uimode night no")
        Thread.sleep(1_500)
        sheet("large", false, 2f, listOf(listOf(latest(tall)), listOf(glance(wide, details = false)), listOf(quiet(wide, on))))
        sheet("large-small", false, 2f, listOf(listOf(latest(small), glance(small, details = false)), listOf(quiet(small, on), glance(small, list = read())), listOf(glance(wide, mood = Mood.SignedOut)), listOf(latest(wide))))
        sheet("large-slim", false, 2f, listOf(listOf(glance(slim, details = false)), listOf(glance(slim, list = read())), listOf(glance(slim, mood = Mood.NotConnected, list = read())), listOf(quiet(slim, on)), listOf(quiet(slim, off)), listOf(quiet(slim, on.copy(mood = Mood.SignedOut))), listOf(quiet(small, on.copy(reachable = false)), quiet(small, off))))
        sheet("text-130", false, 1.3f, listOf(listOf(latest(tall, details = false)), listOf(glance(wide, details = false)), listOf(quiet(wide, on)), listOf(quiet(slim, off))))
        sheet("text-130-small", false, 1.3f, listOf(listOf(latest(wide, details = false)), listOf(latest(small), glance(small, details = false)), listOf(quiet(small, on), quiet(small, on.copy(reachable = false))), listOf(glance(slim, details = false)), listOf(quiet(slim, on))))
        assertEquals("cut off", emptyList<String>(), problems)
    }
}
