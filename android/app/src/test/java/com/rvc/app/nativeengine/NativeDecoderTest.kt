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

    @Test fun everyRealTemplateGivesTheSameSound() {
        for (base in TemplateFit.templates.keys) {
            val shape = small(base)
            val weights = weights(base, shape)
            val random = java.util.Random(base.hashCode().toLong())
            val frames = 35
            val z = FloatArray(shape.features * frames) { random.nextGaussian().toFloat() }
            val pitch = FloatArray(frames) { if (it % 13 > 10) 0f else (200 + 90 * Math.sin(it * 0.4)).toFloat() }
            val phase = 0.37f

            fun reference(used: Map<String, OnnxReference.Tensor>): DoubleArray {
                val graph = OnnxReference(kitBytes("${base}_L35_f32.onnx"), used)
                val startPhase = graph.nodes.single { it.op == "ScatterND" && it.name.startsWith("/dec/m_source") }.outputs.single()
                return graph.run(
                    mapOf(
                        "/Mul_3_output_0" to OnnxReference.Tensor(listOf(1, shape.features, frames), z),
                        "/Slice_1_output_0" to OnnxReference.Tensor(listOf(1, frames), pitch),
                        startPhase to OnnxReference.Tensor(listOf(1, 1, 1), floatArrayOf(phase)),
                    ),
                    "audio",
                ).v
            }
            // 全精度那条查算法，和舍入过的权重比；半精度是手机上跑的，和没动过的原始权重比。
            val algorithm = reference(rounded(weights))
            val original = reference(weights)
            val pack = DecoderPack.open(packed(shape, weights, resampler(base)))!!
            for ((kind, want, floor) in listOf(Triple(DecoderNative.FLOAT, algorithm, 90.0), Triple(DecoderNative.HALF, original, 40.0))) {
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
