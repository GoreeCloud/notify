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
}
