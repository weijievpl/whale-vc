package com.rvc.app

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** T-110 P1-6：离线退出超时绝不提前归还互斥租约，只有工作线程真实退出后由唯一归还者释放。 */
class OfflineLeaseReleaseTest {
    @Before fun reset() = PreviewSession.resetForTest()
    @After fun cleanUp() = PreviewSession.resetForTest()

    private fun offlineLease() = PreviewSession.acquireExclusiveLease(PreviewSession.OFFLINE_HOLDER)
        ?: throw AssertionError("租约应当可得")

    @Test fun waitingPastThirtyAndSixtySecondsKeepsEveryoneElseOut() {
        val lease = offlineLease()
        val exited = CountDownLatch(1)
        var clock = 0L
        val notices = ArrayList<Long>()
        val stillExclusive = ArrayList<Boolean>()
        val release = OfflineLeaseRelease(
            lease,
            await = { latch, ms ->
                // 假时钟：每次等待都走满 30 秒；到 90 秒时工作线程才真实退出。
                clock += ms
                if (clock > 60_000L) latch.countDown()
                latch.count == 0L
            },
            onStillStopping = { waited ->
                notices += waited
                lease.note("还在停止 ${waited / 1000}")
                // 实时与另一次离线都仍被拒绝，提示跟着更新（回调里的断言会被吞掉，记下来到外面判）。
                stillExclusive += PreviewSession.beginIfNoDiag() == null &&
                    PreviewSession.acquireExclusiveLease(PreviewSession.OFFLINE_HOLDER) == null &&
                    PreviewSession.busyMessage() == "还在停止 ${waited / 1000}"
            },
        )
        release.releaseWhenExited(exited)
        assertEquals(listOf(30_000L, 60_000L), notices)
        assertEquals("过了 30 秒、60 秒都没有放开互斥", listOf(true, true), stillExclusive)
        val sid = PreviewSession.beginIfNoDiag()
        assertNotNull("真实退出后实时可以启动", sid)
        PreviewSession.endIfOwner(sid ?: 0) {}
        val next = PreviewSession.acquireExclusiveLease(PreviewSession.OFFLINE_HOLDER)
        assertNotNull("随后离线也可以启动", next)
        assertNull("旧提示不带给下一位", PreviewSession.exclusiveNote())
    }

    @Test fun repeatedNotificationsNeverReleaseTheNextHolder() {
        val lease = offlineLease()
        val release = OfflineLeaseRelease(lease)
        val exited = CountDownLatch(0)
        release.releaseWhenExited(exited)
        val next = offlineLease()
        release.release()
        release.releaseWhenExited(exited)
        lease.close()
        lease.note("旧持有者的话")
        assertTrue("下一位持有者不受影响", next.stillValid())
        assertNull(PreviewSession.beginIfNoDiag())
        assertNull(PreviewSession.exclusiveNote())
    }

    @Test fun interruptingTheWaiterDoesNotReleaseEarly() {
        val lease = offlineLease()
        val exited = CountDownLatch(1)
        val waiter = thread { OfflineLeaseRelease(lease).releaseWhenExited(exited) }
        Thread.sleep(20)
        waiter.interrupt()
        Thread.sleep(60)
        assertTrue("中断只是继续等", waiter.isAlive && lease.stillValid())
        exited.countDown()
        waiter.join(5_000)
        assertFalse(waiter.isAlive)
        assertFalse("真实退出后归还", lease.stillValid())
    }

    @Test fun nothingIsAwaitedWhenTheEngineWasNeverBuilt() {
        val lease = offlineLease()
        OfflineLeaseRelease(lease, await = { _, _ -> throw AssertionError("不该等待") }).releaseWhenExited(CountDownLatch(0))
        assertFalse(lease.stillValid())
        val conv = File("src/main/java/com/rvc/app/OfflineAudioConverter.kt").readText().replace("\r\n", "\n")
        val glue = conv.substringAfter("private class LeaseRelease(").substringBefore("/** 原子发布")
        assertTrue("唯一归还者", glue.contains("OfflineLeaseRelease(lease, onStillStopping = {"))
        assertFalse("接线里不再自己计时放锁", glue.contains(".await(") || glue.contains("lease.close()"))
        assertTrue(TimeUnit.MILLISECONDS.toSeconds(OfflineRenderPlan.BLOCK_TIMEOUT_MS) == 30L)
    }
}
