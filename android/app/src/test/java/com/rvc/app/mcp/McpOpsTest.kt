/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-237：导入任务从开始到头的每一步，和几样东西同时来的时候。 */
class McpOpsTest {
    private val waiting = ArrayDeque<Runnable>()

    /** 排着队、由单测一步步放行的任务台。 */
    private val ops = McpOps { waiting += it }
    private val made = PhoneInstalled(listOf(PhoneInstalled.Role("r1", "御姐")))

    private fun turn() = waiting.removeFirst().run()

    @Test fun oneGoesFromWaitingToDone() {
        val seen = ArrayList<OpLook?>()
        val op = ops.start("御姐.pth") { op ->
            op.step(OpPhase.DOWNLOADING, "正在下载", 30)
            seen += ops.live.value
            op.step(OpPhase.CONVERTING, "正在转换", 10)
            seen += ops.live.value
            made
        }
        assertEquals(OpState.RUNNING, op.look.state)
        assertEquals("还没轮到它，手机上也看得见", op.look, ops.live.value)
        turn()
        assertEquals(listOf(OpPhase.DOWNLOADING to 30, OpPhase.CONVERTING to 30), seen.map { checkNotNull(it).phase to it.percent })
        assertEquals(OpLook(op.id, "御姐.pth", OpState.DONE, OpPhase.CONVERTING, "装好了", 100, made = made), op.look)
        assertNull("装完了页面上就不占地方", ops.live.value)
        assertNull(ops.busy())
        assertEquals("过后带着编号还问得到", op, ops.find(op.id))
    }

    @Test fun onlyOneAtATime() {
        val first = ops.start("甲") { made }
        val no = assertThrows(McpNo::class.java) { ops.start("乙") { made } }
        assertEquals(McpNo.BUSY to first.id, no.code to no.more["opId"])
        assertEquals(PhoneBusy.IMPORT, checkNotNull(ops.busy()).more["holder"])
        turn()
        val second = ops.start("乙") { made }
        assertEquals(second, ops.latest())
        turn()
    }

    @Test fun whatWentWrongIsToldInWords() {
        val known = ops.start("甲") { throw McpNo(McpNo.CANNOT, "这是训练存档") }
        turn()
        assertEquals(OpState.FAILED to "这是训练存档", known.look.state to known.look.why)
        val odd = ops.start("乙") { error("java.lang.NullPointerException at x") }
        turn()
        assertEquals(OpState.FAILED, odd.look.state)
        assertFalse("程序里的原话不往外说", "Exception" in checkNotNull(odd.look.why))
        val out = ops.start("丙") { throw OutOfMemoryError("heap") }
        turn()
        assertEquals("内存不够也要把位子让出来", OpState.FAILED to null, out.look.state to ops.busy())
    }

    @Test fun stoppingRaisesTheFlagAndKeepsTheReason() {
        val op = ops.start("甲") { op ->
            assertTrue(ops.drop("用户要用声音了"))
            assertFalse("已经在停了，后来的理由不算", ops.drop("AI 连接断开了"))
            assertTrue(op.cancel.get())
            op.step(OpPhase.CONVERTING, "正在转换", 80)
            assertEquals("停的时候不再改字", "正在取消" to 0, op.look.stage to op.look.percent)
            assertTrue(checkNotNull(ops.live.value).stopping)
            throw McpNo(McpNo.CANNOT, "导入已取消")
        }
        turn()
        assertEquals(OpState.CANCELLED to "用户要用声音了", op.look.state to op.look.why)
        assertFalse(op.look.stopping)
        assertFalse("到头了的停不了", op.stop("再停一次"))
        assertFalse("没有在装的", ops.drop("没有"))
    }

    /** 说停的时候正好装好了：音色已经在手机里，不能说成取消了。 */
    @Test fun finishedJustInTimeIsStillDone() {
        val op = ops.start("甲") { op -> op.stop("AI 取消了"); made }
        turn()
        assertEquals(OpState.DONE to made, op.look.state to op.look.made)
        assertNull(op.look.why)
    }

    @Test fun aCancelOnTheVoicesPageCountsToo() {
        val op = ops.start("甲") { op -> op.cancel.set(true); throw McpNo(McpNo.CANNOT, "导入已取消") }
        turn()
        assertEquals(OpState.CANCELLED, op.look.state)
        assertNotNull(op.look.why)
    }

    @Test fun theLastFewAreKeptAndNoMore() {
        val all = List(10) { i -> ops.start("$i") { made }.also { turn() } }
        assertEquals(all.takeLast(8), all.filter { ops.find(it.id) != null })
        assertEquals("编号不重样", 10, all.map { it.id }.toSet().size)
        assertNull(ops.find("op_没有"))
    }

    @Test fun aThreadThatCannotStartLeavesNoOneWaiting() {
        val broken = McpOps { throw OutOfMemoryError("unable to create new native thread") }
        assertThrows(OutOfMemoryError::class.java) { broken.start("甲") { made } }
        assertNull(broken.busy())
        assertNull(broken.live.value)
        assertEquals(OpState.FAILED, checkNotNull(broken.latest()).look.state)
    }

    /** 真的另开一条线程：等的人到点就走，装完马上被叫醒，而且一醒来就能装下一个。 */
    @Test fun waitingEndsAsSoonAsItIsDone() {
        val real = McpOps()
        val go = CountDownLatch(1)
        val op = real.start("甲") { go.await(10, TimeUnit.SECONDS); made }
        assertEquals(OpState.RUNNING, op.await(20).state)
        go.countDown()
        assertEquals(OpState.DONE, op.await(10_000).state)
        assertEquals(OpState.DONE, real.start("乙") { made }.await(10_000).state)
    }
}
