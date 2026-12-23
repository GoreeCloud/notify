package com.goreecloud.notify

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.goreecloud.notify.data.AlertStore
import com.goreecloud.notify.data.Session
import com.goreecloud.notify.net.Alert
import com.goreecloud.notify.net.ServerAddress
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class StorageTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = AlertStore(context, null)
    private val session = Session(context, true, "session-test")

    @After fun clean() {
        store.close()
        session.end()
    }

    private fun alert(sequence: Long) = Alert(
        UUID.randomUUID(), sequence, "alerts/door", JSONObject().put("title", "Tür ☂ '; DROP TABLE alert"),
        Instant.ofEpochMilli(1_766_000_000_123), UUID.randomUUID(), null,
    )

    @Test fun keepsAnAlertOnceAndRemembersThatItWasAnnounced() {
        val alert = alert(5)
        assertTrue(store.keep(alert))
        assertTrue("still not announced", store.keep(alert))
        store.markAnnounced(alert.id)
        assertFalse(store.keep(alert))
        val stored = store.newest().single()
        assertFalse(stored.read)
        assertEquals(alert.payload.toString(), stored.alert.payload.toString())
        assertEquals(listOf(alert.id, 5L, "alerts/door", alert.created, alert.publisherId, null),
            stored.alert.run { listOf(id, sequence, topic, created, publisherId, publisherName) })
    }

    @Test fun aPageAndItsPositionBelongTogether() {
        assertNull(store.cursor())
        val known = alert(2)
        store.keep(known)
        store.keepPage(listOf(alert(1), known), 2, asRead = true)
        assertEquals(2L, store.cursor())
        assertEquals("an alert that is already here keeps its state", listOf(false, true), store.newest().map { it.read })
        store.markAllRead()
        assertTrue(store.newest().all { it.read })
        store.erase()
        assertNull(store.cursor())
        assertTrue(store.newest().isEmpty())
    }

    @Test fun keepsOnlyTheNewest() {
        store.keepPage((1L..AlertStore.KEEP + 20).map(::alert), AlertStore.KEEP + 20L, asRead = false)
        assertEquals(AlertStore.KEEP, store.newest(100_000).size)
        assertEquals(AlertStore.KEEP + 20L, store.newest(1).single().alert.sequence)
    }

    @Test fun theTokenIsNeverStoredReadable() {
        session.begin(ServerAddress.parse("https://notify.example.org", false)!!, "Phone", "very-secret-token")
        assertEquals("very-secret-token", session.token)
        val raw = context.getSharedPreferences("session-test", Context.MODE_PRIVATE).all.values.joinToString()
        assertFalse(raw.contains("very-secret-token"))
        val first = session.device
        session.begin(session.server!!, "Phone", "other")
        assertNotEquals("a new start is a new device", first, session.device)
        session.end()
        assertNull(session.token)
        assertFalse(session.active)
    }
}
