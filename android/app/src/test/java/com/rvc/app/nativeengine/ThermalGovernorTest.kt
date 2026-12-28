package com.rvc.app.nativeengine

import java.io.File
import java.util.Random
import kotlin.math.exp
import kotlin.math.max
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-142：手机发烫时先省算力。热状态与用时都是造出来的；真机上多久会热、省下多少，要等真机验证。 */
class ThermalGovernorTest {
    private class Lever(override val label: String, var there: Boolean = true) : HeatLever {
        var on = false
        var told = 0
        override fun applies() = there
        override fun ease(on: Boolean) {
            this.on = on
            told++
        }
    }

    /** 每块 300 ms 的一场变声；[work] 给出这一块的用时，0 = 停顿。 */
    private class Session(val levers: List<Lever> = listOf(Lever("甲"), Lever("乙"))) {
        val governor = ThermalGovernor(300, levers)
        var now = 0L
        val depth: Int get() = levers.count { it.on }
        /** 秒 → 省着几样。 */
        val switches = ArrayList<Pair<Long, Int>>()

        fun run(seconds: Int, work: (Long) -> Int) {
            val until = now + seconds * 1000L
            while (now < until) {
                now += 300
                val before = depth
                governor.onBlock(now, work(now).toLong())
                if (depth != before) switches.add(now / 1000 to depth)
            }
        }
    }

    private fun note(text: String) = HostNativeBuild.note("[T-142 发热调度] $text")

    @Test fun aCoolPhoneIsLeftAlone() {
        val s = Session()
        val r = Random(1)
        s.run(3600) { (170 * exp(.1 * r.nextGaussian())).toInt() }
        assertEquals(emptyList<Any>(), s.switches)
        assertFalse(s.levers.any { it.on })
        assertTrue(s.governor.describe(), s.governor.describe().contains("没在省 · 切换 0 次"))
    }

    /** 报热十秒后先省第一样，再热一分半才省第二样；凉下来稳住一分钟，倒着还。 */
    @Test fun heatTakesOneThingAtATimeAndGivesThemBackInReverse() {
        val s = Session()
        s.governor.status = 2
        s.run(60) { 170 }
        assertTrue("先省的是第一样", s.levers[0].on && !s.levers[1].on)
        s.run(300) { 170 }
        assertEquals(2, s.depth)
        s.governor.status = 0
        s.run(65) { 170 }
        assertTrue("后省的先还", s.levers[0].on && !s.levers[1].on)
        s.run(300) { 170 }
        assertEquals(listOf(1, 2, 1, 0), s.switches.map { it.second })
        val at = s.switches.map { it.first }
        assertTrue("$at", at[0] in 9..12 && at[1] - at[0] in 90..96 && at[2] in 419..426 && at[3] - at[2] in 60..70)
        assertTrue(s.governor.describe(), s.governor.describe().contains("还回「甲」（热状态 0，p95 56%"))
    }

    @Test fun severeHeatDoesNotWait() {
        val s = Session()
        s.governor.status = 3
        s.run(60) { 170 }
        assertEquals(listOf(1, 2), s.switches.map { it.second })
        assertTrue("${s.switches}", s.switches[0].first <= 6 && s.switches[1].first <= 21)
    }

    /** 热状态在两级之间来回跳一小时：无论跳得多勤，切换不超过 6 次。 */
    @Test fun aFlickeringStatusDoesNotFlap() {
        val counts = listOf(20, 100, 300, 600).associateWith { period ->
            val s = Session()
            val r = Random(3)
            s.run(3600) { now ->
                s.governor.status = if ((now / (period * 1000)) % 2 == 1L) 2 else 1
                (170 * exp(.1 * r.nextGaussian())).toInt()
            }
            s.switches.size
        }
        note("热状态每 N 秒跳一次、跳一小时，切换次数：$counts")
        assertTrue("$counts", counts.values.all { it in 1..6 } && counts.getValue(20) <= 2)
    }

    /** 系统一直不报热，但越算越慢：在第一次超时之前就开始省。 */
    @Test fun workThatKeepsClimbingIsCaughtBeforeAnythingIsLate() {
        val s = Session()
        val r = Random(4)
        var late = 0L
        var i = 0
        s.run(600) { now ->
            val ms = ((150 + i++ * .06) * exp(.08 * r.nextGaussian())).toInt()
            if (ms > 300 && late == 0L) late = now / 1000
            ms
        }
        note("用时一直往上爬：第 ${s.switches.first().first} 秒开始省，不管的话第 $late 秒第一次超时")
        assertTrue(s.switches.first().first + 60 < late)
    }

    /** 因为算得慢才省的，看到省出来的那一点不算好转；真的快下来才还。 */
    @Test fun whatWasSavedByEasingIsNotMistakenForRecovery() {
        val s = Session()
        val r = Random(5)
        fun ms(base: Int) = (base * (1 - .1 * s.depth) * exp(.1 * r.nextGaussian())).toInt()
        s.run(3600) { ms(225) }
        assertEquals("一小时里只往上走", listOf(1, 2), s.switches.map { it.second })
        s.run(900) { ms(130) }
        assertEquals(listOf(1, 2, 1, 0), s.switches.map { it.second })
    }

    /** 还回去不久又热：下一次多等一倍再还，最多十分钟。 */
    @Test fun aRelapseWaitsTwiceAsLong() {
        val s = Session(listOf(Lever("甲")))
        val waits = ArrayList<Long>()
        repeat(5) {
            s.governor.status = 2
            s.run(100) { 150 }
            assertEquals(1, s.depth)
            s.governor.status = 0
            val from = s.now
            while (s.depth > 0 && s.now - from < 2_000_000) s.run(1) { 150 }
            waits.add((s.now - from) / 1000)
        }
        assertEquals("$waits", listOf(60, 120, 240, 480, 600), waits.map { (it / 20 * 20).toInt() })
    }

    /** 停顿时没有新的用时：旧的「慢」不能当成现在的，但手机在停顿里凉下来照样算数。 */
    @Test fun aPauseIsNeitherSlowNorForgotten() {
        val s = Session()
        s.run(18) { 250 }
        assertEquals(1, s.depth)
        s.run(600) { 0 }
        assertEquals("不会越停越省", listOf(1), s.switches.map { it.second })
        val hot = Session()
        hot.governor.status = 2
        hot.run(30) { 170 }
        assertEquals(1, hot.depth)
        hot.governor.status = 0
        hot.run(120) { 0 }
        assertEquals("停顿里凉下来就还", 0, hot.depth)
    }

    @Test fun onlyThingsThatAreOnCanBeEased() {
        val s = Session(listOf(Lever("甲", there = false), Lever("乙")))
        s.governor.status = 3
        s.run(300) { 170 }
        assertTrue(!s.levers[0].on && s.levers[1].on)
        val none = Session(listOf(Lever("甲", there = false)))
        none.governor.status = 3
        none.run(300) { 280 }
        assertEquals(0, none.depth)
        assertTrue(none.governor.describe(), none.governor.describe().contains("这套设置没有可以临时省的"))
        val off = Session()
        off.governor.enabled = false
        off.governor.status = 3
        off.run(300) { 280 }
        assertEquals(0, off.depth)
        assertEquals("关（对照）", off.governor.describe())
    }

    /** 会话交接时别处会把省电请求清掉：调度器每次都按自己的账再说一遍，最多差五秒。 */
    @Test fun theLeversAreToldAgainAtEveryLook() {
        val s = Session()
        s.governor.status = 3
        s.run(30) { 170 }
        assertEquals(2, s.depth)
        s.levers[1].on = false
        s.run(6) { 170 }
        assertTrue(s.levers[1].on)
    }

    /** 粗略的发热模型压一小时。模型的数是猜的，只用来看调度稳不稳，不代表真机省多少。 */
    @Test fun anHourInAHotHandStaysCalm() {
        fun hour(ambient: Double, base: Int, load: Double, on: Boolean): Triple<Int, Int, Double> {
            val s = Session()
            s.governor.enabled = on
            val r = Random(7)
            var t = ambient
            var status = 0
            var late = 0
            s.run(3600) {
                t += (ambient + load - 2.5 * s.depth - t) * .3 / 400
                val level = LIMITS.indexOfLast { t >= it }
                if (level > status || t < LIMITS[status] - 1) status = level
                s.governor.status = status
                val ms = (base * (1 + max(0.0, t - 41) * .05) * (1 - .1 * s.depth) * exp(.1 * r.nextGaussian())).toInt()
                if (ms > 300) late++
                ms
            }
            return Triple(s.switches.size, late, t)
        }
        for ((name, a, base, load) in listOf(Case("春秋开黑", 28.0, 170, 16.0), Case("夏天开黑", 33.0, 170, 15.0), Case("本来就慢", 25.0, 225, 10.0))) {
            val off = hour(a, base, load, false)
            val on = hour(a, base, load, true)
            note("$name 一小时（发热模型是猜的）：切换 ${on.first} 次，超时块 ${off.second} → ${on.second}，温度 ${"%.1f".format(off.third)} → ${"%.1f".format(on.third)}")
            assertTrue("$name 切换 ${on.first} 次", on.first in 1..10)
            assertTrue("$name 超时 ${off.second} → ${on.second}", on.second <= off.second && on.second == 0)
        }
    }

    private data class Case(val name: String, val ambient: Double, val base: Int, val load: Double)

    @Test fun watchingCostsNothing() {
        val s = Session()
        val r = Random(6)
        val work = IntArray(4096) { (170 * exp(.1 * r.nextGaussian())).toInt() }
        var now = 0L
        fun blocks(n: Int) = repeat(n) { now += 300; s.governor.onBlock(now, work[it and 4095].toLong()) }
        blocks(20_000)
        repeat(30) { HotPathSignals.allocatedBytes() }
        val before = HotPathSignals.allocatedBytes()
        blocks(4_000)
        val used = HotPathSignals.allocatedBytes() - before
        assertTrue("4000 块（含 240 次判断）用掉 $used 字节", used < 2_048)
    }

    /** 「省着」与「跟不上」是两回事：前者还得回来，后者整场不变。 */
    @Test fun theLongWindowCanBeEasedAndGivenBack() {
        val hop = NativeEngineConfig.Tier.LONG_CONTEXT.blockSamples
        val long = LongHubertWindow(NativeRvcEngine.MAX_IN_FLIGHT, live = true)
        val window = FloatArray(LongHubertWindow.SAMPLES)
        assertTrue(long.health.applies())
        long.health.ease(true)
        assertNull("引擎随即用平时的长度", long.input(window, hop))
        assertEquals("HuBERT 听 1.02 秒（手机发热，先省着）", long.health.describe())
        assertFalse("省着的时候不会再触发「跟不上」", (0 until 50).any { long.health.onBlock(800_000_000L, hop) })
        long.health.ease(false)
        assertTrue(long.input(window, hop) != null)
        assertEquals("HuBERT 听 1.52 秒", long.health.describe())
        long.health.shorten("这份模型不收更长的输入")
        assertFalse("已经整场缩短的没得省", long.health.applies())
        long.health.ease(true)
        long.health.ease(false)
        assertNull(long.input(window, hop))
        assertFalse("文件转换不省", LongHubertWindow(1, live = false).health.applies())
    }

    @Test fun theEngineWatchesEveryBlockAndTheReportShowsIt() {
        fun src(path: String) = File("src/main/java/com/rvc/app/$path").readText().replace("\r\n", "\n")
        val engine = src("nativeengine/NativeRvcEngine.kt")
        assertTrue("只在实时变声里", engine.contains("private val thermal = if (config.purpose == GeneratorPurpose.LIVE) {\n"))
        assertTrue("先省前文，再省降噪", engine.contains("listOfNotNull(longHubert?.health, com.rvc.app.AiDenoiseHeatLever)"))
        assertTrue(engine.contains("record(featMs, lastSynMs, lag, monoLag, blockMs, slow)\n                        watchHeat(t3, slow)\n"))
        assertTrue("停顿也走表", engine.substringAfter("private fun emitSilence(").contains("watchHeat(t3, 0L)\n"))
        assertTrue("开始之前读开关", engine.indexOf("thermal?.enabled = schedule.thermalEase") in 0 until engine.indexOf("onStatus(\"原生引擎已启动"))
        assertTrue("默认开", InferenceSchedule().thermalEase && engine.contains("InferenceSchedulePolicy.KEY_THERMAL_EASE, true)"))
        assertTrue("报告不拿着引擎", engine.contains("val heat = thermal\n            telemetry?.updateThermalSummary { heat?.describe().orEmpty() }"))
        val preview = src("AppAudioPreview.kt")
        assertTrue("换过引擎就报给现在这台", preview.contains("(tripleSession.seat?.current ?: engineToPublish)?.onThermalStatus(it)"))
        assertTrue("停下就不再听", preview.substringAfter("} finally {").contains("thermalWatch?.close()"))
        assertTrue(src("ThermalWatch.kt").contains("power.removeThermalStatusListener(listener)"))
        val row = src("GlassSettingsScreen.kt").substringAfter("private fun InferenceScheduleSwitches()").substringAfter("title = \"发烫时先省算力\",").substringBefore("SettingsSwitchRow(")
        assertTrue(row.contains("InferenceSchedulePolicy.KEY_THERMAL_EASE, on).apply()") && row.contains("下次开启变声生效"))
        val report = AudioTimelineTelemetry()
        report.beginSession(AudioTimelineTelemetry.SessionMeta(deviceModel = "x"))
        assertFalse("没有实时引擎时不写这一行", report.formatMarkdownReport().contains("发热与降载"))
        val governor = ThermalGovernor(300, listOf(Lever("甲")))
        report.updateThermalSummary(governor::describe)
        assertTrue(report.formatMarkdownReport().contains("- 发热与降载: 系统热状态 0 不热（最高 0 不热） · 用时 p95 占块长 — · 没在省 · 切换 0 次\n"))
    }

    private companion object {
        val LIMITS = doubleArrayOf(0.0, 38.0, 41.0, 44.0, 47.0)
    }
}
