package com.goreecloud.notify.net

import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** Reads at most limit bytes, so a faulty server cannot fill the phone's memory. */
fun InputStream.readText(limit: Int): String {
    val out = ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    while (true) {
        val count = read(chunk)
        if (count < 0) return out.toString("UTF-8")
        out.write(chunk, 0, count)
        if (out.size() > limit) throw IOException("Response too large")
    }
}

/** A public JSON document, read without credentials. Null when the server answers but has none. */
fun fetchJson(url: String): JSONObject? {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 10_000
    connection.readTimeout = 15_000
    connection.instanceFollowRedirects = false
    connection.useCaches = false
    connection.setRequestProperty("Accept", "application/json")
    try {
        when (connection.responseCode) {
            200 -> return JSONObject(connection.inputStream.use { it.readText(256 * 1024) })
            in 500..599 -> throw IOException("Server unavailable")
            else -> return null
        }
    } catch (_: JSONException) {
        return null
    } finally {
        connection.disconnect()
    }
}
