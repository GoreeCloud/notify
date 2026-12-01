package com.goreecloud.notify.independent

import java.net.URI
import java.net.Proxy
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class Event(val id: Long, val title: String, val message: String, val priority: Int)
internal data class Batch(val events: List<Event>, val cursor: Long)
internal class ProtocolFailure(val status: Int): Exception("HTTP $status")
internal object Protocol {
    private val topicPattern = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$")
    private val tokenPattern = Regex("^[a-f0-9]{64}$")
    fun endpoint(origin: String, topic: String): URI {
        val uri = URI(origin)
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null && (uri.rawPath == "" || uri.rawPath == "/") &&
            topicPattern.matches(topic)) { "Enter an HTTPS origin and valid topic" }
        return uri.resolve("/v1/topics/$topic/events")
    }
    fun validToken(token: String) = tokenPattern.matches(token)
    private suspend fun request(uri: URI, token: String, payload: JSONObject? = null): JSONObject = withContext(Dispatchers.IO) {
        require(validToken(token))
        val c = uri.toURL().openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 5000
            c.readTimeout = 15000
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Accept", "application/json")
            if (payload != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                val body = payload.toString().toByteArray(Charsets.UTF_8)
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            if (code != if (payload == null) 200 else 201) throw ProtocolFailure(code)
            val bytes = c.inputStream.use { stream ->
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val n = stream.read(chunk)
                    if (n < 0) break
                    require(buffer.size() + n <= 4 * 1024 * 1024) { "Response too large" }
                    buffer.write(chunk, 0, n)
                }
                buffer.toByteArray()
            }
            JSONObject(bytes.toString(Charsets.UTF_8))
        } finally { c.disconnect() }
    }
    suspend fun read(origin: String, topic: String, token: String, after: Long?): Batch {
        val uri = endpoint(origin, topic)
        val query = if (after == null) "?limit=50" else "?limit=50&after=$after&wait=10"
        val data = request(URI(uri.toString() + query), token)
        val values = data.getJSONArray("events")
        require(values.length() <= 50)
        var previous = after ?: 0
        val events = (0 until values.length()).map { i ->
            val item = values.getJSONObject(i)
            val id = item.getLong("id")
            require(id > previous && item.getString("topic") == topic)
            previous = id
            Event(id, item.getString("title"), item.getString("message"), item.getInt("priority"))
        }
        val cursor = data.getLong("next_cursor")
        require(cursor >= previous)
        return Batch(events, cursor)
    }
    suspend fun publish(origin: String, topic: String, token: String, title: String, message: String, priority: Int) {
        require(title.toByteArray().size <= 256 && message.isNotBlank() && message.toByteArray().size <= 4096 && priority in 1..5)
        request(endpoint(origin, topic), token, JSONObject().put("title",title).put("message",message).put("priority",priority))
    }
}
