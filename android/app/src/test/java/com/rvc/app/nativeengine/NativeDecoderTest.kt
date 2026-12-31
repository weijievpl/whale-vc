/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.pthimport.DecoderPack
import com.rvc.app.pthimport.DecoderShape
import com.rvc.app.pthimport.FaissImport
import com.rvc.app.pthimport.Half
import com.rvc.app.pthimport.PthImport
import com.rvc.app.pthimport.TemplateFit
import com.rvc.app.nativeengine.DecoderFixtures.kitBytes
import com.rvc.app.nativeengine.DecoderFixtures.resampler
import com.rvc.app.nativeengine.DecoderFixtures.small
import com.rvc.app.nativeengine.DecoderFixtures.weights
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * T-189：安装包里六种结构的真实模板，配上通道很少的随机权重，照 ONNX 定义用双精度算一遍，
 * 再和「权重打包 → 出货的 C++ 声码器」算出来的波形对答案。算法、权重摆法、补零、斜率、滤波器相位，哪一处错了都过不去。
 */
class NativeDecoderTest {
    @get:Rule val folder = TemporaryFolder()
    @Before fun attachNative() = HostNativeBuild.loadDecoder()

    private fun floats(t: OnnxReference.Tensor) = FloatArray(t.v.size) { t.v[it].toFloat() }

    private fun packed(shape: DecoderShape, weights: Map<String, OnnxReference.Tensor>, resampler: FloatArray): File {
        val file = folder.newFile()
        val pack = DecoderPack(shape, file)
        // 来的顺序不该有影响，倒着送。
        for ((name, t) in weights.entries.reversed()) pack.offer(name, floats(t), t.dims.toList())
        pack.offer("n.flow.flows.0.pre.weight", FloatArray(4), listOf(2, 2))
        pack.finish(resampler)
        return file
    }

    private fun direct(values: FloatArray): ByteBuffer = ByteBuffer.allocateDirect(4 * values.size).order(ByteOrder.nativeOrder()).also { it.asFloatBuffer().put(values) }

    private fun snr(want: DoubleArray, got: FloatArray): Double {
        assertEquals(want.size, got.size)
        var signal = 0.0; var error = 0.0
        for (i in want.indices) { signal += want[i] * want[i]; error += (want[i] - got[i]).let { it * it } }
        return 10 * Math.log10(signal / error)
    }

    /**
     * 权重包里存的是半精度，光是舍入就差出 65 dB 上下。参考图换成同样舍入过的权重，剩下的差别就只能来自算法。
     * 音色那一层先并进第一层的偏置再舍入，和打包时一样。
     */
    private fun rounded(weights: Map<String, OnnxReference.Tensor>): Map<String, OnnxReference.Tensor> {
        fun half(t: OnnxReference.Tensor) =
            OnnxReference.Tensor(t.dims, DoubleArray(t.v.size) { FaissImport.half(Half.fromFloat(t.v[it].toFloat()).toInt() and 0xffff).toDouble() })
        val speaker = weights.getValue("n.emb_g.weight").let { t -> t.v.copyOf(t.dims.last()) }
        val cond = weights.getValue("n.dec.cond.weight").v
        val shift = weights.getValue("n.dec.cond.bias").v
        return weights.mapValues { (name, t) ->
            when (name) {
                "n.emb_g.weight", "n.dec.m_source.l_linear.weight", "n.dec.m_source.l_linear.bias" -> t
                "n.dec.cond.weight", "n.dec.cond.bias" -> OnnxReference.Tensor(t.dims, DoubleArray(t.v.size))
                "n.dec.conv_pre.bias" -> half(OnnxReference.Tensor(t.dims, DoubleArray(t.v.size) { c ->
                    t.v[c] + shift[c] + speaker.indices.sumOf { cond[c * speaker.size + it] * speaker[it] }
                }))
                else -> half(t)
            }
        }
    }

    /** 模板里声码器那一段照 ONNX 定义用双精度算出来的波形。 */
    private fun reference(base: String, used: Map<String, OnnxReference.Tensor>, z: FloatArray, pitch: FloatArray, phase: Float): DoubleArray {
        val graph = OnnxReference(kitBytes("${base}_L35_f32.onnx"), used)
        val startPhase = graph.nodes.single { it.op == "ScatterND" && it.name.startsWith("/dec/m_source") }.outputs.single()
        return graph.run(
            mapOf(
                "/Mul_3_output_0" to OnnxReference.Tensor(listOf(1, z.size / pitch.size, pitch.size), z),
                "/Slice_1_output_0" to OnnxReference.Tensor(listOf(1, pitch.size), pitch),
                startPhase to OnnxReference.Tensor(listOf(1, 1, 1), floatArrayOf(phase)),
            ),
            "audio",
        ).v
    }

    /** [x] 中间 16,384 点（48 kHz）在各频段里的能量，加汉宁窗。 */
    private fun bandEnergy(x: DoubleArray, bandsKhz: List<Pair<Int, Int>>): List<Double> {
        val n = 16_384
        val from = (x.size - n) / 2
        val re = DoubleArray(n) { x[from + it] * (0.5 - 0.5 * Math.cos(2 * Math.PI * it / n)) }
        val im = DoubleArray(n)
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) { val t = re[i]; re[i] = re[j]; re[j] = t }
        }
        var size = 2
        while (size <= n) {
            for (start in 0 until n step size) for (k in 0 until size / 2) {
                val c = Math.cos(-2 * Math.PI * k / size); val s = Math.sin(-2 * Math.PI * k / size)
                val a = start + k; val b = a + size / 2
                val r = re[b] * c - im[b] * s; val q = re[b] * s + im[b] * c
                re[b] = re[a] - r; im[b] = im[a] - q; re[a] += r; im[a] += q
            }
            size *= 2
        }
        return bandsKhz.map { (lo, hi) -> (lo * 1000L * n / 48_000 until hi * 1000L * n / 48_000).sumOf { re[it.toInt()] * re[it.toInt()] + im[it.toInt()] * im[it.toInt()] } }
    }

    /**
     * T-198：老板听着像隔了一层，先查 40k 音色的高频是不是在声码器里丢的。手机上跑的半精度和全精度参考一段一段比：
     * 误差带着相位一起算，所以升到 48k 时错半个样本、少一点高频，都会让那一段的数字掉下来。
     */
    @Test fun the40kVoicesKeepTheirHighBand() {
        val bands = listOf(0 to 4, 4 to 8, 8 to 12, 12 to 16)
        for (base in listOf("v1_40k", "v2_40k")) {
            val shape = small(base)
            val weights = weights(base, shape)
            val random = java.util.Random(40)
            val z = FloatArray(shape.features * 35) { random.nextGaussian().toFloat() }
            val pitch = FloatArray(35) { (180 + 60 * Math.sin(it * 0.3)).toFloat() }
            val want = reference(base, weights, z, pitch, 0.2f)
            val pack = DecoderPack.open(packed(shape, weights, resampler(base)))!!
            NativeDecoder.open(pack, 35, 2, DecoderNative.HALF).use { decoder ->
                val got = FloatArray(35 * 480)
                decoder.decode(direct(z), 35, 0, 35, 0, pitch, 0, 0.2f, 0, 1, got, noise = 0f)
                val signal = bandEnergy(want, bands)
                val made = bandEnergy(DoubleArray(got.size) { got[it].toDouble() }, bands)
                val error = bandEnergy(DoubleArray(got.size) { got[it] - want[it] }, bands)
                val match = bands.indices.map { 10 * Math.log10(signal[it] / error[it]) }
                val level = bands.indices.map { 10 * Math.log10(made[it] / signal[it]) }
                HostNativeBuild.note("[T-198] $base 半精度分频段：" + bands.indices.joinToString("，") { "${bands[it].first}–${bands[it].second} kHz 信噪比 ${"%.1f".format(match[it])} dB、响度差 ${"%+.3f".format(level[it])} dB" })
                for (i in bands.indices) {
                    assertTrue("$base ${bands[i]} 只有 ${match[i]} dB", match[i] > 40)
                    assertTrue("$base ${bands[i]} 响度差 ${level[i]} dB", Math.abs(level[i]) < 0.05)
                }
            }
        }
    }

    /** 模板自带的 40k → 48k 滤波器：14 kHz 以下是平的，升采样多出来的镜像在 80 dB 以下。 */
    @Test fun theFilterThatRaises40kTo48kDoesNotDullTheTop() {
        for (base in listOf("v1_40k", "v2_40k")) {
            val taps = resampler(base)
            fun level(hz: Int): Double {
                val w = 2 * Math.PI * hz / 240_000
                val re = taps.indices.sumOf { taps[it] * Math.cos(w * it) }
                val im = taps.indices.sumOf { taps[it] * Math.sin(w * it) }
                return 20 * Math.log10(Math.hypot(re, im) / 6)
            }
            HostNativeBuild.note("[T-198] $base 升到 48k 的滤波器：" + listOf(4, 8, 12, 14, 15, 16, 17, 18).joinToString("，") { "$it kHz ${"%.2f".format(level(it * 1000))} dB" })
            for (khz in 1..14) assertEquals("$khz kHz", 0.0, level(khz * 1000), 0.02)
            assertEquals("16 kHz", -0.46, level(16_000), 0.05)
            for (khz in 1..16) assertTrue("$khz kHz 的镜像", level(40_000 - khz * 1000) < -80)
        }
    }

    @Test fun everyRealTemplateGivesTheSameSound() {
        for (base in TemplateFit.templates.keys) {
            val shape = small(base)
            val weights = weights(base, shape)
            val random = java.util.Random(base.hashCode().toLong())
            val frames = 35
            val z = FloatArray(shape.features * frames) { random.nextGaussian().toFloat() }
            val pitch = FloatArray(frames) { if (it % 13 > 10) 0f else (200 + 90 * Math.sin(it * 0.4)).toFloat() }
            val phase = 0.37f

            fun reference(used: Map<String, OnnxReference.Tensor>) = reference(base, used, z, pitch, phase)
            // 全精度那条查算法，和舍入过的权重比；半精度是手机上跑的，和没动过的原始权重比。
            val algorithm = reference(rounded(weights))
            val original = reference(weights)
            val pack = DecoderPack.open(packed(shape, weights, resampler(base)))!!
            for ((kind, want, floor) in listOf(Triple(DecoderNative.FLOAT, algorithm, 90.0), Triple(DecoderNative.HALF, original, 50.0))) {
                NativeDecoder.open(pack, frames, 2, kind).use { decoder ->
                    val out = FloatArray(frames * 480)
                    assertFalse(decoder.decode(direct(z), frames, 0, frames, 0, pitch, 0, phase, 0, 1, out, noise = 0f))
                    val match = snr(want, out)
                    HostNativeBuild.note("[T-189] $base ${if (kind == DecoderNative.HALF) "半精度" else "全精度"}：${"%.1f".format(match)} dB")
                    assertTrue("$base 第 $kind 种精度只有 $match dB", match > floor)
                }
            }
        }
    }

    @Test fun theSixShapesAreTheOnesTheTemplatesDeclare() {
        for (base in TemplateFit.templates.keys) {
            val shape = DecoderShape.of(base)!!
            val rows = PthImport.parsePlan(kitBytes("${base}_L55.plan").toString(Charsets.UTF_8)).rows.filter { it.kind == 'R' }.associate { it.name to it.dims }
            assertEquals(listOf(shape.first, shape.features, 7), rows["n.dec.conv_pre.weight"])
            assertEquals(shape.stages.size, rows.keys.count { it.matches(Regex("n\\.dec\\.ups\\.\\d+\\.weight")) })
            shape.stages.forEachIndexed { i, s ->
                assertEquals(listOf(s.channels * 2, s.channels, s.taps), rows["n.dec.ups.$i.weight"])
                assertEquals(shape.stride(i), OnnxPieces(ByteBuffer.wrap(kitBytes("${base}_L35_f32.onnx"))).let { p -> p.integers(p.nodes.single { it.name == "/dec/noise_convs.$i/Conv" }, "strides").single() })
            }
            val counts = LongArray(2)
            assertTrue(DecoderNative.nativeMeasure(shape.describe(55), counts))
            assertEquals(shape.floats.toLong(), counts[0])
            val halves = rows.filterKeys { it.startsWith("n.dec.") && it.removePrefix("n.dec.").substringBefore('.') !in listOf("cond", "m_source") }.values.sumOf { it.fold(1L, Long::times) }
            assertEquals("$base 的权重一个不多一个不少", halves, counts[1])
        }
        assertNull(DecoderShape.of("v3_40k"))
        assertNull(DecoderShape.of("v2_44k"))
    }

    /** 一块接一块往下解：说接上了就真接上了，跳过的帧不写出来，每一块都写在该写的位置。 */
    @Test fun liveBlocksFollowOneAnother() {
        val shape = small("v2_40k")
        val pack = DecoderPack.open(packed(shape, weights("v2_40k", shape), resampler("v2_40k")))!!
        val random = java.util.Random(3)
        val total = 60
        val z = FloatArray(shape.features * total) { random.nextGaussian().toFloat() }
        val pitch = FloatArray(total) { 220f }
        val features = direct(z)
        fun phaseAt(frame: Int) = (frame * 2.2 % 1.0).toFloat()
        NativeDecoder.open(pack, 60, 1, DecoderNative.FLOAT).use { decoder ->
            val whole = FloatArray(total * 480)
            decoder.decode(features, total, 0, total, 0, pitch, 0, phaseAt(0), 0, 1, whole)
            assertTrue(decoder.bytes > 0)
            assertTrue(decoder.spent().take(10).all { it > 0 })

            // 每次给 20 帧新的、16 帧后文，从头两块接出来的和整段解的是同一个声音。
            val joined = FloatArray(40 * 480 + 1)
            val part = FloatArray(36 * 480)
            assertFalse(decoder.decode(features, total, 0, 36, 20, pitch, 0, phaseAt(0), 0, 2, part))
            part.copyInto(joined, 1, 0, 20 * 480)
            assertTrue(decoder.decode(features, total, 20, 36, 20, pitch, 20, phaseAt(20), 20, 2, part))
            part.copyInto(joined, 1 + 20 * 480, 0, 20 * 480)
            val match = snr(DoubleArray(40 * 480) { whole[it].toDouble() }, joined.copyOfRange(1, joined.size))
            assertTrue("接起来和整段差 $match dB", match > 90)

            // 只要后面几帧：前面的照算不写，位置从 outAt 起。
            val tail = FloatArray(10 * 480 + 7) { 9f }
            decoder.decode(features, total, 0, total, 0, pitch, 0, phaseAt(0), 0, 3, tail, outAt = 7, skip = 50)
            assertArrayEquals(whole.copyOfRange(50 * 480, 60 * 480), tail.copyOfRange(7, tail.size), 0f)
            assertTrue(tail.take(7).all { it == 9f })

            // 位置对得上，编号不同：从头算。
            decoder.decode(features, total, 0, 36, 20, pitch, 0, phaseAt(0), 0, 4, part)
            assertFalse(decoder.decode(features, total, 20, 36, 20, pitch, 20, phaseAt(20), 20, 5, part))
            decoder.forget()
            assertFalse(decoder.decode(features, total, 40, 20, 0, pitch, 40, phaseAt(40), 40, 5, part))

            val before = part.copyOf()
            for (wrong in listOf<() -> Unit>(
                { decoder.decode(features, total, 30, 36, 20, pitch, 30, 0f, 0, 6, part) },
                { decoder.decode(features, total, 0, 36, 20, pitch, 40, 0f, 0, 6, part) },
                { decoder.decode(features, total, 0, 36, 20, pitch, 0, 0f, 0, 6, FloatArray(100)) },
                { decoder.decode(ByteBuffer.allocateDirect(64), total, 0, 36, 20, pitch, 0, 0f, 0, 6, part) },
                { decoder.decode(features, total, 0, 36, 20, pitch, 0, Float.NaN, 0, 6, part) },
            )) {
                assertEquals(DecoderNative.BAD_INPUT, assertThrows(NativeDecoder.Failed::class.java) { wrong() }.code)
            }
            assertArrayEquals("失败的一次不碰输出", before, part, 0f)
        }
    }

    @Test fun aBrokenPackIsNeverOpened() {
        val shape = small("v2_40k")
        val weights = weights("v2_40k", shape)
        val taps = resampler("v2_40k")
        fun reason(change: (MutableMap<String, OnnxReference.Tensor>) -> Unit): String? =
            assertThrows(DecoderPack.Unfit::class.java) { packed(shape, weights.toMutableMap().also(change), taps) }.message

        assertEquals("缺少 dec.ups.1.bias", reason { it.remove("n.dec.ups.1.bias") })
        assertTrue(reason { it["n.dec.conv_post.weight"] = OnnxReference.Tensor(listOf(1, 32, 7), FloatArray(224)) }!!.contains("应当是 [1, 16, 7]"))
        assertEquals("多出一层 dec.conv_post.bias", reason { it["n.dec.conv_post.bias"] = OnnxReference.Tensor(listOf(1), FloatArray(1)) })
        assertTrue(reason { it["n.dec.ups.0.bias"] = OnnxReference.Tensor(listOf(32), FloatArray(32) { 70000f }) }!!.contains("超出半精度范围"))
        assertTrue(reason { it["n.dec.cond.bias"] = OnnxReference.Tensor(listOf(32), FloatArray(32) { Float.NaN }) }!!.contains("超出半精度范围"))
        assertThrows(DecoderPack.Unfit::class.java) { packed(shape, weights, FloatArray(72)) }

        val good = packed(shape, weights, taps)
        assertNotNull(DecoderPack.open(good))
        val bytes = good.readBytes()
        fun reopened(change: (ByteArray) -> ByteArray) = DecoderPack.open(folder.newFile().also { it.writeBytes(change(bytes.copyOf())) })
        assertNull("少一个字节", reopened { it.copyOf(it.size - 1) })
        assertNull("格式版本不同", reopened { it.also { b -> b[4] = 9 } })
        assertNull("通道被改过", reopened { it.also { b -> b[32] = 64 } })
        assertNull("空文件", reopened { ByteArray(0) })
        assertNull(DecoderPack.open(File(folder.root, "没有这个文件")))
        // 没写完的文件头是空的，认不出来。
        val half = folder.newFile()
        DecoderPack(shape, half).offer("n.dec.ups.0.bias", FloatArray(32), listOf(32))
        assertNull(DecoderPack.open(half))
    }

    /**
     * T-216：真实的通道数（512 → 256 → 128……）下，半精度比全精度差多少、解 0.1 秒做几次向量运算。
     * 上面那些小结构通道太少，几百个数连着加攒出来的误差看不到。[before] 是分组相加之前同一套权重的数，在同一台机器上量的：
     * 精度要明显高出来，运算和内存读写一次都不许比那时多。手机上快不快要在手机上量，这里守的是「没有偷偷多算」。
     */
    @Test fun realSizesKeepTheirAccuracyWithoutExtraWork() {
        class Cost(val half: Double, val arithmetic: Long, val memory: Long)
        val before = mapOf(
            "v1_32k" to Cost(40.25, 106_934_582, 30_970_210),
            "v2_32k" to Cost(44.19, 157_789_196, 42_916_016),
            "40k" to Cost(47.03, 185_209_324, 49_142_276),
            "v1_48k" to Cost(45.04, 138_182_344, 38_195_532),
            "v2_48k" to Cost(49.41, 224_954_064, 59_430_368),
        )
        val (exit, log) = HostNativeBuild.runDecoderBench()
        HostNativeBuild.note("[T-216] 真实通道数，解 0.1 秒：\n$log")
        assertEquals(log, 0, exit)
        val line = Regex("(\\S+) half=([\\d.]+) arithmetic=(\\d+) memory=(\\d+) ms=[\\d.]+")
        val now = line.findAll(log).associate { m -> m.groupValues[1] to Cost(m.groupValues[2].toDouble(), m.groupValues[3].toLong(), m.groupValues[4].toLong()) }
        assertEquals(before.keys, now.keys)
        for ((name, cost) in now) {
            val old = before.getValue(name)
            assertTrue("$name 半精度 ${cost.half} dB", cost.half > old.half + 9)
            assertTrue("$name 运算 ${cost.arithmetic} 次", cost.arithmetic in 1..old.arithmetic)
            assertTrue("$name 读写 ${cost.memory} 次", cost.memory in 1..old.memory)
        }
        assertTrue("五种结构平均", now.values.map { it.half }.average() > 55)
    }

    @Test fun theDecoderPassesTheMemoryAndThreadCheckers() {
        val (exit, log) = HostNativeBuild.runSanitizedDecoderSelfTest()
        HostNativeBuild.note("[T-189] 声码器自测（退出码 $exit）：\n$log")
        assertEquals(log, 0, exit)
        assertTrue(log.contains("decoder selftest ok"))
        val (raceExit, raceLog) = HostNativeBuild.runDecoderRaceCheck()
        HostNativeBuild.note("[T-189] 多线程检查（退出码 $raceExit）：\n$raceLog")
        assertEquals(raceLog, 0, raceExit)
        assertTrue(raceLog.contains("decoder crew ok"))
    }
}
