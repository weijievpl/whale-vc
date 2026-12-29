/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.nativeengine.FastAdmission.Timing
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-189：快速声码器什么时候用、什么时候退回原来的 8 位模型、诊断报告怎么说。 */
class FastVoiceTest {
    private fun reject(fast: Long, base: Long, block: Int = 300, loudness: Float = 0.1f, reference: Float = 0.1f, problem: String? = null) =
        FastAdmission.reject(problem, Timing(fast, base), block, loudness, reference)

    @Test fun itMustBeSoundLoudEnoughAndReallyFaster() {
        assertNull(reject(35, 70))
        assertNull(reject(170, 620))
        assertEquals("有非数", reject(35, 70, problem = "有非数"))
        assertNull("还是算不完一段，也比退回更慢的那个强", reject(420, 800))
        assertTrue(reject(700, 650)!!.contains("没有原来的 650 ms 快"))
        assertNotNull("比原来慢，又占掉半段以上", reject(200, 180))
        assertNull("本来就只要几十毫秒，差一点不计较", reject(40, 38))
        assertTrue(reject(35, 70, loudness = 0.02f)!!.contains("响度"))
        assertTrue(reject(35, 70, loudness = 0.5f)!!.contains("响度"))
        assertTrue("算出来是非数也拦得住", reject(35, 70, loudness = Float.NaN)!!.contains("响度"))
        assertNull("原来的模型也没出声，就没法比响度", reject(35, 70, loudness = 0.02f, reference = 0f))
    }

    /** T-192：NPU 开关开着但没用起来，不该再挡着快速声码器。 */
    @Test fun onlyAnExperimentThatIsReallyRunningKeepsItOut() {
        fun barred(live: Boolean = true, npu: Boolean = false, precise: Boolean = false, locked: Boolean = true, rate: Int = 48_000) =
            FastAdmission.barred(live, npu, precise, locked, rate)
        assertNull(barred())
        assertTrue(barred(npu = true)!!.contains("NPU"))
        assertTrue(barred(precise = true)!!.contains("高精度"))
        assertNotNull(barred(live = false))
        assertNotNull(barred(locked = false))
        assertNotNull(barred(rate = 40_000))
    }

    @Test fun itStaysClosedWhenThePhoneIsShortOfMemory() {
        assertNull(FastAdmission.crowded(FastAdmission.FREE_BYTES))
        assertTrue(FastAdmission.crowded(120L shl 20)!!.contains("120 MB"))
        assertNotNull(FastAdmission.crowded(0L))
    }

    @Test fun theVerdictIsRememberedForThisPhoneTierAndVersionOnly() {
        val setup = "M2/57/STANDARD/35/2+2"
        val saved = FastAdmission.remember(setup, Timing(35, 70))
        assertEquals(Timing(35, 70), FastAdmission.recall(saved, setup)!!.timing)
        assertNull(FastAdmission.recall(saved, "M2/58/STANDARD/35/2+2"))
        for (broken in listOf(null, "", "35", "35|70", "x|70|$setup", "35|x|$setup")) assertNull("$broken", FastAdmission.recall(broken, setup))
        val failed = FastAdmission.recall(FastAdmission.rememberFailure(setup, "算出了|非数\n第二行"), setup)!!
        assertNull(failed.timing)
        assertEquals("算出了 非数", failed.failure)
        assertNull(FastAdmission.recall(FastAdmission.rememberFailure(setup, "非数"), "别的手机"))
    }

    @Test fun theReportNamesTheRouteTheTimesAndTheReason() {
        val report = SynthReport()
        assertTrue(report.describe(), report.describe().startsWith("QDQ_INT8"))
        report.started(Timing(35, 70), "2 条线程，cpu6-7")
        report.block(continued = false, frontNs = 10_000_000L, decodeNs = 30_000_000L)
        repeat(3) { report.block(continued = true, frontNs = 10_000_000L, decodeNs = 30_000_000L) }
        val on = report.describe()
        for (part in listOf("FAST_CONV_FP16", "2 条线程，cpu6-7", "接着上一块算：开", "快速 35 ms，原来 70 ms", "10.0 ms", "30.0 ms", "接上 3 块", "从头算 1 块")) assertTrue("$on 里没有 $part", on.contains(part))

        report.refused(SynthReport.fallback(RouteController.Reason.HARD_ERROR, "算出了非数"))
        val off = report.describe()
        assertFalse(report.inUse)
        for (part in listOf("QDQ_INT8", "接着上一块算：关", "算错了（算出了非数）", "快速 35 ms，原来 70 ms")) assertTrue("$off 里没有 $part", off.contains(part))
        assertEquals("每种原因说法不同", RouteController.Reason.entries.size + 1, (RouteController.Reason.entries + null).map { SynthReport.fallback(it, null) }.toSet().size)

        report.started(Timing(40, 80), "1 条线程")
        assertFalse("换了音色重新数", report.describe().contains("从头算"))
    }

    // ---- 变声中 ----

    private class Bench {
        val h = 300L
        val now = AtomicLong(1_000L)
        val report = SynthReport()
        val statuses = java.util.concurrent.CopyOnWriteArrayList<String>()
        lateinit var route: RouteGeneration<String>
        val sup: RouteSupervisor<String> = RouteSupervisor(
            h, 3_600_000L, onCpuInUse = { report.refused(SynthReport.fallback(route.lastReason, "非数")) }, onStatus = { statuses += it }, nowMs = { now.get() },
        )
        val synth = RouteSynth()

        init {
            check(sup.install(sup.newTicket(), { true }, adopt = { CandidateLease("fast") {} }, kind = CandidateKind.FAST) { route = it })
            report.started(Timing(170, 620), "1 条线程")
        }

        /** 合成一块，返回用的是哪条路。 */
        fun block(seq: Long, synthMs: Long, fast: () -> FloatArray = { floatArrayOf(1f) }): String {
            val y = synth.produce(route, seq, { now.get() }, { _: String -> fast().also { now.addAndGet(synthMs) } }, {}) { floatArrayOf(0f) }!!
            synth.delivered(route, complete = synth.claim(seq))
            if (synth.fromCandidate) {
                val blamed = FastAdmission.blames(synthMs.toFloat(), report.timing.baseMs)
                route.slots.write(seq, route.epoch, synthMs.toFloat(), 0f, 0f, 1, 0L, voiced = blamed, hardError = false)
            }
            sup.tick()
            return if (y[0] == 1f) "快速" else "原来"
        }
    }

    @Test fun aSlowPhoneKeepsTheFasterOfTheTwo() {
        val b = Bench()
        try {
            for (seq in 1L..8L) assertEquals("发烫变慢了，可还是比原来的 620 ms 快", "快速", b.block(seq, 400))
            assertTrue(b.report.inUse)
        } finally {
            b.sup.stop()
        }
    }

    @Test fun slowerThanTheOldModelGoesBackAndSaysWhy() {
        val b = Bench()
        try {
            val used = (1L..12L).map { b.block(it, 595L + 10L * it) }
            assertEquals("开头还是快速的", "快速", used.first())
            assertEquals("换回以后不再来回跳", "原来", used.last())
            assertEquals(1, used.zipWithNext().count { (a, c) -> a != c })
            assertFalse(b.report.inUse)
            assertTrue(b.report.describe(), b.report.describe().contains("变声中换回来了"))
            assertTrue(b.statuses.toString(), b.statuses.any { it.contains("快速声码器") && it.contains("原来的 8 位模型") })
        } finally {
            b.sup.stop()
        }
    }

    @Test fun aBadBlockIsRedoneByTheOldModelInTheSameBlock() {
        val b = Bench()
        try {
            assertEquals("快速", b.block(1, 170))
            assertEquals("算错的这一块当场用原来的补上", "原来", b.block(2, 170) { throw NativeDecoder.Failed(DecoderNative.NOT_FINITE) })
            assertEquals("原来", b.block(3, 170))
            assertTrue(b.report.describe(), b.report.describe().contains("算错了（非数）"))
            assertTrue(NativeDecoder.Failed(DecoderNative.NOT_FINITE).message!!.contains("半精度"))
        } finally {
            b.sup.stop()
        }
    }

    @Test fun helpersStayOnBigCores() {
        val dimensity1080 = (0..5).map { CpuCore(it, 2_000_000L) } + listOf(CpuCore(6, 2_600_000L), CpuCore(7, 2_600_000L))
        val plan = CpuTopology.planHomogeneousStages(dimensity1080)
        assertEquals("两颗大核都用上", CpuTopology.DecoderCrew(listOf(6, 7), 2), CpuTopology.decoderCrew(dimensity1080, plan.synCores, plan.synThreads))
        assertEquals("用户自己指定一条就一条", CpuTopology.DecoderCrew(plan.synCores, 1), CpuTopology.decoderCrew(dimensity1080, plan.synCores, 1, exact = true))
        for (wanted in 1..8) CpuTopology.decoderCrew(dimensity1080, plan.synCores, wanted).let {
            assertTrue("要 $wanted 条也只给大核：$it", it.workers in 1..2 && it.cores.all { id -> id >= 6 } && it.cores.size >= it.workers)
        }
        val sm8750 = (0..5).map { CpuCore(it, 3_532_800L) } + (6..7).map { CpuCore(it, 4_320_000L) }
        assertEquals(CpuTopology.DecoderCrew(listOf(6, 7), 2), CpuTopology.decoderCrew(sm8750, listOf(6, 7), 2))
        assertEquals("自己那一簇不够才用别的大核", 8, CpuTopology.decoderCrew(sm8750, listOf(6, 7), 4).cores.size)
        assertEquals("读不到核心信息就不绑，最多两条", CpuTopology.DecoderCrew(emptyList(), 2), CpuTopology.decoderCrew(emptyList(), emptyList(), 4))
    }
}
