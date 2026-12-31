package com.rvc.app.nativeengine

import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-116 P2-A2 ~ A4：平滑增益的复位、无索引时的瞬态保护、跨角色淡化的处理阶段。
 */
class AcousticHandoverTest {
    private val frames = 30
    private val n = frames * RmsEnvelopeMix.FRAME
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
    private fun env(v: Float) = FloatArray(frames) { v }
    private fun rates(v: Float) = FloatArray(frames) { v }

    /** 输入比输出响很多：把增益拉到接近 +3 dB 上限。 */
    private fun boosted(serial: Long): SmoothedEnvelopeGain {
        val g = SmoothedEnvelopeGain(maxFrames = frames)
        repeat(10) { g.applyBlock(FloatArray(n) { 0.05f }, env(0.4f), rates(0f), serial) }
        assertTrue("前置条件：增益已拉高（${g.lastDb} dB）", g.lastDb > 2.5f)
        return g
    }

    private fun neutral(g: SmoothedEnvelopeGain, serial: Long): FloatArray =
        FloatArray(n) { 0.1f }.also { assertTrue(g.applyBlock(it, env(0.1f), rates(0f), serial)) }

    @Test fun smoothedGainRestartsFromZeroAfterBypassSilenceAndRoleChange() {
        val fresh = neutral(SmoothedEnvelopeGain(maxFrames = frames), 1L)
        assertEquals("全新实例的首块不改电平", 0.1f, fresh[0], 1e-6f)

        val bypassed = boosted(1L)
        val pcm = FloatArray(n) { 0.05f }
        assertFalse("旁路块不归它处理", bypassed.applyBlock(pcm, null, null, 1L))
        assertArrayEquals("旁路块逐点不动", FloatArray(n) { 0.05f }, pcm, 0f)
        assertArrayEquals("强增益 → 旁路 → 中性：与全新实例首块一致", fresh, neutral(bypassed, 1L), 0f)

        val silent = boosted(1L)
        silent.reset() // 静音块在合成线程上直接复位
        assertArrayEquals("静音之后重新接入", fresh, neutral(silent, 1L), 0f)

        assertArrayEquals("换了角色：首块不带旧角色的增益", fresh, neutral(boosted(1L), 2L), 0f)
        assertNotEquals("同一角色连续说话：增益照常承接，不每块清零", fresh[0], neutral(boosted(1L), 1L)[0], 1e-3f)

        val noInput = boosted(1L)
        noInput.applyBlock(FloatArray(n) { 0.05f }, null, rates(0f), 1L)
        assertEquals("没有输入包络也不留残值", 0f, noInput.lastDb, 0f)
    }

    @Test fun plosivesAreMaskedWithOrWithoutARetrievalIndex() {
        val t = NativeRvcEngine.T
        val upp = NativeRvcEngine.UPP
        val burst = 80
        val rnd = java.util.Random(116)
        val win = FloatArray(NativeRvcEngine.WIN48) { i ->
            val base = 0.02f * sin(2.0 * PI * 200.0 * i / 48_000).toFloat()
            if (i / upp in burst..burst + 2) base + (rnd.nextFloat() - 0.5f) * 0.8f else base
        }
        val energy = FloatArray(t); val scratch = FloatArray(t); val low = BooleanArray(t)
        FrameWeights.frameEnergies(win, t, upp, energy)
        FrameWeights.lowEnergyMask(energy, t, scratch, low)
        val f0 = FloatArray(t) { 200f }
        val confident = FloatArray(t) { 0.9f }
        val start = t - NativeRvcEngine.XF_FR - 30
        fun targets(prosody: Boolean, guard: Boolean): FloatArray {
            val masks = SpeechMasks(t)
            val counters = ProsodyCounters()
            // 掩码只收声音与音高：调用方有没有索引、检索率是不是 0，都走同一次计算。
            masks.update(prosody, guard, f0, low, energy, win, upp, counters)
            if (guard) assertEquals(1L, counters.transients)
            return FloatArray(35).also {
                FormantVoicing.targets(f0, f0, low, if (prosody) masks.whisper else null, if (guard) masks.transient else null, confident, 0.03f, start, 35, it)
            }
        }
        val guarded = targets(prosody = true, guard = true)
        for (k in 0..2) assertEquals("爆破帧 ${burst + k} 走干声", FormantVoicing.PLOSIVE, guarded[burst + k - start], 0f)
        assertEquals("前后浊音照常偏移", 1f, guarded[burst - 3 - start], 0f)
        assertEquals("对照：关掉瞬态保护时同一帧被当成浊音", 1f, targets(prosody = true, guard = false)[burst - start], 0f)

        val feature = src("nativeengine/NativeRvcEngine.kt").substringAfter("fun submitHop(").substringAfter("featExec.execute {").substringBefore("synExec.execute {")
        val update = feature.indexOf("speechMasks.update(prosody, transientGuard, f0, frameLowEnergy, frameEnergy, win48, UPP, prosodyCounters)")
        assertTrue("掩码在进入有原特征的分支之前算好", update in 0 until feature.indexOf("hubOut.raw?.let { raw ->"))
        assertTrue("C3 开着就算，不看检索", feature.contains("if (hubOut.raw != null || formantShift || lively) {\n                    speechMasks.update("))
        assertTrue("C3 判定不再附带有没有原特征的条件", feature.contains("whisper = if (prosody) speechMasks.whisper else null,") &&
            feature.contains("transient = if (transientGuard) speechMasks.transient else null,"))
    }

    @Test fun theOldTailPassesThePostStagesExactlyOnce() {
        val fadeLen = NativeHotSwapCrossfade.FADE_SAMPLES
        val size = 14_400
        val gain = 0.5f
        val fade = SwapFade()
        // 旧角色最后一块：在尾音区放一个单位脉冲。后级 = 固定增益 0.5。
        val at = 200
        val old = FloatArray(size).also { it[size - fadeLen + at] = 1f }
        fade.finish(old, ownsFade = true) { for (i in old.indices) old[i] *= gain }
        assertEquals("旧块自己过一次后级", gain, old[size - fadeLen + at], 0f)

        fade.arm()
        val fresh = FloatArray(size)
        var passes = 0
        fade.finish(fresh, ownsFade = true) { passes++; for (i in fresh.indices) fresh[i] *= gain }
        assertEquals(1, passes)
        val weight = cos(PI * 0.5 * (at + 0.5) / fadeLen).toFloat()
        assertEquals("旧分量只乘过一次增益（再过一次会是 ${gain * gain * weight}）", gain * weight, fresh[at], 1e-6f)
        for (i in fresh.indices) if (i != at) assertEquals(0f, fresh[i], 0f)

        val next = FloatArray(size) { 0.2f }
        fade.finish(next, ownsFade = true) {}
        assertTrue("只有切换后的第一块参与淡化", next.all { it == 0.2f })
    }

    @Test fun statefulPostStagesNeverSeeTheOldTailAgain() {
        // 后级带一个采样延迟的回声：旧尾音若再次进入，新块里会多出一份迟到的回声。
        class Echo(val delay: Int) {
            private val line = FloatArray(delay)
            private var p = 0
            fun run(x: FloatArray) {
                for (i in x.indices) {
                    val wet = line[p]
                    line[p] = x[i]
                    p = (p + 1) % delay
                    x[i] += 0.5f * wet
                }
            }
        }
        val size = 14_400
        val fade = SwapFade()
        val echo = Echo(3_000)
        val old = FloatArray(size).also { it[size - 100] = 1f }
        fade.finish(old, true) { echo.run(old) }
        fade.arm()
        val fresh = FloatArray(size)
        fade.finish(fresh, true) { echo.run(fresh) }
        val natural = 3_000 - 100
        assertEquals("旧块自己的回声照常收尾", 0.5f, fresh[natural], 1e-6f)
        val replayed = NativeHotSwapCrossfade.FADE_SAMPLES - 100
        assertTrue("淡出的旧尾音在淡化区内", abs(fresh[replayed]) > 0f)
        assertEquals("旧尾音没有再进一次回声", 0f, fresh[replayed + 3_000], 0f)
    }

    @Test fun inFlightOldBlocksAndErrorBlocksDoNotConsumeTheFade() {
        val size = 14_400
        val fade = SwapFade()
        fade.finish(FloatArray(size) { 0.4f }, true) {}
        fade.arm()
        val inFlight = FloatArray(size) { 0.3f }
        fade.finish(inFlight, ownsFade = false) {}
        assertTrue("旧代在途的块原样播出", inFlight.all { it == 0.3f })
        val first = FloatArray(size)
        fade.finish(first, ownsFade = true) {}
        assertEquals("新角色首块从最近一次成品尾音淡入", 0.3f, first[0], 1e-3f)
        assertEquals("30 ms 之后完全是新声音", 0f, first[NativeHotSwapCrossfade.FADE_SAMPLES], 0f)

        fade.reset()
        fade.arm()
        val clean = FloatArray(size) { 0.1f }
        fade.finish(clean, true) {}
        assertTrue("重新启动后没有旧尾音可淡", clean.all { it == 0.1f })

        val engine = src("nativeengine/NativeRvcEngine.kt")
        val emit = engine.substringAfter("private fun emit(").substringBefore("private fun rememberOutputTail(")
        val stage = emit.indexOf("swapFade.finish(output, ownsFade = applyHotSwapTransition && generator === activeGenerator) {")
        assertTrue("A4 / C3 / B1 都在淡化之前完成", stage in 0 until emit.indexOf("smoothedGain.applyBlock(") &&
            emit.indexOf("smoothedGain.applyBlock(") < emit.indexOf("formantShifter.processBlend(") &&
            emit.indexOf("formantShifter.processBlend(") < emit.indexOf("EchidnaRack.processPost(output, output.size)\n        }\n"))
        assertTrue("切换点只上膛，由合成线程消费", engine.substringAfter("private fun applyGeneratorSession(").substringBefore("\n    }\n").contains("swapFade.arm()"))
    }
}
