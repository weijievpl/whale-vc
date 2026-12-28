/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.zip.ZipFile
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-187：校准会话关掉内存池以后，张量不再落在同一块反复用的内存里。
 * 这里拿真实模板的全部激活，把两种内存摆法都走一遍，统计出来的范围和写出来的成品必须逐字节一样。
 */
class CalibrationRunTest {
    private val kit = listOf(File("src/main/assets/pthkit.zip"), File("android/app/src/main/assets/pthkit.zip")).first { it.isFile }
    private val windows = 8

    /** 第 [window] 段里第 [layer] 层的输出：长短不一、有正有负，有的层全是零，有的层只有正数。 */
    private fun values(window: Int, layer: Int): FloatArray {
        val random = java.util.Random(window * 10_007L + layer)
        return when {
            layer % 29 == 0 -> FloatArray(64)
            layer % 13 == 0 -> FloatArray(200) { random.nextFloat() * (window + 1) }
            else -> FloatArray(1 + random.nextInt(20_000)) { (random.nextGaussian() * (1 + layer % 7)).toFloat() }
        }
    }

    private fun direct(floats: Int): FloatBuffer = ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    /** 内存池：所有层、所有段都用同一块，用完就被下一次盖掉。 */
    private fun pooled(names: List<String>): PthImport.Ranges {
        val pool = direct(20_001)
        val seen = RangeCollector()
        for (window in 0 until windows) for ((layer, name) in names.withIndex()) {
            val data = values(window, layer)
            pool.clear()
            pool.put(data).flip()
            seen.take(name, pool.slice())
            pool.clear()
            while (pool.hasRemaining()) pool.put(Float.NaN)
        }
        return seen.ranges()
    }

    /** 不用内存池：每个张量各要一块新的。 */
    private fun separate(names: List<String>): PthImport.Ranges {
        val seen = RangeCollector()
        for (window in 0 until windows) {
            val tensors = names.withIndex().map { (layer, name) -> name to values(window, layer).let { data -> direct(data.size).also { it.put(data).flip() } } }
            for ((name, tensor) in tensors) seen.take(name, tensor)
        }
        return seen.ranges()
    }

    @Test fun whereTheTensorsLiveNeverChangesTheVoiceFile() {
        val dir = createTempDirectory("cal-memory").toFile()
        try {
            fun kitBytes(leaf: String) = ZipFile(kit).use { z -> z.getInputStream(z.getEntry(leaf)).use { it.readBytes() } }
            val full = PthImport.parsePlan(kitBytes("v2_40k_L55.plan").toString(Charsets.UTF_8))
            // 权重不参与校准：留下全部激活，再配一对小的权重和偏置，让「偏置用到激活的缩放」这一步也走到。
            val first = full.rows.first { it.kind == 'B' }
            val plan = PthImport.parsePlan(
                "R\t${first.algo}\tw\tplain\t4,3,5\nW\t${first.algo}\t0\nR\t${first.name}\tb\tplain\t4\nB\t${first.name}\t${first.src}\t${first.algo}\n" +
                    full.rows.filter { it.kind == 'A' }.joinToString("\n") { "A\t${it.name}" },
            )
            val names = plan.rows.filter { it.kind == 'A' }.map { it.name }
            assertTrue("真实模板的激活都在：${names.size}", names.size > 200 && first.src in names)
            val template = File(dir, "qdq.tpl").apply { writeBytes(kitBytes("v2_40k_L55_qdq.onnx")) }
            val base = File(dir, "f32.tpl").apply { writeBytes(ByteArray(64)) }

            fun product(label: String, ranges: PthImport.Ranges): ByteArray {
                val quantized = File(dir, "$label.int8")
                val out = File(dir, "$label.onnx")
                val pending = PthImport.assemble(plan, { sink ->
                    sink.onWeight(first.algo, FloatArray(60) { (it - 31) / 9f }, listOf(4, 3, 5))
                    sink.onWeight(first.name, FloatArray(4) { it - 1.5f }, listOf(4))
                }, base, File(dir, "$label.f32"), quantized)
                PthImport.finish(plan, template, ranges, pending, quantized, out)
                return out.readBytes()
            }
            val before = pooled(names)
            val after = separate(names)
            assertEquals(names.toSet(), before.low.keys)
            for (name in names) {
                assertEquals(name, before.low.getValue(name).toRawBits(), after.low.getValue(name).toRawBits())
                assertEquals(name, before.high.getValue(name).toRawBits(), after.high.getValue(name).toRawBits())
            }
            val wanted = product("pooled", before)
            assertArrayEquals(wanted, product("separate", after))
            assertTrue("对照：范围差一点点，成品就不一样", !wanted.contentEquals(product("nudged", PthImport.Ranges(after.low, after.high.mapValues { it.value * 1.01f }))))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun rangesOnlyGrowAndMatchAPlainScan() {
        val seen = RangeCollector()
        seen.take("a", FloatBuffer.wrap(floatArrayOf(0.5f, -0.25f)))
        seen.take("a", FloatBuffer.wrap(floatArrayOf(0.1f)))
        seen.take("a", FloatBuffer.wrap(FloatArray(20_000) { if (it == 19_999) -3f else 0f }))
        assertEquals(-3f, seen.ranges().low.getValue("a"), 0f)
        assertEquals("后面几段比它小，不会把前面的盖掉", 0.5f, seen.ranges().high.getValue("a"), 0f)
    }

    /** 省不成内存也要能导入：一个开关抛错，另一个照关。 */
    @Test fun aSwitchThatRefusesDoesNotStopTheImport() {
        val got = ArrayList<String>()
        assertEquals("内存池、内存规划", CalibrationMemory.lean({ got += "池=$it" }, { got += "规划=$it" }))
        assertEquals("两个都是关，不是开", listOf("池=false", "规划=false"), got)
        assertEquals("内存规划", CalibrationMemory.lean({ throw IllegalStateException("不支持") }, {}))
        assertEquals("都没关成", CalibrationMemory.lean({ error("x") }, { error("y") }))
    }

    @Test fun thePeakIsReadFromTheKernelsOwnNumber() {
        assertEquals(620L, CalibrationMemory.peakMb("Name:\tcom.whalevc\nVmPeak:\t 9000000 kB\nVmHWM:\t  634880 kB\nVmRSS:\t  100000 kB\n"))
        assertNull(CalibrationMemory.peakMb("Name:\tx\n"))
    }
}
