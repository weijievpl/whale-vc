/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.nativeengine.HostNativeBuild
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-130 之前的转换写法，原样留作对照：先把整份权重缓存成浮点，写每张时再拼出几份完整副本。 */
internal object FormerConvert {
    fun convert(plan: PthImport.Plan, weights: (PthImport.WeightSink) -> Unit, tplF32: File, tplQdq: File, ranges: PthImport.Ranges, floatGraph: File, out: File, cached: Boolean) {
        val f32Names = plan.rows.filter { it.kind == 'F' }.map { it.name }.toSet()
        val wAxis = plan.rows.filter { it.kind == 'W' }.associate { it.name to it.src.toInt() }
        val biasRows = plan.rows.filter { it.kind == 'B' }
        val actNames = plan.rows.filter { it.kind == 'A' }.map { it.name }
        val cache = if (cached) ArrayList<Triple<String, FloatArray, List<Int>>>().also { c -> weights { name, data, dims -> c += Triple(name, data.copyOf(), dims.toList()) } } else null
        fun visit(sink: PthImport.WeightSink) {
            if (cache == null) weights(sink) else cache.forEach { (name, data, dims) -> sink.onWeight(name, data, dims) }
        }
        floatGraph.outputStream().buffered(1 shl 20).use { o ->
            o.write(tplF32.readBytes())
            visit { name, data, d -> o.write(PthImport.initMsg(name, PthImport.FLOAT, d, PthImport.littleEndian(data))) }
            for (a in actNames) o.write(PthImport.outputMsg(a))
        }
        val aScale = HashMap<String, Float>()
        val wScale = HashMap<String, FloatArray>()
        val pendingBias = HashMap<String, FloatArray>()
        out.outputStream().buffered(1 shl 20).use { o ->
            o.write(tplQdq.readBytes())
            for (a in actNames) {
                val lo = minOf(ranges.low[a] ?: 0f, 0f); val hi = maxOf(ranges.high[a] ?: 0f, 0f)
                val sc = if (hi > lo) (hi - lo) / 255f else 1f
                aScale[a] = sc
                o.write(PthImport.initMsg(a + "_scale", PthImport.FLOAT, emptyList(), PthImport.littleEndian(floatArrayOf(sc))))
                o.write(PthImport.initMsg(a + "_zero_point", PthImport.UINT8, emptyList(), byteArrayOf(Math.round(-lo / sc).coerceIn(0, 255).toByte())))
            }
            visit { name, data, d ->
                if (name in f32Names) o.write(PthImport.initMsg(name, PthImport.FLOAT, d, PthImport.littleEndian(data)))
                wAxis[name]?.let { axis ->
                    val q = PthImport.quantizeWeight(data, d, axis)
                    wScale[name] = q.scale
                    o.write(PthImport.initMsg(name + "_quantized", PthImport.INT8, d, q.data))
                    o.write(PthImport.initMsg(name + "_scale", PthImport.FLOAT, listOf(d[axis]), PthImport.littleEndian(q.scale)))
                    o.write(PthImport.initMsg(name + "_zero_point", PthImport.INT8, listOf(d[axis]), ByteArray(d[axis])))
                }
                if (biasRows.any { it.name == name }) pendingBias[name] = data
            }
            for (row in biasRows) bias(o, row, pendingBias.getValue(row.name), wScale.getValue(row.algo), aScale.getValue(row.src))
        }
    }

    private fun bias(o: OutputStream, row: PthImport.PlanRow, b: FloatArray, weightScale: FloatArray, activationScale: Float) {
        fun ints(at: (Int) -> Int) = ByteBuffer.allocate(b.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { for (i in b.indices) it.putInt(at(i)) }.array()
        val scale = FloatArray(b.size) { (activationScale * weightScale[it]).let { s -> if (s == 0f) 1e-8f else s } }
        val dims = listOf(b.size)
        o.write(PthImport.initMsg(row.name + "_quantized", PthImport.INT32, dims, ints { Math.rint((b[it] / scale[it]).toDouble()).toInt() }))
        o.write(PthImport.initMsg(row.name + "_quantized_scale", PthImport.FLOAT, dims, PthImport.littleEndian(scale)))
        o.write(PthImport.initMsg(row.name + "_quantized_zero_point", PthImport.INT32, dims, ints { 0 }))
    }
}

/** 放在单独的小堆 JVM 里跑：把一个真实尺寸的 .pth 转完。中间的校准要 ORT，主机上跑不了，用固定范围代替。 */
internal object SmallHeapConvert {
    @JvmStatic
    fun main(args: Array<String>) {
        val (mode, stem) = args
        val dir = File(args[2])
        val plan = PthImport.parsePlan(File(dir, "$stem.plan").readText())
        val f32 = File(dir, "${stem}_f32.onnx")
        val qdq = File(dir, "${stem}_qdq.onnx")
        val names = plan.rows.filter { it.kind == 'A' }.map { it.name }
        val ranges = PthImport.Ranges(names.associateWith { -1f }, names.associateWith { 3f })
        val floatGraph = File(dir, "$mode.f32")
        val out = File(dir, "$mode.onnx")
        PthImport.openPth(File(dir, "voice.pth")).use { p ->
            val weights: (PthImport.WeightSink) -> Unit = { PthImport.weightsToSink(p, plan, it) }
            if (mode == "now") {
                val quantized = File(dir, "$mode.int8")
                PthImport.finish(plan, qdq, ranges, PthImport.assemble(plan, weights, f32, floatGraph, quantized), quantized, out)
            } else {
                FormerConvert.convert(plan, weights, f32, qdq, ranges, floatGraph, out, cached = mode == "cached")
            }
        }
    }
}

/** T-130：权重只读一遍、一张一张写盘。产物和以前逐字节相同，堆里却只需要放得下最大的那一张。 */
class OnePassConvertTest {
    private val kit = listOf(File("src/main/assets/pthkit.zip"), File("android/app/src/main/assets/pthkit.zip")).first { it.isFile }

    private fun <R> inTemp(block: (File) -> R): R {
        val dir = createTempDirectory("one-pass").toFile()
        try {
            return block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun theResultIsByteForByteWhatItUsedToBe() = inTemp { dir ->
        val plan = PthImport.parsePlan(
            """
            R	n.conv	conv.weight	wn	4,3,5
            W	n.conv	0
            R	n.up	up.weight	wn	3,4,2
            W	n.up	1
            R	n.table	emb_g.weight	plain	109,8
            F	n.table
            R	n.both	both.weight	plain	2,3
            W	n.both	0
            F	n.both
            R	n.conv.bias	conv.bias	plain	4
            B	n.conv.bias	act_in	n.conv
            R	n.turned	turned.weight	T	3,2
            F	n.turned
            A	act_in
            A	act_flat
            """.trimIndent(),
        )
        val pth = PthFixture.write(
            File(dir, "voice.pth"),
            mapOf(
                "weight" to mapOf(
                    "conv.weight_g" to PthFixture.noise(4, 1, 1, seed = 1), "conv.weight_v" to PthFixture.noise(4, 3, 5, seed = 2),
                    "up.weight_g" to PthFixture.noise(3, 1, 1, seed = 3), "up.weight_v" to PthFixture.noise(3, 4, 2, seed = 4),
                    "emb_g.weight" to PthFixture.noise(1, 8, seed = 5), "both.weight" to PthFixture.noise(2, 3, seed = 6),
                    "conv.bias" to PthFixture.noise(4, seed = 7), "turned.weight" to PthFixture.noise(2, 3, seed = 8),
                ),
            ),
        )
        val tplF32 = File(dir, "f32.tpl").apply { writeBytes(ByteArray(70_001) { (it * 31).toByte() }) }
        val tplQdq = File(dir, "qdq.tpl").apply { writeBytes(ByteArray(90_007) { (it * 17).toByte() }) }
        val ranges = PthImport.Ranges(mapOf("act_in" to -0.7f, "act_flat" to 0f), mapOf("act_in" to 1.9f, "act_flat" to 0f))
        PthImport.openPth(pth).use { p ->
            val weights: (PthImport.WeightSink) -> Unit = { PthImport.weightsToSink(p, plan, it) }
            var reads = 0
            val steps = ArrayList<Float>()
            val floatGraph = File(dir, "now.f32")
            val quantized = File(dir, "now.int8")
            val pending = PthImport.assemble(plan, { reads++; weights(it) }, tplF32, floatGraph, quantized) { steps += it }
            PthImport.finish(plan, tplQdq, ranges, pending, quantized, File(dir, "now.onnx"))
            assertEquals("权重只读一遍", 1, reads)
            assertEquals("每张一格进度，走到头是 1", 6, steps.size)
            assertEquals(1f, steps.last(), 0f)
            for (cached in listOf(true, false)) {
                FormerConvert.convert(plan, weights, tplF32, tplQdq, ranges, File(dir, "then.f32"), File(dir, "then.onnx"), cached)
                assertArrayEquals("校准用的浮点图", File(dir, "then.f32").readBytes(), floatGraph.readBytes())
                assertArrayEquals("最后的成品", File(dir, "then.onnx").readBytes(), File(dir, "now.onnx").readBytes())
            }
        }
    }

    /** 解码改成整块进行，两千多万个元素不再逐个比字符串；每种存法读出来都要和以前一样。 */
    @Test fun everyStorageTypeStillDecodesExactly() = inTemp { dir ->
        val all = 65_536
        fun bytes(width: Int, put: (ByteBuffer, Int) -> Unit) = ByteBuffer.allocate(all * width).order(ByteOrder.LITTLE_ENDIAN).also { b -> repeat(all) { put(b, it) } }.array()
        val sample = FloatArray(all) { (it - 30_000) / 7f }
        val stored = listOf(
            Triple("HalfStorage", bytes(2) { b, i -> b.putShort(i.toShort()) }, FloatArray(all) { Half.toFloat(it.toShort()) }),
            Triple("BFloat16Storage", bytes(2) { b, i -> b.putShort(i.toShort()) }, FloatArray(all) { java.lang.Float.intBitsToFloat(it shl 16) }),
            Triple("FloatStorage", bytes(4) { b, i -> b.putFloat(sample[i]) }, sample),
            Triple("DoubleStorage", bytes(8) { b, i -> b.putDouble(sample[i].toDouble()) }, sample),
        )
        val file = File(dir, "all.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            stored.forEachIndexed { i, (_, data, _) -> zip.putNextEntry(ZipEntry("m/data/$i")); zip.write(data); zip.closeEntry() }
        }
        val table = stored.mapIndexed { i, (type, _, _) ->
            type to PthImport.Tensor(PthImport.Storage(type, "$i"), 0, longArrayOf(all.toLong()), longArrayOf(1))
        }.toMap()
        PthImport.Pth(MiniZip(file), mapOf("weight" to table), "m/").use { p ->
            for ((type, _, expected) in stored) {
                PthImport.weightsToSink(p, PthImport.parsePlan("R\tx\t$type\tplain\t$all")) { _, data, _ ->
                    assertArrayEquals(type, IntArray(all) { expected[it].toBits() }, IntArray(all) { data[it].toBits() })
                }
            }
        }
    }

    /**
     * 真实尺寸的 v2 48k 单说话人模型：浮点共约 110 MB，最大的一张 12 MB。
     * 另起一个只有 48 MB 堆的 JVM 转完它——缓存整份模型，或者一张权重同时留好几份副本，都放不下。
     */
    @Test fun aFullSizeModelConvertsInASmallHeap() = inTemp { dir ->
        val stem = "v2_48k_L35"
        ZipFile(kit).use { z ->
            for (leaf in listOf("$stem.plan", "${stem}_f32.onnx", "${stem}_qdq.onnx")) {
                File(dir, leaf).outputStream().use { out -> z.getInputStream(z.getEntry(leaf)).copyTo(out) }
            }
        }
        val plan = PthImport.parsePlan(File(dir, "$stem.plan").readText())
        val weight = LinkedHashMap<String, Any?>()
        plan.rows.filter { it.kind == 'R' }.forEachIndexed { i, row ->
            val dims = row.dims.toIntArray()
            when {
                row.src == PthTraits.SPEAKER_TABLE -> weight[row.src] = PthFixture.noise(1, dims[1], seed = i)
                row.algo == "wn" -> {
                    weight[row.src + "_g"] = PthFixture.noise(dims[0], 1, 1, seed = i)
                    weight[row.src + "_v"] = PthFixture.noise(*dims, seed = i)
                }
                else -> weight[row.src] = PthFixture.noise(*dims, seed = i)
            }
        }
        PthFixture.write(File(dir, "voice.pth"), mapOf("weight" to weight, "version" to "v2", "sr" to 48000, "f0" to true, "vocoder" to "HiFi-GAN"))

        val (exit, log) = convertWith(48, "now", stem, dir)
        assertEquals("48 MB 的堆要够用：$log", 0, exit)
        val made = File(dir, "now.onnx")
        assertNull(ModelCheck.onnxProblem(made))
        val wanted = plan.rows.flatMap { row ->
            when (row.kind) {
                'W' -> listOf("_quantized", "_scale", "_zero_point").map { row.name + it }
                'B' -> listOf("_quantized", "_quantized_scale", "_quantized_zero_point").map { row.name + it }
                'A' -> listOf("_scale", "_zero_point").map { row.name + it }
                'F' -> listOf(row.name)
                else -> emptyList()
            }
        }.toSet()
        assertEquals("配方要的一张都不少", wanted, InitializerDigests.read(made, wanted).keys)

        val needs = listOf("now" to listOf(24, 32, 40), "uncached" to listOf(64, 80, 96, 112, 128), "cached" to listOf(160, 192, 224, 256)).map { (mode, heaps) ->
            "$mode=" + (heaps.firstOrNull { convertWith(it, mode, stem, dir).first == 0 } ?: ">${heaps.last()}") + "MB"
        }
        HostNativeBuild.note("[T-130] 转换 v2 48k 所需最小堆：$needs（now = 逐张写盘；uncached / cached = 以前堆小 / 堆大的手机）")
    }

    private fun convertWith(heapMb: Int, mode: String, stem: String, dir: File): Pair<Int, String> {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val log = File(dir, "$mode-$heapMb.log")
        val process = ProcessBuilder(
            java, "-Xmx${heapMb}m", "-XX:+UseSerialGC", "-cp", System.getProperty("java.class.path"), SmallHeapConvert::class.java.name, mode, stem, dir.path,
        ).redirectErrorStream(true).redirectOutput(log).start()
        val finished = process.waitFor(120, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        assertTrue("两分钟内要转完", finished)
        return process.exitValue() to log.readText().take(2000)
    }
}
