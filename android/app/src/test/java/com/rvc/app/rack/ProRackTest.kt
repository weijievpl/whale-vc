/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.ClearVoice
import com.rvc.app.EchidnaRack
import com.rvc.app.EchidnaRackPresets
import com.rvc.app.nativeengine.HostNativeBuild
import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import com.rvc.app.nativeengine.HotPathSignals.voice
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** T-236：十段均衡、谐波激励、软拐弯。声音都从出货的 C++ 里量：实时那一台和离线那一台各走一遍。 */
class ProRackTest {
    private val off = EchidnaRack.Params(masterEnabled = true, highpassOn = false)
    private val ten = listOf(
        Band(60f, 2f, 0.7f, BandShape.LOW_SHELF), Band(210f, -3f, 1.4f), Band(480f, -2.5f, 2f), Band(900f, 1f, 1f), Band(1_700f, -1.5f, 4f),
        Band(2_600f, 2.5f, 1.2f), Band(3_900f, -4f, 8f), Band(6_200f, 1.5f, 1f), Band(9_500f, 2f, 0.6f, BandShape.HIGH_SHELF), Band(14_000f, -6f, 3f),
    )
    private val whole = off.copy(eqOn = true, compOn = true, compMakeupDb = 1f, pro = ProRack(ten, Exciter(5_000f, 45f, 25f), 10f))

    @Before fun attachNative() = HostNativeBuild.load()

    private val create = EchidnaRack::class.java
        .getDeclaredMethod("nativeCreate", Int::class.java, Int::class.java, Int::class.java, Int::class.java, String::class.java).apply { isAccessible = true }

    /** 实时那一台：参数一个个数交过去。 */
    private fun live(p: EchidnaRack.Params, dry: FloatArray): FloatArray = RackStage.open(RATE, BLOCK)!!.use { stage ->
        assertTrue("参数没收下", stage.publish(p, 1))
        blocks(dry) { chunk, at -> assertTrue(stage.process(chunk, BLOCK, 1, at.toLong())) }
    }

    /** 离线、试衣间那一台：参数写成一段文字交过去。 */
    private fun offline(p: EchidnaRack.Params, dry: FloatArray): FloatArray =
        EchidnaRack.Detached(create.invoke(EchidnaRack, RATE, 1, 0, BLOCK, p.toPostJson()) as Long, BLOCK).use { rack ->
            blocks(dry) { chunk, _ -> assertTrue(rack.processInPlace(chunk, BLOCK)) }
        }

    private fun blocks(dry: FloatArray, work: (FloatArray, Int) -> Unit): FloatArray {
        val out = dry.copyOf()
        val chunk = FloatArray(BLOCK)
        for (at in 0..out.size - BLOCK step BLOCK) {
            out.copyInto(chunk, 0, at, at + BLOCK)
            work(chunk, at)
            chunk.copyInto(out, at)
        }
        return out
    }

    private val both = listOf("实时" to this::live, "离线" to this::offline)

    private fun tone(hz: Double, amp: Double, n: Int = RATE) = FloatArray(n) { (amp * sin(2 * PI * hz * it / RATE)).toFloat() }

    /** 后半秒里 [hz] 这一个频率有多响，相对满刻度 dB。 */
    private fun level(x: FloatArray, hz: Double): Double {
        var re = 0.0
        var im = 0.0
        for (i in RATE / 2 until RATE) {
            re += x[i] * cos(2 * PI * hz * i / RATE)
            im += x[i] * sin(2 * PI * hz * i / RATE)
        }
        return 20 * log10(maxOf(hypot(re, im) * 2 / (RATE / 2), 1e-9))
    }

    // ---- 均衡

    /** 画布上那条曲线、实时那一台、离线那一台，说的是同一件事；抬过头的部分按 [RackHeadroom] 说的让掉。 */
    @Test fun whatTheCurveSaysIsWhatBothRacksDo() {
        val steep = ten.map { it.copy(gainDb = if (it.gainDb > 0) 12f else it.gainDb) }
        for (bands in listOf(ten, steep, ten.take(1), ten.takeLast(3).reversed())) {
            val p = off.copy(eqOn = true, pro = ProRack(bands))
            val curve = EqResponse().apply { update(p) }
            for (i in listOf(12, 60, 100, 140, 170, 195, 215, 235, 247)) {
                // 半秒里正好走完整数圈，量出来才准。
                val hz = (EqResponse.hzAt(i) / 2).toInt() * 2.0
                val wanted = nearby(curve.total, hz) - RackHeadroom.reservedDb(p)
                for ((where, rack) in both) assertEquals("$where ${bands.size} 段，$hz Hz", wanted, level(rack(p, tone(hz, 0.02)), hz) - 20 * log10(0.02), 0.12)
            }
            assertTrue("画布上最高的一点不会比算余量时看到的还高", curve.total.max() <= RackHeadroom.boostDb(p) + 0.01f)
        }
        assertTrue("抬过头的那一组真的让了", RackHeadroom.reservedDb(off.copy(eqOn = true, pro = ProRack(steep))) > 3f)
    }

    /** 曲线上 [hz] 处的高低，两点之间拉直。 */
    private fun nearby(curve: FloatArray, hz: Double): Double {
        val x = EqAxis.x(hz.toFloat(), (EqResponse.POINTS - 1).toFloat())
        val i = x.toInt().coerceIn(0, EqResponse.POINTS - 2)
        return curve[i] + (x - i) * (curve[i + 1] - curve[i]).toDouble()
    }

    /** 叠在一处的往上加，一抬一压抵掉的不算；窄峰落在两点之间也看得见。 */
    @Test fun headroomLooksAtTheHighestPointNotTheSum() {
        fun boost(vararg bands: Band) = RackHeadroom.boostDb(off.copy(eqOn = true, pro = ProRack(bands.toList())))
        assertEquals("离得远的两个峰不相加", 5f, boost(Band(100f, 5f, 2f), Band(8_000f, 5f, 2f)), 0.15f)
        assertEquals("叠在一处的相加", 10f, boost(Band(1_000f, 5f, 2f), Band(1_000f, 5f, 2f)), 0.02f)
        assertEquals("一抬一压正好抵掉", 0f, boost(Band(1_000f, 5f, 2f), Band(1_000f, -5f, 2f)), 0.02f)
        for (hz in listOf(1_013f, 4_444f, 15_990f)) assertEquals("$hz Hz 的窄峰", 12f, boost(Band(hz, 12f, 10f)), 0.02f)
        val p = off.copy(eqOn = true, pro = ProRack(listOf(Band(1_000f, 12f, 1f))), compOn = true, compMakeupDb = 2f)
        assertEquals("补偿照加", 8f, RackHeadroom.reservedDb(p), 0.02f)
        assertEquals("均衡关着就只剩补偿", 0f, RackHeadroom.reservedDb(p.copy(eqOn = false)), 0f)
    }

    /** Q 大的搁架，最响的地方在它标的频率旁边：16 kHz 的在 18.09 kHz，300 Hz 的在 212 Hz。余量照真正最响的地方让，两台出来都正好 6 dB。 */
    @Test fun aSteepShelfIsMeasuredWhereItReallyPeaks() {
        for ((shape, hz, peak) in listOf(Triple(BandShape.HIGH_SHELF, 16_000f, 18_092.0), Triple(BandShape.LOW_SHELF, 300f, 212.0))) {
            val two = off.copy(eqOn = true, pro = ProRack(List(2) { Band(hz, 12f, 10f, shape) }))
            assertEquals("$shape", 59.074f, RackHeadroom.boostDb(two), 0.01f)
            for ((where, rack) in both) assertEquals("$where $shape", 6.0, level(rack(two, tone(peak, 0.02)), peak) - 20 * log10(0.02), 0.05)
        }
    }

    /** 拖到挨着邻居的地方，存下来的频率末一位会差一点：不能因为这个就说页面上摆不下。 */
    @Test fun bandsDraggedAgainstTheirNeighboursAreStillFive() {
        for (edge in 4_500..5_600 step 10) {
            val p = EqLimits.set(off.copy(eqHz = off.eqHz.dropLast(1) + edge.toFloat()), 3, hz = 99_999f)
            assertNull("第四段顶着 $edge Hz，停在 ${p.eqHz[3]}", p.withBands(p.bands().mapIndexed { i, it -> if (i == 0) it.copy(gainDb = 1f) else it }).pro)
        }
        for (edge in 180..220) {
            val p = EqLimits.set(off.copy(eqHz = listOf(edge.toFloat()) + off.eqHz.drop(1)), 1, hz = 0f)
            assertNull("第二段顶着 $edge Hz，停在 ${p.eqHz[1]}", p.withBands(p.bands().mapIndexed { i, it -> if (i == 0) it.copy(gainDb = 1f) else it }).pro)
        }
    }

    /** 页面上五个点摆得下的就是五段，手上照样拖得动；摆不下的才另记，原来那五段留着。 */
    @Test fun onlyWhatThePageCannotDrawIsKeptApart() {
        val five = RackPreset.NEAR.on(off).bands()
        assertEquals(RackPreset.NEAR.on(off), RackPreset.NEAR.on(off).withBands(five))
        val moved = off.withBands(five)
        assertNull(moved.pro)
        assertEquals(five, moved.bands())
        val outside = mapOf(
            "多一段" to five + Band(12_000f, 1f, 1f), "少一段" to five.dropLast(1), "搁架" to five.dropLast(1) + five.last().copy(shape = BandShape.HIGH_SHELF),
            "超过 6 dB" to five.dropLast(1) + five.last().copy(gainDb = 6.1f), "太窄" to five.dropLast(1) + five.last().copy(q = 3.1f),
            "不在那一格里" to five.dropLast(1) + five.last().copy(hz = 15_000f), "次序反了" to five.reversed(), "两段挨着" to listOf(five[0].copy(hz = 210f), five[1].copy(hz = 215f)) + five.drop(2),
        )
        for ((what, bands) in outside) {
            val p = moved.withBands(bands)
            assertEquals(what, bands, p.proBands)
            assertEquals("$what：原来的五段还在", moved.eqGains to moved.eqHz, p.eqGains to p.eqHz)
            assertEquals("$what：能回到原来的五段", moved, p.fiveBands())
            assertEquals("$what：换回摆得下的", moved.withBands(RackPreset.RADIO.on(off).bands()), p.withBands(RackPreset.RADIO.on(off).bands()))
        }
        val old = off.copy(eqGains = listOf(10f, 0f, 0f, 0f, 0f))
        assertEquals("旧的 10 dB 没动它，不算摆不下", listOf(10f, 0f, 2f, 0f, 0f), old.withBands(old.bands().toMutableList().also { it[2] = it[2].copy(gainDb = 2f) }).also { assertNull(it.pro) }.eqGains)
        assertNotNull("把它再往上推就摆不下了", old.withBands(old.bands().toMutableList().also { it[0] = it[0].copy(gainDb = 11f) }).pro)
    }

    // ---- 谐波激励

    @Test fun theExciterAddsOvertonesAndNothingElse() {
        for ((where, rack) in both) {
            fun second(drive: Float, mix: Float = 30f, hz: Double = 7_000.0) = level(rack(off.copy(pro = ProRack(exciter = Exciter(6_000f, drive, mix))), tone(hz, 0.1)), 2 * hz)
            val rising = listOf(0f, 10f, 30f, 60f, 100f).map { second(it) }
            assertTrue("$where：推得越狠泛音越多 $rising", rising.zipWithNext().all { (less, more) -> more > less + 0.3 })
            assertTrue("$where：不推就没有泛音 $rising", rising.first() < -100)
            assertTrue("$where：听得到，又远比原声轻 $rising", rising.last() in -50.0..-26.0)
            assertTrue("$where：低处的声音不受影响", second(60f, hz = 300.0) < -90)
            assertTrue("$where：混得越多越响", second(60f, mix = 50f) > second(60f, mix = 10f) + 10)

            val silence = FloatArray(RATE)
            assertTrue("$where：安静进去还是安静", rack(off.copy(pro = ProRack(exciter = Exciter(2_000f, 100f, 50f))), silence).all { it == 0f })
            val dry = voice(RATE, 210.0, 7L)
            assertSameBits("$where：混 0% 就是没开", rack(off, dry), rack(off.copy(pro = ProRack(exciter = Exciter(6_000f, 80f, 0f))), dry))
        }
    }

    /** 每一样都拧到头，又喊又嘶：不出怪数，不破。 */
    @Test fun everythingAtFullStaysBounded() {
        val all = List(10) { Band(40f * Math.pow(400.0, it / 9.0).toFloat().coerceAtMost(400f), 12f, 10f, BandShape.entries[it % 3]) }
        val wild = off.copy(eqOn = true, compOn = true, compRatio = 5f, compMakeupDb = 4f, reverbOn = true, reverbWetPercent = 20f, deesserOn = true, pro = ProRack(all, Exciter(2_000f, 100f, 50f), 0f))
        val shout = FloatArray(RATE) { (2.5 * sin(2 * PI * 210 * it / RATE) + 0.9 * sin(2 * PI * 7_300 * it / RATE)).toFloat() }
        for ((where, rack) in both) for (p in listOf(wild, whole)) {
            val out = rack(p, shout)
            assertTrue("$where 最高 ${out.maxOf { abs(it) }}", out.all { it.isFinite() && abs(it) <= 1f })
        }
    }

    // ---- 软拐弯

    /** 声音正好在门限上：拐弯越软，这里就已经收得越多；0 是硬拐弯，一点不收。 */
    @Test fun aSofterKneeStartsEarlier() {
        val comp = off.copy(compOn = true, compThresholdDb = -20f, compRatio = 4f, compMakeupDb = 0f)
        for ((where, rack) in both) {
            fun cut(knee: Float, db: Double) = level(rack(comp.withPro { it.copy(kneeDb = knee) }, tone(1_000.0, Math.pow(10.0, db / 20))), 1_000.0) - db
            // 正好在门限上时，收的是 (1 - 1/4) × 软度 ÷ 8。
            for ((knee, wanted) in listOf(0f to 0.0, 6f to -0.56, 12f to -1.125)) assertEquals("$where，软度 $knee", wanted, cut(knee, -20.0), 0.06)
            assertEquals("$where：远高于门限时软硬一样", cut(0f, -4.0), cut(12f, -4.0), 0.1)
        }
        assertNull("6 dB 就是原来的样子，不另记", comp.withPro { it.copy(kneeDb = 6f) }.pro)
    }

    // ---- 实时线程的规矩

    @Test fun tenBandsAndTheExciterAllocateNothing() {
        val pcm = voice(BLOCK, 150.0, 2L)
        RackStage.open(RATE, BLOCK)!!.use { stage ->
            assertTrue(stage.publish(whole, 1))
            repeat(50) { allocatedBytes() }
            repeat(200) { stage.process(pcm, BLOCK, 1, it.toLong()) }
            val before = allocatedBytes()
            repeat(2_000) { stage.process(pcm, BLOCK, 1, it * 960L) }
            val total = allocatedBytes() - before
            assertTrue("2000 块一共分配了 $total 字节", total < 2_000)
        }
    }

    @Test fun badProNumbersLeaveTheCurrentSoundAlone() {
        val dry = voice(9_600, 130.0, 6L)
        val expected = live(whole, dry)
        fun with(change: (ProRack) -> ProRack) = whole.withPro(change)
        val bad = listOf(
            with { it.copy(kneeDb = Float.NaN) }, with { it.copy(kneeDb = -1f) }, with { it.copy(exciter = Exciter(30f)) }, with { it.copy(exciter = Exciter(drive = 120f)) },
            with { it.copy(exciter = Exciter(mix = Float.POSITIVE_INFINITY)) }, with { it.copy(bands = ten.dropLast(1) + Band(30_000f, 1f, 1f)) }, with { it.copy(bands = ten.dropLast(1) + Band(1_000f, 1f, 0f)) },
        )
        RackStage.open(RATE, BLOCK)!!.use { stage ->
            assertTrue(stage.publish(whole, 1))
            for ((i, p) in bad.withIndex()) assertFalse("第 $i 个不该收", stage.publish(p, 2))
            assertSameBits("继续用原来的", expected, blocks(dry) { chunk, at -> stage.process(chunk, BLOCK, 1, at.toLong()) })
        }
    }

    /** 新加的几样都在默认值时，交给 C++ 的和以前一样，多出来的那几格是空的。 */
    @Test fun anOrdinaryRackHandsOverTheSameNumbers() {
        val p = RackPreset.LIVE.on(off)
        val values = RackStage.fill(p)
        assertEquals(RackStage.VALUES, values.size)
        assertEquals(listOf(6f, 0f, 6_000f, 0.3f, 0.2f, 0f), values.slice(31..36))
        assertFalse("写出去的文字里也不提", "pro" in p.toPostJson())
        assertFalse("收麦那一头从来没有这几样", "pro" in whole.toPreJson())
    }

    // ---- 存起来、读回来

    @Test fun everythingComesBackExactly() {
        for (pro in listOf(whole.pro, ProRack(ten), ProRack(exciter = Exciter()), ProRack(kneeDb = 0f), ProRack(ten.take(1), kneeDb = 11.5f))) {
            val rack = RackPreset.GAME.on(off).copy(pro = pro)
            assertEquals(rack, RackCodec.decode(RackCodec.encode(rack)))
            assertEquals("「去闷」打开前记下的那份", rack, ClearVoice.decode(ClearVoice.encode(rack)))
            val prefs = MemoryPrefs()
            RackCodecTest.save(prefs, rack)
            assertEquals("存进偏好再读", rack, EchidnaRack.fromPreferences(prefs))
            RackCodecTest.save(prefs, rack.copy(pro = null))
            assertNull("去掉了就不留在偏好里", EchidnaRack.fromPreferences(prefs).pro)
        }
    }

    @Test fun anythingWrongRefusesTheWholeSet() {
        val good = RackCodec.encode(whole)
        val last = "{\"freq_hz\":14000.0,\"gain_db\":-6.0,\"q\":3.0,\"type\":\"peak\"}"
        val broken = mapOf(
            "十一段" to good.replace(last, "$last,$last"), "不认识的样子" to good.replace(last, last.replace("peak", "notch")), "没写样子" to good.replace(",\"type\":\"peak\"}", "}"),
            "没写频率" to good.replace("\"freq_hz\":14000.0,", ""), "频率太高" to good.replace("14000.0", "17000.0"), "抬得太多" to good.replace("\"gain_db\":-6.0", "\"gain_db\":12.5"),
            "太宽" to good.replace("\"q\":3.0", "\"q\":0.3"), "激励推过头" to good.replace("\"drive\":45.0", "\"drive\":101.0"), "拐弯太软" to good.replace("\"knee_db\":10.0", "\"knee_db\":13.0"),
            "没有拐弯" to good.replace(",\"knee_db\":10.0", ""), "整个写成了空" to good.replace(Regex("\"pro\":\\{.*?\"knee_db\":10.0\\}"), "\"pro\":null"),
        )
        for ((what, text) in broken) {
            assertTrue("这一条根本没改到：$what", text != good)
            assertNull(what, RackCodec.decode(text))
        }
        val prefs = MemoryPrefs(hashMapOf("rack_enabled" to true, "rack_pro" to "坏的"))
        assertEquals("偏好里那一份坏了：别的照用", EchidnaRack.fromPreferences(MemoryPrefs(hashMapOf("rack_enabled" to true))), EchidnaRack.fromPreferences(prefs))
    }

    // ---- 手机页面上的那几样动一下，结果都是看得懂的

    @Test fun thePageAlwaysEndsUpOnFiveBands() {
        for (preset in RackPreset.entries) {
            assertEquals("换预设就整套换掉", preset.on(off), preset.on(whole))
            assertNull("多了一样就不是这一套", RackPreset.matching(preset.on(off).copy(pro = ProRack(exciter = Exciter()))))
        }
        for (scene in EchidnaRackPresets.scenes) assertNull(EchidnaRackPresets.activeId(scene.params.copy(pro = whole.pro)))
        for (air in AirTouch.entries) {
            val on = air.on(whole)
            assertNull("空气感动的是第五段", on.proBands)
            assertEquals("听不见的那四段不会冒出来", listOf(0f, 0f, 0f, 0f), on.eqGains.take(4))
            assertEquals("别的都不碰", whole.pro?.exciter to 10f, on.pro?.exciter to on.pro?.kneeDb)
            assertEquals(air, AirTouch.of(on))
            assertNull(AirTouch.of(whole))
        }
        val dragged = EqLimits.set(whole, 2, gainDb = 3f)
        assertEquals(listOf(0f, 0f, 3f, 0f, 0f), dragged.eqGains)
        assertNull(dragged.proBands)
        assertEquals("换上的那几段不在点上，没有东西可拖", EqTouch.NONE, EqTouch(8f, 72f, 300L).down(EqAxis.x(1_000f, 960f), 300f, 960f, 600f, whole, 2))
        assertNull(RackKnobs.plainTone(whole).proBands)
        assertEquals(ProRack.KNEE_DB, RackKnobs.plainSqueeze(whole).pro?.kneeDb)
        assertEquals("压缩复位不动均衡和激励", whole.pro?.copy(kneeDb = 6f), RackKnobs.plainSqueeze(whole).pro)
    }

    /** 配方码的写法定死了：写不下就说写不下，绝不悄悄丢掉。 */
    @Test fun aRecipeNeverDropsThemQuietly() {
        fun why(p: EchidnaRack.Params) = (runCatching { PostRack.of(p) }.exceptionOrNull() as PostRackUnfit).why
        assertTrue("10 段均衡、谐波激励、压缩软拐弯" in why(whole))
        assertTrue("10 段均衡" !in why(whole.copy(eqOn = false)) && "谐波激励" in why(whole.copy(eqOn = false)))
        assertEquals("都没在用就写得下", PostRack.of(off), PostRack.of(off.copy(pro = ProRack(ten, kneeDb = 2f))))
        assertEquals("总开关关着就是什么都没有", PostRack.BYPASS, PostRack.of(whole.copy(masterEnabled = false)))
        assertNull("套上一份配方，这几样就没有了", PostRack.of(RackPreset.NEAR.on(off)).on(whole).pro)
        val plain = whole.copy(pro = null)
        assertEquals(listOf("均衡的数值不同", "压缩的数值不同", "谐波激励 关 → 开"), PostRack.moved(plain, whole))
        assertEquals(emptyList<String>(), PostRack.moved(whole, whole))
    }

    private companion object {
        const val RATE = 48_000
        const val BLOCK = 960
    }
}
