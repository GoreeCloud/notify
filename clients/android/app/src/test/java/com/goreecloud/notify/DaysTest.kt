package com.goreecloud.notify

import com.goreecloud.notify.data.StoredAlert
import com.goreecloud.notify.data.byDay
import com.goreecloud.notify.net.Alert
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

class DaysTest {
    private fun at(vararg times: String) = times.map {
        StoredAlert(Alert(UUID.randomUUID(), 1, "servers/test", JSONObject(), Instant.parse(it), UUID.randomUUID(), "Server"), false)
    }
    private fun days(alerts: List<StoredAlert>, zone: String) = byDay(alerts, ZoneId.of(zone)).map { it.date.toString() to it.alerts.size }

    @Test fun aDayFollowsThePersonsOwnClock() {
        val alerts = at("2026-12-25T07:30:00Z", "2026-12-25T05:30:00Z", "2026-12-24T12:00:00Z")
        assertEquals(listOf("2026-12-25" to 1, "2026-12-24" to 2), days(alerts, "America/Chicago"))
        assertEquals(listOf("2026-12-25" to 2, "2026-12-24" to 1), days(alerts, "UTC"))
    }

    @Test fun theOrderStaysAsTheServerGaveIt() {
        val alerts = at("2026-12-24T12:00:00Z", "2026-12-24T18:00:00Z", "2026-12-23T12:00:00Z")
        assertEquals(alerts, byDay(alerts, ZoneId.of("UTC")).flatMap { it.alerts })
        assertTrue(byDay(emptyList(), ZoneId.of("UTC")).isEmpty())
    }

    @Test fun theDayTheClocksChangeIsOneDay() {
        assertEquals(listOf("2026-11-01" to 3), days(at("2026-11-02T05:59:00Z", "2026-11-01T07:30:00Z", "2026-11-01T05:01:00Z"), "America/Chicago"))
    }
}
