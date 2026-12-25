package com.goreecloud.notify

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import com.goreecloud.notify.data.AlertStore
import com.goreecloud.notify.data.Session
import com.goreecloud.notify.net.NotifyApi
import com.goreecloud.notify.net.Refusal
import com.goreecloud.notify.net.RefusedException
import com.goreecloud.notify.receive.Announcer
import com.goreecloud.notify.receive.ReceiverService
import com.goreecloud.notify.receive.ReceiverState
import com.goreecloud.notify.signin.Access
import com.goreecloud.notify.signin.IdentityClient
import com.goreecloud.notify.signin.SignInFlow
import com.goreecloud.notify.widget.Widgets
import com.goreecloud.ui.material3.GoreeAi
import com.goreecloud.ui.material3.GoreeAiProvider
import com.goreecloud.ui.material3.GoreeScreenshots
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.net.URI

class NotifyApp : Application() {
    val session by lazy { Session(this) }
    val identity by lazy { IdentityClient(URI("$packageName:/signed-in"), System::currentTimeMillis) }
    val access by lazy { Access(session, identity::renew, System::currentTimeMillis) }
    val signIn by lazy { SignInFlow(this, MainScope()) }
    val alerts by lazy { AlertStore(this) }
    val announcer by lazy { Announcer(this) }
    val state = MutableStateFlow(ReceiverState.Off)
    val widgets by lazy { Widgets(this) }

    /** Covers every screen of the app. Entering an AI key is protected apart from it. */
    lateinit var screenshots: GoreeScreenshots
        private set
    private var openAi: GoreeAi? = null
    private val openingAi = Mutex()

    override fun onCreate() {
        super.onCreate()
        // The founder chose this start on December 25, 2026: allowed as before, and entering keys blocked.
        screenshots = GoreeScreenshots.install(this, startsBlocked = false)
        widgets.follow(MainScope())
    }

    /** The widgets' pictures are drawn for light or dark, a text size and a language. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        widgets.ask()
    }

    /** The person's own AI connection. Opened when a screen first needs it, not at every start. */
    suspend fun ai(): GoreeAi = openingAi.withLock { openAi ?: GoreeAi.open(this).also { openAi = it } }

    /** The next person must not use, or pay with, somebody else's key. Not for the main thread. */
    fun forgetAi() = runBlocking {
        val ai = ai()
        GoreeAiProvider.entries.forEach { ai.remove(it) }
    }

    fun api(): NotifyApi? = session.server?.let { NotifyApi(it, access::token) }

    /**
     * Leaves the server and ends the sign-in at Identity. The device is removed first, so nothing
     * waits for a phone that will not come back. This phone is cleared in any case. False when one
     * of the two could not be told. Not for the main thread.
     */
    fun signOut(): Boolean {
        ReceiverService.stopAndWait(this)
        val told = try {
            session.device?.let { api()?.remove(it) }
            true
        } catch (e: RefusedException) {
            e.refusal == Refusal.DeviceRemoved
        } catch (_: IOException) {
            false
        }
        val ended = try {
            session.grant?.let(identity::revoke)
            true
        } catch (_: IOException) {
            false
        }
        session.end()
        alerts.erase()
        announcer.clear()
        widgets.forget()
        forgetAi()
        return told && ended
    }
}

val Context.notify: NotifyApp get() = applicationContext as NotifyApp
