package com.rvc.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RoleDeletionTransactionTest {
    @Test fun currentRoleStopsAndAwaitsBeforeFilesAreDeleted() = runBlocking {
        val events = mutableListOf<String>()
        val result = RoleDeletionTransaction.run(
            isCurrentRole = true,
            stopAndAwait = { events += "stop-complete" },
            delete = { events += "delete"; true },
        )
        assertEquals(true, result)
        assertEquals(listOf("stop-complete", "delete"), events)
    }

    @Test fun failedStopPreventsRoleFilesFromBeingDeleted() = runBlocking {
        var deleteCalled = false
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                RoleDeletionTransaction.run(
                    isCurrentRole = true,
                    stopAndAwait = { throw IllegalStateException("stop not complete") },
                    delete = { deleteCalled = true },
                )
            }
        }
        assertEquals(false, deleteCalled)
    }

    @Test fun deletingNonCurrentRoleDoesNotStopActiveSession() = runBlocking {
        val events = mutableListOf<String>()
        RoleDeletionTransaction.run(
            isCurrentRole = false,
            stopAndAwait = { events += "stop" },
            delete = { events += "delete" },
        )
        assertEquals(listOf("delete"), events)
    }
}
