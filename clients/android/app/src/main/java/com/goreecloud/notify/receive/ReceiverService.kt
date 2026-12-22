package com.goreecloud.notify.receive

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.SignIn
import com.goreecloud.notify.notify
import kotlin.concurrent.thread

/**
 * Keeps the connection open while the screen is off. A foreground service is Android's
 * supported way to do this without an outside push service.
 */
class ReceiverService : Service() {
    private var receiver: Receiver? = null
    private var network: Network? = null
    private lateinit var awake: PowerManager.WakeLock

    private val networks = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val before = this@ReceiverService.network
            this@ReceiverService.network = network
            val receiver = receiver ?: return
            // Closing a connection can touch the network, so not on the caller's thread.
            thread { if (before == null || before == network) receiver.nudge() else receiver.reconnect() }
        }

        override fun onLost(network: Network) {
            if (this@ReceiverService.network == network) receiver?.let { thread { it.reconnect() } }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "notify:receive")
            .apply { setReferenceCounted(false) }
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networks)
        current = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = notify
        val notice = app.announcer.connection(app.state.value)
        if (Build.VERSION.SDK_INT >= 34) startForeground(Announcer.CONNECTION_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(Announcer.CONNECTION_ID, notice)
        val device = app.session.device
        val api = app.api()
        if (device == null || api == null || app.session.paused) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (receiver == null) {
            stayAwake()
            app.announcer.running()
            val next = Receiver(
                server = api, inbox = app.alerts, device = device, deviceName = app.session::deviceName,
                registered = app.session::registered, onRegistered = app.session::setRegistered,
                announce = { stayAwake(); app.announcer.announce(it) }, onState = { show(app, it) },
                refreshSignIn = { SignIn.refresh(app.session) }, now = SystemClock::elapsedRealtime,
            )
            receiver = next
            worker = thread(name = "receiver") {
                next.run()
                stopSelf()
            }
            schedule(this)
        }
        return START_STICKY
    }

    private fun show(app: NotifyApp, state: ReceiverState) {
        if (receiver == null) return
        app.state.value = state
        when {
            state.needsPerson -> app.announcer.stopped(state)
            state != ReceiverState.Off -> app.announcer.update(state)
        }
        // Also between two connections. The server ends a connection with its access token, every few
        // minutes, and a phone that fell asleep in that moment would come back much later.
        if (state == ReceiverState.Connecting || state == ReceiverState.Waiting) stayAwake()
    }

    /** Long enough to connect or store an alert. Android releases it even if something hangs. */
    private fun stayAwake() = awake.acquire(30_000)

    private fun check() = receiver?.let { thread { stayAwake(); it.checkAlive() } }

    override fun onDestroy() {
        current = null
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networks)
        receiver?.let { old ->
            receiver = null
            thread { old.stop() }
            if (!notify.state.value.needsPerson) notify.state.value = ReceiverState.Off
        }
        if (awake.isHeld) awake.release()
        super.onDestroy()
    }

    companion object {
        private const val CHECK_MS = 15 * 60_000L
        @Volatile private var current: ReceiverService? = null
        @Volatile private var worker: Thread? = null

        /** Starts receiving if this phone is set up and not paused. */
        fun start(context: Context) {
            val session = context.notify.session
            if (!session.active || session.paused) return
            try {
                context.startForegroundService(Intent(context, ReceiverService::class.java))
            } catch (_: IllegalStateException) {
                // Android refuses this from the background in some cases. Say so instead of failing quietly.
                context.notify.announcer.stopped(ReceiverState.Off)
            }
        }

        fun stop(context: Context) {
            context.getSystemService(AlarmManager::class.java).cancel(checkIntent(context))
            context.stopService(Intent(context, ReceiverService::class.java))
        }

        /** For signing out: nothing may arrive after the stored alerts are erased. Not for the main thread. */
        fun stopAndWait(context: Context) {
            val receiver = current?.receiver
            stop(context)
            receiver?.stop()
            worker?.join(10_000)
        }

        private fun checkIntent(context: Context) = PendingIntent.getBroadcast(
            context, 0, Intent(context, CheckReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
        )

        private fun schedule(context: Context) = context.getSystemService(AlarmManager::class.java)
            .setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + CHECK_MS, checkIntent(context))

        fun checkNow(context: Context) {
            if (!context.notify.session.active || context.notify.session.paused || context.notify.state.value.needsPerson) return
            schedule(context)
            current?.check() ?: start(context)
        }
    }
}

/** Every 15 minutes: timers do not run while the phone sleeps deeply, but this does. */
class CheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = ReceiverService.checkNow(context)
}

/** After the phone starts or the app is updated. */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) ReceiverService.start(context)
    }
}
