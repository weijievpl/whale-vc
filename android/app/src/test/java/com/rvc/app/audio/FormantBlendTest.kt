package com.rvc.app.audio

import com.rvc.app.nativeengine.FormantVoicing
import java.io.File
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-107 A3（Astra v0.9.6 规格 2C · C3）：按对应音频时刻做清浊渐变，接缝对齐，前视只读，稳定清音逐点干声。 */
class FormantBlendTest {
    private val frame = FormantShifter.FRAME
    private val block = 30
    private fun voiced(n: Int, phase: Int = 0) = FloatArray(n) { 0.3f * sin((it + phase) * 0.031f) + 0.1f * sin((it + phase) * 0.173f) }

    @Test fun voicingNeedsBothF0sEnergyAndCalibratedConfidence() {
        val t = 12
        val f0 = FloatArray(t) { 200f }
        val raw = FloatArray(t) { 200f }
        val conf = FloatArray(t) { 0.9f }
        val out = FloatArray(6)
        FormantVoicing.targets(f0, raw, null, null, null, conf, 0.03f, 4, 6, out)
        assertArrayEquals("全部达标：浊音", FloatArray(6) { 1f }, out, 0f)
        raw[5] = 0f
        FormantVoicing.targets(f0, raw, null, null, null, conf, 0.03f, 4, 6, out)
        assertEquals("原始 F0 无声：干声", 0f, out[1], 0f)
        assertEquals("退出后要重新连续 2 帧高置信才进入", 0f, out[2], 0f)
        assertEquals(1f, out[3], 0f)
        raw[5] = 200f
        val low = BooleanArray(t) { it == 6 }
        val whisper = BooleanArray(t) { it == 7 }
        val plosive = BooleanArray(t) { it == 9 }
        FormantVoicing.targets(f0, raw, low, whisper, plosive, conf, 0.03f, 4, 6, out)
        assertEquals("低能量：干声", 0f, out[2], 0f)
        assertEquals("耳语：干声", 0f, out[3], 0f)
        assertEquals("爆破：提前归零标记", FormantVoicing.PLOSIVE, out[5], 0f)
        FormantVoicing.targets(f0, raw, null, null, null, FloatArray(t) { Float.NaN }, 0.03f, 4, 6, out)
        assertArrayEquals("没有置信度：全干声", FloatArray(6), out, 0f)
        FormantVoicing.targets(f0, raw, null, null, null, FloatArray(t) { 0.04f }, 0.03f, 4, 6, out)
        assertArrayEquals("高于阈值但不到 1.5 倍：不进入", FloatArray(6), out, 0f)
        FormantVoicing.targets(f0, raw, null, null, null, FloatArray(t) { 0.04f }, 0.02f, 4, 6, out)
        assertArrayEquals("FCPE 阈值不同：按各自解码阈值标定", FloatArray(6) { 1f }, out, 0f)
    }

    @Test fun allDryBlocksAreBitExactAndStillRemembered() {
        val n = block * frame
        val a = FormantShifter(n)
        val b = FormantShifter(n)
        val x1 = voiced(n)
        val y1 = x1.copyOf()
        assertFalse(a.processBlend(y1, n, voiced(2400, n), 2f, FloatArray(block + 5), block, 0))
        assertArrayEquals("整块清音：逐点等于干声", x1, y1, 0f)
        b.remember(x1.copyOf(), n)
        val x2a = voiced(n, n)
        val x2b = x2a.copyOf()
        a.process(x2a, n, voiced(2400, 2 * n), 2f)
        b.process(x2b, n, voiced(2400, 2 * n), 2f)
        assertArrayEquals("全干块照常推进历史：下一块与只 remember 的处理器一致", x2b, x2a, 0f)
    }

    @Test fun voicedFadesInAndFallsBeforeTheConsonantWithPlosivesZeroedEarly() {
        val n = block * frame
        val s = FormantShifter(n)
        val targets = FloatArray(block + 5) { if (it in 10..19) 0f else 1f }
        targets[25] = FormantVoicing.PLOSIVE
        val dry = voiced(n)
        val y = dry.copyOf()
        val look = voiced(2400, n)
        val lookCopy = look.copyOf()
        assertTrue(s.processBlend(y, n, look, 3f, targets, block, 0))
        assertArrayEquals("生成器前视只读不改", lookCopy, look, 0f)
        // 稳定清音段（第 10–19 帧）中段逐点等于干声。
        for (i in 11 * frame until 19 * frame) assertEquals("清音帧 $i 逐点干声", dry[i], y[i], 0f)
        // 升入：第 0 帧起步时仍接近干声，第 2 帧之后才显著变湿。
        assertTrue("块首接近干声", abs(y[10] - dry[10]) < abs(y[3 * frame] - dry[3 * frame]) + 1e-3f)
        // 爆破前一帧内降到零，爆破帧（第 25 帧）逐点干声。
        for (i in 25 * frame until 26 * frame) assertEquals("爆破帧 $i 逐点干声", dry[i], y[i], 0f)
        assertEquals("块末湿度记为状态", 1f, s.lastWet, 0f)
    }

    @Test fun negativeSolaShiftReadsThePreviousBlockEndWeight() {
        val n = block * frame
        val s = FormantShifter(n)
        val dry = voiced(n)
        val y = dry.copyOf()
        s.processBlend(y, n, voiced(2400, n), 3f, FloatArray(block + 5) { 1f }, block, -240)
        for (i in 0 until 240) assertEquals("负位移：块首读上一块末湿度（首块为 0 → 干声）", dry[i], y[i], 0f)
        s.reset()
        assertEquals("复位后湿度从零开始", 0f, s.lastWet, 0f)
    }

    @Test fun anyBlockingGivesTheSameContinuousOutput() {
        val total = 300 * frame
        val signal = voiced(total + 3000)
        fun render(frames: Int): FloatArray {
            val n = frames * frame
            val s = FormantShifter(n)
            val out = FloatArray(total)
            var p = 0
            while (p < total) {
                val buf = signal.copyOfRange(p, p + n)
                s.processBlend(buf, n, signal.copyOfRange(p + n, p + n + 2400), 2f, FloatArray(frames + 5) { 1f }, frames, 0)
                System.arraycopy(buf, 0, out, p, n)
                p += n
            }
            return out
        }
        val a = render(30)
        val b = render(25)
        val c = render(50)
        var diff = 0f
        for (i in a.indices) diff = maxOf(diff, abs(a[i] - b[i]), abs(a[i] - c[i]))
        assertTrue("连续元音：任意分块与整段一致（$diff）", diff < 1e-4f)
    }

    @Test fun engineComputesConfidenceForC3AndAlignsTheMaskWithSola() {
        val engine = File("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        assertTrue("这一块真的用得上才算", engine.contains("val needPeaks = acoustic.tracker || formantShift || lively\n") && engine.contains("val out = runF0(a16, f0Advance, confidence = needPeaks)"))
        assertEquals("两种 F0 都按它决定", 2, Regex(Regex.escape("if (confidence) f0PeakCount = F0Confidence.peaks(")).findAll(engine).count())
        assertTrue("精修前留原始 F0", engine.indexOf("System.arraycopy(pitchTrack.hz, 0, f0, 0, T)") in 0 until engine.indexOf("if (acoustic.f0Refine) f0Refiner.refine("))
        assertTrue("无索引且 D1 关也算能量", engine.contains("if (frameWeighting || driver != null || prosody || transientGuard || formantShift || lively) FrameWeights.frameEnergies("))
        assertTrue("双阈按各自解码阈值", engine.contains("if (needPeaks) f0PeakCount else 0, if (core == 1) acoustic.fcpeThreshold else RMVPE_THRESHOLD, core)"))
        assertTrue("掩码按 SOLA 位移对齐", engine.contains("formantShifter.processBlend(output, output.size, spliced.nextTail, formantSt, voicing, config.tier.block, spliced.shift)"))
        assertFalse("自动补偿默认关", AcousticTuning.EngineSwitches().formantShift)
    }
}
