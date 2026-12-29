/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-187：算不完时一步一步让，算得完时一步都不让。每个用例把一段一段的用时喂进去，看它什么时候让、让什么。 */
class OverloadReliefTest {
    private val block = 300

    private class Run(budget: Int, ask: (Relief) -> ReliefReply = { ReliefReply.TAKEN }, applies: (Relief) -> Boolean = { true }) {
        val log = ReliefLog()
        val relief = OverloadRelief(budget, log, ask, applies)
        val steps = ArrayList<Pair<Int, Relief>>()
        var fed = 0
        var lost = 0L

        fun feed(times: Int, workMs: Long, loseEvery: Int = 0) = apply {
            repeat(times) {
                fed++
                if (loseEvery > 0 && fed % loseEvery == 0) lost++
                relief.onBlock(workMs, lost)?.let { step -> steps += fed to step }
            }
        }
    }

    @Test fun aPhoneThatKeepsUpGivesUpNothing() {
        assertTrue(Run(block).feed(400, 250L).steps.isEmpty())
        assertTrue("正好用满一段也还跟得上", Run(block).feed(400, 300L).steps.isEmpty())
        val spiky = Run(block)
        repeat(40) { spiky.feed(6, 200L).feed(2, 900L) }
        assertTrue("偶尔慢一下不算：看的是中位数", spiky.steps.isEmpty())
    }

    @Test fun stepsComeInOrderAndEachOnlyOnce() {
        val run = Run(block).feed(400, 390L)
        assertEquals(Relief.entries.toList(), run.steps.map { it.second })
        assertEquals("连着两次都跟不上才让第一步", 2 * OverloadRelief.WINDOW, run.steps[0].first)
        val gaps = run.steps.zipWithNext { a, b -> b.first - a.first }
        assertEquals("让完先等它见效，再看够两次", OverloadRelief.SETTLE + 2 * OverloadRelief.WINDOW, gaps[0])
        assertEquals("暂停要看得更久", OverloadRelief.SETTLE + OverloadRelief.PAUSE_WINDOWS * OverloadRelief.WINDOW, gaps.last())
    }

    @Test fun whatThisPhoneCannotGiveUpIsSkipped() {
        val run = Run(block) { it == Relief.POWER_SAVE || it == Relief.PAUSE }.feed(400, 390L)
        assertEquals(listOf(Relief.POWER_SAVE, Relief.PAUSE), run.steps.map { it.second })
    }

    /** T-189：刚换音色、快速声码器还没备好的那几秒跑的是更慢的旧模型，不能让这部手机白白让出降噪和档位。 */
    @Test fun waitingForTheFastDecoderAfterASwapDoesNotCount() {
        val run = Run(block).feed(OverloadRelief.WINDOW, 390L)
        repeat(30) { run.lost++; assertNull(run.relief.onBlock(900L, run.lost, waiting = true)) }
        assertTrue(run.feed(100, 250L).steps.isEmpty())

        val still = Run(block)
        repeat(30) { still.relief.onBlock(900L, 0L, waiting = true) }
        still.feed(100, 900L)
        assertEquals("备好以后还是跟不上，照样从头看够一轮再让", OverloadRelief.WINDOW to Relief.LIGHT_DENOISE, still.steps.first())
    }

    @Test fun oneSlowSpellIsForgiven() {
        val run = Run(block)
        repeat(20) { run.feed(OverloadRelief.WINDOW, 390L).feed(OverloadRelief.WINDOW, 200L) }
        assertTrue("慢一阵又好了，不攒着算旧账", run.steps.isEmpty())
    }

    @Test fun farBehindActsAtOnce() {
        assertEquals("慢出一半：第一次看到就让", OverloadRelief.WINDOW, Run(block).feed(60, 460L).steps.first().first)
        val warned = Run(block)
        warned.relief.expectTrouble()
        assertEquals("试跑时就算不完：也是第一次就让", OverloadRelief.WINDOW, warned.feed(60, 330L).steps.first().first)
        val fine = Run(block)
        fine.relief.expectTrouble()
        assertTrue("试跑说不行、真用起来却跟得上：不让", fine.feed(200, 200L).steps.isEmpty())
    }

    @Test fun droppedBlocksCountWhenTheMarginIsGone() {
        assertTrue("用时还宽裕，丢的那几段另有原因", Run(block).feed(200, 200L, loseEvery = 2).steps.isEmpty())
        val tight = Run(block).feed(60, 285L, loseEvery = 3)
        assertEquals("用时压着线、又一直在丢：算跟不上", Relief.LIGHT_DENOISE, tight.steps.first().second)
    }

    /** 整个停掉是最后一招：只慢一点点时，偶尔断一下也比没有声音强。 */
    @Test fun aLittleSlowNeverStopsTheVoice() {
        val run = Run(block).feed(2_000, 320L)
        assertEquals(Relief.entries - Relief.PAUSE, run.steps.map { it.second })
    }

    @Test fun silenceIsNotEvidence() {
        val run = Run(block)
        repeat(30) { run.feed(7, 390L).feed(50, 0L) }
        val talked = run.steps.first().first
        assertTrue("没说话的段落不计数，也不清掉前面看到的", talked in 57..180)
        assertNull("一直没人说话就一直不动", Run(block).also { it.feed(500, 0L) }.steps.firstOrNull())
    }

    /** T-196：说「现在不行」的那一步不算用掉，下一轮还慢就再问；说「这次都不行」的跳过，去看下一步。 */
    @Test fun onlyAStepThatWasReallyTakenIsSpent() {
        var busy = true
        val asked = ArrayList<Relief>()
        val run = Run(block, ask = {
            asked += it
            when {
                it == Relief.POWER_SAVE -> ReliefReply.NEVER
                it == Relief.PAUSE && busy -> ReliefReply.LATER
                else -> ReliefReply.TAKEN
            }
        }) { it >= Relief.POWER_SAVE }
        run.feed(200, 390L)
        assertTrue("一步都没让出去", run.steps.isEmpty())
        assertEquals("做不到的只问一次", 1, asked.count { it == Relief.POWER_SAVE })
        assertTrue("现在不行的一直记着", asked.count { it == Relief.PAUSE } > 5)
        assertTrue("没做的不写进报告", run.log.describe().endsWith("没有退让"))
        busy = false
        run.feed(OverloadRelief.WINDOW, 390L)
        assertEquals("腾出手来马上就做", listOf(Relief.PAUSE), run.steps.map { it.second })
    }

    /** T-191 的反例原样重放：第 8 段答应换省电档，还在备料时要暂停，随后没换成。以后一直跟不上，最后要停得下来。 */
    @Test fun aFailedSwitchDoesNotUseUpThePause() {
        val work = ArrayDeque<() -> Unit>()
        val log = ReliefLog()
        val told = ArrayList<String>()
        val seat = EngineHandover("旧的", object : EngineHandover.Ops<String> {
            override fun prepare() = false
            override fun retire(engine: String) = true.also { told += "停" }
            override fun create(lighter: Boolean) = throw AssertionError("备料都没成，不该开")
            override fun start(engine: String) = Unit
            override fun abort(engine: String) = Unit
            override fun onAir(engine: String?) = Unit
            override fun adopted(engine: String, lighter: Boolean) = Unit
            override fun kept() { told += "没换成"; log.undone(Relief.POWER_SAVE) }
            override fun stuck() = Unit
            override fun failed(error: Throwable) = Unit
        }) { work += it }
        val relief = OverloadRelief(block, log, ask = { if (it == Relief.PAUSE) seat.pause() else seat.switchToLighter() }) { it >= Relief.POWER_SAVE }
        val taken = ArrayList<Pair<Int, Relief>>()
        fun feed(range: IntRange) { for (i in range) relief.onBlock(480L, 0L)?.let { taken += i to it } }
        feed(1..60)
        assertEquals("还在备料，暂停没有被当成做过了", listOf(8 to Relief.POWER_SAVE), taken)
        while (work.isNotEmpty()) work.removeFirst()()
        assertEquals("旧的", seat.current)
        feed(61..160)
        assertEquals(listOf(Relief.POWER_SAVE, Relief.PAUSE), taken.map { it.second })
        assertTrue("在下一轮就停下来", taken.last().first <= 60 + 2 * OverloadRelief.WINDOW)
        assertTrue(seat.paused)
        while (work.isNotEmpty()) work.removeFirst()()
        assertEquals(listOf("没换成", "停"), told)
        val report = log.describe()
        assertTrue(report, "「换 0.5 秒省电档」（160%，刚丢 0 段，没做成）" in report && report.count { it == '「' } == 2 && report.split("没做成").size == 2)
    }

    /** 「没做成」在另一条线程上，可能比「答应了」记得还早。 */
    @Test fun aFailureThatArrivesFirstIsStillWrittenDown() {
        val log = ReliefLog()
        val quick = OverloadRelief(block, log, ask = { log.undone(it); ReliefReply.TAKEN }) { it == Relief.POWER_SAVE }
        repeat(8) { quick.onBlock(480L, 0L) }
        assertTrue(log.describe(), log.describe().endsWith("没做成）"))
    }

    @Test fun theReportTellsWhatWasGivenUpAcrossEngines() {
        val log = ReliefLog()
        assertEquals("没有试跑 · 最近一次看：用时中位占一段的 — · 没有退让", log.describe())
        log.fit = "真模型试跑 450 ms / 一段 300 ms（OVER）"
        val first = OverloadRelief(300, log) { it == Relief.POWER_SAVE }
        repeat(8) { first.onBlock(450L, 1L) }
        val second = OverloadRelief(500, log) { it == Relief.PAUSE }
        repeat(8) { second.onBlock(450L, 0L) }
        assertEquals(
            "真模型试跑 450 ms / 一段 300 ms（OVER） · 最近一次看：用时中位占一段的 90% · 已退让：第 8 段「换 0.5 秒省电档」（150%，刚丢 1 段）",
            log.describe(),
        )
    }
}
