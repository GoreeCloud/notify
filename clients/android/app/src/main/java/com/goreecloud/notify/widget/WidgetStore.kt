package com.goreecloud.notify.widget

import android.content.Context
import android.content.SharedPreferences
import com.goreecloud.notify.net.QuietHours
import java.time.LocalTime

/** What the widgets need to remember. No alert is copied here. Left out of phone backups like everything else. */
class WidgetStore(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("widgets", Context.MODE_PRIVATE)

    /** Whether a widget may show what alerts say. Not until the person allows it for that widget. */
    fun details(widget: Int): Boolean = prefs.getBoolean("details.$widget", false)
    fun chosen(widget: Int): Boolean = prefs.contains("details.$widget")
    fun setDetails(widget: Int, allowed: Boolean) = prefs.edit().putBoolean("details.$widget", allowed).apply()
    fun remove(widgets: IntArray) = prefs.edit().apply { widgets.forEach { remove("details.$it") } }.apply()

    /** Android can give a restored widget a new number. */
    fun rename(old: IntArray, new: IntArray) = prefs.edit().apply {
        val allowed = old.map(::details)
        old.forEach { remove("details.$it") }
        new.zip(allowed).forEach { (widget, details) -> putBoolean("details.$widget", details) }
    }.apply()

    /** Since when the phone has had no connection. Null while it has one. */
    val awaySince: Long? get() = prefs.getLong("away", 0).takeIf { it > 0 }
    fun connected(now: Boolean, millis: Long) {
        if (now) prefs.edit().remove("away").apply() else if (awaySince == null) prefs.edit().putLong("away", millis).apply()
    }

    val quietKnown: Boolean get() = prefs.contains("quiet.on")
    val quietHours: QuietHours? get() = if (prefs.getBoolean("quiet.on", false)) lastQuietHours else null
    val lastQuietHours: QuietHours? get() {
        val start = prefs.getString("quiet.start", null) ?: return null
        val end = prefs.getString("quiet.end", null) ?: return null
        return QuietHours(LocalTime.parse(start), LocalTime.parse(end), prefs.getString("quiet.zone", null) ?: return null)
    }

    /** Null means off. The times stay, so that the widget can turn the same ones on again. */
    fun keepQuiet(hours: QuietHours?) = prefs.edit().apply {
        putBoolean("quiet.on", hours != null)
        if (hours != null) putString("quiet.start", hours.start.toString()).putString("quiet.end", hours.end.toString()).putString("quiet.zone", hours.timeZone)
    }.apply()

    /** Another person, or nobody, uses the app now. What a widget may show has to be chosen again. */
    fun forget() = prefs.edit().clear().apply()
}
