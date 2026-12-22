package com.goreecloud.notify.receive

import com.goreecloud.notify.net.Alert
import com.goreecloud.notify.net.AlertFeed
import com.goreecloud.notify.net.AlertServer
import com.goreecloud.notify.net.Refusal
import com.goreecloud.notify.net.RefusedException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.random.Random

enum class ReceiverState {
    Off, Connecting, Connected, Waiting,
    /** These need the person. The receiver has stopped. */
    SignedOut, DeviceRemoved, TooManyDevices,
    /** The server knows the person but does not let them use devices. Checked again now and then. */
    NotAllowed;

    val needsPerson get() = this == SignedOut || this == DeviceRemoved || this == TooManyDevices
}

/** Where received alerts are kept. */
interface AlertInbox {
    /** Sequence of the last alert read from the server's inbox, or null before the first time. */
    fun cursor(): Long?
    /** Keep a page from the inbox and move the cursor, together or not at all. */
    fun keepPage(alerts: List<Alert>, next: Long, asRead: Boolean)
    /** Keep one alert. True when it was not announced on this phone yet. */
    fun keep(alert: Alert): Boolean
    fun markAnnounced(id: UUID)
}

/**
 * Keeps one connection to the server and handles what arrives. An alert is confirmed only
 * after it is stored, so losing power or signal in between means that it comes again. It is
 * announced once, however often it arrives.
 */
class Receiver(
    private val server: AlertServer,
    private val inbox: AlertInbox,
    private val device: UUID,
    private val deviceName: () -> String,
    private val registered: () -> Boolean,
    private val onRegistered: () -> Unit,
    private val announce: (Alert) -> Unit,
    private val onState: (ReceiverState) -> Unit,
    private val refreshSignIn: () -> Boolean,
    private val now: () -> Long,
    private val pause: ((Long) -> Unit)? = null,
) {
    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    private var nudged = false
    private var stopped = false
    private var feed: AlertFeed? = null
    @Volatile private var lastActivity = 0L

    /** Blocks until stop() is called or the person has to act. */
    fun run() {
        var failures = 0
        var refreshed = false
        while (!isStopped()) {
            onState(ReceiverState.Connecting)
            val started = now()
            var received = false
            var wait: Long
            try {
                if (!registered()) {
                    server.register(device, deviceName())
                    onRegistered()
                }
                catchUp()
                lastActivity = now()
                val open = server.open(device) { lastActivity = now() }
                if (!hold(open)) break
                onState(ReceiverState.Connected)
                refreshed = false
                while (true) {
                    val incoming = open.next() ?: break
                    received = true
                    failures = 0
                    if (isStopped()) break
                    if (inbox.keep(incoming.alert)) {
                        announce(incoming.alert)
                        inbox.markAnnounced(incoming.alert.id)
                    }
                    server.confirm(device, incoming.alert.id, incoming.generation)
                }
                // The server ends streams on purpose. One that ends at once is a problem.
                failures = if (received || now() - started > STABLE_MS) 0 else failures + 1
                wait = if (failures == 0) 1_000 else backoff(failures)
            } catch (e: RefusedException) {
                when (e.refusal) {
                    Refusal.SignedOut -> {
                        val renewed = try {
                            !refreshed && refreshSignIn()
                        } catch (_: IOException) {
                            null // Identity cannot be reached. That is an outage, not a sign-out.
                        }
                        if (renewed == false) return finish(ReceiverState.SignedOut)
                        if (renewed == true) {
                            refreshed = true
                            continue
                        }
                        wait = backoff(++failures)
                    }
                    Refusal.DeviceRemoved -> return finish(ReceiverState.DeviceRemoved)
                    Refusal.TooManyDevices -> return finish(ReceiverState.TooManyDevices)
                    Refusal.NotAllowed -> {
                        release()
                        onState(ReceiverState.NotAllowed)
                        rest(MAX_WAIT_MS)
                        continue
                    }
                    else -> wait = backoff(++failures)
                }
            } catch (_: IOException) {
                failures = if (now() - started > STABLE_MS) 1 else failures + 1
                wait = backoff(failures)
            } finally {
                release()
            }
            if (isStopped()) break
            onState(ReceiverState.Waiting)
            rest(wait)
        }
        onState(ReceiverState.Off)
    }

    /** Alerts that arrived in the server's inbox while this phone was away. Never announced
     *  from here: the stream delivers what the person chose to be told about. */
    private fun catchUp() {
        val first = inbox.cursor() == null
        var after = inbox.cursor() ?: 0
        while (!isStopped()) {
            val page = try {
                server.inbox(after)
            } catch (e: RefusedException) {
                // Receiving is possible without permission to read the whole inbox.
                if (e.refusal == Refusal.NotAllowed) return
                throw e
            }
            inbox.keepPage(page.alerts, page.next, asRead = first)
            if (page.alerts.isEmpty() || page.next <= after) return
            after = page.next
        }
    }

    fun stop() {
        val open = lock.withLock {
            stopped = true
            wake.signalAll()
            feed
        }
        open?.close()
    }

    /** Try again now, for example because the network came back. A working connection stays. */
    fun nudge() = lock.withLock {
        nudged = true
        wake.signalAll()
    }

    /** Start over on a new connection, because the phone moved to another network. */
    fun reconnect() {
        nudge()
        lock.withLock { feed }?.close()
    }

    /** For a regular check: a connection that has been silent too long is dead. */
    fun checkAlive() {
        val silent = lock.withLock { feed != null } && now() - lastActivity > SILENT_MS
        if (silent) reconnect() else nudge()
    }

    private fun finish(state: ReceiverState) = onState(state)
    private fun isStopped() = lock.withLock { stopped }

    private fun hold(open: AlertFeed): Boolean {
        val keep = lock.withLock {
            if (!stopped) feed = open
            nudged = false
            !stopped
        }
        if (!keep) open.close()
        return keep
    }

    private fun release() = lock.withLock { feed.also { feed = null } }?.close() ?: Unit

    private fun rest(millis: Long) {
        pause?.let { return it(millis) }
        lock.withLock {
            var left = TimeUnit.MILLISECONDS.toNanos(millis)
            while (!stopped && !nudged && left > 0) left = wake.awaitNanos(left)
            nudged = false
        }
    }

    companion object {
        const val MAX_WAIT_MS = 300_000L
        private const val STABLE_MS = 10_000L
        private const val SILENT_MS = 70_000L

        /** 2, 4, 8 seconds and so on up to five minutes, spread out so that all phones do not
         *  return at the same moment after a server restart. */
        fun backoff(failures: Int, random: Random = Random): Long {
            val full = minOf(MAX_WAIT_MS, 2_000L shl (failures - 1).coerceIn(0, 8))
            return full / 2 + random.nextLong(full / 2 + 1)
        }
    }
}
