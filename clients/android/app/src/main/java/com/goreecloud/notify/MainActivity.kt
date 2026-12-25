package com.goreecloud.notify

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.goreecloud.notify.receive.ReceiverService
import com.goreecloud.notify.ui.NotifyRoot
import com.goreecloud.ui.material3.GoreeCloudExpressiveTheme
import java.util.UUID

class MainActivity : ComponentActivity() {
    private var opened by mutableStateOf<UUID?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            opened = alertIn(intent)
            finishSignIn(intent)
        }
        val still = Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        setContent {
            GoreeCloudExpressiveTheme(customAccent = androidx.compose.ui.graphics.Color(getColor(R.color.brand)), reduceMotion = still) {
                NotifyRoot(notify, opened) { opened = it }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!notify.state.value.needsPerson) ReceiverService.start(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        alertIn(intent)?.let { opened = it }
        finishSignIn(intent)
    }

    private fun finishSignIn(intent: Intent) {
        if (intent.action == SIGNED_IN) intent.data?.let(notify.signIn::finish)
    }

    private fun alertIn(intent: Intent): UUID? = try {
        intent.getStringExtra(ALERT)?.let(UUID::fromString)
    } catch (_: IllegalArgumentException) {
        null
    }

    companion object {
        const val ALERT = "alert"
        const val SIGNED_IN = "signed-in"

        /** Opens the app, at this alert if there is one. */
        fun opening(context: Context, alertId: String?): PendingIntent = PendingIntent.getActivity(
            context, alertId.hashCode(),
            Intent(context, MainActivity::class.java).setAction("open:${alertId.orEmpty()}")
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra(ALERT, alertId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
