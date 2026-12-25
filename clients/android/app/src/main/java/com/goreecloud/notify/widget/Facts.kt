package com.goreecloud.notify.widget

import com.goreecloud.notify.data.AlertLevel
import com.goreecloud.notify.data.AlertText
import com.goreecloud.notify.data.StoredAlert
import com.goreecloud.notify.net.QuietHours
import com.goreecloud.notify.receive.ReceiverState
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** What a widget has to say about this phone before it says anything about alerts. */
enum class Mood { SignedOut, Stopped, Paused, NotConnected, Fine }

/**
 * The server ends a connection every few minutes and the app comes straight back, so a widget
 * speaks of a lost connection only after this long.
 */
const val PATIENCE_MS = 120_000L

fun moodOf(active: Boolean, paused: Boolean, state: ReceiverState, awaySince: Long?, now: Long): Mood = when {
    !active || state == ReceiverState.SignedOut -> Mood.SignedOut
    state.needsPerson || state == ReceiverState.NotAllowed -> Mood.Stopped
    paused -> Mood.Paused
    state != ReceiverState.Connected && awaySince != null && now - awaySince >= PATIENCE_MS -> Mood.NotConnected
    else -> Mood.Fine
}

/** Everything the two alert widgets show, read once. */
data class AlertFacts(val mood: Mood, val awaySince: Long?, val alerts: List<StoredAlert>) {
    private val unread = alerts.filter { !it.read }.map { it to AlertText.of(it.alert) }

    /** Unread and worth acting on, the most serious first, then the newest. */
    val needs: List<Pair<StoredAlert, AlertText>> =
        unread.filter { it.second.level == AlertLevel.Critical } + unread.filter { it.second.level == AlertLevel.Warning }
    val critical = needs.count { it.second.level == AlertLevel.Critical }
    val warnings = needs.size - critical
    val unreadCount = unread.size

    override fun toString() = "AlertFacts(content redacted)"
}

/** The server's answer about quiet hours, as this phone last heard it. */
data class QuietFacts(
    val mood: Mood,
    /** False until the server has answered once. */
    val known: Boolean = true,
    /** Null while quiet hours are off. */
    val hours: QuietHours? = null,
    /** The times to turn on again. The server forgets them when quiet hours go off. */
    val last: QuietHours? = null,
    val reachable: Boolean = true,
    /** What the person just chose, while the server has not answered yet. */
    val wanted: Boolean? = null,
) {
    val on get() = wanted ?: (hours != null)
}

/** The times to use when quiet hours are turned on for the first time, the same as in Settings. */
fun usualHours(zone: String) = QuietHours(LocalTime.of(22, 0), LocalTime.of(7, 0), zone)

/** The server checks the names, but a phone can be older than a time zone. */
fun zoneOf(name: String): ZoneId = try {
    ZoneId.of(name)
} catch (_: DateTimeException) {
    ZoneId.systemDefault()
}

fun QuietHours.isQuietAt(moment: Instant): Boolean {
    val time = moment.atZone(zoneOf(timeZone)).toLocalTime()
    return if (start < end) time >= start && time < end else time >= start || time < end
}

/** When it next becomes quiet, or stops being so. */
fun QuietHours.nextChange(moment: Instant): Instant {
    val here = moment.atZone(zoneOf(timeZone))
    fun next(time: LocalTime): ZonedDateTime = here.toLocalDate().atTime(time).atZone(here.zone).let {
        if (it.toInstant() > moment) it else here.toLocalDate().plusDays(1).atTime(time).atZone(here.zone)
    }
    return minOf(next(start).toInstant(), next(end).toInstant())
}

/** Where a time of day stands on a line from noon to noon, from 0 to 1. A night is then in one piece. */
fun fromNoon(time: LocalTime): Float = ((time.toSecondOfDay() + 43_200) % 86_400) / 86_400f

/** How much room the phone gives a widget, in dp. */
data class Room(val width: Int, val height: Int) {
    /** Four of five columns, for example: too narrow for words beside the picture, but more than half a screen. */
    val between: Boolean get() = width in 240..289 && height in 130..259

    /** The words stand beside the picture only where both fit. */
    val shape: Shape
        get() = when {
            height < 110 && width >= 230 -> Shape.Slim
            width < 290 -> Shape.Small
            height < 260 -> Shape.Wide
            else -> Shape.Tall
        }
}

enum class Shape { Small, Slim, Wide, Tall }

/** The alerts to list: the newest first, with the day that the heading names. */
fun heading(alerts: List<StoredAlert>, zone: ZoneId): LocalDate? = alerts.firstOrNull()?.alert?.created?.atZone(zone)?.toLocalDate()
