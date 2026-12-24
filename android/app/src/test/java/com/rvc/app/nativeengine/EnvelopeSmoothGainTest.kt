package com.rvc.app.nativeengine

import com.rvc.app.audio.AcousticTuning
import java.io.File
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-107 A2（Astra v0.9.6 规格 2C · A4）：包络增益只由一处决定、零分配、dB 域平滑实验默认关。 */
class EnvelopeSmoothGainTest {
    private val frame = RmsEnvelopeMix.FRAME
    private fun tone(n: Int, amp: (Int) -> Float) = FloatArray(n) { amp(it) * sin(it * 0.07f) }
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test fun scratchPathIsBitIdenticalToTheLegacyMix() {
        val n = 30 * frame
        for (rate in listOf(0f, 0.25f, 0.6f, 0.95f, 0.999f)) {
            val input = tone(n) { 0.05f + 0.4f * ((it / frame) % 7) / 7f }
            val inEnv = RmsEnvelopeMix.envelope(input, 0, n)
            val a = tone(n) { 0.3f }
            val b = a.copyOf()
            RmsEnvelopeMix.apply(a, inEnv, rate)
            RmsEnvelopeMix.applyWith(b, inEnv, rate, FloatArray(30), FloatArray(30))
            assertArrayEquals("rate=$rate 逐点相同", a, b, 0f)
        }
        val ie = floatArrayOf(0.1f, 0.2f, 0f)
        val oe = floatArrayOf(0.3f, 0.1f, 0.5f)
        assertArrayEquals(RmsEnvelopeMix.gains(ie, oe, 0.4f), FloatArray(3).also { RmsEnvelopeMix.gainsInto(ie, oe, 0.4f, it) }, 0f)
    }

    @Test fun d1PullsOnlyTowardBypassAndOnlyALittle() {
        assertEquals("未对齐：用户值", 0.3f, EnvelopeRate.effective(0.3f, 0.9f, aligned = false), 0f)
        assertEquals("用户直通优先", 1f, EnvelopeRate.effective(1f, 0.2f, aligned = true), 0f)
        assertEquals("最多拉 0.10", 0.4f, EnvelopeRate.effective(0.3f, 0.9f, aligned = true), 1e-6f)
        assertEquals("不越过 0.65", 0.65f, EnvelopeRate.effective(0.6f, 0.9f, aligned = true), 1e-6f)
        assertEquals("r0 > 0.65 不动", 0.7f, EnvelopeRate.effective(0.7f, 0.95f, aligned = true), 0f)
        assertEquals("单向：D1 更低时不往下拉", 0.5f, EnvelopeRate.effective(0.5f, 0.2f, aligned = true), 0f)
        assertEquals("非有限 rD1：用户值", 0.5f, EnvelopeRate.effective(0.5f, Float.NaN, aligned = true), 0f)
    }

    private fun run(gain: SmoothedEnvelopeGain, inAmp: Float, outAmp: Float, frames: Int, rate: Float = 0f): FloatArray {
        val n = frames * frame
        val out = tone(n) { outAmp }
        val inEnv = RmsEnvelopeMix.envelope(tone(n) { inAmp }, 0, n)
        return gain.apply(out, inEnv, FloatArray(frames) { rate })
    }

    @Test fun smoothedGainIsBoundedSlewLimitedAndAsymmetric() {
        val up = SmoothedEnvelopeGain(maxFrames = 30)
        var prev = 0f
        repeat(20) {
            run(up, inAmp = 0.5f, outAmp = 0.05f, frames = 30)
            assertTrue("每块末值单调抬升且不超过 +3 dB：${up.lastDb}", up.lastDb >= prev - 1e-6f && up.lastDb <= SmoothedEnvelopeGain.MAX_DB + 1e-6f)
            prev = up.lastDb
        }
        assertEquals("最终贴近 +3 dB 上限", 3f, up.lastDb, 0.05f)
        val one = SmoothedEnvelopeGain(maxFrames = 1)
        run(one, 0.5f, 0.05f, frames = 1)
        assertTrue("每 10 ms 最多变 0.5 dB：${one.lastDb}", one.lastDb <= SmoothedEnvelopeGain.MAX_STEP_DB + 1e-6f)
        val down = SmoothedEnvelopeGain(maxFrames = 30)
        run(down, inAmp = 0.05f, outAmp = 0.5f, frames = 30)
        assertTrue("压低（30 ms）一块内就到 −6 dB 附近：${down.lastDb}", down.lastDb <= -5.9f)
        val rise = SmoothedEnvelopeGain(maxFrames = 3)
        run(rise, inAmp = 0.5f, outAmp = 0.05f, frames = 3)
        assertTrue("抬高慢（180 ms）：3 帧只到 ${rise.lastDb}", rise.lastDb < 1f)
        run(down, inAmp = 0.05f, outAmp = 0.5f, frames = 30)
        assertTrue("不低于 −6 dB", down.lastDb >= SmoothedEnvelopeGain.MIN_DB - 1e-6f)
    }

    @Test fun silenceInvalidAndBypassNeverChaseGain() {
        val g = SmoothedEnvelopeGain(maxFrames = 30)
        val quiet = run(g, inAmp = 0f, outAmp = 0.3f, frames = 30)
        assertEquals("输入无声：不追增益", 0f, g.lastDb, 1e-6f)
        assertTrue(quiet.all { it.isFinite() })
        val n = 30 * frame
        val nanEnv = FloatArray(30) { Float.NaN }
        val out = tone(n) { 0.3f }
        g.apply(out, nanEnv, FloatArray(30))
        assertTrue("非有限包络不产生 NaN", out.all { it.isFinite() })
        val bypassed = tone(n) { 0.3f }
        val ref = bypassed.copyOf()
        run(g, 0.5f, 0.05f, 30)
        g.apply(bypassed, RmsEnvelopeMix.envelope(tone(n) { 0.5f }, 0, n), FloatArray(30) { 1f })
        assertArrayEquals("用户直通：逐点原样，且从 0 dB 重新接入", ref, bypassed, 0f)
        assertEquals(0f, g.lastDb, 0f)
    }

    @Test fun blockSizeDoesNotChangeTheResult() {
        val frames = 300
        val n = frames * frame
        val input = tone(n) { 0.02f + 0.5f * (((it / (frame * 17)) % 3) / 2f) }
        val output = tone(n) { 0.2f }
        fun render(blockFrames: Int): FloatArray {
            val g = SmoothedEnvelopeGain(maxFrames = blockFrames)
            val out = output.copyOf()
            var f = 0
            while (f < frames) {
                val len = blockFrames * frame
                val block = out.copyOfRange(f * frame, f * frame + len)
                val inEnv = RmsEnvelopeMix.envelope(input, f * frame, len)
                g.apply(block, inEnv, FloatArray(blockFrames) { 0.3f })
                System.arraycopy(block, 0, out, f * frame, len)
                f += blockFrames
            }
            return out
        }
        val std = render(30)
        val adv = render(25)
        val ps = render(50)
        var maxDiff = 0f
        for (i in std.indices) maxDiff = maxOf(maxDiff, abs(std[i] - adv[i]), abs(std[i] - ps[i]))
        assertTrue("标准 / 高级 / 省电三种分块同序列逐点一致：$maxDiff", maxDiff < 1e-6f)
    }

    @Test fun inFlightRateSlotsNeverAliasAndD1RatesArePerFrame() {
        val pool = FeatureWindowPool(NativeRvcEngine.MAX_IN_FLIGHT, 30)
        val slots = List(NativeRvcEngine.MAX_IN_FLIGHT + 1) { pool.next() }
        for (i in slots.indices) for (j in i + 1 until slots.size) assertNotSame("在途槽不串写", slots[i], slots[j])
        val t = NativeRvcEngine.T
        val d = AdaptiveFrameDriver(t, com.rvc.app.audio.AdaptiveVocalTracker())
        val block = 30
        val start = t - NativeRvcEngine.XF_FR - block
        d.step(1L, block, start, block, FloatArray(t) { 150f }, FloatArray(t) { 1f }, FloatArray(t) { 0.01f }, 0f, 0.4f, 0.33f, 0.4f)
        assertTrue("逐帧值有效", (start until start + block).all { d.rmsMixAt(it) in 0f..1f })
        assertEquals("越界下标夹到窗口内", d.rmsMixAt(t - 1), d.rmsMixAt(t + 50), 0f)
    }

    @Test fun experimentIsOffByDefaultAndGainIsDecidedInOnePlace() {
        assertFalse(AcousticTuning.EngineSwitches().envelopeSmooth)
        val engine = src("nativeengine/NativeRvcEngine.kt")
        assertTrue(engine.contains("val rateFrames = if (acoustic.envelopeSmooth && acoustic.rmsAlign && !RmsEnvelopeMix.isBypass(params.rmsMix)) {"))
        val emit = engine.substringAfter("private fun emit(").substringBefore("private fun rememberOutputTail(")
        // T-130：没有平滑增益时先试「包络 + 机架」合成一次跨 JNI，做不了才走这里；两条路逐位一致（RackNativeTest）。
        val legacy = emit.substringAfter("if (!smoothedGain.applyBlock(output, inputEnvelope, rateFrames, generator.serial)) {\n").substringBefore("\n            }\n")
        assertTrue("平滑路径与旧路径二选一", legacy.endsWith("                RmsEnvelopeMix.applyWith(output, inputEnvelope, rmsMix, synthOutEnv, synthGains)"))
        assertEquals("旧路径只有这一处", 1, Regex("RmsEnvelopeMix\\.applyWith\\(").findAll(emit).count())
        assertTrue("静音块之后从 0 dB 重新接入", engine.substringAfter("val output = NativeSola.fadeOutToSilence(").substringBefore("onOutput(output)").contains("smoothedGain.reset()"))
        assertFalse("合成线程不再每块分配包络 / 增益数组", emit.contains("RmsEnvelopeMix.apply(output"))
        assertTrue("设置页有开关", src("GlassSettingsScreen.kt").contains("AcousticTuning.KEY_ENVELOPE_SMOOTH, on"))
    }
}
