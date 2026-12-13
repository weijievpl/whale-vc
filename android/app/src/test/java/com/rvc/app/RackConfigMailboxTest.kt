package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RackConfigMailboxTest {
    @Test fun coalescesRapidSliderChangesToLatestConfig() {
        val mailbox = RackConfigMailbox()
        mailbox.offer("older")
        mailbox.offer("latest")
        assertEquals("latest", mailbox.take())
        assertNull(mailbox.take())
    }

    @Test fun failedApplyRetriesOnlyWhenNoNewerConfigArrived() {
        val mailbox = RackConfigMailbox()
        mailbox.offer("bad")
        val failed = mailbox.take()!!
        mailbox.offer("newer")
        mailbox.retryIfNoNewer(failed)
        assertEquals("newer", mailbox.take())

        mailbox.retryIfNoNewer(failed)
        assertEquals("bad", mailbox.take())
    }
}