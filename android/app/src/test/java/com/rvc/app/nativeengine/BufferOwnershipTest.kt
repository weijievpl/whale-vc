package com.rvc.app.nativeengine

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos

/**
 * 审查 B07（Astra 蓝图 §4）：按缓冲所有权去掉实时路径的多余数组分配。
 * 复用后的 NativeSola / 包络 / 静音块必须与旧的「每次新分配」逐点一致；提交后立即用哨兵覆写源数组也不得串音。
 */
class BufferOwnershipTest {
    private val block = 14_400
    private val xf = NativeRvcEngine.XF
    private val fadeIn = FloatArray(xf) { i -> (0.5 - 0.5 * cos(PI * (i + 0.5) / xf)).toFloat() }

    private fun noise(n: Int, seed: Long): FloatArray {
        var x = seed
        return FloatArray(n) {
            x = (6364136223846793005L * x + 1442695040888963407L)
            ((x ushr 40).toInt() and 0xFFFF) / 32768f - 1f
        }
    }

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    /** 按引擎 emit 的分支顺序驱动一个 SOLA 实例；返回每块 (pcm, tail, shift) 的拷贝。 */
    private fun drive(sola: NativeSola, blocks: List<FloatArray>, modes: List<Int>, sentinel: Boolean): List<Triple<FloatArray, FloatArray?, Int>> {
        var prevTail: FloatArray? = null
        val out = ArrayList<Triple<FloatArray, FloatArray?, Int>>()
        for ((k, y0) in blocks.withIndex()) {
            val y = y0.copyOf()
            val tail = prevTail
            val spliced = when (modes[k]) {
                0 -> if (tail == null || sola.hasPrior()) sola.splice(tail, y, block) else sola.fixedFade(tail, y, block, fadeIn).also { sola.prime(y) }
                1 -> if (tail == null) sola.passthrough(y, block) else sola.fixedFade(tail, y, block, fadeIn)
                else -> { sola.reset(); prevTail = null; out += Triple(FloatArray(0), null, 0); continue }
            }
            prevTail = spliced.nextTail
            out += Triple(spliced.pcm.copyOf(), spliced.nextTail.copyOf(), spliced.shift)
            // 交出后立即用哨兵覆写：调用方的生成器输出与刚拿到的输出缓冲都不得影响下一块。
            if (sentinel) { y.fill(Float.NaN); spliced.pcm.fill(Float.NaN) }
        }
        return out
    }

    @Test fun reusedSolaIsPointwiseIdenticalToTheAllocatingOneAcrossModeSwitches() {
        val blocks = (0 until 40).map { noise(block + xf, 17L + it) }
        val modes = (0 until 40).map { k -> when { k % 13 == 7 -> 2; k % 9 < 4 -> 1; else -> 0 } }
        val reference = drive(NativeSola(), blocks, modes, sentinel = false)
        val reused = drive(NativeSola(reuseBuffers = true), blocks, modes, sentinel = true)
        for (k in blocks.indices) {
            assertArrayEquals("块 $k pcm", reference[k].first, reused[k].first, 0f)
            assertEquals("块 $k 位移", reference[k].third, reused[k].third)
            val a = reference[k].second
            val b = reused[k].second
            if (a == null) assertNull(b) else assertArrayEquals("块 $k 尾巴", a, b, 0f)
        }
    }

    @Test fun reuseModeHandsOutTheSameBuffersWhileTheDefaultAllocates() {
        val y1 = noise(block + xf, 1)
        val y2 = noise(block + xf, 2)
        val reuse = NativeSola(reuseBuffers = true)
        val a = reuse.splice(null, y1, block)
        val b = reuse.splice(a.nextTail, y2, block)
        assertSame("输出缓冲复用", a.pcm, b.pcm)
        assertSame("尾巴缓冲复用（先读完再覆写）", a.nextTail, b.nextTail)
        val fresh = NativeSola()
        val c = fresh.splice(null, y1, block)
        assertNotSame(c.pcm, fresh.splice(c.nextTail, y2, block).pcm)
    }

    @Test fun silenceBlocksReuseAClearedBufferWithTheSameFade() {
        val tail = FloatArray(xf) { .5f }
        val into = FloatArray(block) { 9f }
        val reused = NativeSola.fadeOutToSilence(tail, block, NativeSola.SILENCE_FADE_SAMPLES, into)
        assertSame(into, reused)
        assertArrayEquals(NativeSola.fadeOutToSilence(tail, block, NativeSola.SILENCE_FADE_SAMPLES), reused, 0f)
        assertEquals("上一轮内容已清零", 0f, reused[block - 1], 0f)
        assertNotSame("长度不符时新分配", into, NativeSola.fadeOutToSilence(tail, block / 2, 240, into))
    }

    @Test fun envelopeIntoMatchesTheAllocatingEnvelope() {
        val win = noise(NativeRvcEngine.WIN48, 5)
        for (tier in NativeEngineConfig.Tier.values()) {
            val offset = RmsEnvelopeMix.emittedInputOffset(NativeRvcEngine.T, tier.block, NativeRvcEngine.XF_FR, NativeRvcEngine.UPP)
            val buf = FloatArray(RmsEnvelopeMix.frames(tier.blockSamples)) { -1f }
            assertArrayEquals(RmsEnvelopeMix.envelope(win, offset, tier.blockSamples), RmsEnvelopeMix.envelopeInto(win, offset, tier.blockSamples, buf), 0f)
        }
        val wrong = runCatching { RmsEnvelopeMix.envelopeInto(win, 0, 14_400, FloatArray(29)) }
        assertTrue("长度不符拒绝", wrong.isFailure)
    }

    /** 三块在途、第四块被拒；包络缓冲只在它的块结束后才会被再次交出。 */
    @Test fun envelopeRingNeverHandsOutABufferStillInFlight() {
        val order = NativeBlockOrder()
        val pool = FeatureWindowPool(NativeRvcEngine.MAX_IN_FLIGHT, 30)
        val inFlight = ArrayDeque<FloatArray>()
        var accepted = 0
        var rejected = 0
        for (step in 0 until 200) {
            val slot = order.tryAcquire(14_400, NativeRvcEngine.MAX_IN_FLIGHT)
            if (slot == null) {
                rejected++
            } else {
                val buf = pool.next()
                assertFalse("第 $step 步把在途块的包络缓冲又交出去了", inFlight.any { it === buf })
                inFlight.addLast(buf)
                accepted++
            }
            // 合成线程按 FIFO 完成：每 2 步完成一块（让在途数在 3 附近波动）。
            if (step % 2 == 1 && inFlight.isNotEmpty()) { inFlight.removeFirst(); order.finish() }
            assertTrue(inFlight.size <= NativeRvcEngine.MAX_IN_FLIGHT)
        }
        assertTrue(accepted > 0 && rejected > 0)
        assertNull("第四块被拒", NativeBlockOrder().also { o -> repeat(3) { o.tryAcquire(1, 3) } }.tryAcquire(1, 3))
    }

    @Test fun captureWindowCopiesTheHopSoTheCallerMayOverwriteItImmediately() {
        val window = NativeCaptureWindow(NativeRvcEngine.WIN48)
        val hop = noise(14_400, 9)
        val keep = hop.copyOf()
        window.append(hop)
        hop.fill(Float.NaN)
        val snap = window.snapshot()
        assertTrue("哨兵没有进历史", snap.none { it.isNaN() })
        assertArrayEquals(keep, snap.copyOfRange(snap.size - keep.size, snap.size), 0f)
    }

    @Test fun engineOwnsItsBuffersAndNeverRetainsTheCallersHop() {
        val engine = src("nativeengine/NativeRvcEngine.kt")
        val submit = engine.substringAfter("fun submitHop(pcm48: FloatArray, tAvail: Long) {").substringBefore("/** 音高：按当前音高会话")
        val closure = submit.substringAfter("featExec.execute {")
        assertFalse("异步闭包不得引用调用方的 hop", closure.contains("pcm48"))
        assertTrue(engine.contains("private val sola = NativeSola(reuseBuffers = true)"))
        assertTrue(engine.contains("tail == null -> sola.passthrough(yFit, blockSamples)"))
        assertFalse(engine.contains("yFit.copyOfRange(0, blockSamples)"))
        assertTrue(engine.contains("into = silenceBuf,"))
        assertEquals("两种包络取法都走缓冲环", 2, Regex(Regex.escape("envelopePool.next()")).findAll(engine).count())
        assertTrue(src("OfflineAudioConverter.kt").contains("e.submitHop(block, System.nanoTime())"))
    }
}
