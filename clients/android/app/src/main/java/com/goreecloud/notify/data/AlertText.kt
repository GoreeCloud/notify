package com.goreecloud.notify.data

import com.goreecloud.notify.net.Alert
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

enum class AlertLevel { Info, Warning, Critical }

/**
 * What to show for an alert. Publishers should send `title`, `body` and `level`; see
 * docs/ANDROID.md in the repository. Anything else is listed as extra details.
 */
data class AlertText(val title: String?, val body: String?, val level: AlertLevel, val details: List<Pair<String, String>>) {
    override fun toString() = "AlertText(content redacted)"

    companion object {
        private val shown = setOf("title", "body", "message", "level")

        fun of(alert: Alert): AlertText = of(alert.payload)

        fun of(payload: JSONObject): AlertText {
            val body = payload.line("body", 8000) ?: payload.line("message", 8000)
            return AlertText(
                title = payload.line("title", 200)?.replace('\n', ' '),
                body = body,
                level = when (payload.optString("level").lowercase()) {
                    "critical" -> AlertLevel.Critical
                    "warning" -> AlertLevel.Warning
                    else -> AlertLevel.Info
                },
                details = payload.keys().asSequence().filter { it !in shown && !payload.isNull(it) }.sorted().take(40)
                    .map { it.take(80) to payload.get(it).toString().take(2000) }.toList(),
            )
        }

        private fun JSONObject.line(name: String, limit: Int): String? =
            (opt(name) as? String)?.trim()?.take(limit)?.ifEmpty { null }
    }
}

/**
 * When something happened, if a sender says so in the detail `happened`, such as "2026-12-24 19:53 UTC" or
 * "2026-12-24T13:53:00-06:00". Null when it can't be read for certain: a short name like CST means one thing in
 * Chicago and another in Shanghai, so it counts only when this phone uses the same name for its own time.
 */
fun happened(value: String, zone: ZoneId): Instant? {
    try {
        return OffsetDateTime.parse(value).toInstant()
    } catch (_: DateTimeParseException) {
        // Then the other form.
    }
    val (text, name) = Regex("""(\d{4}-\d\d-\d\d \d\d:\d\d) ([A-Z]{2,5})""").matchEntire(value)?.destructured ?: return null
    val local = try {
        LocalDateTime.parse(text.replace(' ', 'T'))
    } catch (_: DateTimeParseException) {
        return null
    }
    if (name == "UTC" || name == "GMT") return local.toInstant(ZoneOffset.UTC)
    val here = local.atZone(zone)
    return here.toInstant().takeIf { DateTimeFormatter.ofPattern("zzz", Locale.US).format(here) == name }
}

/** "alerts/front-door" reads better as "Alerts, front door". */
fun readableTopic(topic: String): String =
    topic.split('/').joinToString(", ") { it.replace('-', ' ').replace('_', ' ').trim() }.replaceFirstChar { it.uppercase() }
