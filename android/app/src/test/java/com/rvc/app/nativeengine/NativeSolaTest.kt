package com.rvc.app.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * SOLA2（NativeSola）拼接的单测。
 *
 * 源码口径（NativeSola.kt）：
 *  - 输出长度恒为 blockSamples（固定长度，负位移不会让播出变短）；
 *  - 负位移 k<0 时 curAt 从上一块的 prevTail[overlap + k] 取，不会索引 y[-n]；
 *  - 参数约束 F + S <= XF，且 S 必须为偶数。
 */
class NativeSolaTest {
    private val blockSamples = 1920
    private val xf = NativeRvcEngine.XF // 2400（const，编译期内联）

    private fun sine(startSample: Int, count: Int, freq: Double = 440.0, amp: Double = 1.0) =
        FloatArray(count) { (amp * sin(2.0 * PI * freq * (startSample + it) / 48000.0)).toFloat() }

    /** 确定性伪随机序列（LCG）。正弦有周期性，会把 -100 位移混叠成 +9，必须用非周期信号。 */
    private fun noise(count: Int, seed: Long = 7L): FloatArray {
        var x = seed
        return FloatArray(count) {
            x = (1103515245L * x + 12345L) and 0x7fffffffL
            ((x.toDouble() / 2147483648.0) * 2.0 - 1.0).toFloat()
        }
    }

    @Test
    fun `identity sine keeps zero shift and fixed block length`() {
        val sola = NativeSola()
        val first = sine(0, blockSamples + xf)
        val head = sola.splice(null, first, blockSamples)
        assertEquals(blockSamples, head.pcm.size)
        assertEquals(xf, head.nextTail.size)
        assertEquals(0, head.shift)

        val second = sine(blockSamples, blockSamples + xf)
        val out = sola.splice(head.nextTail, second, blockSamples)
        assertEquals(blockSamples, out.pcm.size)
        assertEquals(0, out.shift)

        val expected = second.copyOfRange(0, blockSamples)
        for (i in 0 until blockSamples) {
            assertEquals("i=$i", expected[i].toDouble(), out.pcm[i].toDouble(), 1e-4)
        }
    }

    @Test
    fun `negative shift reads the previous tail and keeps fixed length`() {
        val sola = NativeSola()
        val base = noise(7000)
        val first = base.copyOfRange(0, blockSamples + xf)
        val head = sola.splice(null, first, blockSamples)

        // 当前块相对上一块前移 100 采样 => 对齐需要 d* = -100（负偏移走 prevTail 分支）
        val second = base.copyOfRange(blockSamples + 100, blockSamples + 100 + blockSamples + xf)
        val out = sola.splice(head.nextTail, second, blockSamples)

        assertTrue("shift=${out.shift}", out.shift in -102..-98)
        // 固定长度：负位移不改播出长度
        assertEquals(blockSamples, out.pcm.size)
        assertEquals(xf, out.nextTail.size)
        for (v in out.pcm) assertTrue("not finite: $v", v.isFinite())
    }

    @Test
    fun `silence yields zeros without nan`() {
        val sola = NativeSola()
        val zeros = FloatArray(blockSamples + xf)
        val head = sola.splice(null, zeros, blockSamples)
        val out = sola.splice(head.nextTail, zeros, blockSamples)

        assertEquals(0, out.shift)
        assertEquals(blockSamples, out.pcm.size)
        for (v in out.pcm) {
            assertTrue("NaN/inf: $v", v.isFinite())
            assertEquals(0.0, v.toDouble(), 0.0)
        }
    }

    @Test
    fun `two hundred drifted blocks stay bounded and never throw`() {
        val sola = NativeSola()
        val step = blockSamples + 240
        val base = noise(200 * step + blockSamples + xf)
        var prevTail: FloatArray? = null
        var maxAbsShift = 0

        // 【声学 A3】搜索范围扩到 ±S/2（±408 样本 = ±8.5ms）：平移始终落在搜索范围内。
        val half = sola.searchSamples / 2
        repeat(200) { block ->
            val offset = block * step
            val y = base.copyOfRange(offset, offset + blockSamples + xf)
            val spliced = sola.splice(prevTail, y, blockSamples)
            assertEquals(blockSamples, spliced.pcm.size)
            assertTrue("block=$block shift=${spliced.shift}", abs(spliced.shift) <= half)
            maxAbsShift = maxOf(maxAbsShift, abs(spliced.shift))
            prevTail = spliced.nextTail
        }
        assertTrue("maxAbsShift=$maxAbsShift", maxAbsShift <= half)
    }

    @Test
    fun `fixed fade blends previous tail into the head`() {
        val sola = NativeSola()
        val fadeIn = FloatArray(xf) { i -> (0.5 - 0.5 * cos(PI * (i + 0.5) / xf)).toFloat() }
        val prevTail = FloatArray(xf) { 1f }
        val y = FloatArray(blockSamples + xf) { 2f }

        val out = sola.fixedFade(prevTail, y, blockSamples, fadeIn)
        assertEquals(blockSamples, out.pcm.size)
        assertEquals(0, out.shift)
        // blockSamples(1920) < overlap(2400)，整块都落在淡入区：out[i] = 1*(1-fadeIn) + 2*fadeIn = 1 + fadeIn
        for (i in out.pcm.indices) {
            assertEquals("i=$i", 1.0 + fadeIn[i].toDouble(), out.pcm[i].toDouble(), 1e-6)
        }
        assertEquals(1f, out.pcm[0], 1e-6f)
        for (i in 1 until out.pcm.size) {
            assertTrue("i=$i", out.pcm[i] >= out.pcm[i - 1] - 1e-6f)
        }
    }

    @Test
    fun `rejects fade plus search beyond the overlap window`() {
        assertThrows(IllegalArgumentException::class.java) {
            NativeSola(fadeSamples = 2000, searchSamples = 480, overlap = 2400)
        }
    }

    @Test
    fun `rejects non positive and odd parameters`() {
        assertThrows(IllegalArgumentException::class.java) { NativeSola(fadeSamples = 0) }
        assertThrows(IllegalArgumentException::class.java) { NativeSola(overlap = 0) }
        assertThrows(IllegalArgumentException::class.java) { NativeSola(searchSamples = 481) }
    }

    @Test
    fun `quiet fade uses only the pending tail then exact zeros`() {
        val output = NativeSola.fadeOutToSilence(FloatArray(2400) { .75f }, 960, 240)
        assertEquals(960, output.size)
        assertTrue(output[0] > output[1])
        assertTrue(output[0] > .74f)
        assertEquals(0f, output[239], 1e-6f)
        for (i in 240 until output.size) assertEquals("i=$i", 0f, output[i], 0f)
    }

    @Test
    fun `quiet fade with no pending tail emits exact silence`() {
        assertEquals(0f, NativeSola.fadeOutToSilence(null, 960, 240).maxOrNull() ?: 1f, 0f)
    }
}
