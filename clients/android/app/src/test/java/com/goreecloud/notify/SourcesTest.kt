package com.goreecloud.notify

import com.goreecloud.notify.net.Source
import com.goreecloud.notify.ui.firstForNight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

class SourcesTest {
    private val home = UUID.randomUUID()
    private val vps = UUID.randomUUID()
    private fun source(publisher: UUID, topic: String, on: Boolean, atNight: Boolean = false) = Source(publisher, "Server", topic, on, canEnable = true, duringQuietHours = atNight)

    /** This once closed the app: quiet hours were on, and no source was on or the list was still on its way. */
    @Test fun theNightTipNeedsASourceThatIsOn() {
        assertNull(firstForNight(emptyList()))
        assertNull(firstForNight(listOf(source(home, "backups", on = false))))
    }

    @Test fun theNightTipStandsAtTheFirstOneOnThePage() {
        val storage = source(home, "storage", on = true)
        assertEquals(storage, firstForNight(listOf(source(home, "backups", on = false), source(vps, "offline", on = true), storage)))
    }

    @Test fun whoeverHasUsedItNeedsNoTip() = assertNull(firstForNight(listOf(source(home, "backups", on = true), source(vps, "offline", on = true, atNight = true))))
}
