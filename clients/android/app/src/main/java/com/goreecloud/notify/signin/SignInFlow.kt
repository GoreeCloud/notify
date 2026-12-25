package com.goreecloud.notify.signin

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.browser.customtabs.CustomTabsIntent
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.R
import com.goreecloud.notify.net.NotifyApi
import com.goreecloud.notify.net.ServerAddress
import com.goreecloud.notify.receive.ReceiverService
import com.goreecloud.notify.ui.explain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI

sealed interface SignInStep {
    data object Idle : SignInStep
    data object Working : SignInStep
    data object InBrowser : SignInStep
    data class Failed(@param:StringRes val message: Int) : SignInStep
}

/** Signing in, from the button to a stored grant. Survives the app being closed while the browser is open. */
class SignInFlow(private val app: NotifyApp, private val scope: CoroutineScope) {
    val step = MutableStateFlow<SignInStep>(SignInStep.Idle)

    /** Counts changes of person, so that screens start over. */
    val people = MutableStateFlow(0)
    private var job: Job? = null

    fun start(context: Context, server: ServerAddress, deviceName: String) = run {
        val (address) = withContext(Dispatchers.IO) {
            val identity = app.identity.discover(server)
            app.identity.begin(server, deviceName, identity, ask = app.session.leftHere).also { app.session.pending = it.second }
        }
        try {
            CustomTabsIntent.Builder().setShareState(CustomTabsIntent.SHARE_STATE_OFF).setShowTitle(true).build()
                .launchUrl(context, Uri.parse(address.toString()))
            step.value = SignInStep.InBrowser
        } catch (_: ActivityNotFoundException) {
            app.session.pending = null
            step.value = SignInStep.Failed(R.string.error_no_browser)
        }
    }

    fun finish(answer: Uri) = run {
        // Forgotten before it is used, so that the same answer cannot be used again.
        val pending = app.session.pending ?: return@run
        app.session.pending = null
        val server = ServerAddress.parse(pending.server) ?: return@run
        withContext(Dispatchers.IO) {
            val grant = app.identity.finish(pending, URI(answer.toString()))
            try {
                // Checks that this person may use this server before anything is kept.
                NotifyApi(server, { grant.accessToken }).devices()
            } catch (e: IOException) {
                try { app.identity.revoke(grant) } catch (_: IOException) { }
                throw e
            }
            keep(server, pending.deviceName, grant)
        }
        step.value = SignInStep.Idle
        people.value++
        app.widgets.ask()
        ReceiverService.start(app)
    }

    private fun keep(server: ServerAddress, deviceName: String, grant: Grant) {
        val session = app.session
        val before = session.lastPerson
        if (session.active && session.server == server && before != null && before == grant.identity.issuer + " " + grant.subject) {
            // The same person signed in again: this phone and its alerts stay as they are.
            session.resume(grant)
            return
        }
        ReceiverService.stopAndWait(app)
        app.alerts.erase()
        app.announcer.clear()
        app.widgets.forget()
        app.forgetAi()
        session.begin(server, deviceName, grant)
    }

    fun cancel() {
        job?.cancel()
        app.session.pending = null
        step.value = SignInStep.Idle
    }

    private fun run(block: suspend () -> Unit) {
        job?.cancel()
        job = scope.launch {
            step.value = SignInStep.Working
            try {
                block()
                if (step.value == SignInStep.Working) step.value = SignInStep.Idle
            } catch (e: SignInException) {
                step.value = when (e.problem) {
                    SignInProblem.Cancelled -> SignInStep.Idle
                    SignInProblem.NotSupported -> SignInStep.Failed(R.string.error_no_sign_in)
                    SignInProblem.Expired -> SignInStep.Failed(R.string.error_sign_in_expired)
                    SignInProblem.Refused -> SignInStep.Failed(R.string.error_sign_in_refused)
                }
            } catch (e: IOException) {
                step.value = SignInStep.Failed(explain(e))
            }
        }
    }
}
