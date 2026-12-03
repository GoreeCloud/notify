package com.goreecloud.notify.independent

import java.net.URI
import java.net.Proxy
import java.util.Base64
import java.time.Instant
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class Event(val topic: String, val id: Long, val title: String, val message: String, val priority: Int)
internal data class Grant(val topic: String, val read: Boolean, val write: Boolean)
internal data class Batch(val events: List<Event>, val cursor: Long)
internal class ProtocolFailure(val status: Int): Exception("HTTP $status")
internal object Protocol {
    private val topicPattern = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$")
    private val tokenPattern = Regex("^[a-f0-9]{64}$")
    private fun baseOrigin(origin: String): URI {
        val uri = URI(origin)
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null && (uri.rawPath == "" || uri.rawPath == "/")) { "Enter an HTTPS origin" }
        return uri
    }
    fun endpoint(origin: String, topic: String): URI {
        require(topicPattern.matches(topic))
        return baseOrigin(origin).resolve("/v1/topics/$topic/events")
    }
    fun parseTopics(value: String): List<String> {
        val topics = value.split(",").map { it.trim() }
        require(topics.size in 1..4 && topics.distinct().size == topics.size && topics.all { topicPattern.matches(it) })
        return topics
    }
    fun grantsEndpoint(origin: String): URI = baseOrigin(origin).resolve("/v1/topics")
    suspend fun grants(origin: String, token: String): List<Grant> {
        val values = request(grantsEndpoint(origin), token).getJSONArray("topics")
        require(values.length() <= 16)
        val grants = (0 until values.length()).map { i ->
            val item = values.getJSONObject(i)
            val topic = item.getString("topic")
            val read = item.getBoolean("read")
            val write = item.getBoolean("write")
            require(topicPattern.matches(topic) && (read || write))
            Grant(topic, read, write)
        }
        require(grants.map { it.topic }.distinct().size == grants.size)
        return grants
    }
    fun sessionEndpoint(origin: String): URI = baseOrigin(origin).resolve("/v1/session")
    fun validLogin(username: String, password: String): Boolean = Regex("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$").matches(username) && password.toByteArray(Charsets.UTF_8).size in 12..256
    private fun basicHeader(username: String, password: String): String {
        require(validLogin(username,password))
        return "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
    }
    fun validToken(token: String) = tokenPattern.matches(token)
    private suspend fun request(uri: URI, token: String, payload: JSONObject? = null): JSONObject {
        require(validToken(token))
        return exchange(uri, "Bearer $token", if (payload == null) "GET" else "POST", payload, if (payload == null) 200 else 201)
    }
    private suspend fun exchange(uri: URI, authorization: String, method: String, payload: JSONObject?, expected: Int): JSONObject = withContext(Dispatchers.IO) {
        val c = uri.toURL().openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 5000
            c.readTimeout = 15000
            c.requestMethod = method
            c.setRequestProperty("Authorization", authorization)
            c.setRequestProperty("Accept", "application/json")
            if (payload != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                val body = payload.toString().toByteArray(Charsets.UTF_8)
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            if (code != expected) throw ProtocolFailure(code)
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
    suspend fun login(origin: String, username: String, password: String): String {
        val data = exchange(sessionEndpoint(origin), basicHeader(username,password), "POST", null, 201)
        val token = data.getString("token")
        require(validToken(token) && Instant.parse(data.getString("expires_at")).isAfter(Instant.now()))
        return token
    }
    suspend fun revoke(origin: String, token: String) {
        require(validToken(token))
        exchange(sessionEndpoint(origin), "Bearer $token", "DELETE", null, 200)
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
            Event(topic, id, item.getString("title"), item.getString("message"), item.getInt("priority"))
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
