/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.PlainWords
import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import com.rvc.app.nativeengine.HotPathSignals.noise
import com.rvc.app.nativeengine.VoiceIndexTest.Sample
import com.rvc.app.pthimport.FaissFixture
import com.rvc.app.pthimport.IndexConvert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory
import kotlin.math.sqrt

/** T-141 #7：索引压成 8 位。电脑上没有真的 HuBERT 特征，这里都是合成的；真索引的召回率由导入时的自检当场量。 */
class PackedIndexTest {
    private fun note(text: String) = HostNativeBuild.note("[T-141 8 位索引] $text")

    private fun inFolder(block: (File) -> Unit) {
        val root = createTempDirectory("packed-index").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }

    private fun write(sample: Sample, file: File) = file.also { it.outputStream().channel.use { out -> out.write(sample.bytes()) } }

    /** 压好的 [sample]，连同体检结果。 */
    private fun packed(sample: Sample, dir: File): Pair<File, IndexPacker.Report> {
        val small = File(dir, "small-${sample.d}-${sample.ntotal}.bin")
        val report = IndexPacker.pack(write(sample, File(dir, "wide-${sample.d}-${sample.ntotal}.bin")), small)
        assertEquals(small.length(), report.after)
        return small to report
    }

    /** 前 8 名找对几成。 */
    private fun recall(sample: Sample, wide: FaissIvfIndex, small: FaissIvfIndex, rows: FloatArray): Double {
        var right = 0
        var asked = 0
        for (r in 0 until rows.size / sample.d) {
            val row = rows.copyOfRange(r * sample.d, (r + 1) * sample.d)
            val exact = wide.search(row).indices.filter { it >= 0 }.toSet()
            asked += exact.size
            right += small.search(row).indices.count { it >= 0 && sample.ids[it] in exact }
        }
        return right.toDouble() / asked
    }

    @Test fun aQuarterOfTheSizeFindsTheSameNeighbours() = inFolder { dir ->
        for (sample in listOf(Sample(768, 16, 900), Sample(256, 8, 400, 23), Sample(768, 64, 6_000))) {
            val (file, report) = packed(sample, dir)
            val wide = FaissIvfIndex.of(sample.bytes(), "32 位")
            val small = FaissIvfIndex.load(file, sample.d)
            assertTrue(small.packed && !wide.packed)
            assertEquals(listOf(wide.nlist, wide.d, wide.ntotal), listOf(small.nlist, small.d, small.ntotal))
            val rows = sample.rows(60, 7)
            val found = recall(sample, wide, small, rows)
            // 混出来的特征差多少：与 32 位的结果比。
            val rates = FloatArray(60) { 1f }
            val a = rows.copyOf().also { wide.mixRows(it, 0, 60, rates) }
            val b = rows.copyOf().also { small.mixRows(it, 0, 60, rates) }
            val off = List(60) { r ->
                var gap = 0.0
                var size = 0.0
                for (j in r * sample.d until (r + 1) * sample.d) {
                    gap += (a[j] - b[j]).toDouble() * (a[j] - b[j])
                    size += a[j].toDouble() * a[j]
                }
                sqrt(gap / size)
            }.sorted()
            val saved = 1.0 - report.after.toDouble() / report.before
            note("${sample.ntotal} 条 × ${sample.d} 维：${report.before shr 10} → ${report.after shr 10} KB（省 ${"%.1f".format(saved * 100)} %），" +
                "最近 8 条找对 ${"%.2f".format(found * 100)} %（自检 ${"%.2f".format(report.recall * 100)} %），混出来的特征差 ${"%.2f".format(off[30] * 100)} %（中位）")
            assertTrue("至少省七成：$saved", saved >= 0.70)
            assertTrue("召回 $found", found >= 0.98)
            assertTrue("自检 ${report.recall}", report.good)
            assertTrue("混出来几乎一样：${off[30]}", off[30] < 0.005)
        }
    }

    /** 真特征里总有几维特别大，也难免混进离群的几条：都不能拖累别的。 */
    @Test fun hugeDimensionsAndStrayVectorsDoNotSpoilTheRest() = inFolder { dir ->
        val sample = Sample(768, 8, 800)
        for (i in 0 until sample.ntotal) for (j in intArrayOf(3, 100, 401, 767)) sample.vectors[i * 768 + j] *= 12f
        for (stray in intArrayOf(5, 250, 610)) for (j in 0 until 768) sample.vectors[stray * 768 + j] *= 30f
        val (file, report) = packed(sample, dir)
        val found = recall(sample, FaissIvfIndex.of(sample.bytes(), "32 位"), FaissIvfIndex.load(file), sample.rows(60, 9))
        note("几维放大 12 倍、三条放大 30 倍：最近 8 条找对 ${"%.2f".format(found * 100)} %（自检 ${"%.2f".format(report.recall * 100)} %）")
        assertTrue("召回 $found，自检 ${report.recall}", found >= 0.98 && report.good)
    }

    @Test fun cppAndKotlinAgreeBitForBitOnPackedFiles() = inFolder { dir ->
        HostNativeBuild.load()
        var compared = 0
        for (sample in listOf(
            Sample(768, 12, 700), Sample(1, 2, 5, 4), Sample(7, 1, 3, 5), Sample(15, 3, 40, 6), Sample(16, 3, 40, 7, empty = 1),
            Sample(17, 4, 33, 8, empty = 0), Sample(40, 9, 9, 9), Sample(1024, 3, 30, 10, empty = 2),
        )) {
            // 一整维都等于聚类中心：这一维的缩放是 0。
            for (slot in 0 until sample.ntotal) {
                val list = (0 until sample.nlist).first { slot < sample.starts[it + 1] }
                sample.vectors[sample.ids[slot] * sample.d + sample.d / 2] = sample.centroids[list * sample.d + sample.d / 2]
            }
            val index = FaissIvfIndex.load(packed(sample, dir).first)
            val count = 24
            val given = sample.rows(count, 13)
            val rates = FloatArray(count) { floatArrayOf(0f, 0.01f, 0.0101f, 0.3f, 0.75f, 1f, 1.7f, -1f, Float.NaN)[it % 9] }
            for (j in 0 until sample.d) given[4 * sample.d + j] = 1e18f
            given[13 * sample.d] = Float.NaN
            val kotlin = given.copyOf()
            val cpp = given.copyOf()
            index.mixWithKotlin(kotlin, 0, count, rates)
            assertEquals(0, VoiceIndexKernel.nativeMix(index.file, cpp, 0, count, rates))
            assertSameBits("${sample.d} 维", kotlin, cpp)
            for (r in 0 until count) if (!(rates[r] > 0.01f)) for (j in 0 until sample.d) {
                assertEquals("比例 ${rates[r]} 不查", given[r * sample.d + j].toBits(), cpp[r * sample.d + j].toBits())
            }
            compared += count * sample.d
        }
        note("C++ 与 Kotlin 逐位一致：$compared 个数")
    }

    @Test fun damagedPackedFilesAreRefusedAndNeverReadOutside() = inFolder { dir ->
        HostNativeBuild.load()
        val sample = Sample(16, 3, 40)
        val good = packed(sample, dir).first.readBytes()
        fun damaged(size: Int = good.size, change: (ByteBuffer) -> Unit = {}): ByteBuffer {
            val out = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until minOf(size, good.size)) out.put(i, good[i])
            change(out)
            return out
        }
        fun refusal(bytes: ByteBuffer) = assertThrows(IllegalArgumentException::class.java) { FaissIvfIndex.of(bytes, "坏.bin") }.message.orEmpty()
        val rows = sample.rows(4, 3)
        val rates = FloatArray(4) { 1f }
        fun run(bytes: ByteBuffer): Pair<Int, FloatArray> {
            val touched = rows.copyOf()
            return VoiceIndexKernel.nativeMix(bytes, touched, 0, 4, rates) to touched
        }
        FaissIvfIndex.of(damaged(), "好的先认得")
        assertEquals(0, run(damaged()).first)
        for (bytes in listOf(damaged(good.size - 1), damaged(good.size + 1), damaged { it.putInt(16, 41) }, damaged { it.putInt(8, 2) }, damaged { it.putInt(12, 17) })) {
            assertTrue(refusal(bytes).contains("长度不符"))
            assertTrue(run(bytes).first < 0)
        }
        assertTrue("换个文件头也混不过去", refusal(damaged { it.put("ATRIIDX1".toByteArray()) }).contains("长度不符"))
        val table = 20
        for (change in listOf<(ByteBuffer) -> Unit>({ it.putInt(table, 1) }, { it.putInt(table + 4, 99) }, { it.putInt(table + 12, 7) }, { it.putInt(table + 8, -5) })) {
            assertTrue(refusal(damaged(change = change)).contains("倒排表"))
            run(damaged(change = change))
        }
        val scales = 20 + 4 * 4 + 4 * 3 * 16
        for (at in listOf(scales, scales + 4 * 16, scales + 4 * 16 + 4 * 40)) for (bad in floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, -1f)) {
            assertTrue(refusal(damaged { it.putFloat(at, bad) }).contains("缩放"))
            run(damaged { it.putFloat(at, bad) })
        }
        val broken = run(damaged { for (i in 0 until 40) it.putFloat(scales + 4 * 16 + 4 * 40 + 4 * i, Float.NaN) })
        assertEquals(0, broken.first)
        assertSameBits("距离全都不是数 = 一条都找不到", rows, broken.second)
    }

    /** 导入时：大一点的索引落盘就是 8 位的，小的不折腾，两种都数得出条数、搜得到自己。 */
    @Test fun anImportedIndexComesOutPacked() = inFolder { dir ->
        val spread = noise(1_300 * 256, 3)
        val at = { v: Int, j: Int -> spread[v * 256 + j] + (v / 10) % 7 * 0.5f }
        val bytes = FaissFixture.iwFl(d = 256, vectors = 1_300, nlist = 130, at = at)
        val made = IndexConvert.convert(ByteArrayInputStream(bytes), bytes.size.toLong(), File(dir, "big"), 256)
        assertEquals("不留下半成品", listOf("voice_index.bin"), File(dir, "big").list()?.toList())
        assertEquals("WHLIDXQ8", String(made.outputFile.readBytes(), 0, 8, Charsets.US_ASCII))
        assertEquals(1_300, FaissIvfIndex.vectorCount(made.outputFile))
        val index = FaissIvfIndex.load(made.outputFile, 256)
        assertTrue(index.describe(), index.packed && index.describe().startsWith("1300 条 × 256 维，8 位，只读映射 "))
        for (v in intArrayOf(0, 444, 888)) {
            val row = FloatArray(256) { at(v, it) }
            val hit = index.search(row)
            assertTrue("自己离自己最近：${hit.distances.toList()}", hit.distances[0] < 0.01f && hit.distances[1] > 1f)
        }
        val few = FaissFixture.iwFl(d = 256, vectors = 16) { v, j -> if (j == v) 1f else 0f }
        val little = IndexConvert.convert(ByteArrayInputStream(few), few.size.toLong(), File(dir, "little"), 256)
        assertEquals("ATRIIDX1", String(little.outputFile.readBytes(), 0, 8, Charsets.US_ASCII))
    }

    /** 每条都有一维大得离谱：8 位装不下剩下的细节，自检量得出来，就留着 32 位的。 */
    @Test fun anIndexThatPacksBadlyKeepsIts32Bits() = inFolder { dir ->
        val spread = noise(600 * 768, 5)
        val bytes = FaissFixture.iwFl(d = 768, vectors = 600, centre = { _, _ -> 0f }) { v, j -> if (j == v) 1_000f else spread[v * 768 + j] }
        val kept = ArrayList<String>()
        PlainWords.keepOriginal = { kept.add(it) }
        val made = try {
            IndexConvert.convert(ByteArrayInputStream(bytes), bytes.size.toLong(), dir, 768)
        } finally {
            PlainWords.keepOriginal = {}
        }
        assertEquals("ATRIIDX1", String(made.outputFile.readBytes(), 0, 8, Charsets.US_ASCII))
        assertEquals("不留下半成品", listOf("voice_index.bin"), dir.list()?.toList())
        assertTrue("原因留给诊断报告：$kept", kept.single().contains("召回率只有") && kept.single().contains("32 位"))
        assertNotNull(FaissIvfIndex.load(made.outputFile, 768))
    }

    @Test fun packedRetrievalIsQuickAndAllocatesNothing() = inFolder { dir ->
        HostNativeBuild.load()
        val sample = Sample(768, 128, 10_000)
        val (file, report) = packed(sample, dir)
        val wide = FaissIvfIndex.of(sample.bytes(), "32 位")
        val small = FaissIvfIndex.load(file)
        val rows = sample.rows(50, 5)
        val rates = FloatArray(50) { 0.5f }
        fun median(times: Int, run: () -> Unit): Double {
            repeat(times) { run() }
            return LongArray(times) { val t = System.nanoTime(); run(); System.nanoTime() - t }.sorted()[times / 2] / 1e6
        }
        val old = HeapIvfReference.load(File(dir, "wide-768-10000.bin"))
        val split = Array(50) { rows.copyOfRange(it * 768, (it + 1) * 768) }
        val before = median(9) { old.mixPerFrame(split, rates) }
        val work = rows.copyOf()
        val float = median(40) { assertEquals(0, VoiceIndexKernel.nativeMix(wide.file, work, 0, 50, rates)) }
        val byte = median(40) { assertEquals(0, VoiceIndexKernel.nativeMix(small.file, work, 0, 50, rates)) }
        val kotlin = median(9) { small.mixWithKotlin(work, 0, 50, rates) }
        note("每块 50 行、1 万条（${report.before shr 10} → ${report.after shr 10} KB，自检召回 ${"%.2f".format(report.recall * 100)} %）：原来 ${"%.2f".format(before)} ms；" +
            "C++ 32 位 ${"%.2f".format(float)} ms、8 位 ${"%.2f".format(byte)} ms；Kotlin 接手 8 位 ${"%.2f".format(kotlin)} ms")
        assertTrue("$byte ms 要明显快过原来的 $before ms", byte < before / 2)
        repeat(30) { allocatedBytes() }
        val start = allocatedBytes()
        repeat(50) { if (VoiceIndexKernel.nativeMix(small.file, work, 0, 50, rates) != 0) throw AssertionError("被拒的一块不算数") }
        repeat(5) { small.mixWithKotlin(work, 0, 50, rates) }
        val each = (allocatedBytes() - start) / 55
        assertTrue("每块 $each 字节", each < 64)
    }

    @Test fun packingIsTheLastStepOfImportAndNeverDuringPlayback() {
        fun code(rel: String) = HostNativeBuild.appFile(rel).readText().replace("\r\n", "\n")
        val convert = code("src/main/java/com/rvc/app/pthimport/IndexConvert.kt")
        val body = convert.substringAfter("internal fun convert(").substringBefore("/** 这个索引对特征是")
        assertTrue("写完就收尾", body.indexOf("FaissImport.convert(") in 0 until body.indexOf("settle(out, dim)"))
        val settle = convert.substringAfter("internal fun settle(").substringBefore("\n    }\n")
        assertTrue("先试用过关再压，导入和调色都走这一处", settle.indexOf("trial(out, dim)") in 0 until settle.indexOf("shrink(out)"))
        val main = HostNativeBuild.appFile("src/main/java")
        val users = main.walkTopDown().filter { it.extension == "kt" && it.readText().contains("IndexPacker.pack(") }.map { it.name }.toList()
        assertEquals(listOf("IndexConvert.kt"), users)
        val kernel = code("src/main/cpp/whale_voice_index.hpp")
        assertTrue(kernel.contains("std::memcmp(file, \"${String(FaissIvfIndex.PACKED_MAGIC)}\", 8)"))
        assertTrue(kernel.contains("std::memcmp(file, \"${String(FaissIvfIndex.MAGIC)}\", 8)"))
        assertFalse("压好的不能再压", IndexPacker.Report(100, 100, 1.0).good)
        assertFalse(IndexPacker.Report(100, 25, 0.9799).good)
        assertTrue(IndexPacker.Report(100, 25, 0.98).good)
    }
}
