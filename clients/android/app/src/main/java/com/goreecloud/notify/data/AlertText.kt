package com.goreecloud.notify.data

import com.goreecloud.notify.net.Alert
import org.json.JSONObject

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

/** "alerts/front-door" reads better as "Alerts, front door". */
fun readableTopic(topic: String): String =
    topic.split('/').joinToString(", ") { it.replace('-', ' ').replace('_', ' ').trim() }.replaceFirstChar { it.uppercase() }
