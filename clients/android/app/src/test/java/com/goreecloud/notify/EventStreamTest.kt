package com.goreecloud.notify

import com.goreecloud.notify.net.EventStream
import com.goreecloud.notify.net.ServerAddress
import com.goreecloud.notify.net.ServerEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.io.InputStream

class EventStreamTest {
    /** Hands out the text a few bytes at a time, as a network does. */
    private fun stream(text: String, size: Int = 3, onActivity: () -> Unit = {}): EventStream {
        val bytes = text.toByteArray()
        var at = 0
        return EventStream(object : InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(target: ByteArray, offset: Int, length: Int): Int {
                if (at == bytes.size) return -1
                val count = minOf(size, length, bytes.size - at)
                bytes.copyInto(target, offset, at, at + count)
                at += count
                return count
            }
        }, onActivity)
    }

    @Test fun readsEventsAcrossAnySplit() {
        val text = ": connected\n\nevent: notification\ndata: {\"a\":\"é ☂\"}\n\n: keep-alive\n\nevent: notification\r\ndata: two\r\n\r\n"
        for (size in 1..text.length) {
            val events = stream(text, size)
            assertEquals(ServerEvent("notification", "{\"a\":\"é ☂\"}"), events.next())
            assertEquals(ServerEvent("notification", "two"), events.next())
            assertNull(events.next())
        }
    }

    @Test fun joinsDataLinesAndIgnoresUnfinishedEvents() {
        val events = stream("data: one\ndata:two\nid: 5\nretry\n\nevent: notification\ndata: cut off")
        assertEquals(ServerEvent("message", "one\ntwo"), events.next())
        assertNull(events.next())
    }

    @Test fun signsOfLifeCount() {
        var count = 0
        assertNull(stream(": connected\n\n: keep-alive\n\n") { count++ }.next())
        assertEquals(4, count)
    }

    @Test fun refusesEndlessInput() {
        assertThrows(IOException::class.java) { stream("data: " + "x".repeat(EventStream.MAX_LINE + 1), 8192).next() }
        assertThrows(IOException::class.java) { stream(("data: " + "x".repeat(60_000) + "\n").repeat(3), 8192).next() }
    }

    @Test fun acceptsOnlySafeAddresses() {
        fun url(text: String, local: Boolean = false) = ServerAddress.parse(text, local)?.url
        assertEquals("https://notify.example.org", url(" notify.example.org/ "))
        assertEquals("https://notify.example.org:8443/family", url("HTTPS://Notify.Example.org:8443/family/"))
        for (bad in listOf("", "http://notify.example.org", "ftp://notify.example.org", "https://user:pass@example.org", "example.org?a=b",
            "example.org#x", "https://", "exa mple.org", "javascript:alert(1)", "http://10.0.2.2:8080", "https://example.org:99999")) assertNull(bad, url(bad))
        assertEquals("http://127.0.0.1:8080", url("http://127.0.0.1:8080", local = true))
        assertNull(url("http://notify.example.org", local = true))
        assertNull(url("http://127.0.0.1.example.org", local = true))
        assertEquals("https://example.org:8443/.well-known/x/family", ServerAddress.parse("example.org:8443/family")!!.wellKnown("x"))
    }
}
