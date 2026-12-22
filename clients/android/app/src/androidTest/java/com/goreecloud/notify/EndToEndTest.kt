package com.goreecloud.notify

import android.app.Notification
import android.app.NotificationManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.goreecloud.notify.net.NotifyApi
import com.goreecloud.notify.net.ServerAddress
import com.goreecloud.notify.receive.ReceiverState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.regex.Pattern

/**
 * The app on a device against a real Notify server with its database and worker, started by
 * tests/android/serve.sh. Run through tests/android/e2e.sh; skipped without its arguments.
 */
@RunWith(AndroidJUnit4::class)
class EndToEndTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val app = instrumentation.targetContext.applicationContext as NotifyApp
    private val device = UiDevice.getInstance(instrumentation)
    private val server = "http://10.0.2.2:${arguments.getString("port")}"
    private val manager = app.getSystemService(NotificationManager::class.java)

    private fun argument(name: String): String {
        val value = arguments.getString(name)
        assumeNotNull(value)
        return value!!
    }

    private fun publish(title: String, body: String, level: String = "info"): UUID {
        val connection = URL("$server/v1/notifications").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Authorization", "Bearer ${argument("publisher")}")
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Idempotency-Key", UUID.randomUUID().toString())
        val content = JSONObject().put("title", title).put("body", body).put("level", level).put("camera", "Front")
        connection.outputStream.use { it.write(JSONObject().put("topic", "alerts/front-door").put("payload", content).toString().toByteArray()) }
        assertEquals(201, connection.responseCode)
        return UUID.fromString(JSONObject(connection.inputStream.reader().readText()).getString("eventId"))
    }

    private fun <T : Any> waitFor(what: String, seconds: Int = 20, find: () -> T?): T {
        val end = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < end) {
            try {
                find()?.let { return it }
            } catch (_: StaleObjectException) {
                // The screen changed while it was being read.
            }
            Thread.sleep(200)
        }
        shot("failure")
        throw AssertionError("Not in time: $what. State ${app.state.value}")
    }

    private fun see(selector: BySelector, what: String): UiObject2 = device.wait(Until.findObject(selector), 20_000) ?: run {
        shot("failure")
        throw AssertionError("Not on screen: $what. State ${app.state.value}")
    }

    private fun see(text: String) = see(By.text(text), text)
    private fun state(state: ReceiverState, seconds: Int = 40) = waitFor("state $state", seconds) { state.takeIf { app.state.value == it } }
    private fun notice(id: UUID): StatusBarNotification? = manager.activeNotifications.firstOrNull { it.tag == id.toString() }
    private fun shell(command: String) = device.executeShellCommand(command)
    private fun shot(name: String) = device.takeScreenshot(File(app.getExternalFilesDir(null), "$name.png"))

    /** The lowest match: a tab below its screen's title, or a dialog's button below the list. */
    private fun lowest(text: String): UiObject2 = see(text).let { device.findObjects(By.text(text)).maxBy { it.visibleBounds.top } }
    private fun tab(name: String) = lowest(name).click()

    /** A switch and its label are one element or nested ones, depending on the Android version. */
    private fun switch(label: String): UiObject2 = generateSequence(see(label)) { it.parent }.first { it.isCheckable }
    private fun network(state: String) {
        shell("svc wifi $state")
        shell("svc data $state")
    }

    private fun launch() {
        // Through the shell, as a tap on the icon would. A phone that just started can take a while.
        shell("am start -W -n ${app.packageName}/${MainActivity::class.java.name}")
        if (!device.wait(Until.hasObject(By.pkg(app.packageName)), 60_000)) {
            shot("failure")
            throw AssertionError("The app did not open. On screen: ${device.currentPackageName}")
        }
    }

    private fun signIn() {
        launch()
        see(By.res("address"), "address").text = server
        see(By.res("name"), "name").text = "Test phone"
        see(By.res("token"), "token").text = argument("owner")
        shot("setup")
        see(By.res("connect").enabled(true), "connect").click()
        state(ReceiverState.Connected)
        if (Build.VERSION.SDK_INT >= 33 && !manager.areNotificationsEnabled()) {
            see("Turn on").click()
            val allow = By.res(Pattern.compile(".*:id/permission_allow_button"))
            see(allow, "the permission question")
            // Android ignores a tap that comes too soon after the question appears.
            waitFor("notifications allowed") {
                device.findObject(allow)?.click()
                Thread.sleep(500)
                true.takeIf { manager.areNotificationsEnabled() }
            }
        }
        assertTrue(manager.areNotificationsEnabled())
    }

    private fun turnOnFrontDoor() {
        tab("Sources")
        see("Stream Fixture")
        if (!switch("Alerts, front door").isChecked) switch("Alerts, front door").click()
        waitFor("front door turned on") { true.takeIf { switch("Alerts, front door").isChecked } }
        shot("sources")
    }

    @Test fun alertsReachThePhone() {
        val owner = NotifyApi(ServerAddress.parse(server, true)!!) { argument("owner") }
        signIn()
        see("No alerts yet")
        shot("inbox-empty")
        val unwanted = publish("Not chosen", "This source is still off")
        turnOnFrontDoor()

        val first = publish("Someone is at the door", "Seen at the front door just now.", "warning")
        val shown = waitFor("notification") { notice(first) }.notification
        assertEquals("Someone is at the door", shown.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Seen at the front door just now.", shown.extras.getString(Notification.EXTRA_TEXT))
        assertEquals("content hidden on the lock screen", "New alert", shown.publicVersion.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Stream Fixture: Alerts, front door", manager.getNotificationChannel(shown.channelId).name)
        assertEquals("a source that is off stays silent", null, notice(unwanted))
        waitFor("confirmation reached the server", 15) { true.takeIf { owner.devices().single().connected } }

        // While the phone sleeps deeply.
        device.pressHome()
        device.sleep()
        shell("dumpsys battery unplug")
        shell("dumpsys deviceidle enable all") // emulators ship with deep sleep turned off
        waitFor("deep sleep") { shell("dumpsys deviceidle force-idle").takeIf { it.contains("Now forced in to") } }
        assertEquals("IDLE", shell("dumpsys deviceidle get deep").trim())
        val asleep = publish("While asleep", "Doze is on")
        waitFor("notification during doze", 40) { notice(asleep) }
        shell("dumpsys deviceidle unforce")
        shell("dumpsys battery reset")
        device.wakeUp()
        shell("wm dismiss-keyguard")

        // After losing the network.
        network("disable")
        state(ReceiverState.Waiting, 90)
        network("enable")
        state(ReceiverState.Connected, 90)
        val back = publish("Back online", "After losing the network", "critical")
        waitFor("notification after reconnecting") { notice(back) }

        // Published while receiving is off, delivered afterwards.
        launch()
        tab("Settings")
        see("Test phone")
        shot("settings")
        switch("Receive alerts on this phone").click()
        state(ReceiverState.Off)
        waitFor("server noticed") { true.takeIf { owner.devices().none { it.connected } } }
        val missed = publish("While paused", "Sent while this phone was not receiving")
        switch("Receive alerts on this phone").click()
        waitFor("missed alert") { notice(missed) }

        // The inbox, the alert, and another device.
        tab("Inbox")
        see("Someone is at the door")
        shot("inbox")
        see("Back online").click()
        see("After losing the network")
        see("camera")
        shot("alert")
        waitFor("opening clears the notification") { true.takeIf { notice(back) == null } }
        device.pressBack()
        val tablet = UUID.randomUUID()
        owner.register(tablet, "Kitchen tablet")
        tab("Devices")
        see("Kitchen tablet")
        shot("devices")
        see("Remove").click()
        see("Remove Kitchen tablet?")
        shot("remove")
        tab("Remove")
        waitFor("tablet removed") { true.takeIf { owner.devices().none { it.id == tablet } } }

        shell("cmd uimode night yes")
        tab("Inbox")
        see("Someone is at the door")
        // Android 10 applies this only after a restart of the screen, so the picture is checked on newer versions.
        if (Build.VERSION.SDK_INT >= 30) waitFor("dark appearance") {
            shot("inbox-dark")
            val corner = BitmapFactory.decodeFile(File(app.getExternalFilesDir(null), "inbox-dark.png").path).getPixel(20, device.displayHeight / 2)
            true.takeIf { Color.luminance(corner) < 0.1f }
        }
        shell("cmd uimode night no")

        // Removed from somewhere else: it stops, says so, and can start again.
        owner.remove(owner.devices().single().id)
        state(ReceiverState.DeviceRemoved)
        waitFor("a notice that alerts stopped") {
            manager.activeNotifications.firstOrNull { it.notification.extras.getString(Notification.EXTRA_TITLE) == "Alerts have stopped" }
        }
        see("Set up again").click()
        see("Connect to your server")
        assertTrue(app.alerts.newest().isEmpty() && app.session.token == null)
    }

    /** Sets up the restart check. tests/android/e2e.sh does the rest from outside, because a test run stops the app. */
    @Test fun prepareRestart() {
        assumeNotNull(arguments.getString("restart"))
        signIn()
        turnOnFrontDoor()
    }
}
