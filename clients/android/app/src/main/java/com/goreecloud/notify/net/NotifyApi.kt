package com.goreecloud.notify.net

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalTime
import java.time.format.DateTimeParseException
import java.util.UUID

/** An alert as the server sends it. The content is only ever shown, never interpreted as code. */
data class Alert(
    val id: UUID,
    val sequence: Long,
    val topic: String,
    val payload: JSONObject,
    val created: Instant,
    val publisherId: UUID,
    val publisherName: String?,
) {
    // Keep content out of logs and crash reports.
    override fun toString() = "Alert(content redacted)"
}

data class IncomingAlert(val alert: Alert, val generation: Long)
data class InboxPage(val alerts: List<Alert>, val next: Long)
data class Source(val publisherId: UUID, val publisherName: String?, val topic: String, val enabled: Boolean, val canEnable: Boolean, val duringQuietHours: Boolean)
data class SourceChoice(val enabled: Boolean, val duringQuietHours: Boolean)

/** One daily period in which alerts wait on the server. It may cross midnight. */
data class QuietHours(val start: LocalTime, val end: LocalTime, val timeZone: String)

data class Device(val id: UUID, val name: String, val lastSeen: Instant?, val connected: Boolean)

enum class Refusal { SignedOut, NotAllowed, DeviceRemoved, TooManyDevices, Invalid, Unavailable, Unexpected }

/** Why the server did not do something. Holds no response text. */
class RefusedException(val refusal: Refusal, val status: Int = 0) : IOException("Server refused: $refusal")

/** Reads alerts for one device. */
interface AlertFeed {
    /** Blocks until an alert arrives. Null when the server ended the stream. */
    fun next(): IncomingAlert?
    fun close()
}

/** The parts of the server that receiving needs. */
interface AlertServer {
    fun register(device: UUID, name: String)
    fun inbox(after: Long): InboxPage
    fun open(device: UUID, onActivity: () -> Unit): AlertFeed
    fun confirm(device: UUID, alert: UUID, generation: Long): Boolean
}

/** Notify REST API v1. Blocking calls; use from a background thread. The token function returns null when
 *  the person has to sign in, and may itself fail to reach Identity. */
class NotifyApi(private val server: ServerAddress, private val token: () -> String?) : AlertServer {

    override fun register(device: UUID, name: String) {
        call("PUT", "/v1/devices/$device", JSONObject().put("name", name))
    }

    fun devices(): List<Device> = read {
        call("GET", "/v1/devices").getJSONArray("devices").map {
            Device(it.uuid("id"), it.getString("name"), it.text("lastSeenUtc")?.let(::instant), it.getBoolean("connected"))
        }
    }

    fun remove(device: UUID): Boolean = read { call("DELETE", "/v1/devices/$device").getBoolean("removed") }

    override fun inbox(after: Long): InboxPage = read {
        val page = call("GET", "/v1/notifications?after=$after&limit=100")
        InboxPage(page.getJSONArray("events").map(::alert), page.getLong("nextCursor"))
    }

    fun sources(): List<Source> = read(::allSources)

    private fun allSources(): List<Source> {
        val all = mutableListOf<Source>()
        var path = "/v1/delivery-consents?limit=100"
        // Bounded, so a faulty server cannot keep the phone paging for ever.
        repeat(20) {
            val page = call("GET", path)
            page.getJSONArray("consents").map {
                val publisher = it.getJSONObject("publisher")
                all += Source(publisher.uuid("id"), publisher.text("name"), it.getString("topic"), it.getBoolean("enabled"), it.getBoolean("canEnable"), it.optBoolean("duringQuietHours"))
            }
            val next = page.optJSONObject("nextCursor") ?: return all
            path = "/v1/delivery-consents?limit=100&afterPublisher=${next.uuid("afterPublisher")}&afterTopic=" +
                URLEncoder.encode(next.getString("afterTopic"), "UTF-8")
        }
        return all
    }

    /** Without a choice for quiet hours, the server keeps the one it has. */
    fun setSource(publisher: UUID, topic: String, enabled: Boolean, duringQuietHours: Boolean? = null): SourceChoice = read {
        val choice = JSONObject().put("publisher", publisher.toString()).put("topic", topic).put("enabled", enabled)
        if (duringQuietHours != null) choice.put("duringQuietHours", duringQuietHours)
        call("PUT", "/v1/delivery-consents", choice).let { SourceChoice(it.getBoolean("enabled"), it.optBoolean("duringQuietHours")) }
    }

    /** Null while quiet hours are off. */
    fun quietHours(): QuietHours? = read { quiet(call("GET", "/v1/quiet-hours")) }

    /** Null turns them off, and the server forgets the times. */
    fun setQuietHours(hours: QuietHours?): QuietHours? = read {
        val wanted = JSONObject().put("enabled", hours != null)
        if (hours != null) wanted.put("start", hours.start.toString()).put("end", hours.end.toString()).put("timeZone", hours.timeZone)
        quiet(call("PUT", "/v1/quiet-hours", wanted))
    }

    private fun quiet(json: JSONObject) =
        if (json.getBoolean("enabled")) QuietHours(LocalTime.parse(json.getString("start")), LocalTime.parse(json.getString("end")), json.getString("timeZone")) else null

    override fun confirm(device: UUID, alert: UUID, generation: Long): Boolean = read {
        val receipt = JSONObject().put("eventId", alert.toString()).put("generation", generation)
        call("POST", "/v1/devices/$device/confirmations", receipt).getBoolean("confirmed")
    }

    /** To all of the person's devices. The server chooses the words. Returns the alert to wait for. */
    fun sendTestAlert(): UUID = read { call("POST", "/v1/devices/test-alert").uuid("eventId") }

    override fun open(device: UUID, onActivity: () -> Unit): AlertFeed {
        val connection = connect("GET", "/v1/devices/$device/stream", READ_STREAM_MS)
        try {
            connection.setRequestProperty("Accept", "text/event-stream")
            if (connection.responseCode != 200) throw refusal(connection)
            if (connection.contentType?.substringBefore(';')?.trim() != "text/event-stream") throw RefusedException(Refusal.Unexpected)
            val events = EventStream(connection.inputStream, onActivity) { connection.disconnect() }
            return object : AlertFeed {
                override fun next(): IncomingAlert? {
                    while (true) {
                        val event = events.next() ?: return null
                        if (event.name != "notification") continue
                        val json = parse(event.data)
                        return IncomingAlert(read { alert(json) }, read { json.getLong("generation") })
                    }
                }

                override fun close() = events.close()
            }
        } catch (e: IOException) {
            connection.disconnect()
            throw e
        }
    }

    private fun connect(method: String, path: String, readTimeout: Int): HttpURLConnection {
        val bearer = token() ?: throw RefusedException(Refusal.SignedOut)
        val connection = URL(server.url + path).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 10_000
        connection.readTimeout = readTimeout
        // Following a redirect could hand the access token to another server.
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("Authorization", "Bearer $bearer")
        connection.setRequestProperty("Accept-Encoding", "identity")
        return connection
    }

    private fun call(method: String, path: String, body: JSONObject? = null): JSONObject {
        val connection = connect(method, path, 20_000)
        try {
            // A POST without content still has to say so, or the server waits for some.
            if (body != null || method == "POST") {
                val bytes = body?.toString().orEmpty().toByteArray()
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(bytes.size)
                if (body != null) connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(bytes) }
            }
            if (connection.responseCode !in 200..201) throw refusal(connection)
            return parse(connection.inputStream.use { it.readText(MAX_BODY) })
        } finally {
            connection.disconnect()
        }
    }

    private fun refusal(connection: HttpURLConnection): RefusedException {
        val code = try {
            connection.errorStream?.use { JSONObject(it.readText(4096)).optString("error") }
        } catch (_: JSONException) {
            null
        }
        return RefusedException(
            when (connection.responseCode) {
                400, 413, 415 -> Refusal.Invalid
                401 -> Refusal.SignedOut
                403 -> Refusal.NotAllowed
                404 -> if (code == "device_unavailable") Refusal.DeviceRemoved else Refusal.Unexpected
                409 -> if (code == "device_limit") Refusal.TooManyDevices else Refusal.Unexpected
                429, 502, 503, 504 -> Refusal.Unavailable
                else -> Refusal.Unexpected
            },
            connection.responseCode,
        )
    }

    private companion object {
        /** The server shows a sign of life every 25 seconds. Two missing ones mean a dead connection. */
        const val READ_STREAM_MS = 60_000
        const val MAX_BODY = 8 * 1024 * 1024

        fun parse(text: String): JSONObject = read { JSONObject(text) }

        /** Anything the app cannot read is the server's fault, not a reason to crash. */
        fun <T> read(block: () -> T): T = try {
            block()
        } catch (_: JSONException) {
            throw RefusedException(Refusal.Unexpected)
        } catch (_: IllegalArgumentException) {
            throw RefusedException(Refusal.Unexpected)
        } catch (_: DateTimeParseException) {
            throw RefusedException(Refusal.Unexpected)
        }

        fun alert(json: JSONObject): Alert {
            val publisher = json.getJSONObject("publisher")
            return Alert(
                json.uuid("eventId"), json.getLong("sequence"), json.getString("topic"), json.getJSONObject("payload"),
                instant(json.getString("createdUtc")), publisher.uuid("id"), publisher.text("name"),
            )
        }

        fun instant(text: String): Instant = Instant.parse(text)
        fun JSONObject.uuid(name: String): UUID = UUID.fromString(getString(name))
        fun JSONObject.text(name: String): String? = if (isNull(name)) null else getString(name)
        fun <T> JSONArray.map(transform: (JSONObject) -> T): List<T> = (0 until length()).map { transform(getJSONObject(it)) }
    }
}
