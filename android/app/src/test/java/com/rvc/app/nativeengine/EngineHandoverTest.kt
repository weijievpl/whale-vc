/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-187：变声中途换引擎。真正怕的几件事：两台一起开、旧的没停就开新的、停止变声时漏掉正在开的那台、换不成就没声音了。 */
class EngineHandoverTest {
    private class Engine(val name: String) {
        override fun toString() = name
    }

    /** 记下每一步，按需要在某一步失败。 */
    private inner class Bench(
        val ready: Boolean = true, val lighterStarts: Boolean = true, val oldStarts: Boolean = true,
        val duringStart: (Bench) -> Unit = {},
    ) : EngineHandover.Ops<Engine> {
        val steps = ArrayList<String>()
        val open = LinkedHashSet<String>().apply { add("原来的") }
        var mostOpen = 1
        val pending = ArrayDeque<() -> Unit>()
        val first = Engine("原来的")
        val seat = EngineHandover(first, this) { pending.add(it) }

        fun work() { while (pending.isNotEmpty()) pending.removeFirst()() }

        override fun prepare(): Boolean = ready.also { steps += "备料" }
        override fun retire(engine: Engine) { steps += "停 $engine"; open.remove(engine.name) }
        override fun create(lighter: Boolean) = Engine(if (lighter) "省电" else "原档")
        override fun start(engine: Engine) {
            steps += "开 $engine"
            open.add(engine.name)
            mostOpen = maxOf(mostOpen, open.size)
            duringStart(this)
            if (engine.name == "省电" && !lighterStarts || engine.name == "原档" && !oldStarts) error("$engine 开不起来")
        }
        override fun abort(engine: Engine) { steps += "作废 $engine"; open.remove(engine.name) }
        override fun adopted(engine: Engine, lighter: Boolean) { steps += "接上 $engine 省=$lighter" }
        override fun kept() { steps += "没动" }
        override fun failed(error: Throwable) { steps += "失败 ${error.message}" }
    }

    @Test fun theOldOneIsGoneBeforeTheNewOneOpens() {
        val bench = Bench()
        assertTrue(bench.seat.switchToLighter { bench.steps += "说一声" })
        assertSame("备料的时候旧的照样出声", bench.first, bench.seat.current)
        bench.work()
        assertEquals(listOf("说一声", "备料", "停 原来的", "开 省电", "接上 省电 省=true"), bench.steps)
        assertEquals("省电", bench.seat.current?.name)
        assertEquals("任何时候都只开着一台", 1, bench.mostOpen)
    }

    @Test fun nothingIsTouchedWhenTheLighterFilesAreMissing() {
        val bench = Bench(ready = false)
        bench.seat.switchToLighter()
        bench.work()
        assertEquals(listOf("备料", "没动"), bench.steps)
        assertSame(bench.first, bench.seat.current)
        assertFalse("声音没停过，断声保护照常", bench.seat.quiet(1L))
    }

    @Test fun aFailedSwitchComesBackToTheOldTier() {
        val bench = Bench(lighterStarts = false)
        bench.seat.switchToLighter()
        bench.work()
        assertEquals(listOf("备料", "停 原来的", "开 省电", "作废 省电", "开 原档", "接上 原档 省=false"), bench.steps)
        assertEquals("原档", bench.seat.current?.name)
        assertEquals(1, bench.mostOpen)
        assertFalse("一次变声只试一回", bench.seat.switchToLighter())
        assertTrue("但还能暂停", bench.seat.pause())
    }

    @Test fun onlyWhenBothFailIsItReported() {
        val bench = Bench(lighterStarts = false, oldStarts = false)
        bench.seat.switchToLighter()
        bench.work()
        assertEquals("失败 原档 开不起来", bench.steps.last())
        assertNull(bench.seat.current)
        assertTrue("一台都没漏在外面", bench.open.isEmpty())
    }

    @Test fun stoppingAtAnyMomentLeavesNothingRunning() {
        val idle = Bench()
        assertSame("没在换：交还给调用方去停", idle.first, idle.seat.close())

        val early = Bench()
        early.seat.switchToLighter()
        assertSame("说了要换但还没动手", early.first, early.seat.close())
        early.work()
        assertEquals(listOf("备料"), early.steps)

        val halfway = Bench(duringStart = { it.seat.close() })
        halfway.seat.switchToLighter()
        halfway.work()
        assertTrue("正在开的那台作废", halfway.open.isEmpty())
        assertFalse("停了就不再接上、不再重开、也不报错", halfway.steps.any { "接上" in it || "原档" in it || "失败" in it })
        assertNull(halfway.seat.current)
        assertFalse(halfway.seat.switchToLighter())
        assertFalse(halfway.seat.pause())
    }

    @Test fun pausingKeepsTheSessionSilentInsteadOfClosingIt() {
        val bench = Bench()
        assertTrue(bench.seat.pause())
        assertNull("立刻就没有引擎可喂", bench.seat.current)
        bench.work()
        assertEquals(listOf("停 原来的"), bench.steps)
        assertTrue("过多久都不算断声", bench.seat.quiet(0L) && bench.seat.quiet(Long.MAX_VALUE))
        assertFalse(bench.seat.pause())
        assertFalse(bench.seat.switchToLighter())
        assertNull(bench.seat.close())
        assertFalse("停了以后照常判断", bench.seat.quiet(1L))
    }

    /** 换的那几秒没有声音是正常的；一直换不完就是真坏了，断声保护要能接手。 */
    @Test fun theQuietSpellHasALimit() {
        val bench = Bench()
        assertFalse(bench.seat.quiet(5L))
        bench.seat.switchToLighter()
        val from = 7_000_000_000L
        assertTrue(bench.seat.quiet(from))
        assertTrue(bench.seat.quiet(from + EngineHandover.SWITCH_LIMIT_NS - 1))
        assertFalse(bench.seat.quiet(from + EngineHandover.SWITCH_LIMIT_NS))
        bench.work()
        assertFalse("接上以后又归断声保护管", bench.seat.quiet(from))
    }

    /** 用真线程：开到一半时停止变声，正在加载的那台必须被叫停。 */
    @Test fun closingFromAnotherThreadInterruptsTheOneThatIsLoading() {
        val loading = CountDownLatch(1)
        val aborted = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val ops = object : EngineHandover.Ops<Engine> {
            override fun prepare() = true
            override fun retire(engine: Engine) = Unit
            override fun create(lighter: Boolean) = Engine("新的")
            override fun start(engine: Engine) {
                loading.countDown()
                check(aborted.await(5, TimeUnit.SECONDS)) { "没人叫停" }
                error("被叫停")
            }
            override fun abort(engine: Engine) = aborted.countDown()
            override fun adopted(engine: Engine, lighter: Boolean) { throw AssertionError("不该接上") }
            override fun kept() = Unit
            override fun failed(error: Throwable) { throw AssertionError("停止不是失败", error) }
        }
        val seat = EngineHandover(Engine("旧的"), ops) { work -> thread { work(); finished.countDown() } }
        assertTrue(seat.switchToLighter())
        assertTrue(loading.await(5, TimeUnit.SECONDS))
        assertNull(seat.close())
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertNull(seat.current)
    }
}
