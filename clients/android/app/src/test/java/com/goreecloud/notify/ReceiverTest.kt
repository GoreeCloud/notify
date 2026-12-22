package com.goreecloud.notify

import com.goreecloud.notify.data.AlertLevel
import com.goreecloud.notify.data.AlertText
import com.goreecloud.notify.data.readableTopic
import com.goreecloud.notify.net.Alert
import com.goreecloud.notify.net.AlertFeed
import com.goreecloud.notify.net.AlertServer
import com.goreecloud.notify.net.InboxPage
import com.goreecloud.notify.net.IncomingAlert
import com.goreecloud.notify.net.Refusal
import com.goreecloud.notify.net.RefusedException
import com.goreecloud.notify.receive.AlertInbox
import com.goreecloud.notify.receive.Receiver
import com.goreecloud.notify.receive.ReceiverState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ReceiverTest {
    private val log = mutableListOf<String>()
    private val names = mutableMapOf<UUID, String>()
    private fun alert(name: String, sequence: Long = 1) =
        Alert(UUID.randomUUID().also { names[it] = name }, sequence, "alerts/door", JSONObject(), Instant.EPOCH, UUID.randomUUID(), "Door")

    private inner class Inbox : AlertInbox {
        val announced = mutableSetOf<UUID>()
        val kept = mutableListOf<String>()
        var position: Long? = null
        var full = 0
        override fun cursor() = position
        override fun keepPage(alerts: List<Alert>, next: Long, asRead: Boolean) {
            alerts.forEach { kept += names.getValue(it.id) + if (asRead) " read" else "" }
            position = next
        }
        override fun keep(alert: Alert): Boolean {
            if (full-- > 0) throw IOException("full")
            log += "keep ${names[alert.id]}"
            return alert.id !in announced
        }
        override fun markAnnounced(id: UUID) { announced += id }
    }

    /** Each connection plays one script: alerts, then an ending. */
    private inner class Server(vararg scripts: List<Any>) : AlertServer {
        val left = ArrayDeque(scripts.toList())
        var registrations = 0
        var registerFails: Refusal? = null
        var pages = ArrayDeque<Any>()
        lateinit var receiver: Receiver
        override fun register(device: UUID, name: String) {
            registerFails?.let { throw RefusedException(it) }
            registrations++
        }
        override fun inbox(after: Long): InboxPage = when (val next = pages.removeFirstOrNull()) {
            is InboxPage -> next
            is IOException -> throw next
            else -> InboxPage(emptyList(), after)
        }
        override fun open(device: UUID, onActivity: () -> Unit): AlertFeed {
            val script = ArrayDeque(left.removeFirstOrNull() ?: listOf("stop"))
            (script.firstOrNull() as? RefusedException)?.let { throw it }
            log += "open"
            return object : AlertFeed {
                override fun next(): IncomingAlert? = when (val step = script.removeFirstOrNull()) {
                    is IncomingAlert -> step
                    is IOException -> throw step
                    "stop" -> { receiver.stop(); null }
                    else -> null
                }
                override fun close() { if (log.last() != "close") log += "close" }
            }
        }
        override fun confirm(device: UUID, alert: UUID, generation: Long): Boolean {
            log += "confirm ${names[alert]} $generation"
            return true
        }
    }

    private val inbox = Inbox()
    private val states = mutableListOf<ReceiverState>()
    private val waits = mutableListOf<Long>()
    private var registered = false
    private var renewals = 0
    private var identityDown = 0
    private var clock = 0L

    private fun run(server: Server): Server {
        server.receiver = Receiver(
            server, inbox, UUID.randomUUID(), { "Phone" }, { registered }, { registered = true }, { log += "announce ${names[it.id]}" },
            { states += it }, { if (identityDown-- > 0) throw IOException("down"); renewals-- > 0 }, { clock }, { waits += it },
        )
        server.receiver.run()
        return server
    }

    @Test fun keepsThenAnnouncesThenConfirms() {
        val a = alert("a")
        val server = run(Server(listOf(IncomingAlert(a, 4), "stop")))
        assertEquals(listOf("open", "keep a", "announce a", "confirm a 4", "close"), log)
        assertEquals(1, server.registrations)
        assertEquals(listOf(ReceiverState.Connecting, ReceiverState.Connected, ReceiverState.Off), states)
    }

    @Test fun announcesOnceHoweverOftenItArrives() {
        val a = alert("a")
        run(Server(listOf(IncomingAlert(a, 1)), listOf(IncomingAlert(a, 2), "stop")))
        assertEquals(1, log.count { it == "announce a" })
        assertEquals(listOf("confirm a 1", "confirm a 2"), log.filter { it.startsWith("confirm") })
    }

    @Test fun neverConfirmsWhatItCouldNotKeep() {
        val a = alert("a")
        inbox.full = 1
        run(Server(listOf(IncomingAlert(a, 1)), listOf(IncomingAlert(a, 2), "stop")))
        assertEquals(listOf("open", "close", "open", "keep a", "announce a", "confirm a 2", "close"), log)
    }

    @Test fun catchesUpQuietlyFirst() {
        val server = Server(listOf("stop"))
        server.pages += InboxPage(listOf(alert("old1", 1), alert("old2", 2)), 2)
        run(server)
        assertEquals(listOf("old1 read", "old2 read"), inbox.kept)
        assertEquals(2L, inbox.position)
        inbox.kept.clear()
        val later = Server(listOf("stop"))
        later.pages += InboxPage(listOf(alert("missed", 3)), 3)
        run(later)
        assertEquals("later ones stay unread", listOf("missed"), inbox.kept)
        assertFalse(log.any { it.startsWith("announce") })
    }

    @Test fun receivesWithoutPermissionToReadTheInbox() {
        val server = Server(listOf(IncomingAlert(alert("a"), 1), "stop"))
        server.pages += RefusedException(Refusal.NotAllowed)
        run(server)
        assertTrue("announce a" in log)
        assertNull(inbox.position)
    }

    @Test fun stopsWhenThePersonHasToAct() {
        run(Server(listOf(RefusedException(Refusal.DeviceRemoved))))
        assertEquals(ReceiverState.DeviceRemoved, states.last())
        run(Server(listOf(RefusedException(Refusal.SignedOut))))
        assertEquals(ReceiverState.SignedOut, states.last())
        registered = false
        run(Server().apply { registerFails = Refusal.TooManyDevices })
        assertEquals(ReceiverState.TooManyDevices, states.last())
        assertTrue(waits.isEmpty())
    }

    @Test fun renewsSignInOnce() {
        renewals = 5
        run(Server(listOf(RefusedException(Refusal.SignedOut)), listOf("stop")))
        assertEquals(ReceiverState.Off, states.last())
        renewals = 5
        run(Server(listOf(RefusedException(Refusal.SignedOut)), listOf(RefusedException(Refusal.SignedOut)), listOf("stop")))
        assertEquals("a renewed sign-in that is refused again is over", ReceiverState.SignedOut, states.last())
    }

    @Test fun anIdentityOutageIsNotASignOut() {
        identityDown = 2
        renewals = 1
        val ended = listOf<Any>(RefusedException(Refusal.SignedOut))
        run(Server(ended, ended, ended, listOf("stop")))
        assertEquals(ReceiverState.Off, states.last())
        assertEquals("waited twice", 2, waits.size)
    }

    @Test fun waitsLongerAfterEachFailure() {
        val down = listOf<Any>(RefusedException(Refusal.Unavailable))
        run(Server(down, down, down, down, down, down, down, down, down, down, listOf("stop")))
        assertEquals(10, waits.size)
        waits.forEachIndexed { i, wait ->
            val full = minOf(Receiver.MAX_WAIT_MS, 2_000L shl minOf(i, 8))
            assertTrue("$i $wait", wait in full / 2..full)
        }
        assertEquals(1, log.count { it == "open" })
    }

    @Test fun aStreamThatEndsAtOnceIsNotRetriedInALoop() {
        run(Server(emptyList(), emptyList(), emptyList(), listOf("stop")))
        assertTrue(waits.toString(), waits[0] in 1_000..2_000 && waits[1] in 2_000..4_000 && waits[2] in 4_000..8_000)
    }

    @Test fun aNudgeEndsTheWaitAndStopEndsEverything() {
        val opened = CountDownLatch(2)
        val server = object : AlertServer {
            override fun register(device: UUID, name: String) = Unit
            override fun inbox(after: Long) = InboxPage(emptyList(), after)
            override fun open(device: UUID, onActivity: () -> Unit): AlertFeed { opened.countDown(); throw RefusedException(Refusal.Unavailable) }
            override fun confirm(device: UUID, alert: UUID, generation: Long) = true
        }
        val receiver = Receiver(server, inbox, UUID.randomUUID(), { "" }, { true }, {}, {}, {}, { false }, { clock })
        val running = thread { receiver.run() }
        while (opened.count == 2L) Thread.sleep(10)
        receiver.nudge()
        assertTrue("retried at once", opened.await(900, TimeUnit.MILLISECONDS))
        receiver.stop()
        running.join(2_000)
        assertFalse(running.isAlive)
    }

    @Test fun aSilentConnectionIsReplaced() {
        val closed = CountDownLatch(1)
        val opened = CountDownLatch(1)
        val server = object : AlertServer {
            override fun register(device: UUID, name: String) = Unit
            override fun inbox(after: Long) = InboxPage(emptyList(), after)
            override fun open(device: UUID, onActivity: () -> Unit) = object : AlertFeed {
                override fun next(): IncomingAlert? { opened.countDown(); closed.await(); throw IOException("closed") }
                override fun close() = closed.countDown()
            }
            override fun confirm(device: UUID, alert: UUID, generation: Long) = true
        }
        val receiver = Receiver(server, inbox, UUID.randomUUID(), { "" }, { true }, {}, {}, {}, { false }, { clock })
        val running = thread { receiver.run() }
        opened.await()
        receiver.checkAlive()
        assertEquals("a live connection stays", 1, closed.count)
        clock += 71_000
        receiver.checkAlive()
        assertTrue(closed.await(1, TimeUnit.SECONDS))
        receiver.stop()
        running.join(2_000)
        assertFalse(running.isAlive)
    }

    @Test fun showsWhatPublishersSend() {
        val full = AlertText.of(JSONObject("""{"title":" Door\nopen ","body":"Since 10:00","level":"CRITICAL","camera":2,"empty":null}"""))
        assertEquals(listOf("Door open", "Since 10:00", AlertLevel.Critical, listOf("camera" to "2")), listOf(full.title, full.body, full.level, full.details))
        val other = AlertText.of(JSONObject("""{"title":5,"message":"Hi","level":"loud"}"""))
        assertEquals(listOf(null, "Hi", AlertLevel.Info), listOf(other.title, other.body, other.level))
        assertFalse(full.toString().contains("Door"))
        assertEquals("Alerts, front door", readableTopic("alerts/front-door"))
    }
}
