/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.AcousticTuning
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-140 #6：八度听原声裁决。报错的折回来；真的大跳、颤音、滑音不动；噪声里不乱改；平常说话不花时间。 */
class OctaveJudgeTest {
    private val frames = NativeRvcEngine.T
    private val live = NativeEngineConfig.Tier.STANDARD

    private class Tally(var fixed: Int = 0, var wrong: Int = 0, var harmed: Int = 0) {
        operator fun plusAssign(o: Tally) { fixed += o.fixed; wrong += o.wrong; harmed += o.harmed }
        val share: Double get() = if (wrong == 0) 1.0 else fixed / wrong.toDouble()
        override fun toString() = "修好 $fixed/$wrong，误伤 $harmed"
    }

    @Test
    fun aWrongOctaveIsFoldedBackHoweverLongItLasts() {
        val truth = talk(1100, 3)
        val sound = sing(truth)
        val now = Tally()
        val before = Tally()
        for (tier in listOf(NativeEngineConfig.Tier.STANDARD, NativeEngineConfig.Tier.ADVANCED)) {
            for (factor in floatArrayOf(2f, 0.5f)) for (length in intArrayOf(1, 3, 5, 8, 12, 20)) for (place in 0..2) {
                val reported = truth.copyOf()
                val wrong = misreport(reported, length, place, factor)
                now += score(play(reported, sound, tier), truth, wrong)
                before += score(play(reported, null, tier), truth, wrong)
            }
        }
        HostNativeBuild.note("T-140 八度报错（10–200 ms，段首 / 段中 / 段尾）：邻帧多数票 $before；听原声 $now")
        assertTrue("至少修好 95 %：$now", now.share >= 0.95)
        assertEquals("报对的一帧都不改", 0, now.harmed)
        assertTrue("老办法做不到，这个测试才有意义：$before", before.share < 0.6 && before.harmed > 500)
    }

    @Test
    fun aWholePhraseInTheWrongOctaveIsFoldedBackToo() {
        val truth = talk(1100, 3)
        val sound = sing(truth)
        val now = Tally()
        for (factor in floatArrayOf(2f, 0.5f)) for (length in intArrayOf(14, 20, 26)) {
            val reported = truth.copyOf()
            val wrong = misreport(reported, length, WHOLE, factor)
            now += score(play(reported, sound), truth, wrong)
        }
        assertTrue("一口气从头到尾都报错、曲线里没有接缝：$now", now.wrong > 500 && now.share >= 0.95 && now.harmed == 0)
    }

    @Test
    fun aCurveThatKeepsFlippingIsStraightened() {
        val truth = talk(1100, 3)
        val sound = sing(truth)
        for (factor in floatArrayOf(2f, 0.5f)) {
            val random = Random(5)
            val reported = truth.copyOf()
            val wrong = BooleanArray(truth.size)
            for ((a, b) in runs(truth)) {
                if (a < 60) continue
                var k = a + random.nextInt(6)
                while (k < b) {
                    val e = minOf(b, k + 1 + random.nextInt(5))
                    for (i in k until e) { reported[i] *= factor; wrong[i] = true }
                    k = e + 1 + random.nextInt(5)
                }
            }
            val now = score(play(reported, sound), truth, wrong)
            assertTrue("来回乱跳 ×$factor：$now", now.wrong > 250 && now.share >= 0.97 && now.harmed == 0)
        }
    }

    @Test
    fun realLeapsVibratoAndGlidesAreLeftAlone() {
        val songs = LinkedHashMap<String, FloatArray>()
        for (length in intArrayOf(6, 10, 15, 20, 40)) for (ramp in intArrayOf(0, 3)) {
            val x = FloatArray(260) { 150f }
            for (a in intArrayOf(95, 135 + length)) {
                for (k in 0 until length) x[a + k] = 300f
                for (q in 0 until ramp) {
                    x[a - ramp + q] = 150f * 2f.pow((q + 1f) / (ramp + 1))
                    x[a + length + q] = 300f * 2f.pow(-(q + 1f) / (ramp + 1))
                }
            }
            songs["跳高 ${length * 10} ms，过渡 $ramp 帧"] = x
        }
        songs["跳低 100 / 200 ms"] = FloatArray(200) { if (it in 90 until 100 || it in 130 until 150) 75f else 150f }
        songs["约德尔"] = FloatArray(260) { if (it >= 80 && it < 240 && (it - 80) % 36 < 18) 300f else 150f }
        songs["颤音 ±1 半音"] = FloatArray(200) { 200f * 2f.pow(sin(2 * PI * 5.5 * it / 100).toFloat() / 12f) }
        songs["颤音 ±3 半音"] = FloatArray(200) { 200f * 2f.pow(3f * sin(2 * PI * 6.0 * it / 100).toFloat() / 12f) }
        for (length in intArrayOf(15, 30, 60)) {
            songs["滑一个八度 ${length * 10} ms"] = FloatArray(200) { 150f * 2f.pow(((it - 90f) / length).coerceIn(0f, 1f)) }
        }
        var before = 0
        for ((name, truth) in songs) {
            assertEquals(name, 0, score(play(truth, sing(truth)), truth, null).harmed)
            before += score(play(truth, null), truth, null).harmed
        }
        HostNativeBuild.note("T-140 真的大跳 / 颤音 / 滑音：邻帧多数票改坏 $before 帧，听原声改坏 0 帧")
        assertTrue("老办法会折掉真跳：$before", before > 100)
    }

    @Test
    fun noiseNeitherHidesAWrongOctaveNorSpoilsARightOne() {
        val truth = talk(1100, 3)
        val clean = sing(truth)
        var power = 0.0
        var voiced = 0
        for (g in truth.indices) if (truth[g] > 0f) for (s in 0 until HOP) { val v = clean[g * HOP + HOP / 2 + s]; power += v * v; voiced++ }
        for (snr in intArrayOf(15, 8, 3)) {
            val hiss = HotPathSignals.noise(clean.size, 7L, 1f)
            val level = sqrt(power / voiced) * 10.0.pow(-snr / 20.0) / sqrt(hiss.sumOf { it.toDouble() * it } / hiss.size)
            val sound = FloatArray(clean.size) { clean[it] + (hiss[it] * level).toFloat() }
            assertEquals("报对了，$snr dB 噪声里也不改", 0, score(play(truth, sound), truth, null).harmed)
            val now = Tally()
            for (factor in floatArrayOf(2f, 0.5f)) for ((length, place) in listOf(3 to 1, 8 to 0, 12 to 2)) {
                val reported = truth.copyOf()
                val wrong = misreport(reported, length, place, factor)
                now += score(play(reported, sound), truth, wrong)
            }
            assertTrue("$snr dB 噪声里照样修：$now", now.share >= 0.95 && now.harmed == 0)
        }
    }

    @Test
    fun creakAtTheEndOfAPhraseStaysWithTheVoice() {
        val truth = talk(1100, 3)
        for (length in intArrayOf(6, 14)) {
            // 气泡音：周期真的加倍，追踪器报低一个八度也不算错；但照着唱会突然掉下去，仍跟着正常音高走。
            val creak = BooleanArray(truth.size)
            val reported = truth.copyOf()
            for ((a, b) in runs(truth)) if (a >= 60 && b - a >= length + 10) for (i in b - length until b) { creak[i] = true; reported[i] /= 2f }
            val now = score(play(reported, sing(truth, creak)), truth, creak)
            assertTrue("${length * 10} ms 气泡音：$now", now.share >= 0.9 && now.harmed == 0)
        }
    }

    @Test
    fun ordinarySpeechIsNotEvenListenedTo() {
        val truth = FloatArray(700) { if (it % 40 < 30) 180f * 2f.pow(-(it % 40) / 90f) else 0f }
        val refiner = fresh()
        val now = play(truth, sing(truth), refiner = refiner)
        assertArrayEquals("没有跳变时与旧规则逐位相同", play(truth, null), now, 0f)
        assertEquals("一次都不用去听原声", 0L, refiner.octavesAsked)
        assertEquals(0L, refiner.octaveFixes)
    }

    @Test
    fun theCountersTellFoldsFromRealLeaps() {
        val truth = FloatArray(260) { 150f }
        val reported = truth.copyOf()
        for (i in 100 until 112) reported[i] = 300f
        val wrong = fresh()
        play(reported, sing(truth), refiner = wrong)
        assertEquals("报错的 12 帧折回来", 12L, wrong.octaveFixes)
        assertTrue(wrong.octavesAsked in 1L..3L)
        val real = fresh()
        play(reported, sing(reported), refiner = real)
        assertEquals("真的跳了就不改", 0L, real.octaveFixes)
        assertEquals("一上一下两处真跳", 2L, real.octavesKept)
        assertEquals(0L, wrong.octavesKept)
    }

    @Test
    fun brokenSoundIsHarmless() {
        val reported = FloatArray(frames) { if (it in 80 until 90) 360f else 180f }
        for (sound in listOf(FloatArray(0), FloatArray(100), FloatArray(WINDOW), FloatArray(WINDOW) { Float.NaN }, FloatArray(WINDOW) { Float.POSITIVE_INFINITY })) {
            val refiner = fresh()
            val f0 = reported.copyOf()
            refiner.refine(f0, 1, live.block, live.emittedStart, sound)
            assertTrue("什么也听不到时曲线连贯说了算", f0.all { abs(it - 180f) < 1f })
            val truth = FloatArray(260) { 180f }
            assertTrue("坏声音不留后患", play(truth, sing(truth), refiner = refiner).all { abs(it - 180f) < 1f })
        }
    }

    @Test
    fun listeningIsCheapBoundedAndDoesNotAllocate() {
        val truth = FloatArray(frames + 2) { 150f }
        val sound = sing(truth).copyOf(WINDOW)
        val calm = FloatArray(frames) { 150f }
        val doubt = FloatArray(frames) { if (it in 75 until 80) 300f else 150f }
        val worst = FloatArray(frames) { if (it >= live.emittedStart && it % 2 == 0) 300f else 150f }
        val work = FloatArray(frames)
        fun run(input: FloatArray, pcm: FloatArray?, refiner: F0Refiner, times: Int, first: Long): Long {
            val start = System.nanoTime()
            for (k in 0 until times) {
                System.arraycopy(input, 0, work, 0, frames)
                refiner.refine(work, first + k, live.block, live.emittedStart, pcm)
            }
            return System.nanoTime() - start
        }
        fun micros(input: FloatArray, pcm: FloatArray?): Double {
            val refiner = fresh()
            run(input, pcm, refiner, 3_000, 1)
            return (0 until 7).minOf { run(input, pcm, refiner, 400, 3_001L + 400 * it) } / 400 / 1_000.0
        }
        val base = micros(calm, null)
        val cost = listOf(calm, doubt, worst).map { micros(it, sound) - base }
        HostNativeBuild.note("T-140 八度裁决每块多用（CI 机器，µs）：平常 %.1f，有一处报错 %.1f，每帧都在跳 %.1f".format(cost[0], cost[1], cost[2]))
        assertTrue("最坏的一块也远小于 1 ms：$cost", cost.all { it < 500.0 })

        val refiner = fresh()
        run(worst, sound, refiner, 200, 1)
        val held = HotPathSignals.allocatedBytes()
        run(worst, sound, refiner, 200, 201)
        assertTrue("稳态零分配", HotPathSignals.allocatedBytes() - held < 4_096)
        val source = HostNativeBuild.appFile("src/main/java/com/rvc/app/nativeengine/OctaveJudge.kt").readText().replace("\r\n", "\n")
        val body = source.substringAfter("fun settle(").substringBefore("\n    companion object")
        for (alloc in listOf("FloatArray(", "IntArray(", "listOf(", "sorted", "copyOf", "synchronized")) assertTrue("特征线程上不得出现：$alloc", !body.contains(alloc))
        assertTrue("每块听几处有上限", OctaveJudge.BUDGET <= 24 && body.contains("if (spots > left) {"))
    }

    @Test
    fun theEngineGivesItTheSameWindowAndTheSwitchBringsBackTheOldRule() {
        val engine = HostNativeBuild.appFile("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        val feature = engine.substringAfter("fun submitHop(").substringAfter("featExec.execute {").substringBefore("synExec.execute {")
        assertTrue("音高和裁决听的是同一个窗口", feature.contains("val out = runF0(a16, f0Advance") &&
            feature.contains("f0Refiner.refine(f0, id, config.tier.block, config.tier.emittedStart, if (acoustic.octaveEar) a16 else null)"))
        assertTrue("第 i 帧的中心在第 (i + 1) × 160 个样本", feature.contains("pitchTrack.fill(f0All, ") && F0Track(2).also { it.fill(floatArrayOf(1f, 2f, 3f), FloatArray(0), 0, 0.03f, 0) }.hz.contentEquals(floatArrayOf(2f, 3f)))
        assertTrue(engine.contains("octaveEar = prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_OCTAVE_EAR, true)"))
        val settings = File("src/main/java/com/rvc/app/GlassSettingsScreen.kt").readText().replace("\r\n", "\n")
        assertTrue(settings.substringAfter("private fun AcousticTuningSwitches()").contains("AcousticTuning.KEY_OCTAVE_EAR, on"))

        fun line(switches: AcousticTuning.EngineSwitches) = AcousticTuning.engineSummary(switches, 0, 0, 0, 0, octaveLabel = "开（起疑 3 块）")
        assertTrue(line(AcousticTuning.EngineSwitches()).contains(" | 八度听原声=开（起疑 3 块） | "))
        assertTrue(line(AcousticTuning.EngineSwitches(octaveEar = false)).contains(" | 八度听原声=关（对照：邻帧多数票） | "))
        assertTrue("总开关关掉时不提它", !line(AcousticTuning.EngineSwitches(f0Refine = false)).contains("八度听原声"))
    }

    // ===== 合成人声与播放 =====

    private fun fresh() = F0Refiner(frames).also { it.prosodyGuard = true }

    /** 像引擎一样一块块往前走，只留真正播出的帧；[sound] 为空时走旧规则。 */
    private fun play(
        reported: FloatArray,
        sound: FloatArray?,
        tier: NativeEngineConfig.Tier = live,
        refiner: F0Refiner = fresh(),
    ): FloatArray {
        val out = reported.copyOf()
        val f0 = FloatArray(frames)
        val pcm = FloatArray(WINDOW)
        var at = 0
        var seq = 100L
        while (at + frames <= reported.size) {
            System.arraycopy(reported, at, f0, 0, frames)
            if (sound != null) System.arraycopy(sound, at * HOP, pcm, 0, WINDOW)
            refiner.refine(f0, seq++, tier.block, tier.emittedStart, if (sound != null) pcm else null)
            for (i in maxOf(0, tier.emittedStart - at) until tier.emittedStart) assertEquals("已播出的帧不许再改", out[at + i], f0[i], 0f)
            System.arraycopy(f0, tier.emittedStart, out, at + tier.emittedStart, tier.block)
            at += tier.block
        }
        return out.copyOf(at + tier.emittedStart)
    }

    private fun score(played: FloatArray, truth: FloatArray, wrong: BooleanArray?): Tally {
        val t = Tally()
        for (k in live.emittedStart until played.size) {
            if (truth[k] <= 0f) continue
            val off = played[k] <= 0f || 12f * abs(log2(played[k] / truth[k])) >= 1.5f
            if (wrong != null && wrong[k]) {
                t.wrong++
                if (!off) t.fixed++
            } else if (played[k] > 0f && off) {
                t.harmed++
            }
        }
        return t
    }

    /** 像说话一样的音高：一口气 14–40 帧，先微升后降，中间停 6–20 帧。 */
    private fun talk(size: Int, seed: Long): FloatArray {
        val random = Random(seed)
        val out = FloatArray(size)
        var i = 4
        while (i < size) {
            val length = 14 + random.nextInt(27)
            val top = 130f * 2f.pow(0.7f * random.nextFloat())
            for (k in 0 until minOf(length, size - i)) {
                val p = k / (length - 1f)
                out[i + k] = top * 2f.pow(0.12f * sin(PI * p).toFloat() - 0.3f * p)
            }
            i += length + 6 + random.nextInt(15)
        }
        return out
    }

    /** 按给定的基频唱出来（16 kHz）：20 个谐波、三个共振峰、一点气声；第 g 帧的中心在第 (g + 1) × 160 个样本。 */
    private fun sing(track: FloatArray, creak: BooleanArray? = null): FloatArray {
        val out = HotPathSignals.noise((track.size + 2) * HOP, 1L, 0.004f)
        val loud = DoubleArray(21)
        val rough = DoubleArray(21)
        var phase = 0.0
        for (g in track.indices) {
            val hz = track[g]
            if (hz <= 0f) continue
            for (h in 1..20) {
                loud[h] = gain(h * hz) / sqrt(h.toDouble())
                // 气泡音：半频谐波，一强一弱两个周期才重复一次。
                rough[h] = if (creak != null && creak[g] && h % 2 == 1) 0.6 * gain(h * hz / 2) / sqrt(h / 2.0 + 0.5) else 0.0
            }
            for (s in 0 until HOP) {
                phase += hz / 16_000.0
                var v = 0.0
                for (h in 1..20) v += loud[h] * sin(2 * PI * h * phase)
                if (creak != null && creak[g]) for (h in 1..19 step 2) v += rough[h] * sin(PI * h * phase + h)
                out[g * HOP + HOP / 2 + s] += (0.08 * v).toFloat()
            }
        }
        return out
    }

    private fun gain(hz: Float): Double {
        fun peak(center: Double, width: Double) = exp(-((hz - center) / width).pow(2))
        return 0.25 + peak(550.0, 250.0) + 0.7 * peak(1300.0, 300.0) + 0.3 * peak(2600.0, 400.0)
    }

    private fun runs(track: FloatArray): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        var i = 0
        while (i < track.size) {
            if (track[i] <= 0f) { i++; continue }
            var e = i
            while (e < track.size && track[e] > 0f) e++
            out += i to e
            i = e
        }
        return out
    }

    /** 每口气里挑 [length] 帧报错（[place]：0 开头、1 中间、2 结尾、[WHOLE] 整口气），返回报错的是哪些帧。 */
    private fun misreport(reported: FloatArray, length: Int, place: Int, factor: Float): BooleanArray {
        val wrong = BooleanArray(reported.size)
        for ((a, b) in runs(reported)) {
            if (a < 60 || (if (place == WHOLE) b - a !in length..length + 8 else b - a < length + 8)) continue
            val from = if (place == 1) (a + b - length) / 2 else if (place == 2) b - length else a
            for (i in from until if (place == WHOLE) b else from + length) {
                reported[i] *= factor
                wrong[i] = true
            }
        }
        return wrong
    }

    private companion object {
        const val HOP = 160
        const val WINDOW = 16_320
        const val WHOLE = 3
    }
}
