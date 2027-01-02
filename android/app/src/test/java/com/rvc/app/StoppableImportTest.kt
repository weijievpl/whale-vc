/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

/** T-237：喊停和登记谁先到算谁的。不会装上了却说成取消，也不会说了取消还装上。 */
class StoppableImportTest {
    private val stop = AtomicBoolean()

    @Test fun aStopBeforeRegisteringWins() {
        val registered = AtomicBoolean()
        assertThrows(CancellationException::class.java) {
            stoppable<Unit>(stop::get) { registering ->
                stop.set(true)
                registering()
                registered.set(true)
            }
        }
        assertFalse(registered.get())
        assertThrows("卡在下载里的也停得下来", CancellationException::class.java) { stoppable<Unit>(stop::get) { awaitCancellation() } }
    }

    @Test fun aStopAfterRegisteringIsTooLate() {
        val got = stoppable(stop::get) { registering ->
            registering()
            stop.set(true)
            delay(350)
            "装好了"
        }
        assertEquals("装好了", got)
    }

    @Test(timeout = 20_000) fun aFailureComesOutAsItIsAndNobodyKeepsWaiting() {
        assertEquals("坏了", assertThrows(IllegalStateException::class.java) { stoppable<Unit>(stop::get) { error("坏了") } }.message)
    }
}
