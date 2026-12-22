package com.goreecloud.notify

import android.app.Application
import android.content.Context
import com.goreecloud.notify.data.AlertStore
import com.goreecloud.notify.data.Session
import com.goreecloud.notify.net.NotifyApi
import com.goreecloud.notify.net.Refusal
import com.goreecloud.notify.net.RefusedException
import com.goreecloud.notify.receive.Announcer
import com.goreecloud.notify.receive.ReceiverService
import com.goreecloud.notify.receive.ReceiverState
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.IOException

class NotifyApp : Application() {
    val session by lazy { Session(this, SignIn.LOCAL_TEST_SERVER) }
    val alerts by lazy { AlertStore(this) }
    val announcer by lazy { Announcer(this) }
    val state = MutableStateFlow(ReceiverState.Off)

    fun api(): NotifyApi? = session.server?.let { NotifyApi(it, session::token) }

    /**
     * Leaves the server. The device is removed there first, so nothing waits for a phone that
     * will not come back. Not for the main thread. False when the server could not be told; this phone is cleared anyway.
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
        session.end()
        alerts.erase()
        announcer.clear()
        return told
    }
}

val Context.notify: NotifyApp get() = applicationContext as NotifyApp
