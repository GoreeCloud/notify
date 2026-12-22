package com.goreecloud.notify.net

import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/** One server-sent event. */
data class ServerEvent(val name: String, val data: String)

/**
 * Reads server-sent events from an open connection. Lines are bounded, so a faulty server
 * cannot fill the phone's memory. Comment lines only show that the connection is alive.
 */
class EventStream(
    private val input: InputStream,
    private val onActivity: () -> Unit = {},
    private val onClose: () -> Unit = {},
) : Closeable {
    private val buffer = ByteArray(8 * 1024)
    private var start = 0
    private var end = 0

    /** The next event, or null when the server ended the stream. */
    fun next(): ServerEvent? {
        var name = ""
        val data = StringBuilder()
        var hasData = false
        while (true) {
            val line = readLine() ?: return null
            onActivity()
            if (line.isEmpty()) {
                if (hasData) return ServerEvent(name.ifEmpty { "message" }, data.toString())
                name = ""
                continue
            }
            if (line.startsWith(":")) continue
            val colon = line.indexOf(':')
            val field = if (colon < 0) line else line.substring(0, colon)
            val value = if (colon < 0) "" else line.substring(colon + 1).removePrefix(" ")
            when (field) {
                "event" -> name = value
                "data" -> {
                    if (hasData) data.append('\n')
                    data.append(value)
                    hasData = true
                    if (data.length > MAX_LINE) throw IOException("Event too large")
                }
            }
        }
    }

    private fun readLine(): String? {
        val line = java.io.ByteArrayOutputStream()
        while (true) {
            if (start == end) {
                val count = input.read(buffer)
                if (count < 0) return null
                start = 0
                end = count
                continue
            }
            var i = start
            while (i < end && buffer[i] != '\n'.code.toByte()) i++
            line.write(buffer, start, i - start)
            if (line.size() > MAX_LINE) throw IOException("Line too long")
            val found = i < end
            start = if (found) i + 1 else i
            if (found) return line.toString("UTF-8").removeSuffix("\r")
        }
    }

    override fun close() = onClose()

    companion object {
        /** Above the server's 16 KiB content limit even when every character is escaped. */
        const val MAX_LINE = 128 * 1024
    }
}
