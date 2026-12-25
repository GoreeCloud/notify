package com.goreecloud.notify

import com.goreecloud.notify.data.StoredAlert
import com.goreecloud.notify.data.happened
import com.goreecloud.notify.net.Alert
import com.goreecloud.notify.net.QuietHours
import com.goreecloud.notify.receive.ReceiverState
import com.goreecloud.notify.widget.AlertFacts
import com.goreecloud.notify.widget.Mood
import com.goreecloud.notify.widget.PATIENCE_MS
import com.goreecloud.notify.widget.Room
import com.goreecloud.notify.widget.Shape
import com.goreecloud.notify.widget.fromNoon
import com.goreecloud.notify.widget.isQuietAt
import com.goreecloud.notify.widget.moodOf
import com.goreecloud.notify.widget.nextChange
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

class WidgetFactsTest {
    private val chicago = ZoneId.of("America/Chicago")
    private val night = QuietHours(LocalTime.of(22, 0), LocalTime.of(7, 0), "America/Chicago")

    private fun mood(state: ReceiverState, awayFor: Long? = null, active: Boolean = true, paused: Boolean = false) =
        moodOf(active, paused, state, awayFor?.let { 1_000_000 - it }, 1_000_000)

    @Test fun aShortGapBetweenTwoConnectionsIsNoNews() {
        assertEquals(Mood.Fine, mood(ReceiverState.Connecting, 5_000))
        assertEquals(Mood.Fine, mood(ReceiverState.Off, 5_000))
        assertEquals(Mood.NotConnected, mood(ReceiverState.Waiting, PATIENCE_MS))
        assertEquals(Mood.NotConnected, mood(ReceiverState.Off, PATIENCE_MS))
        assertEquals("connected again", Mood.Fine, mood(ReceiverState.Connected, PATIENCE_MS))
    }

    @Test fun whatNeedsThePersonComesBeforeEverythingElse() {
        assertEquals(Mood.SignedOut, mood(ReceiverState.SignedOut, paused = true))
        assertEquals("never set up", Mood.SignedOut, mood(ReceiverState.Off, active = false))
        for (state in listOf(ReceiverState.DeviceRemoved, ReceiverState.TooManyDevices, ReceiverState.NotAllowed)) assertEquals(Mood.Stopped, mood(state, PATIENCE_MS))
        assertEquals(Mood.Paused, mood(ReceiverState.Off, PATIENCE_MS, paused = true))
    }

    private fun alert(title: String, level: String, read: Boolean = false) = StoredAlert(
        Alert(UUID.randomUUID(), 1, "servers/test", JSONObject().put("title", title).put("level", level), Instant.EPOCH, UUID.randomUUID(), "Server"), read,
    )

    @Test fun criticalAlertsLeadAndReadOnesDoNotCount() {
        val facts = AlertFacts(Mood.Fine, null, listOf(alert("a", "warning"), alert("b", "info"), alert("c", "critical"), alert("d", "critical", read = true), alert("e", "critical")))
        assertEquals(listOf("c", "e", "a"), facts.needs.map { it.second.title })
        assertEquals(Triple(2, 1, 4), Triple(facts.critical, facts.warnings, facts.unreadCount))
        assertFalse("no alert text in logs", facts.toString().contains("Server") || facts.toString().contains("title"))
    }

    @Test fun quietHoursCrossMidnightAndFollowTheirOwnTimeZone() {
        fun quiet(hours: QuietHours, at: String) = hours.isQuietAt(Instant.parse(at))
        assertFalse(quiet(night, "2026-12-25T03:59:59Z")) // 9:59 PM in Chicago
        assertTrue(quiet(night, "2026-12-25T04:00:00Z"))
        assertTrue(quiet(night, "2026-12-25T12:59:59Z"))
        assertFalse(quiet(night, "2026-12-25T13:00:00Z"))
        val noon = QuietHours(LocalTime.of(12, 0), LocalTime.of(13, 0), "UTC")
        assertTrue(quiet(noon, "2026-12-25T12:30:00Z"))
        assertFalse(quiet(noon, "2026-12-25T13:00:00Z"))
    }

    @Test fun theNextChangeIsAlwaysAhead() {
        fun next(at: String) = night.nextChange(Instant.parse(at)).toString()
        assertEquals("2026-12-25T04:00:00Z", next("2026-12-25T03:00:00Z"))
        assertEquals("2026-12-25T13:00:00Z", next("2026-12-25T04:00:00Z"))
        assertEquals("2026-12-26T04:00:00Z", next("2026-12-25T13:00:00Z"))
        // The clocks go forward in the night of March 14, 2027, so 7 AM comes an hour sooner.
        assertEquals("2027-03-14T12:00:00Z", next("2027-03-14T04:00:00Z"))
    }

    @Test fun aNightIsOnePieceOnTheLineFromNoonToNoon() {
        assertEquals(0f, fromNoon(LocalTime.NOON), 0f)
        assertEquals(.5f, fromNoon(LocalTime.MIDNIGHT), 0f)
        assertTrue(fromNoon(night.start) < fromNoon(night.end))
    }

    @Test fun theShapeFollowsTheRoom() {
        assertEquals(Shape.Wide, Room(342, 164).shape)
        assertEquals(Shape.Slim, Room(342, 76).shape)
        assertEquals(Shape.Small, Room(164, 164).shape)
        assertEquals(Shape.Small, Room(164, 90).shape)
        assertEquals("words and picture need more", Shape.Small, Room(260, 164).shape)
        assertEquals(Shape.Tall, Room(342, 332).shape)
        assertTrue("four of five columns", Room(265, 151).between)
        assertFalse(Room(164, 164).between || Room(342, 164).between || Room(265, 76).between)
    }

    @Test fun whenItHappenedIsReadOnlyWhenItIsCertain() {
        val moment = Instant.parse("2026-12-24T19:53:00Z")
        assertEquals(moment, happened("2026-12-24 19:53 UTC", chicago))
        assertEquals(moment, happened("2026-12-24 13:53 CST", chicago))
        assertEquals(moment, happened("2026-12-24T13:53:00-06:00", chicago))
        assertNull("China's CST", happened("2026-12-24 13:53 CST", ZoneId.of("Europe/Berlin")))
        for (text in listOf("yesterday", "2026-13-40 19:53 UTC", "2026-12-24", "")) assertNull(text, happened(text, chicago))
    }
}
