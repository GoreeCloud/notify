package com.goreecloud.notify.independent
import org.junit.Assert.*
import org.junit.Test
class ProtocolTest {
    @Test fun rejectsUnsafeOrigins() {
        for (origin in listOf("http://example.org", "https://user@example.org", "https://example.org/path", "https://example.org?q=x")) {
            assertTrue(runCatching { Protocol.endpoint(origin,"family") }.isFailure)
        }
        assertTrue(runCatching { Protocol.endpoint("https://example.org","../bad") }.isFailure)
        assertEquals("https://example.org/v1/topics/family/events", Protocol.endpoint("https://example.org","family").toString())
    }
    @Test fun tokenFormat() {
        assertTrue(Protocol.validToken("a".repeat(64)))
        assertFalse(Protocol.validToken("x".repeat(64)))
        assertFalse(Protocol.validToken("a".repeat(63)))
    }
    @Test fun validatesAccountLogin() {
        assertEquals("https://example.org/v1/session", Protocol.sessionEndpoint("https://example.org/").toString())
        assertTrue(runCatching { Protocol.sessionEndpoint("http://example.org") }.isFailure)
        assertTrue(runCatching { Protocol.sessionEndpoint("https://user@example.org") }.isFailure)
        assertTrue(Protocol.validLogin("alice", "synthetic-test-password"))
        assertFalse(Protocol.validLogin("alice:admin", "synthetic-test-password"))
        assertFalse(Protocol.validLogin("alice", "short"))
    }
}
