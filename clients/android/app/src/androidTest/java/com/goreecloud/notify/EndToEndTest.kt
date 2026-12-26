package com.goreecloud.notify

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.service.notification.StatusBarNotification
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.goreecloud.notify.data.Session
import com.goreecloud.notify.net.Alert
import com.goreecloud.notify.net.NotifyApi
import com.goreecloud.notify.net.QuietHours
import com.goreecloud.notify.receive.ReceiverState
import com.goreecloud.notify.widget.AtAGlanceWidget
import com.goreecloud.notify.widget.LatestAlertsWidget
import com.goreecloud.notify.widget.NotifyWidget
import com.goreecloud.notify.widget.QuietHoursWidget
import com.goreecloud.notify.widget.WidgetSetupActivity
import com.goreecloud.notify.widget.exampleAlerts
import com.goreecloud.ui.material3.GoreeAiProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.regex.Pattern
import kotlin.concurrent.thread

/**
 * The app on a device against a real Notify server with its database and worker, and a real
 * Identity engine, all started by tests/android/serve.sh. Run through tests/android/e2e.sh; skipped without its arguments.
 */
@RunWith(AndroidJUnit4::class)
class EndToEndTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val app = instrumentation.targetContext.applicationContext as NotifyApp
    private val device = UiDevice.getInstance(instrumentation)
    private val address = "10.0.2.2:${arguments.getString("port")}"
    private val server = "https://$address"
    private val identity = "https://10.0.2.2:${arguments.getString("identityPort")}"
    private val manager = app.getSystemService(NotificationManager::class.java)

    private companion object {
        /** Between two questions to the server, which limits how often anyone may ask. */
        const val ASKING = 1_000L

        /** Made up. Looked for in everything the app stores. */
        const val AI_TOKEN = "made-up-token-for-this-test-7c1f"
    }

    private fun argument(name: String): String {
        val value = arguments.getString(name)
        assumeNotNull(value)
        return value!!
    }

    private fun ask(method: String, url: String, bearer: String? = null, type: String = "application/json", body: String? = null, expected: Int = 200): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        bearer?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
        if (url.endsWith("/v1/notifications")) connection.setRequestProperty("Idempotency-Key", UUID.randomUUID().toString())
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", type)
            connection.outputStream.use { it.write(body.toByteArray()) }
        }
        assertEquals("$method $url", expected, connection.responseCode)
        return if (expected == 204) "" else connection.inputStream.reader().readText()
    }

    private fun token(realm: String, form: String) = JSONObject(
        ask("POST", "$identity/realms/$realm/protocol/openid-connect/token", type = "application/x-www-form-urlencoded", body = form),
    ).getString("access_token")

    private fun publish(title: String, body: String, level: String = "info"): UUID {
        val bearer = token("family", "grant_type=client_credentials&scope=notify.events.publish&client_id=fixture-publisher&client_secret=${argument("publisherSecret")}")
        val content = JSONObject().put("title", title).put("body", body).put("level", level).put("camera", "Front")
        val event = JSONObject().put("topic", "alerts/front-door").put("payload", content)
        return UUID.fromString(JSONObject(ask("POST", "$server/v1/notifications", bearer, body = event.toString(), expected = 201)).getString("eventId"))
    }

    /** What an administrator or the person would do about a lost phone. */
    private fun endSignInAtIdentity() {
        val admin = token("master", "grant_type=password&client_id=admin-cli&username=admin&password=${argument("adminPassword")}")
        val sessions = JSONArray(ask("GET", "$identity/admin/realms/family/users/${argument("person")}/offline-sessions/${argument("appRecord")}", admin))
        assertTrue(sessions.length() > 0)
        for (i in 0 until sessions.length())
            ask("DELETE", "$identity/admin/realms/family/sessions/${sessions.getJSONObject(i).getString("id")}?isOffline=true", admin, expected = 204)
    }

    private fun <T : Any> waitFor(what: String, seconds: Int = 20, pause: Long = 200, find: () -> T?): T {
        val end = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < end) {
            try {
                find()?.let { return it }
            } catch (_: StaleObjectException) {
                // The screen changed while it was being read.
            }
            Thread.sleep(pause)
        }
        shot("failure")
        throw AssertionError("Not in time: $what. State ${app.state.value}")
    }

    private fun see(selector: BySelector, what: String): UiObject2 = device.wait(Until.findObject(selector), 20_000) ?: run {
        // Now and then the test tool remembers an older screen than the one that is there. So look once more, afresh.
        if (Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache()
        device.wait(Until.findObject(selector), 10_000)
    } ?: run {
        shot("failure")
        throw AssertionError("Not on screen: $what. State ${app.state.value}")
    }

    private fun see(text: String) = see(By.text(text), text)
    private fun state(state: ReceiverState, seconds: Int = 40) = waitFor("state $state", seconds) { state.takeIf { app.state.value == it } }
    private fun notice(id: UUID): StatusBarNotification? = manager.activeNotifications.firstOrNull { it.tag == id.toString() }
    private fun shell(command: String) = device.executeShellCommand(command)
    private fun shot(name: String) {
        // The test tool can see a new page a moment before it is drawn.
        Thread.sleep(700)
        device.takeScreenshot(File(app.getExternalFilesDir(null), "$name.png"))
    }

    /** The lowest match: a tab below its screen's title, or a dialog's button below the list. */
    private fun lowest(text: String): UiObject2 = see(text).let { device.findObjects(By.text(text)).maxBy { it.visibleBounds.top } }
    private fun tab(name: String) = lowest(name).click()

    /** A switch and its label are one element or nested ones, depending on the Android version. */
    private fun switch(selector: BySelector): UiObject2 = generateSequence(see(selector, "$selector")) { it.parent }.first { it.isCheckable }
    private fun switch(label: String) = switch(By.text(label))
    private fun network(state: String) {
        shell("svc wifi $state")
        shell("svc data $state")
    }

    /** Through the shell, as a tap on the icon would. */
    private fun tapIcon() = shell("am start -W -n ${app.packageName}/${MainActivity::class.java.name}")

    private fun launch() {
        tapIcon()
        // A phone that just started can take a while.
        if (!device.wait(Until.hasObject(By.pkg(app.packageName)), 60_000)) {
            shot("failure")
            throw AssertionError("The app did not open. On screen: ${device.currentPackageName}")
        }
    }

    /** Fills in Identity's own page in the browser. Skipped when the browser is still signed in. */
    private fun passwordPage() {
        // Now and then the test tool sees nothing inside the browser, although the page is there. Coming
        // back to it, as a person does from another app, makes the browser describe the page again.
        fun ready() = app.state.value == ReceiverState.Connected || device.hasObject(By.res("password"))
        for (turn in 1..3) {
            val end = System.currentTimeMillis() + 20_000
            while (!ready() && System.currentTimeMillis() < end) Thread.sleep(200)
            if (ready() || !device.hasObject(By.pkg("com.android.chrome"))) break
            device.pressHome()
            Thread.sleep(1_000)
            // Identity's page lies on top of the app, so the app itself may stay hidden.
            tapIcon()
        }
        waitFor("Identity's page or the app", 60) { true.takeIf { ready() } }
        if (app.state.value == ReceiverState.Connected) return
        shot("identity")
        device.findObject(By.res("username"))?.takeIf { it.isEnabled && it.className.endsWith("EditText") }?.text = "alex"
        see(By.res("password"), "password").text = argument("password")
        see(By.res("kc-login"), "sign-in button").click()
    }

    /** Scrolls until it is on the screen, because large words push the buttons below the edge. */
    private fun reach(selector: BySelector, what: String): UiObject2 {
        see(By.pkg(app.packageName), "the app")
        for (turn in 1..6) {
            if (device.wait(Until.hasObject(selector), 1_500)) break
            device.swipe(device.displayWidth / 2, device.displayHeight * 2 / 3, device.displayWidth / 2, device.displayHeight / 3, 30)
            device.waitForIdle()
        }
        return see(selector, what)
    }

    private fun next() = reach(By.res("next").enabled(true), "the button at the bottom").click()
    private fun welcome() = see("Set up Notify").click()

    /**
     * The rest of the setup guide after signing in, with what a person may really do on the way. Leaves
     * the front door off and quiet hours off, as the checks after it expect.
     */
    private fun finishGuide(refuse: Boolean) {
        see(By.text(Pattern.compile("Let alerts reach you|You won't hear alerts yet")), "the second step")
        if (Build.VERSION.SDK_INT >= 33) {
            assertTrue("nothing is allowed beforehand", !manager.areNotificationsEnabled())
            shot("setup-2-allow")
            see(By.res("allow-notifications"), "the button").click()
            val answer = By.res(Pattern.compile(if (refuse) ".*:id/permission_deny_button" else ".*:id/permission_allow_button"))
            see(answer, "the permission question")
            // Android ignores a tap that comes too soon after the question appears.
            waitFor("the question is answered") {
                device.findObject(answer)?.click()
                Thread.sleep(500)
                true.takeIf { !device.hasObject(answer) }
            }
            if (refuse) {
                see("You won't hear alerts yet")
                see("Continue anyway")
                shot("setup-2-refused")
                // What the person would do in Android's settings.
                see(By.res("allow-notifications"), "the way to the settings").click()
                waitFor("Android's settings") { true.takeIf { !device.hasObject(By.pkg(app.packageName)) } }
                shell("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS")
                waitFor("back in the app") {
                    device.pressBack()
                    true.takeIf { device.wait(Until.hasObject(By.pkg(app.packageName)), 2_000) }
                }
            }
            waitFor("notifications allowed") { true.takeIf { manager.areNotificationsEnabled() } }
        }
        see("Let alerts reach you")
        see(By.desc("Allowed"), "the check mark")
        // The deep sleep check below has to pass without this, so it is taken back at once.
        see(By.res("allow-sleep"), "the button for sleep").click()
        see(By.res("android:id/button1"), "Android's own question").click()
        waitFor("both are allowed") { true.takeIf { device.findObjects(By.desc("Allowed")).size == 2 } }
        shot("setup-2-allowed")
        shell("dumpsys deviceidle whitelist -${app.packageName}")
        next()

        see("What should reach this phone?")
        see("Stream Fixture")
        // The test server starts with one source on. It also remembers what this person chose earlier.
        val chosenEarlier = !refuse
        see(if (chosenEarlier) "Continue with 2" else "Continue with 1")
        if (chosenEarlier) {
            switch("Alerts, front door").click()
            see("Continue with 1")
        }
        // Leaving halfway: the app starts anew and continues at the same step.
        assertEquals(3, app.session.setupStep)
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        Thread.sleep(1_500)
        see("What should reach this phone?")
        switch("Alerts, front door").click()
        see("Continue with 2")
        shot("setup-3-choose")
        assertTrue("the server knows", app.api()!!.sources().single { it.topic == "alerts/front-door" }.enabled)
        switch("Alerts, front door").click()
        see("Continue with 1")
        next()

        see("Quiet at night?")
        shot("setup-4-quiet")
        device.pressBack()
        see("What should reach this phone?")
        next()
        see("Quiet at night?")
        see(By.res("skip").enabled(true), "skip").click()

        see("Notify is ready")
        see("Connected to $address")
        see("1 source can reach this phone")
        shot("setup-5-ready-skipped")
        assertEquals("skipping changes nothing", null, app.api()!!.quietHours())
        next()
        see("Inbox")
        assertEquals(Session.SETUP_DONE, app.session.setupStep)
    }

    /** Opens the guide again from the settings and walks through it. It must not change anything by itself. */
    private fun guideAgain(look: String) {
        tab("Settings")
        reach(By.text("Setup and tips"), "the row").click()
        see("Go through setup again")
        shot("setup-and-tips$look")
        reach(By.text("Go through setup again"), "the row").click()
        see("Set up Notify")
        shot("setup-0-welcome$look")
        welcome()
        see("You are connected")
        shot("setup-1-connected$look")
        next()
        see("Let alerts reach you")
        shot("setup-2-allow$look")
        next()
        see("What should reach this phone?")
        see("Continue with 2")
        shot("setup-3-choose$look")
        next()
        see("Quiet at night?")
        reach(By.res("skip").enabled(true), "skip")
        shot("setup-4-quiet$look")
    }

    private fun guides(owner: NotifyApi) {
        guideAgain("-again")
        next()
        see("Notify is ready")
        see("2 sources can reach this phone")
        shot("setup-5-ready")
        val hours = owner.quietHours()!!
        assertEquals("from the settings' own start", LocalTime.of(22, 0) to LocalTime.of(7, 0), hours.start to hours.end)
        next()
        see("Inbox")
        assertEquals("the phone keeps its name", "Test phone", owner.devices().single().name)

        // Again, now that quiet hours are on: it says so, and can turn them off.
        guideAgain("-later")
        see("Turn off quiet hours").click()
        see("Notify is ready")
        assertEquals(null, owner.quietHours())
        // Going back through all of it leads out again.
        for (title in listOf("Quiet at night?", "What should reach this phone?", "Let alerts reach you", "You are connected", "Set up Notify", "Go through setup again")) {
            device.pressBack()
            see(title)
        }
        device.pressBack()
        tab("Inbox")
    }

    private fun showTipsAgain() {
        tab("Settings")
        reach(By.text("Setup and tips"), "the row").click()
        reach(By.text("Show the tips again"), "the row").click()
        see("Tap an alert to open it")
    }

    /** The first alert brings the first tip. Tapping the real alert is what it asks for, and ends it. */
    private fun tipAboutOpening(title: String, body: String) {
        see("Tap an alert to open it")
        shot("tip-open")
        val before = app.session.tipsSeen
        // Outside the alert nothing happens.
        device.click(device.displayWidth / 2, device.displayHeight - 200)
        Thread.sleep(700)
        assertTrue(before.isEmpty() && app.session.tipsSeen.isEmpty() && device.hasObject(By.text("Tap an alert to open it")))
        see(title).click()
        see("Received")
        see(body)
        assertEquals(setOf("Open"), app.session.tipsSeen)
        device.pressBack()
        see("Inbox")
        tipAboutReading(sure = false)
    }

    private fun tipAboutReading(sure: Boolean) {
        if ("ReadAll" in app.session.tipsSeen) return
        if (!sure && !device.wait(Until.hasObject(By.text("All seen? Clear the marks")), 3_000)) return
        see("All seen? Clear the marks")
        shot("tip-read")
        see("Got it").click()
        waitFor("the tip is gone") { true.takeIf { !device.hasObject(By.text("Got it")) } }
        assertEquals(setOf("Open", "ReadAll"), app.session.tipsSeen)
    }

    private fun signIn(refuse: Boolean) {
        launch()
        // After a cancelled try, the guide is already at the first step.
        if (!device.wait(Until.hasObject(By.res("address")), 3_000)) welcome()
        see(By.res("address"), "address").text = address
        see(By.res("name"), "name").text = "Test phone"
        shot("setup-1-connect")
        reach(By.res("sign-in").enabled(true), "sign-in").click()
        passwordPage()
        state(ReceiverState.Connected)
        finishGuide(refuse)
        assertTrue(manager.areNotificationsEnabled())
    }

    private fun turnOnFrontDoor() {
        tab("Sources")
        see("Stream Fixture")
        if (!switch("Alerts, front door").isChecked) switch("Alerts, front door").click()
        waitFor("front door turned on") { true.takeIf { switch("Alerts, front door").isChecked } }
        shot("sources")
    }

    /** Leaving the browser without signing in must not leave the app stuck. */
    private fun cancelSignIn() {
        launch()
        see("Set up Notify")
        shot("setup-0-welcome")
        welcome()
        // Nothing listens there.
        see(By.res("address"), "address").text = "10.0.2.2:9"
        reach(By.res("sign-in").enabled(true), "sign-in").click()
        see("Can't reach your server. Check the address, and that this phone is on the right network.")
        see("Try again")
        shot("setup-1-no-server")
        see(By.res("address"), "address").text = address
        see(By.res("sign-in").enabled(true), "sign-in").click()
        see(By.res("password"), "Identity's page")
        // The page lies on top of the app, so going back leads there. The first time may only close the keyboard.
        waitFor("the app under Identity's page", 40) {
            if (!device.hasObject(By.pkg(app.packageName))) device.pressBack()
            device.wait(Until.findObject(By.text("Cancel")), 2_000)
        }.click()
        see(By.res("sign-in").enabled(true), "sign-in again")
        assertTrue(app.session.pending == null && !app.session.active)
    }

    /** The fields from top to bottom. A field's name for a screen reader is an element of its own, so it does not lead to the field. */
    private fun fields(count: Int): List<UiObject2> = waitFor("$count fields") {
        device.findObjects(By.clazz("android.widget.EditText")).takeIf { it.size == count }?.sortedBy { it.visibleBounds.top }
    }

    private fun rename(owner: NotifyApi) {
        for ((before, after) in listOf("Test phone" to "Pocket phone", "Pocket phone" to "Test phone")) {
            see(By.desc("Rename $before"), "the name").click()
            see("You see it in the list of devices.")
            fields(1).single().text = after
            if (after == "Pocket phone") shot("settings-rename")
            // The button is off until the new name has reached it. A tap before that does nothing.
            waitFor("Rename switched on") {
                device.findObject(By.text("Rename"))?.takeIf { button -> generateSequence(button) { it.parent }.take(3).all { it.isEnabled } }
            }.click()
            see(By.desc("Rename $after"), "the new name")
            assertEquals(after, owner.devices().single().name)
        }
    }

    /** Whether Android refuses pictures of the screen now. */
    private fun protected(): Boolean {
        var flags = 0
        instrumentation.runOnMainSync {
            flags = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single().window.attributes.flags
        }
        return flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }

    private fun stored(text: String): List<File> =
        app.dataDir.walk().onFail { _, _ -> }.filter { it.isFile && String(it.readBytes(), Charsets.ISO_8859_1).contains(text) }.toList()

    /** AI is off until the person connects their own, and its token cannot be photographed or read. Starts and ends on Settings. */
    private fun aiSettings() {
        see("AI").click()
        see("AI is off")
        see(By.textStartsWith("This app has no AI features yet"), "that there is no AI feature")
        shot("settings-ai")
        assertTrue("nothing is set beforehand", runBlocking { app.ai().access() } == null)
        assertTrue("the page itself is not secret", !protected())
        see("GoreeCloud AI server").click()
        see(By.desc("Access token"), "the token's name for a screen reader")
        fields(2).let { (address, token) -> address.text = "https://10.0.2.2:9"; token.text = AI_TOKEN }
        waitFor("the entry is protected") { true.takeIf { protected() } }
        // Nothing listens there, so the test of the connection fails. Saving is still allowed.
        see("Test connection").click()
        see(By.textStartsWith("No connection."), "the result")
        see("Save and use server").click()
        see("AI is on")
        waitFor("pictures are allowed again") { true.takeIf { !protected() } }
        shot("settings-ai-on")
        assertEquals("the token opens only inside the app", AI_TOKEN, runBlocking { app.ai().access() }?.secret)
        assertEquals("the token is stored nowhere as it is", emptyList<File>(), stored(AI_TOKEN))
        see("Send nothing").click()
        see("AI is off")
        assertTrue("off sends nothing", runBlocking { app.ai().access() } == null)
        assertEquals("kept for later", setOf(GoreeAiProvider.GoreeCloudAi), runBlocking { app.ai() }.state.saved)
        device.pressBack()
        see("Always allowed")
    }

    private fun screenshotSettings() {
        see("Screenshots").click()
        see("The whole app")
        shot("settings-screenshots")
        device.findObjects(By.text("Block")).minBy { it.visibleBounds.top }.click()
        waitFor("the whole app is protected") { true.takeIf { protected() } }
        see("Always allow").click()
        waitFor("pictures are allowed again") { true.takeIf { !protected() } }
        see("Passwords, PINs and keys")
        device.pressBack()
        see("Always allowed")
    }

    /** Set on this phone, kept by the server: alerts wait, and an allowed source comes through. Starts and ends on Settings. */
    private fun quietHours(owner: NotifyApi) {
        fun quietSwitch(on: Boolean) = waitFor("the quiet hours switch, $on") { switch(By.desc("Quiet hours")).takeIf { it.isEnabled && it.isChecked == on } }
        // The screen changes only after the server has answered. So wait for the screen and ask the server
        // once, because it limits how often anyone may ask.
        quietSwitch(false).click()
        quietSwitch(true)
        assertEquals(LocalTime.of(22, 0) to LocalTime.of(7, 0), owner.quietHours()?.let { it.start to it.end })
        see("Quiet hours").click()
        see("From").click()
        see("Save")
        fun field() = device.findObjects(By.clazz("android.widget.EditText")).firstOrNull { it.isFocused }
        waitFor("the hour") { field()?.takeIf { it.text == "10" || it.text == "22" } }
        // A real key, because the field reads digits as a person types them. A 9 replaces the old hour.
        Thread.sleep(1_000)
        device.pressKeyCode(KeyEvent.KEYCODE_9)
        waitFor("the minutes, which come next by themselves") { field()?.takeIf { it.text == "00" } }
        shot("quiet-hours-time")
        see("Save").click()
        see(By.text(Pattern.compile("0?9:00.*")), "the new time")
        shot("quiet-hours-times")
        see("Done").click()
        see(By.text(Pattern.compile("0?9:00.* to .*")), "the times on the settings page")
        shot("quiet-hours")
        val evening = owner.quietHours()!!
        assertTrue("$evening", evening.start.hour in setOf(9, 21) && evening.end == LocalTime.of(7, 0))

        val zone = evening.timeZone
        val now = LocalTime.now(ZoneId.of(zone)).truncatedTo(ChronoUnit.MINUTES)
        owner.setQuietHours(QuietHours(now.minusHours(1), now.plusHours(1), zone))
        val waiting = publish("In quiet hours", "This one waits")
        Thread.sleep(8_000)
        assertEquals("an alert waits in quiet hours", null, notice(waiting))
        tab("Sources")
        val allowed = By.desc("Alerts, front door, also during quiet hours")
        // The tip points at the real switch of the first source that is on, and using that ends it.
        see("Let this one wake you")
        shot("tip-night")
        switch(By.desc("Alerts, device, also during quiet hours")).click()
        waitFor("the tip is gone") { true.takeIf { !device.hasObject(By.text("Let this one wake you")) } }
        assertTrue("Night" in app.session.tipsSeen)
        waitFor("the switches work again") { true.takeIf { switch(allowed).isEnabled } }
        switch(allowed).click()
        waitFor("the allowed source comes through", 40) { notice(waiting) }
        waitFor("choice shown") { true.takeIf { switch(allowed).isChecked } }
        shot("sources-quiet-hours")
        tab("Settings")
        quietSwitch(true).click()
        quietSwitch(false)
        assertEquals("the server forgot the times", null, owner.quietHours())
    }

    /** The approved drawing's own alerts, so that the real screens can be compared with it. */
    private fun openHelp() {
        tab("Settings")
        reach(By.res("help"), "the row").click()
        see("Check this phone")
    }

    /** The check finds what is wrong, sees that it is repaired, and proves it with a real alert. */
    private fun help(owner: NotifyApi) {
        val power = app.getSystemService(PowerManager::class.java)
        fun sleep(allowed: Boolean) {
            shell("dumpsys deviceidle whitelist ${if (allowed) "+" else "-"}${app.packageName}")
            waitFor("work during sleep, $allowed") { true.takeIf { power.isIgnoringBatteryOptimizations(app.packageName) == allowed } }
        }
        sleep(false)
        openHelp()
        see("Notify ${BuildConfig.VERSION_NAME}")
        shot("help")
        see("Check this phone").click()
        see("One thing holds alerts back")
        see("Android may delay alerts")
        assertTrue("no test while something is wrong", !device.hasObject(By.text("Send a test alert")))
        shot("help-check-trouble")
        sleep(true)
        see(By.res("check-again").enabled(true), "check again").click()
        see("Alerts can reach this phone")
        see("2 of 2 can reach this phone")
        shot("help-check")
        val known = app.alerts.newest().map { it.alert.id }.toSet()
        see(By.res("send-test").enabled(true), "send").click()
        see("It arrived. Alerts from your server reach this phone.")
        shot("help-check-arrived")
        val test = app.alerts.newest().single { it.alert.id !in known }.alert
        assertEquals("Notify" to "Test alert", test.publisherName to test.payload.getString("title"))
        waitFor("the test alert is announced like any other") { notice(test.id) }
        assertEquals("it is not among the choices", 2, owner.sources().size)
        app.announcer.clear()
        device.pressBack()
        see("Read the guide")
        device.pressBack()
        reach(By.res("help"), "the settings")
    }

    private fun pictures() {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val sources = mapOf("Home Server" to UUID.randomUUID(), "VPS Ecosystem" to UUID.randomUUID())
        var place = 9_000_000L
        fun example(day: Long, time: LocalTime, source: String, title: String, body: String?, level: String = "info", read: Boolean = false): UUID {
            val content = JSONObject().put("title", title).put("body", body).put("level", level)
            val alert = Alert(UUID.randomUUID(), place--, "servers/offline", content, today.minusDays(day).atTime(time).atZone(zone).toInstant(), sources.getValue(source), source)
            app.alerts.keep(alert)
            if (read) app.alerts.markRead(alert.id)
            return alert.id
        }
        tab("Settings")
        app.alerts.erase()
        example(0, LocalTime.of(13, 42), "VPS Ecosystem", "Home Server is offline", "Nothing on it can be reached. Check its power and network.", "critical")
        example(0, LocalTime.of(12, 39), "Home Server", "Automatic cleanup is on", "Both servers now check storage and memory every 10 minutes.")
        example(0, LocalTime.of(7, 12), "VPS Ecosystem", "Home Server is back online", "It was offline for about 6 minutes.", read = true)
        example(0, LocalTime.of(4, 31), "Home Server", "Nightly backup failed", "It ended with error 1.", "warning")
        example(1, LocalTime.of(21, 20), "Home Server", "Storage drive is connected again", "No action is needed.", read = true)
        tab("Inbox")
        see("Home Server is offline")
        shot("timeline")
        // The test's other alerts of today come in between.
        for (turn in 1..8) {
            if (device.hasObject(By.text("Yesterday"))) break
            device.swipe(device.displayWidth / 2, device.displayHeight * 2 / 3, device.displayWidth / 2, device.displayHeight / 4, 40)
            device.waitForIdle()
        }
        see("Yesterday")
        shot("timeline-end")
        tab("Settings")
        tab("Inbox")
        if (Build.VERSION.SDK_INT >= 30) {
            shell("cmd uimode night yes")
            Thread.sleep(3000)
            see("Home Server is offline")
            shot("timeline-dark")
            see("Home Server is offline").click()
            see("Settings for this source")
            shot("alert-critical-dark")
            device.pressBack()
            tab("Settings")
            see(By.desc("Quiet hours"), "quiet hours")
            shot("settings-dark")
            see("AI").click()
            see("AI is off")
            shot("settings-ai-dark")
            device.pressBack()
            see("Screenshots").click()
            see("The whole app")
            shot("settings-screenshots-dark")
            device.pressBack()
            openHelp()
            shot("help-dark")
            see("Check this phone").click()
            see(By.res("send-test"), "the check")
            shot("help-check-dark")
            device.pressBack()
            device.pressBack()
            guideAgain("-dark")
            see("Skip").click()
            see("Notify is ready")
            shot("setup-5-ready-dark")
            next()
            showTipsAgain()
            shot("tip-open-dark")
            see("Got it").click()
            see("All seen? Clear the marks")
            shot("tip-read-dark")
            see("No more tips").click()
            waitFor("no tip is left") { true.takeIf { app.session.tipsSeen.size == 3 && !device.hasObject(By.text("Got it")) } }
            shell("cmd uimode night no")
            Thread.sleep(3000)
        }
        see("Home Server is offline").click()
        see("Settings for this source").click()
        see("Alerts, front door")
        tab("Inbox")
        see("Home Server is offline").click()
        see("Received")
        shot("alert-critical")
        device.pressBack()
        shell("settings put system font_scale 1.6")
        try {
            Thread.sleep(3000)
            see("Home Server is offline")
            shot("timeline-large-text")
            tab("Settings")
            see(By.desc("Quiet hours"), "quiet hours")
            shot("settings-large-text")
            openHelp()
            shot("help-large-text")
            see("Check this phone").click()
            see("Alerts can reach this phone")
            shot("help-check-large-text")
            device.pressBack()
            device.pressBack()
            guideAgain("-large-text")
            see("Skip").click()
            see("Notify is ready")
            shot("setup-5-ready-large-text")
            next()
            showTipsAgain()
            shot("tip-open-large-text")
            reach(By.text("No more tips"), "the way out of the tips").click()
            tab("Inbox")
        } finally {
            shell("settings put system font_scale 1.0")
        }
        Thread.sleep(2000)
        see("Mark all read".let(By::desc), "mark all read").click()
        waitFor("everything is read") { true.takeIf { app.alerts.newest().all { it.read } } }
        see("Connected")
        shot("timeline-read")
    }

    /** Through Android's own widget service, with this app in the place of a home screen. */
    private fun widgets(owner: NotifyApi) {
        shell("appwidget grantbind --package ${app.packageName} --user 0")
        val service = AppWidgetManager.getInstance(app)
        lateinit var host: AppWidgetHost
        lateinit var activity: Activity
        instrumentation.runOnMainSync {
            activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single()
            host = AppWidgetHost(activity, 4711).apply { startListening() }
        }
        fun place(kind: Class<out NotifyWidget>, height: Int): Int {
            val id = host.allocateAppWidgetId()
            val size = Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 342); putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 342)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height); putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, height)
            }
            assertTrue("$kind can be placed", service.bindAppWidgetIdIfAllowed(id, ComponentName(app, kind), size))
            return id
        }
        val open = place(LatestAlertsWidget::class.java, 164)
        val careful = place(LatestAlertsWidget::class.java, 164)
        val glance = place(AtAGlanceWidget::class.java, 164)
        val quiet = place(QuietHoursWidget::class.java, 164)

        // The question about what may be shown, for the first one only.
        app.startActivity(
            Intent(app, WidgetSetupActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, open).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        see("What may it show?")
        Thread.sleep(1_000)
        shot("widget-setup")
        see("What each alert says").click()
        Thread.sleep(500)
        shot("widget-setup-details")
        see("Add widget").click()
        waitFor("the choice is kept") { true.takeIf { app.widgets.store.details(open) } }
        assertTrue("nothing is shown without a choice", !app.widgets.store.details(careful) && !app.widgets.store.details(glance))
        // A number that is not one of our widgets gets no question.
        app.startActivity(Intent(app, WidgetSetupActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 1).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(1_500)
        assertTrue(!device.hasObject(By.text("What may it show?")))

        launch()
        waitFor("the app is in front") { true.takeIf { device.hasObject(By.text("Inbox")) } }
        instrumentation.runOnMainSync {
            activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).first { it is MainActivity }
            val density = activity.resources.displayMetrics.density
            val home = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(Color.parseColor("#CFC4EA"))
            }
            for (id in listOf(open, careful, glance, quiet)) home.addView(
                host.createView(activity, id, service.getAppWidgetInfo(id)).apply { setPadding(0, 0, 0, 0) },
                LinearLayout.LayoutParams((342 * density).toInt(), (164 * density).toInt()).apply { bottomMargin = (14 * density).toInt() },
            )
            activity.setContentView(home)
        }
        // The examples of the pictures stand before every real alert. These older ones do not.
        app.alerts.erase()
        exampleAlerts(app).forEach { app.alerts.keep(it.alert); app.alerts.markRead(it.alert.id) }
        val wet = publish("Water in the cellar", "The sensor is wet.", "critical")
        waitFor("the alert") { notice(wet) }
        // The announcement on top of the screen says the same words, so it has to go first.
        app.announcer.clear()
        fun inWidgets(text: String) = By.pkg(app.packageName).text(text)
        see(inWidgets("1 needs you"), "the glance")
        see(inWidgets("Water in the cellar"), "the alert in the widget that may show it")
        see(inWidgets("Critical alert"), "the alert in the careful widget")
        assertEquals("only the widget that may show it does", 1, device.findObjects(inWidgets("Water in the cellar")).size)

        // The switch says "on" only once the server has recorded it.
        see(By.desc("Turn quiet hours on"), "the switch").click()
        see(By.desc("Turn quiet hours off"), "the switch, on")
        waitFor("the server knows", pause = ASKING) { owner.quietHours() }
        shot("widgets-live")
        see(By.desc("Turn quiet hours off"), "the switch").click()
        see(By.desc("Turn quiet hours on"), "the switch, off")
        waitFor("the server forgot", pause = ASKING) { true.takeIf { owner.quietHours() == null } }

        // Android asks for pictures while alerts come and go. The last picture has to show the last state.
        repeat(12) {
            app.alerts.markAllRead()
            val asking = List(4) { thread { repeat(5) { app.widgets.draw(AtAGlanceWidget::class.java, intArrayOf(glance)) } } }
            app.alerts.keep(exampleAlerts(app).first().alert.let { example -> example.copy(id = UUID.randomUUID(), sequence = example.sequence + 100 + it) })
            asking.forEach { it.join() }
        }
        see(inWidgets("1 needs you"), "the last state after many pictures")

        app.alerts.markAllRead()
        see("All quiet")
        shot("widgets-live-quiet")
        instrumentation.runOnMainSync {
            host.stopListening()
            host.deleteHost()
            activity.recreate()
        }
        see("Connected")
    }

    @Test fun alertsReachThePhone() {
        cancelSignIn()
        signIn(refuse = true)
        see("All quiet")
        val owner = app.api()!!
        val firstRefresh = app.session.grant!!.refreshToken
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
        waitFor("confirmation reached the server", 15, ASKING) { true.takeIf { owner.devices().single().connected } }

        device.openNotification()
        see("Someone is at the door")
        shot("notification")
        device.pressBack()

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
        launch()
        tab("Settings")
        see("No connection. New alerts arrive when it is back.")
        see("Needs a connection to change")
        shot("settings-no-connection")
        network("enable")
        state(ReceiverState.Connected, 90)
        waitFor("quiet hours can be changed again") { true.takeIf { switch(By.desc("Quiet hours")).isEnabled } }
        tab("Inbox")
        tipAboutOpening("While asleep", "Doze is on")
        device.pressHome()
        val back = publish("Back online", "After losing the network", "critical")
        val urgent = waitFor("notification after reconnecting") { notice(back) }.notification
        val loud = manager.getNotificationChannel(urgent.channelId)
        assertEquals("Stream Fixture: Alerts, front door (critical)", loud.name)
        assertEquals("a critical alert slides over the screen", NotificationManager.IMPORTANCE_HIGH, loud.importance)
        assertTrue("and vibrates longer", loud.shouldVibrate() && loud.vibrationPattern!!.sum() > 2000)
        assertEquals("others keep the ordinary category", NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel(shown.channelId).importance)

        // Published while receiving is off, delivered afterwards.
        launch()
        see("Inbox")
        tipAboutReading(sure = false)
        tab("Settings")
        see(By.desc("From Test phone to $address. Connected"), "the connection")
        shot("settings")
        rename(owner)
        aiSettings()
        screenshotSettings()
        switch("Receive alerts").click()
        state(ReceiverState.Off)
        see("Receiving is off")
        shot("settings-off")
        waitFor("server noticed", pause = ASKING) { true.takeIf { owner.devices().none { it.connected } } }
        val missed = publish("While paused", "Sent while this phone was not receiving")
        switch("Receive alerts").click()
        waitFor("missed alert") { notice(missed) }
        quietHours(owner)

        // The inbox, the alert, and another device.
        tab("Inbox")
        tipAboutReading(sure = true)
        see("Someone is at the door")
        see("Today")
        shot("inbox")
        see("Back online").click()
        see("After losing the network")
        see("Camera")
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
        waitFor("tablet removed", pause = ASKING) { true.takeIf { owner.devices().none { it.id == tablet } } }

        guides(owner)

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
        help(owner)
        pictures()
        // As before, because the next test signs in on a phone without this.
        shell("dumpsys deviceidle whitelist -${app.packageName}")
        widgets(owner)

        // The sign-in ends at Identity: receiving stops and says why. The same person continues where they were.
        waitFor("the sign-in was renewed by itself", 90) { true.takeIf { app.session.grant?.refreshToken != firstRefresh } }
        val phone = app.session.device
        val kept = app.alerts.newest().size
        assertTrue(kept > 0)
        endSignInAtIdentity()
        state(ReceiverState.SignedOut, 120)
        see("Sign in again")
        shot("signed-out")
        see("Sign in again").click()
        passwordPage()
        state(ReceiverState.Connected)
        assertEquals(phone, app.session.device)
        assertTrue("alerts stay", app.alerts.newest().size >= kept)
        val again = publish("Signed in again", "Still the same phone")
        waitFor("alerts after signing in again") { notice(again) }

        // Removed from somewhere else: it stops, says so, and can start again.
        owner.remove(owner.devices().single().id)
        state(ReceiverState.DeviceRemoved)
        waitFor("a notice that alerts stopped") {
            manager.activeNotifications.firstOrNull { it.notification.extras.getString(Notification.EXTRA_TITLE) == "Alerts have stopped" }
        }
        see("Set up again").click()
        see("Set up Notify")
        assertEquals("the next person starts over", Session.SETUP_DONE to emptySet<String>(), app.session.setupStep to app.session.tipsSeen)
        assertTrue(app.alerts.newest().isEmpty() && app.session.grant == null)
        assertTrue("the AI key went with the sign-in", runBlocking { app.ai() }.state.saved.isEmpty())
    }

    /** Sets up the restart check. tests/android/e2e.sh does the rest from outside, because a test run stops the app. */
    @Test fun prepareRestart() {
        assumeNotNull(arguments.getString("restart"))
        signIn(refuse = false)
        // The inbox comes back from the server with its older alerts, so the first tip appears at once.
        see("Tap an alert to open it")
        see("No more tips").click()
        waitFor("no tip is left") { true.takeIf { app.session.tipsSeen.size == 3 && !device.hasObject(By.text("Got it")) } }
        turnOnFrontDoor()
    }
}
