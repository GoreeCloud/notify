package com.goreecloud.notify

import com.goreecloud.notify.net.NotifyApi
import com.goreecloud.notify.net.QuietHours
import com.goreecloud.notify.net.Refusal
import com.goreecloud.notify.net.RefusedException
import com.goreecloud.notify.net.ServerAddress
import com.goreecloud.notify.net.SourceChoice
import com.goreecloud.notify.ui.explainTest
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.time.LocalTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class NotifyApiTest {
    private val pool = Executors.newCachedThreadPool()
    private val requests = CopyOnWriteArrayList<String>()
    private var answer: (HttpExchange) -> Unit = {}
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = pool
        createContext("/") {
            requests += "${it.requestMethod} ${it.requestURI} ${it.requestHeaders.getFirst("Authorization")} ${it.requestBody.readBytes().decodeToString()}".trim()
            answer(it)
        }
        start()
    }
    private val address = ServerAddress.parse("http://127.0.0.1:${http.address.port}", true)!!
    private var token: String? = "secret-token"
    private val api = NotifyApi(address) { token }
    private val device = UUID.randomUUID()
    private val id = UUID.randomUUID()
    private val publisher = UUID.randomUUID()

    @After fun close() {
        http.stop(0)
        pool.shutdownNow()
    }

    private fun reply(code: Int, body: String, type: String = "application/json") {
        answer = {
            it.responseHeaders.add("Content-Type", type)
            it.sendResponseHeaders(code, body.toByteArray().size.toLong())
            it.responseBody.use { out -> out.write(body.toByteArray()) }
        }
    }

    private fun event(payload: String = """{"title":"Hi"}""") = """{"eventId":"$id","generation":2,"sequence":7,"topic":"alerts/door","payload":$payload,
        "createdUtc":"2026-12-22T11:44:24.123456Z","publisher":{"id":"$publisher","name":null}}""".replace("\n", "")

    private fun refusal(block: () -> Unit) = assertThrows(RefusedException::class.java, block).refusal

    @Test fun asksForATestAlertWithoutChoosingItsWords() {
        var length: String? = null
        val said = """{"eventId":"$id","sequence":7,"createdUtc":"2026-12-26T11:44:24Z","created":true}"""
        reply(201, said)
        val send = answer
        answer = { length = it.requestHeaders.getFirst("Content-Length"); send(it) }
        assertEquals(id, api.sendTestAlert())
        assertEquals("POST /v1/devices/test-alert Bearer secret-token", requests.single())
        assertEquals("says that nothing follows", "0", length)
        reply(200, said.replace("true", "false"))
        assertEquals("asked twice, sent once", id, api.sendTestAlert())
    }

    @Test fun saysWhyThereIsNoTestAlert() {
        fun why(code: Int, error: String): Int {
            reply(code, """{"error":"$error"}""")
            return explainTest(assertThrows(RefusedException::class.java) { api.sendTestAlert() })
        }
        assertEquals(R.string.test_too_often, why(429, "rate_limited"))
        assertEquals(R.string.test_old_server, why(404, "test_alert_unavailable"))
        assertEquals("a server from before", R.string.test_old_server, why(405, ""))
        assertEquals(R.string.error_not_allowed, why(403, "forbidden"))
        assertEquals(R.string.error_unreachable, why(503, "unavailable"))
        assertEquals(R.string.error_unreachable, explainTest(IOException()))
    }

    @Test fun registersThisDeviceWithTheToken() {
        reply(201, """{"id":"$device","name":"x","registeredUtc":"2026-12-22T11:44:24Z","created":true}""")
        api.register(device, "Hall \"phone\"")
        assertEquals("""PUT /v1/devices/$device Bearer secret-token {"name":"Hall \"phone\""}""", requests.single())
    }

    @Test fun readsTheInbox() {
        reply(200, """{"events":[${event()}],"nextCursor":7}""")
        val page = api.inbox(3)
        assertEquals("GET /v1/notifications?after=3&limit=100 Bearer secret-token", requests.single())
        val alert = page.alerts.single()
        assertEquals(listOf(id, 7L, "alerts/door", "Hi", null, 7L), listOf(alert.id, alert.sequence, alert.topic, alert.payload.getString("title"), alert.publisherName, page.next))
        assertFalse(alert.toString().contains("Hi"))
    }

    @Test fun readsTheStreamAndCanBeClosed() {
        val finished = CountDownLatch(1)
        answer = {
            it.responseHeaders.add("Content-Type", "text/event-stream")
            it.sendResponseHeaders(200, 0)
            it.responseBody.write(": connected\n\nevent: other\ndata: {}\n\nevent: notification\ndata: ${event()}\n\n".toByteArray())
            it.responseBody.flush()
            finished.await(10, TimeUnit.SECONDS)
        }
        val feed = api.open(device) {}
        val incoming = feed.next()!!
        assertEquals(id to 2L, incoming.alert.id to incoming.generation)
        val ended = CountDownLatch(1)
        thread { try { feed.next() } catch (_: IOException) { } finally { ended.countDown() } }
        Thread.sleep(200)
        feed.close()
        assertTrue("closing ends a waiting read", ended.await(5, TimeUnit.SECONDS))
        finished.countDown()
    }

    @Test fun confirms() {
        reply(200, """{"confirmed":false}""")
        assertFalse(api.confirm(device, id, 2))
        assertEquals("POST /v1/devices/$device/confirmations Bearer secret-token {\"eventId\":\"$id\",\"generation\":2}",
            requests.single().let { if (it.contains("{\"generation\"")) it.replace("{\"generation\":2,\"eventId\":\"$id\"}", "{\"eventId\":\"$id\",\"generation\":2}") else it })
    }

    @Test fun followsSourcePages() {
        fun source(topic: String) = """{"publisher":{"id":"$publisher","name":"Wardveil"},"topic":"$topic","enabled":true,"allowSinceUtc":null,"canEnable":true}"""
        answer = {
            val first = !it.requestURI.query.contains("afterTopic")
            val body = """{"consents":[${source(if (first) "a/b" else "a/c")}],"nextCursor":${if (first) """{"afterPublisher":"$publisher","afterTopic":"a/b"}""" else "null"}}"""
            it.sendResponseHeaders(200, body.length.toLong())
            it.responseBody.use { out -> out.write(body.toByteArray()) }
        }
        assertEquals(listOf("a/b", "a/c"), api.sources().map { it.topic })
        assertTrue(requests[1].contains("afterPublisher=$publisher&afterTopic=a%2Fb"))
    }

    @Test fun choosesASource() {
        fun sent() = JSONObject(requests.removeAt(0).substringAfter("secret-token "))
        reply(200, """{"enabled":true,"duringQuietHours":true}""")
        assertEquals(SourceChoice(enabled = true, duringQuietHours = true), api.setSource(publisher, "a/b", true))
        assertFalse("the server keeps the choice it has", sent().has("duringQuietHours"))
        api.setSource(publisher, "a/b", true, duringQuietHours = false)
        assertFalse(sent().also { assertEquals(setOf("publisher", "topic", "enabled", "duringQuietHours"), it.keys().asSequence().toSet()) }.getBoolean("duringQuietHours"))
        reply(200, """{"enabled":true}""")
        assertEquals("a server without quiet hours", SourceChoice(enabled = true, duringQuietHours = false), api.setSource(publisher, "a/b", true))
    }

    @Test fun readsAndSetsQuietHours() {
        val night = QuietHours(LocalTime.of(22, 0), LocalTime.of(6, 30), "America/Chicago")
        reply(200, """{"enabled":true,"start":"22:00","end":"06:30","timeZone":"America/Chicago","quietNow":false}""")
        assertEquals(night, api.quietHours())
        assertEquals("GET /v1/quiet-hours Bearer secret-token", requests.removeAt(0))
        assertEquals(night, api.setQuietHours(night))
        val sent = JSONObject(requests.removeAt(0).substringAfter("PUT /v1/quiet-hours Bearer secret-token "))
        assertEquals(mapOf("enabled" to true, "start" to "22:00", "end" to "06:30", "timeZone" to "America/Chicago"), sent.keys().asSequence().associateWith(sent::get))
        reply(200, """{"enabled":false,"start":null,"end":null,"timeZone":null,"quietNow":false}""")
        assertEquals(null, api.quietHours())
        requests.clear()
        assertEquals(null, api.setQuietHours(null))
        assertEquals("""PUT /v1/quiet-hours Bearer secret-token {"enabled":false}""", requests.single())
        reply(200, """{"enabled":true,"start":"late","end":"06:30","timeZone":"UTC","quietNow":false}""")
        assertEquals(Refusal.Unexpected, refusal { api.quietHours() })
    }

    @Test fun explainsRefusals() {
        for ((code, body, expected) in listOf(
            Triple(401, "", Refusal.SignedOut), Triple(403, """{"error":"forbidden"}""", Refusal.NotAllowed),
            Triple(404, """{"error":"device_unavailable"}""", Refusal.DeviceRemoved), Triple(404, "<html>", Refusal.Unexpected),
            Triple(409, """{"error":"device_limit"}""", Refusal.TooManyDevices), Triple(400, """{"error":"invalid_request"}""", Refusal.Invalid),
            Triple(503, """{"error":"unavailable"}""", Refusal.Unavailable), Triple(500, """{"error":"internal_error"}""", Refusal.Unexpected),
        )) {
            reply(code, body)
            assertEquals("$code", expected, refusal { api.register(device, "x") })
            assertEquals("$code stream", expected, refusal { api.open(device) {} })
        }
    }

    @Test fun nonsenseIsAnErrorNotACrash() {
        for (body in listOf("", "[]", "<html>", "{}", """{"events":[{}],"nextCursor":1}""", """{"events":[${event().replace("$id", "nope")}],"nextCursor":1}""",
            """{"events":[${event().replace("2026-12-22T11", "yesterday")}],"nextCursor":1}""")) {
            reply(200, body)
            assertEquals(body, Refusal.Unexpected, refusal { api.inbox(0) })
            if (body != "{}") continue
            for (ask in listOf<() -> Unit>({ api.devices() }, { api.sources() }, { api.remove(device) }, { api.confirm(device, id, 1) }, { api.setSource(publisher, "a", true) }, { api.quietHours() }, { api.setQuietHours(null) }))
                assertEquals(Refusal.Unexpected, refusal(ask))
        }
        reply(200, "<html>sign in to the hotel network</html>", "text/html")
        assertEquals(Refusal.Unexpected, refusal { api.open(device) {} })
    }

    @Test fun neverSendsTheTokenElsewhere() {
        answer = {
            it.responseHeaders.add("Location", "http://127.0.0.1:${http.address.port}/elsewhere")
            it.sendResponseHeaders(302, -1)
            it.close()
        }
        assertEquals(Refusal.Unexpected, refusal { api.inbox(0) })
        assertEquals(1, requests.size)
        token = null
        assertEquals(Refusal.SignedOut, refusal { api.inbox(0) })
        assertEquals(1, requests.size)
    }

    @Test fun unreachableServerIsAnOrdinaryFailure() {
        http.stop(0)
        val failure = assertThrows(IOException::class.java) { api.inbox(0) }
        assertNull(failure as? RefusedException)
    }
}
