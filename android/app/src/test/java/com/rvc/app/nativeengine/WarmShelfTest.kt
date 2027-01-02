/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.PreviewSession
import java.util.Collections
import java.util.Random
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** T-236：连着试变声时模型接着用；放久了、有人要用声音、这一次没做成，都要关得干净，而且只关一次。 */
class WarmShelfTest {
    /** 一个假模型：记着自己开没开着，关两次就是错。 */
    private class Model(val name: String) {
        val closes = AtomicInteger()
        fun close() {
            assertEquals("「$name」关了两次", 1, closes.incrementAndGet())
        }

        val open get() = closes.get() == 0
    }

    /** 手动拨的钟。 */
    private class Clock {
        private class Due(val at: Long, val work: () -> Unit)

        private val due = ArrayList<Due>()
        private var now = 0L
        fun later(afterMs: Long, work: () -> Unit) {
            due += Due(now + afterMs, work)
        }

        fun pass(ms: Long) {
            now += ms
            while (true) {
                val next = due.filter { it.at <= now }.minByOrNull { it.at } ?: return
                due -= next
                next.work()
            }
        }
    }

    private val clock = Clock()
    private val shelf = WarmShelf(keepMs = 60_000, later = clock::later)
    private val ear = WarmShelf.Spot<Model>()
    private val voice = WarmShelf.Spot<Model>()
    private val steps = ArrayList<String>()
    private val made = ArrayList<Model>()

    private fun model(name: String) = Model(name).also {
        made += it
        steps += "开 $name"
    }

    /** 试一次：开两样，用完放下。返回这一次用的两个模型。 */
    private fun trial(role: String, good: Boolean = true, on: WarmShelf? = shelf): Triple<Model, Model, Boolean> {
        val hand = WarmHand(on)
        val a = hand.open(ear, "耳朵") { model("耳朵") }
        val b = hand.open(voice, role) { model(role) }
        assertTrue("拿到手的都是开着的", a.open && b.open)
        val warm = hand.warm
        hand.keep = good
        for (each in listOf(a, b)) hand.done(each) {
            steps += "关 ${it.name}"
            it.close()
        }
        hand.end()
        return Triple(a, b, warm)
    }

    private fun until(what: String, ready: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!ready() && System.nanoTime() < end) Thread.sleep(2)
        assertTrue(what, ready())
    }

    @Before fun fresh() {
        PreviewSession.resetForTest()
        WarmShelf.trial.drop()
    }

    @After fun tidy() {
        PreviewSession.resetForTest()
        WarmShelf.trial.drop()
    }

    @Test fun theSameVoiceTwiceLoadsOnce() {
        val first = trial("小鲸")
        val second = trial("小鲸")
        assertFalse("头一次要加载", first.third)
        assertTrue(second.third)
        assertSame(first.first, second.first)
        assertSame(first.second, second.second)
        assertEquals(listOf("开 耳朵", "开 小鲸"), steps)
    }

    /** 换音色：共用的那个接着用，旧音色先关掉再开新的，任何时候只有一份。 */
    @Test fun anotherVoiceClosesTheOldOneFirst() {
        val first = trial("小鲸")
        val second = trial("晚风")
        assertFalse("有一样是新开的", second.third)
        assertSame(first.first, second.first)
        assertEquals(listOf("开 耳朵", "开 小鲸", "开 晚风"), steps.filter { it.startsWith("开") })
        assertFalse(first.second.open)
        assertEquals(2, shelf.size)
        val order = ArrayList<String>()
        shelf.put(voice, "甲", "甲") { order += "关 甲" }
        val hand = WarmHand(shelf)
        hand.open(voice, "乙") { Model("乙").also { order += "开 乙" } }
        assertEquals(listOf("关 甲", "开 乙"), order)
    }

    /** 从最后一次用完算起满一分钟才关；中间又用过，前面定的钟不算数。 */
    @Test fun aQuietMinuteClosesEverythingOnce() {
        trial("小鲸")
        clock.pass(50_000)
        assertTrue(trial("小鲸").third)
        clock.pass(59_999)
        assertEquals("前一次的钟早就到了，不该关", 2, shelf.size)
        assertTrue(made.all { it.open })
        clock.pass(1)
        assertEquals(0, shelf.size)
        assertTrue(made.none { it.open })
        clock.pass(600_000)
        assertFalse("关掉以后要重新加载", trial("小鲸").third)
    }

    /** 正在用的那一份不在架子上，钟到了碰不到它，用完照样放回来；没拿的那一份到点就关。 */
    @Test fun whatIsInUseIsNeverClosedByTheClock() {
        val rest = trial("小鲸").second
        val hand = WarmHand(shelf)
        val a = hand.open(ear, "耳朵") { model("不该开") }
        clock.pass(300_000)
        assertTrue(a.open && !rest.open)
        hand.keep = true
        hand.done(a) { it.close() }
        hand.end()
        assertEquals(1, shelf.size)
        assertSame(a, shelf.take(ear, "耳朵"))
    }

    /** 正用着的时候有人要用声音、急停、内存吃紧：手里的接着用完，用完就关，不再放回来占着。 */
    @Test fun whatWasInHandWhenTheShelfWasEmptiedDoesNotComeBack() {
        trial("小鲸")
        val hand = WarmHand(shelf)
        val a = hand.open(ear, "耳朵") { model("不该开") }
        shelf.drop()
        clock.pass(0)
        val b = hand.open(voice, "小鲸") { model("后开的") }
        assertTrue("拿在手里的不能半路关掉", a.open && b.open)
        hand.keep = true
        for (each in listOf(a, b)) hand.done(each) { it.close() }
        hand.end()
        assertEquals(0, shelf.size)
        assertTrue(made.none { it.open })
        assertFalse(trial("小鲸").third)
        assertTrue("下一次又能接着用", trial("小鲸").third)
    }

    /** 做到一半出错、被取消的，模型都关掉，连架子上还没轮到用的也不留。 */
    @Test fun aFailedTrialLeavesNothingBehind() {
        trial("小鲸")
        val hand = WarmHand(shelf)
        val a = hand.open(ear, "耳朵") { model("不该开") }
        hand.done(a) { it.close() }
        hand.end()
        clock.pass(0)
        assertEquals(0, shelf.size)
        assertTrue(made.none { it.open })
        trial("小鲸", good = false)
        assertEquals(0, shelf.size)
        assertTrue(made.none { it.open })
    }

    /** 实时变声和转换文件没有架子：每次现开、用完就关，和原来一样。 */
    @Test fun withoutAShelfNothingIsKept() {
        val first = trial("小鲸", on = null)
        val second = trial("小鲸", on = null)
        assertFalse(second.third)
        assertNotSame(first.second, second.second)
        assertTrue(made.none { it.open })
        // 不是从这里开的，做成了也照样关。
        val stranger = Model("外来的")
        WarmHand(shelf).apply { keep = true }.done(stranger) { it.close() }
        assertFalse(stranger.open)
        assertEquals(0, shelf.size)
    }

    /** 放着的生成器还占着额度；一放掉额度就回来，实时变声才开得起来。 */
    @Test fun theQuotaComesBackWithTheGenerator() {
        val budget = GeneratorBudget()
        val spot = WarmShelf.Spot<OwnedGenerator<Model>?>()
        fun go(): WarmHand {
            val hand = WarmHand(shelf)
            val owner = hand.open(spot, "小鲸") { OwnedGenerator.reserve(budget, "base", 0L, closer = { m: Model -> m.close() }) { model("小鲸") } }
            hand.keep = true
            hand.done(checkNotNull(owner)) { it.close() }
            return hand
        }
        go()
        assertEquals(1, budget.active)
        assertTrue(go().warm)
        assertEquals("接着用不多占一份", 1, budget.active)
        assertEquals(1, budget.peak)
        shelf.drop()
        shelf.drop()
        clock.pass(600_000)
        assertEquals(0, budget.active)
        assertEquals(listOf(1), made.map { it.closes.get() })
        // 额度让别的全占了：开不出来就是没有，也不往架子上放空的。
        val all = List(GeneratorBudget.MAX) { budget.tryAcquire("别人") }
        val none = WarmHand(shelf).open(spot, "小鲸") { OwnedGenerator.reserve(budget, "base", 0L, closer = { m: Model -> m.close() }) { model("不该开") } }
        assertEquals(null, none)
        assertEquals(0, shelf.size)
        all.forEach(budget::release)
    }

    /** 用应用里真的那个架子和真的会话租约：只有 AI 自己接着试才留着，别人一来就放。 */
    @Test fun anyoneElseTakingTheVoicePathEmptiesTheShelf() {
        fun put() = Model("留着的").also { model -> WarmShelf.trial.put(voice, "小鲸", model) { model.close() } }
        val kept = put()
        checkNotNull(PreviewSession.acquireExclusiveLease(PreviewSession.AI_HOLDER)).close()
        assertTrue("AI 自己接着试，不放", kept.open)
        assertSame(kept, WarmShelf.trial.take(voice, "小鲸"))

        fun taken(who: String, take: () -> Unit) {
            val model = put()
            take()
            assertEquals("$who：马上就拿不到了", 0, WarmShelf.trial.size)
            until("$who：随后关掉") { !model.open }
        }
        taken("开始变声") { PreviewSession.endIfOwner(checkNotNull(PreviewSession.beginIfNoDiag())) {} }
        taken("变声重新起头") { PreviewSession.endIfOwner(PreviewSession.begin()) {} }
        taken("自检") { checkNotNull(PreviewSession.acquireDiagLease()).close() }
        for (who in listOf(PreviewSession.OFFLINE_HOLDER, PreviewSession.FITTING_HOLDER, PreviewSession.LATENCY_HOLDER, PreviewSession.G0_HOLDER)) {
            taken(who) { checkNotNull(PreviewSession.acquireExclusiveLease(who)).close() }
        }

        // 没抢到的不算：AI 正试着，别人进不来，模型也不动。
        val model = put()
        checkNotNull(PreviewSession.acquireExclusiveLease(PreviewSession.AI_HOLDER)).use {
            assertEquals(null, PreviewSession.beginIfNoDiag())
            assertEquals(null, PreviewSession.acquireExclusiveLease(PreviewSession.OFFLINE_HOLDER))
            assertTrue(model.open && WarmShelf.trial.size == 1)
        }
    }

    /** 一头连着试，一头不停地叫放掉：拿到手的总是开着的，最后每一个都恰好关一次。 */
    @Test fun nobodyEverHoldsAClosedModel() {
        val busy = WarmShelf(keepMs = 1)
        val all = Collections.synchronizedList(ArrayList<Model>())
        val wrong = Collections.synchronizedList(ArrayList<String>())
        val reused = AtomicInteger()
        val rush = thread {
            val random = Random(7)
            repeat(400) {
                busy.drop()
                if (random.nextInt(3) == 0) Thread.sleep(1)
            }
        }
        val random = Random(11)
        repeat(1_500) { n ->
            val hand = WarmHand(busy)
            val role = if (random.nextInt(4) == 0) "晚风" else "小鲸"
            val model = hand.open(voice, role) { Model(role).also { all += it } }
            if (hand.warm) reused.incrementAndGet()
            if (!model.open || model.name != role) wrong += "第 $n 次拿到的是「${model.name}」，开着 ${model.open}"
            hand.keep = random.nextInt(8) != 0
            hand.done(model) { it.close() }
            hand.end()
        }
        rush.join()
        busy.drop()
        assertEquals(emptyList<String>(), wrong)
        until("每一个都关了") { all.all { it.closes.get() == 1 } }
        assertTrue("总有接着用上的", reused.get() > 0)
        assertNotNull(all.firstOrNull())
    }
}
