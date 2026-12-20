package com.rvc.app

import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 审查 E05：输出重采样 4 点三次插值（默认）与线性对照共用绝对时间轴、零逐块分配。 */
class ResamplerCubicTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }
            .replace("\r\n", "\n")

    private fun sine(n: Int, hz: Double, rate: Int = 40_000) =
        FloatArray(n) { (0.5 * sin(2 * PI * hz * it / rate)).toFloat() }

    /** 用 [RvcResampler.Core] 按给定分块处理整段，返回拼接后的输出。 */
    private fun run(src: FloatArray, sizes: IntArray, cubic: (Int) -> Boolean = { true }, rate: Int = 40_000): FloatArray {
        val core = RvcResampler.Core()
        val out = ArrayList<Float>()
        var off = 0
        var k = 0
        while (off < src.size) {
            val n = minOf(sizes[k % sizes.size], src.size - off)
            val block = src.copyOfRange(off, off + n)
            val buf = FloatArray(core.maxOutputFor(n, rate))
            val m = core.processInto(block, n, rate, buf, cubic(k))
            for (i in 0 until m) out += buf[i]
            off += n
            k++
        }
        return out.toFloatArray()
    }

    /** 旧实现（PR #194 之前）的 2 点线性插值，只用来对照每块产出的样本数。 */
    private class LegacyLinear {
        private var nextAbs = 0.0
        private var blockStart = 0L
        private var prev = 0f
        private var hasPrev = false
        fun count(src: FloatArray, rate: Int): Int {
            val ratio = rate.toDouble() / 48_000
            val n = src.size
            val ext = FloatArray(n + 1)
            ext[0] = if (hasPrev) prev else src[0]
            System.arraycopy(src, 0, ext, 1, n)
            val base = blockStart - 1
            var count = 0
            var p = nextAbs
            while (true) {
                val rel = p - base
                if (rel < 0) { p += ratio; continue }
                val i = rel.toInt()
                if (i + 1 >= ext.size) break
                count++
                p += ratio
            }
            nextAbs = p; blockStart += n; prev = src[n - 1]; hasPrev = true
            return count
        }
    }

    @Test fun cubicIsTheDefaultAndKernelPassesThroughItsSamplePoints() {
        assertTrue("默认三次插值", RvcResampler.cubicEnabled)
        assertEquals(0.3f, RvcResampler.catmullRom(0.9f, 0.3f, -0.7f, 0.2f, 0f), 0f)
        assertEquals(-0.7f, RvcResampler.catmullRom(0.9f, 0.3f, -0.7f, 0.2f, 0.99999f), 1e-4f)
        // 对二次多项式精确：y = 2x² − 3x + 1，在 x = 1 + t 处取值。
        fun q(x: Float) = 2 * x * x - 3 * x + 1
        for (t in listOf(0.1f, 0.25f, 0.5f, 0.8f)) {
            assertEquals(q(1 + t), RvcResampler.catmullRom(q(0f), q(1f), q(2f), q(3f), t), 1e-5f)
        }
    }

    @Test fun anyBlockSizeMatchesWholeStreamExactlyForBothKernels() {
        val x = sine(9_600, 1_234.0)
        for (cubic in listOf(true, false)) {
            val whole = run(x, intArrayOf(x.size), { cubic })
            val chunked = run(x, intArrayOf(480, 1_600, 333, 960, 25, 2_000, 1, 2), { cubic })
            assertArrayEquals("cubic=$cubic", whole, chunked, 1e-6f)
        }
    }

    @Test fun perBlockOutputCountIsIdenticalToTheLegacyLinearTimeline() {
        for (rate in listOf(40_000, 32_000)) {
            val legacy = LegacyLinear()
            val core = RvcResampler.Core()
            val n = rate / 1000 * 350 // 标准档 350 ms 窗口
            repeat(6) { b ->
                val block = sine(n, 440.0, rate)
                val buf = FloatArray(core.maxOutputFor(n, rate))
                val got = core.processInto(block, n, rate, buf, true)
                assertEquals("rate=$rate block=$b", legacy.count(block, rate), got)
                if (b > 0) assertEquals("稳态每块恒为 350 ms @48k", 16_800, got)
            }
        }
    }

    @Test fun cubicTracksTheIdealSignalFarBetterThanLinear() {
        fun rmsError(hz: Double, cubic: Boolean): Double {
            val x = sine(8_000, hz)
            val y = run(x, intArrayOf(960), { cubic })
            var sum = 0.0
            var cnt = 0
            for (m in 100 until y.size) {
                val q = m * (40_000.0 / 48_000) - 1 // 两种插值共用的时间轴：晚 1 个源样本
                val ideal = 0.5 * sin(2 * PI * hz * q / 40_000)
                sum += (y[m] - ideal) * (y[m] - ideal)
                cnt++
            }
            return sqrt(sum / cnt)
        }
        val lin1k = rmsError(1_000.0, false)
        val cub1k = rmsError(1_000.0, true)
        val lin8k = rmsError(8_000.0, false)
        val cub8k = rmsError(8_000.0, true)
        assertTrue("1 kHz: cubic $cub1k vs linear $lin1k", cub1k < lin1k * 0.05)
        assertTrue("8 kHz: cubic $cub8k vs linear $lin8k", cub8k < lin8k * 0.4)
    }

    @Test fun switchingKernelsMidStreamKeepsTheTimeline() {
        val x = sine(12_000, 300.0)
        val allCubic = run(x, intArrayOf(960))
        val alternating = run(x, intArrayOf(960), { it % 2 == 0 })
        assertEquals(allCubic.size, alternating.size)
        for (i in allCubic.indices) assertTrue("i=$i", abs(allCubic[i] - alternating[i]) < 1e-3f)
    }

    @Test fun steadyStateNeverGrowsBuffersAndPassthroughIsBitExact() {
        val core = RvcResampler.Core()
        val block = sine(960, 700.0)
        val buf = FloatArray(core.maxOutputFor(960, 40_000))
        core.processInto(block, 960, 40_000, buf, true)
        val cap = core.extCapacity()
        repeat(200) { assertTrue(core.processInto(block, 960, 40_000, buf, it % 2 == 0) <= buf.size) }
        assertEquals("no per-block growth", cap, core.extCapacity())

        val stream = RvcResampler.Stream()
        val pcm = ShortArray(stream.maxOutputFor(960, 40_000))
        stream.processInto(block, 960, 40_000, 1f, pcm)
        val fcap = stream.floatCapacity()
        repeat(200) { stream.processInto(block, 960, 40_000, 1f, pcm) }
        assertEquals(fcap, stream.floatCapacity())

        val pass = FloatArray(960)
        assertEquals(960, RvcResampler.Core().processInto(block, 960, 48_000, pass, true))
        assertArrayEquals(block, pass, 0f)
    }

    @Test fun engineAndInjectionShareTheCoreAndTheDeveloperSwitch() {
        val engine = src("nativeengine/NativeRvcEngine.kt")
        val fr = engine.substringAfter("internal class FloatResampler {").substringBefore("\n}\n")
        assertTrue(fr.contains("private val core = com.rvc.app.RvcResampler.Core()"))
        assertTrue(fr.contains("core.processInto(src, src.size, srcRate, scratch, com.rvc.app.RvcResampler.cubicEnabled)"))
        assertTrue("中转缓冲只在更大块时增长", fr.contains("if (scratch.size < need) scratch = FloatArray(need)"))
        assertTrue(!fr.contains("FloatArray(n + 1)"))
        assertTrue(engine.contains("cubicResample = com.rvc.app.RvcResampler.cubicEnabled,"))

        val resampler = src("RvcResampler.kt")
        val stream = resampler.substringAfter("class Stream {").substringBefore("class Core {")
        assertTrue(stream.contains("core.processInto(src, n, srcRate, f, cubicEnabled)"))
        assertTrue(resampler.contains("@Volatile\n    var cubicEnabled: Boolean = true"))

        val settings = src("GlassSettingsScreen.kt")
        val dev = settings.substringAfter("private fun AcousticTuningSwitches() {")
        assertTrue(dev.contains("RvcResampler.cubicEnabled = on"))
        assertTrue(dev.contains("prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_CUBIC_RESAMPLE, on)"))
        val vm = src("RvcViewModel.kt")
        assertTrue(vm.contains("core.prefs.getBoolean(com.rvc.app.audio.AcousticTuning.KEY_CUBIC_RESAMPLE, true)"))
        assertTrue(
            com.rvc.app.audio.AcousticTuning.engineSummary(com.rvc.app.audio.AcousticTuning.EngineSwitches(), 0, 0, 0, 0, cubicResample = false)
                .endsWith("| E05 输出重采样=线性插值（对照）"),
        )
    }
}
