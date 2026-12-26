package com.goreecloud.notify

import com.goreecloud.notify.receive.ReceiverState
import com.goreecloud.notify.ui.Finding
import com.goreecloud.notify.ui.findingOf
import com.goreecloud.notify.ui.held
import org.junit.Assert.assertEquals
import org.junit.Test

class HelpTest {
    @Test fun saysThatAllIsWellOnlyWhenEveryLineIs() {
        assertEquals(0, held(List(5) { Finding.Good }))
        assertEquals("one is still being asked", null, held(listOf(Finding.Good, Finding.Asking)))
        assertEquals("one could not be asked", null, held(listOf(Finding.Good, Finding.Unknown)))
        assertEquals("what is known counts at once", 2, held(listOf(Finding.Bad, Finding.Asking, Finding.Bad, Finding.Unknown)))
    }

    @Test fun onlyAConnectedPhoneCounts() {
        assertEquals(listOf(ReceiverState.Connected), ReceiverState.entries.filter { findingOf(it) == Finding.Good })
        assertEquals(listOf(ReceiverState.Connecting), ReceiverState.entries.filter { findingOf(it) == Finding.Asking })
    }
}
