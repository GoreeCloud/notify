package com.goreecloud.notify

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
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
            find()?.let { return it }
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
    private fun tab(name: String) = see(By.text(name).clickable(false), name).let { (it.parent ?: it).click() }

    private fun launch() {
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        assertTrue(device.wait(Until.hasObject(By.pkg(app.packageName)), 20_000))
    }

    private fun signIn() {
        launch()
        see(By.res("address"), "address").text = server
        see(By.res("name"), "name").text = "Test phone"
        see(By.res("token"), "token").text = argument("owner")
        shot("setup")
        device.pressBack() // closes the keyboard
        see(By.res("connect"), "connect").click()
        state(ReceiverState.Connected)
        if (Build.VERSION.SDK_INT >= 33 && !manager.areNotificationsEnabled()) {
            see("Turn on").click()
            see(By.text("Allow"), "Android's question").click()
        }
        waitFor("notifications allowed") { true.takeIf { manager.areNotificationsEnabled() } }
    }

    private fun turnOnFrontDoor() {
        tab("Sources")
        see("Stream Fixture")
        val row = see(By.checkable(true).hasDescendant(By.text("Alerts, front door")), "front door switch")
        if (!row.isChecked) row.click()
        see(By.checked(true).hasDescendant(By.text("Alerts, front door")), "front door turned on")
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
        assertTrue(shell("dumpsys deviceidle force-idle").contains("Now forced in to"))
        val asleep = publish("While asleep", "Doze is on")
        waitFor("notification during doze", 40) { notice(asleep) }
        shell("dumpsys deviceidle unforce")
        shell("dumpsys battery reset")
        device.wakeUp()
        shell("wm dismiss-keyguard")

        // After losing the network.
        shell("cmd connectivity airplane-mode enable")
        state(ReceiverState.Waiting, 90)
        shell("cmd connectivity airplane-mode disable")
        state(ReceiverState.Connected, 90)
        val back = publish("Back online", "After airplane mode", "critical")
        waitFor("notification after reconnecting") { notice(back) }

        // Published while receiving is off, delivered afterwards.
        launch()
        tab("Settings")
        see("Test phone")
        shot("settings")
        see(By.checkable(true).hasDescendant(By.text("Receive alerts on this phone")), "receive switch").click()
        state(ReceiverState.Off)
        waitFor("server noticed") { true.takeIf { owner.devices().none { it.connected } } }
        val missed = publish("While paused", "Sent while this phone was not receiving")
        see(By.checkable(true).hasDescendant(By.text("Receive alerts on this phone")), "receive switch").click()
        waitFor("missed alert") { notice(missed) }

        // The inbox, the alert, and another device.
        tab("Inbox")
        see("Someone is at the door")
        shot("inbox")
        see("Back online").click()
        see("After airplane mode")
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
        device.findObjects(By.text("Remove")).last().click()
        waitFor("tablet removed") { true.takeIf { owner.devices().none { it.id == tablet } } }

        shell("cmd uimode night yes")
        tab("Inbox")
        see("Someone is at the door")
        Thread.sleep(1000)
        shot("inbox-dark")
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
