package com.goreecloud.notify.widget

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import com.goreecloud.notify.MainActivity
import com.goreecloud.notify.R
import com.goreecloud.notify.data.AlertLevel
import com.goreecloud.notify.data.AlertText
import com.goreecloud.notify.data.StoredAlert
import com.goreecloud.notify.data.readableTopic
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date

/** The mark on the phone's alert, on the large picture and by itself. */
private enum class Mark(@param:DrawableRes val onPhone: Int, @param:DrawableRes val alone: Int) {
    Critical(R.drawable.widget_mark_critical, R.drawable.widget_dot_critical),
    Warning(R.drawable.widget_mark_warning, R.drawable.widget_dot_warning),
    News(R.drawable.widget_mark_info, R.drawable.widget_dot_info),
    Fine(R.drawable.widget_mark_ok, R.drawable.widget_dot_ok),
    Off(R.drawable.widget_mark_off, R.drawable.widget_dot_off),
    SignIn(R.drawable.widget_mark_key, R.drawable.widget_dot_key),
    Wait(R.drawable.widget_mark_wait, R.drawable.widget_dot_wait),
}

private enum class Ground(@param:DrawableRes val shape: Int, @param:ColorRes val ink: Int) {
    Critical(R.drawable.widget_ground_critical, R.color.widget_critical_ink),
    Warning(R.drawable.widget_ground_warning, R.color.widget_warning_ink),
    News(R.drawable.widget_ground_news, R.color.widget_quiet_ink),
    Quiet(R.drawable.widget_ground_quiet, R.color.widget_quiet_ink),
    Offline(R.drawable.widget_ground_offline, R.color.widget_offline_ink),
    SignedOut(R.drawable.widget_ground_signed_out, R.color.widget_signed_out_ink),
}

/** A picture with a few words. [text] has room for more than [short], which must fit one line. */
private class Face(val mark: Mark, val ground: Ground, val title: String, val text: String, val short: String = text, val action: String? = null, val slim: String = short)

/**
 * Draws the three widgets. The home screen shows them, so this makes instructions for it (RemoteViews)
 * instead of views. Colors, sizes and words follow the approved drawing.
 */
class Faces(private val context: Context) {
    private val resources = context.resources

    /** From here on the words need the room of the pictures. */
    private val largeText get() = resources.configuration.fontScale > 1.3f

    /**
     * Follows the phone's text size up to a limit in dp. A widget cannot grow with its words, and Android
     * before version 14 doubles headings that are large already.
     */
    private fun size(views: RemoteViews, id: Int, sp: Float, most: Float) =
        views.setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_DIP, minOf(sp * resources.configuration.fontScale, most))

    fun atAGlance(facts: AlertFacts, room: Room, details: Boolean): RemoteViews {
        val away = if (facts.mood == Mood.NotConnected && facts.awaySince != null) context.getString(R.string.widget_not_connected_since, clock(facts.awaySince)) else null
        val face = stopped(facts.mood) ?: when {
            facts.needs.isNotEmpty() -> needs(facts, details, away)
            facts.mood == Mood.Paused -> paused()
            away != null -> {
                val since = clock(facts.awaySince!!)
                Face(
                    Mark.Off, Ground.Offline, context.getString(R.string.widget_not_connected),
                    context.getString(R.string.widget_since_retry, since), context.getString(R.string.widget_since, since),
                )
            }
            facts.unreadCount > 0 -> Face(Mark.News, Ground.News, count(R.plurals.widget_unread, facts.unreadCount), context.getString(R.string.widget_nothing_urgent))
            else -> Face(Mark.Fine, Ground.Quiet, context.getString(R.string.widget_quiet), context.getString(R.string.widget_quiet_help))
        }
        return draw(face, room.shape.let { if (it == Shape.Tall) Shape.Wide else it }, room.between)
    }

    private fun needs(facts: AlertFacts, details: Boolean, away: String?): Face {
        val critical = facts.critical > 0
        val names = facts.needs.map { (stored, text) -> title(stored, text) }
        val both = facts.critical > 0 && facts.warnings > 0
        val text = when {
            details -> names.take(if (away == null) 3 else 2).joinToString("\n")
            both -> count(R.plurals.widget_critical_count, facts.critical) + "\n" + count(R.plurals.widget_warning_count, facts.warnings)
            critical -> count(R.plurals.widget_critical_count, facts.critical)
            else -> count(R.plurals.widget_warning_count, facts.warnings)
        }
        val short = when {
            details -> names.first()
            both -> context.getString(R.string.widget_two, count(R.plurals.widget_critical_short, facts.critical), count(R.plurals.widget_warning_count, facts.warnings))
            else -> text
        }
        val slim = if (details && names.size > 1) resources.getQuantityString(R.plurals.widget_and_more, names.size - 1, names.first(), names.size - 1) else short
        return Face(
            if (critical) Mark.Critical else Mark.Warning, if (critical) Ground.Critical else Ground.Warning,
            count(R.plurals.widget_need_you, facts.needs.size), listOfNotNull(text, away).joinToString("\n"), away ?: short, slim = away ?: slim,
        )
    }

    /** The states in which nothing arrives until the person acts. */
    private fun stopped(mood: Mood): Face? = when (mood) {
        Mood.SignedOut -> Face(
            Mark.SignIn, Ground.SignedOut, context.getString(R.string.signed_out), context.getString(R.string.widget_cant_reach_you),
            context.getString(R.string.widget_no_new), context.getString(R.string.widget_sign_in), context.getString(R.string.widget_cant_reach_you),
        )
        Mood.Stopped -> Face(
            Mark.Off, Ground.SignedOut, context.getString(R.string.widget_stopped), context.getString(R.string.widget_cant_reach_you),
            context.getString(R.string.widget_no_new), context.getString(R.string.widget_open), context.getString(R.string.widget_cant_reach_you),
        )
        else -> null
    }

    private fun paused() = Face(Mark.Off, Ground.Offline, context.getString(R.string.receiver_off), context.getString(R.string.widget_paused_help))

    private fun draw(face: Face, shape: Shape, between: Boolean = false): RemoteViews {
        val large = largeText && shape != Shape.Slim
        val views = RemoteViews(
            context.packageName,
            when {
                large -> R.layout.widget_face_large
                shape == Shape.Slim -> R.layout.widget_face_slim
                between -> R.layout.widget_face_medium
                shape == Shape.Small -> R.layout.widget_face_small
                shape == Shape.Tall -> R.layout.widget_face_tall
                else -> R.layout.widget_face_wide
            },
        )
        views.setTextViewText(R.id.title, face.title)
        views.setTextViewText(R.id.text, when (shape) { Shape.Small -> face.short; Shape.Slim -> face.slim; else -> face.text })
        if (shape == Shape.Slim) {
            views.setImageViewResource(R.id.dot, face.mark.alone)
        } else {
            val ink = context.getColor(face.ground.ink)
            views.setInt(android.R.id.background, "setBackgroundResource", face.ground.shape)
            views.setTextColor(R.id.title, ink)
            views.setTextColor(R.id.text, ink)
            if (!large) views.setImageViewResource(R.id.mark, face.mark.onPhone)
        }
        if (large) {
            size(views, R.id.title, 24f, if (shape == Shape.Small) 24f else 38f)
            size(views, R.id.text, 15f, if (shape == Shape.Small) 19f else 26f)
            // The button says what to do, and both do not fit.
            if (face.action != null && shape == Shape.Wide) views.setViewVisibility(R.id.text, View.GONE)
            size(views, R.id.action, 16f, 22f)
        } else if (largeText) slimWords(views)
        // One line, in half the width.
        else if (shape == Shape.Small) size(views, R.id.text, 14f, 15.5f)
        if (face.action != null && (shape == Shape.Wide || shape == Shape.Tall)) {
            views.setViewVisibility(R.id.action, View.VISIBLE)
            views.setTextViewText(R.id.action, face.action)
            views.setOnClickPendingIntent(R.id.action, MainActivity.opening(context, null))
        }
        views.setOnClickPendingIntent(android.R.id.background, MainActivity.opening(context, null))
        return views
    }

    fun latest(facts: AlertFacts, room: Room, details: Boolean, zone: ZoneId = ZoneId.systemDefault(), today: LocalDate = LocalDate.now(zone)): RemoteViews {
        // The list needs less width than a picture beside words.
        val shape = when {
            room.width < 230 -> Shape.Small
            room.height < 260 -> Shape.Wide
            else -> Shape.Tall
        }
        val day = heading(facts.alerts, zone)
        stopped(facts.mood)?.let { return draw(it, faceShape(room, shape), room.between) }
        if (day == null) return draw(
            when (facts.mood) {
                Mood.Paused -> paused()
                else -> Face(Mark.Fine, Ground.Quiet, context.getString(R.string.widget_quiet), context.getString(R.string.widget_empty_help), context.getString(R.string.widget_no_new))
            },
            faceShape(room, shape), room.between,
        )
        if (shape == Shape.Small) return newest(facts, details)
        val large = largeText
        // Without a column for the time, a title keeps most of the width. The time then stands under it.
        val narrow = !large && room.width < 300
        val views = RemoteViews(context.packageName, if (large) R.layout.widget_latest_large else if (narrow) R.layout.widget_latest_narrow else R.layout.widget_latest)
        views.setTextViewText(R.id.day, dayName(day, today))
        if (!large) {
            val note = when {
                facts.mood == Mood.Paused -> context.getString(R.string.receiver_off)
                facts.mood == Mood.NotConnected -> context.getString(R.string.widget_not_connected)
                facts.unreadCount > 0 -> count(R.plurals.widget_unread, facts.unreadCount)
                else -> ""
            }
            views.setTextViewText(R.id.note, note)
            views.setViewVisibility(R.id.note_icon, if (facts.mood == Mood.Fine) View.GONE else View.VISIBLE)
        }
        val scale = resources.configuration.fontScale
        // How far apart two alerts stand: as in the drawing, 56 dp in the low widget and 70 in the tall one.
        val text = if (large) 83 else (41 * scale).toInt() + 5
        val above = if (large) 54 else 50
        val usual = if (large) 97 else if (shape == Shape.Wide) 56 else 70
        // Home screens differ by a few dp. The low widget moves its alerts together before it leaves one out.
        val least = if (shape == Shape.Wide && !large) text + 4 else usual
        if (large) size(views, R.id.day, 18f, 30f)
        val fit = ((room.height - above - text) / least + 1).coerceIn(1, 7)
        val step = if (fit > 1) minOf(usual, (room.height - above - text) / (fit - 1)) else usual
        val alone = minOf(fit, facts.alerts.size) == 1 && room.height >= above + (87 * scale).toInt()
        views.removeAllViews(R.id.rows)
        facts.alerts.take(fit).forEachIndexed { place, stored ->
            views.addView(R.id.rows, row(stored, details, large, if (place == fit - 1) 0 else step - text, day, zone, alone && !large, narrow))
        }
        views.setOnClickPendingIntent(android.R.id.background, MainActivity.opening(context, null))
        return views
    }

    private fun faceShape(room: Room, shape: Shape) = if (room.width < 290) Shape.Small else shape

    private fun row(stored: StoredAlert, details: Boolean, large: Boolean, below: Int, day: LocalDate, zone: ZoneId, alone: Boolean, narrow: Boolean): RemoteViews {
        val views = RemoteViews(context.packageName, if (large) R.layout.widget_latest_row_large else if (narrow) R.layout.widget_latest_row_narrow else R.layout.widget_latest_row)
        val text = AlertText.of(stored.alert)
        val source = stored.alert.publisherName ?: context.getString(R.string.unnamed_source)
        node(views, text.level, stored.read)
        val title = if (details) title(stored, text) else kind(text.level)
        views.setTextViewText(R.id.title, if (stored.read) title else bold(title))
        views.setTextColor(R.id.title, color(text.level))
        val density = resources.displayMetrics.density
        views.setViewPadding(R.id.row, ((if (large) 16 else if (narrow) 18 else 14) * density).toInt(), 0, (14 * density).toInt(), (below * density).toInt())
        val created = stored.alert.created
        // The heading names one day. An alert of another day says which.
        val time = if (created.atZone(zone).toLocalDate() == day) clock(created.toEpochMilli())
        else DateUtils.formatDateTime(context, created.toEpochMilli(), DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NO_YEAR or DateUtils.FORMAT_ABBREV_ALL)
        if (!narrow) views.setTextViewText(R.id.time, time)
        if (large) {
            size(views, R.id.title, 14f, 24f)
            size(views, R.id.time, 13f, 21f)
        } else {
            // Its column keeps its width, because the line of the day stands beside it.
            if (!narrow) size(views, R.id.time, 13f, 13.5f)
            views.setTextViewTextSize(R.id.title, TypedValue.COMPLEX_UNIT_SP, if (text.level == AlertLevel.Info) 15f else 16f)
            val words = if (details) text.body?.replace('\n', ' ') ?: source else source
            views.setTextViewText(R.id.text, if (narrow) context.getString(R.string.source_and_time, time, words) else words)
        }
        if (alone) {
            // Nobody else needs the room.
            views.setInt(R.id.title, "setMaxLines", 2)
            views.setInt(R.id.text, "setMaxLines", 2)
        }
        views.setOnClickPendingIntent(R.id.row, MainActivity.opening(context, stored.alert.id.toString()))
        return views
    }

    /** The small size has room for one alert. */
    private fun newest(facts: AlertFacts, details: Boolean): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_latest_small)
        val stored = facts.alerts.first()
        val text = AlertText.of(stored.alert)
        node(views, text.level, stored.read)
        views.setTextViewText(R.id.time, clock(stored.alert.created.toEpochMilli()))
        val title = if (details) title(stored, text) else kind(text.level)
        views.setTextViewText(R.id.title, title)
        views.setTextColor(R.id.title, color(text.level))
        val more = facts.unreadCount - if (stored.read) 0 else 1
        val note = when {
            facts.mood == Mood.NotConnected -> context.getString(R.string.widget_not_connected)
            facts.mood == Mood.Paused -> context.getString(R.string.receiver_off)
            details && more > 0 -> count(R.plurals.widget_more_unread, more)
            else -> stored.alert.publisherName ?: context.getString(R.string.unnamed_source)
        }
        views.setTextViewText(R.id.note, note)
        if (largeText) {
            views.setViewVisibility(R.id.note, View.GONE)
            size(views, R.id.title, 18f, 22f)
            size(views, R.id.time, 14f, 19f)
        } else {
            size(views, R.id.title, 18f, 19.5f)
            size(views, R.id.note, 14f, 15.5f)
        }
        views.setOnClickPendingIntent(android.R.id.background, MainActivity.opening(context, stored.alert.id.toString()))
        return views
    }

    private fun node(views: RemoteViews, level: AlertLevel, read: Boolean) {
        views.setImageViewResource(
            R.id.node,
            when (level) {
                AlertLevel.Critical -> if (read) R.drawable.widget_node_critical_read else R.drawable.widget_node_critical
                AlertLevel.Warning -> if (read) R.drawable.widget_node_warning_read else R.drawable.widget_node_warning
                AlertLevel.Info -> if (read) R.drawable.widget_node_info_read else R.drawable.widget_node_info
            },
        )
        val name = when (level) {
            AlertLevel.Critical -> context.getString(R.string.level_critical)
            AlertLevel.Warning -> context.getString(R.string.level_warning)
            AlertLevel.Info -> null
        }
        views.setContentDescription(R.id.node, if (read) name else name?.let { context.getString(R.string.level_unread, it) } ?: context.getString(R.string.unread))
    }

    fun quietHours(facts: QuietFacts, room: Room, now: Instant = Instant.now(), zone: String = ZoneId.systemDefault().id): RemoteViews {
        val shape = room.shape.let {
            when {
                it == Shape.Slim -> it
                it == Shape.Tall || (!largeText && (it == Shape.Wide || room.between)) -> Shape.Wide
                else -> Shape.Small
            }
        }
        stopped(facts.mood)?.let { return signInFirst(it, if (room.between) Shape.Small else shape, room.between) }
        if (!facts.known) return if (facts.reachable) RemoteViews(context.packageName, R.layout.widget_wait).also {
            it.setOnClickPendingIntent(android.R.id.background, MainActivity.opening(context, null))
        } else draw(Face(Mark.Off, Ground.Offline, context.getString(R.string.widget_not_connected), context.getString(R.string.widget_quiet_unreachable), context.getString(R.string.widget_quiet_unreachable_short)), if (room.between) Shape.Small else shape, room.between)

        val night = facts.on
        val hours = facts.hours ?: facts.last ?: usualHours(zone)
        val quiet = facts.wanted == null && facts.hours?.isQuietAt(now) == true
        val from = hour(hours.start)
        val until = hour(hours.end)
        val views = RemoteViews(
            context.packageName,
            when {
                shape == Shape.Slim -> R.layout.widget_quiet_slim
                shape == Shape.Small && largeText -> R.layout.widget_quiet_large
                shape == Shape.Small -> R.layout.widget_quiet_small
                else -> R.layout.widget_quiet_wide
            },
        )
        val line = shape == Shape.Wide && night && facts.reachable && facts.wanted == null
        val here = now.atZone(zoneOf(hours.timeZone)).toLocalTime()
        views.setImageViewBitmap(R.id.sky, QuietSky(context).draw(room, shape, night, hours.takeIf { line }, here.takeIf { line }))
        views.setTextViewText(
            R.id.title,
            when {
                shape == Shape.Small && !night -> context.getString(R.string.widget_off)
                shape == Shape.Small && quiet -> context.getString(R.string.widget_quiet_until_lines, until)
                shape == Shape.Small -> context.getString(R.string.widget_quiet_times_lines, from, until)
                !night -> context.getString(R.string.widget_quiet_off)
                quiet -> context.getString(R.string.widget_quiet_now)
                else -> context.getString(R.string.widget_quiet_times, from, until)
            },
        )
        val busy = when (facts.wanted) { true -> context.getString(R.string.widget_quiet_turning_on); false -> context.getString(R.string.widget_quiet_turning_off); null -> null }
        if (shape != Shape.Small) views.setTextViewText(
            R.id.text,
            busy ?: when {
                !facts.reachable -> context.getString(R.string.widget_quiet_unreachable)
                !night -> context.getString(R.string.widget_quiet_when_on, from, until)
                quiet -> context.getString(R.string.widget_quiet_until, until)
                else -> context.getString(R.string.widget_quiet_on)
            },
        )
        if (shape == Shape.Small) views.setTextViewText(
            R.id.low,
            busy ?: context.getString(if (!facts.reachable) R.string.widget_quiet_unreachable_short else if (quiet) R.string.widget_quiet_now else R.string.quiet_hours),
        )
        if (shape == Shape.Wide) views.setTextViewText(
            R.id.low,
            // The line above says already that the server is away.
            if (!facts.reachable && busy == null) if (room.between) "" else context.getString(R.string.widget_quiet_later) else if (!night) context.getString(R.string.widget_quiet_any_time) else "",
        )
        if (shape == Shape.Slim) views.setImageViewResource(R.id.icon, if (night) R.drawable.widget_moon else R.drawable.widget_sun)
        val ink = context.getColor(if (night) R.color.widget_night_ink else R.color.widget_off_ink)
        views.setTextColor(R.id.title, ink)
        if (shape != Shape.Small) views.setTextColor(R.id.text, context.getColor(if (night) R.color.widget_night_soft else R.color.widget_off_soft))
        if (shape != Shape.Slim) views.setTextColor(R.id.low, ink)

        views.setImageViewResource(R.id.quiet_switch, if (night) R.drawable.widget_switch_on else R.drawable.widget_switch_off)
        views.setContentDescription(R.id.quiet_switch, context.getString(if (night) R.string.widget_quiet_turn_off else R.string.widget_quiet_turn_on))
        val ready = facts.reachable && facts.wanted == null
        views.setInt(R.id.quiet_switch, "setImageAlpha", if (ready) 255 else 140)
        views.setBoolean(R.id.quiet_switch, "setEnabled", ready)
        if (ready) views.setOnClickPendingIntent(R.id.quiet_switch, QuietHoursWidget.switching(context, !night))
        if (shape == Shape.Small && !facts.reachable) {
            // Nothing to switch, and the words need its place.
            views.setViewVisibility(R.id.quiet_switch, View.GONE)
            views.setViewPadding(R.id.low, 0, 0, 0, 0)
        }
        if (largeText && shape == Shape.Small) {
            size(views, R.id.title, 22f, if (room.width < 290) 20f else 34f)
            size(views, R.id.low, 14f, if (room.width < 290) 15f else 26f)
        } else if (shape == Shape.Small) size(views, R.id.low, 14f, 15f)
        else if (room.between && shape == Shape.Wide) {
            size(views, R.id.text, 13.5f, 13.5f)
            size(views, R.id.low, 13f, 13.5f)
        }
        else if (largeText && shape == Shape.Slim) slimWords(views)
        views.setOnClickPendingIntent(android.R.id.background, MainActivity.opening(context, null))
        return views
    }

    private fun slimWords(views: RemoteViews) {
        size(views, R.id.title, 19f, 23f)
        size(views, R.id.text, 14f, 17f)
    }

    private fun signInFirst(face: Face, shape: Shape, between: Boolean): RemoteViews {
        val views = draw(Face(face.mark, face.ground, face.title, face.text, context.getString(R.string.quiet_hours), face.action, context.getString(R.string.quiet_hours)), shape, between)
        if (shape != Shape.Slim) return views
        val ink = context.getColor(face.ground.ink)
        views.setInt(android.R.id.background, "setBackgroundResource", face.ground.shape)
        views.setTextColor(R.id.title, ink)
        views.setTextColor(R.id.text, ink)
        views.setViewVisibility(R.id.action, View.VISIBLE)
        views.setTextViewText(R.id.action, face.action)
        if (largeText) size(views, R.id.action, 16f, 18f)
        views.setOnClickPendingIntent(R.id.action, MainActivity.opening(context, null))
        return views
    }

    private fun title(stored: StoredAlert, text: AlertText) = text.title ?: readableTopic(stored.alert.topic)

    private fun kind(level: AlertLevel) = context.getString(
        when (level) {
            AlertLevel.Critical -> R.string.widget_critical_alert
            AlertLevel.Warning -> R.string.widget_warning_alert
            AlertLevel.Info -> R.string.widget_alert
        },
    )

    private fun color(level: AlertLevel) = context.getColor(
        when (level) {
            AlertLevel.Critical -> R.color.widget_critical_text
            AlertLevel.Warning -> R.color.widget_warning_text
            AlertLevel.Info -> R.color.widget_ink
        },
    )

    private fun dayName(day: LocalDate, today: LocalDate): String = when (day) {
        today -> context.getString(R.string.today)
        today.minusDays(1) -> context.getString(R.string.yesterday)
        else -> DateUtils.formatDateTime(
            context, day.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(), DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NO_YEAR,
        )
    }

    private fun count(plural: Int, number: Int) = resources.getQuantityString(plural, number, number)
    private fun bold(text: String) = SpannableString(text).apply { setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_INCLUSIVE_INCLUSIVE) }
    private fun clock(millis: Long): String = DateFormat.getTimeFormat(context).format(Date(millis))

    /** "10 PM" instead of "10:00 PM", because the large words have little room. */
    private fun hour(time: LocalTime): String = when {
        DateFormat.is24HourFormat(context) -> time.format(DateTimeFormatter.ofPattern("HH:mm"))
        time.minute == 0 -> time.format(DateTimeFormatter.ofPattern("h a"))
        else -> time.format(DateTimeFormatter.ofPattern("h:mm a"))
    }
}
