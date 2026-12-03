package com.goreecloud.notify.independent
import org.junit.Assert.*
import org.junit.Test
class InboxTest {
    @Test fun topicSelectionIsBounded() {
        assertEquals(listOf("family","other"), Protocol.parseTopics("family, other"))
        for (v in listOf("", "family,family", "a,b,c,d,e", "family,../bad", "family,")) {
            assertTrue(runCatching { Protocol.parseTopics(v) }.isFailure)
        }
    }
    @Test fun topicLocalIdsDoNotCollide() {
        val a = Event("family",1,"","first",3)
        val b = Event("other",1,"","second",3)
        assertEquals(listOf(b,a),mergeInbox(listOf(a),listOf(b)))
        assertEquals(listOf(a,b),mergeInbox(listOf(b,a),listOf(a)))
    }
    @Test fun inboxBounded() {
        val rows = (1L..120L).map { Event("family",it,"","sample",3) }
        assertEquals(100,mergeInbox(emptyList(),rows).size)
        assertEquals(120L,mergeInbox(emptyList(),rows).first().id)
    }
}
