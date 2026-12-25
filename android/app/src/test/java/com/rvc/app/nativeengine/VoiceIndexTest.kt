/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import com.rvc.app.nativeengine.HotPathSignals.noise
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** T-141 #17 与 #7 的前一半：索引只读映射、C++ 检索。真手机上的耗时和内存仍待真机验证。 */
class VoiceIndexTest {
    private fun note(text: String) = HostNativeBuild.note("[T-141 索引] $text")

    /** 一份像样的索引：特征成团，编号打乱，[empty] 组空着。 */
    internal class Sample(val d: Int, val nlist: Int, val ntotal: Int, seed: Long = 11, val empty: Int = -1) {
        val centroids = noise(nlist * d, seed)
        val starts = IntArray(nlist + 1).also { at ->
            val used = (0 until nlist).filter { it != empty }
            for (list in 0 until nlist) at[list + 1] = at[list] + if (list == empty) 0 else ntotal / used.size + if (list == used.last()) ntotal % used.size else 0
        }
        /** 编号倒着排：第 0 个槽位放最后一条。 */
        val ids = IntArray(ntotal) { ntotal - 1 - it }
        val vectors = FloatArray(ntotal * d).also { out ->
            val spread = noise(ntotal * d, seed + 1, 0.4f)
            for (list in 0 until nlist) for (slot in starts[list] until starts[list + 1]) {
                for (j in 0 until d) out[ids[slot] * d + j] = centroids[list * d + j] + spread[ids[slot] * d + j]
            }
        }

        fun bytes(): ByteBuffer {
            val out = ByteBuffer.allocateDirect(20 + 4 * (starts.size + centroids.size + ids.size + vectors.size)).order(ByteOrder.LITTLE_ENDIAN)
            out.put("ATRIIDX1".toByteArray(Charsets.US_ASCII)).putInt(nlist).putInt(d).putInt(ntotal)
            for (v in starts) out.putInt(v)
            for (v in centroids) out.putFloat(v)
            for (v in ids) out.putInt(v)
            for (v in vectors) out.putFloat(v)
            out.flip()
            return out
        }

        /** 靠近某几条特征、又不完全相同的一批行。 */
        fun rows(count: Int, seed: Long): FloatArray {
            val jitter = noise(count * d, seed, 0.3f)
            return FloatArray(count * d) { vectors[(it / d) * 37 % ntotal * d + it % d] + jitter[it] }
        }
    }

    private fun <T> onDisk(sample: Sample, block: (File) -> T): T {
        val file = File.createTempFile("voice-index", ".bin")
        try {
            file.outputStream().channel.use { it.write(sample.bytes()) }
            return block(file)
        } finally {
            file.delete()
        }
    }

    /** 参考实现还在用旧写法：先算平方和再减两倍点积。两种写法只差浮点舍入。 */
    @Test fun findsTheSameNeighboursAsTheOldHeapImplementation() {
        for (sample in listOf(Sample(768, 16, 900), Sample(256, 8, 400, 23), Sample(40, 5, 60, 31), Sample(3, 2, 9, 41))) onDisk(sample) { file ->
            val old = HeapIvfReference.load(file)
            val new = FaissIvfIndex.load(file, sample.d)
            assertEquals(listOf(sample.nlist, sample.d, sample.ntotal), listOf(new.nlist, new.d, new.ntotal))
            val count = 40
            val rows = sample.rows(count, 7)
            val split = Array(count) { rows.copyOfRange(it * sample.d, (it + 1) * sample.d) }
            var swapped = 0
            for ((r, row) in split.withIndex()) {
                val a = old.search(row)
                val b = new.search(row)
                // 组里不满 8 条时旧实现没有排序。
                val order = (0 until 8).sortedBy { a.distances[it] }
                for (i in 0 until 8) {
                    val was = a.distances[order[i]]
                    assertEquals("${sample.d} 维第 $r 行第 $i 近", was, b.distances[i], 1e-3f * maxOf(1f, was))
                    if (a.indices[order[i]] != b.indices[i]) swapped++
                }
            }
            assertTrue("只有远近几乎一样的才可能换个位置：$swapped", swapped <= 2)
            val rates = FloatArray(count) { it * 0.03f }
            val expected = old.mixPerFrame(split, rates)
            val actual = rows.copyOf()
            new.mixRows(actual, 0, count, rates)
            for (r in 0 until count) for (j in 0 until sample.d) assertEquals("第 $r 行第 $j 维", expected[r][j], actual[r * sample.d + j], 2e-4f)
        }
    }

    @Test fun cppAndKotlinAgreeBitForBit() {
        HostNativeBuild.load()
        var compared = 0
        for (sample in listOf(
            Sample(768, 12, 700), Sample(256, 6, 200, 3), Sample(1, 2, 5, 4), Sample(7, 1, 3, 5), Sample(15, 3, 40, 6),
            Sample(16, 3, 40, 7, empty = 1), Sample(17, 4, 33, 8, empty = 0), Sample(40, 9, 9, 9), Sample(1024, 3, 30, 10, empty = 2),
        )) {
            val index = FaissIvfIndex.of(sample.bytes(), "对照")
            val count = 24
            val given = sample.rows(count + 2, 13)
            // 各种比例都有：不查、刚过线、超过 1、负的、不是数。
            val rates = FloatArray(count) { floatArrayOf(0f, 0.01f, 0.0101f, 0.3f, 0.75f, 1f, 1.7f, -1f, Float.NaN)[it % 9] }
            // 一行正好等于某条特征（距离是 0），一行离谱地大，一行里有 NaN。
            System.arraycopy(sample.vectors, 0, given, 3 * sample.d, sample.d)
            for (j in 0 until sample.d) given[5 * sample.d + j] = 1e18f
            given[13 * sample.d] = Float.NaN
            val kotlin = given.copyOf()
            val cpp = given.copyOf()
            index.mixWithKotlin(kotlin, 1, count, rates)
            assertEquals(0, VoiceIndexKernel.nativeMix(index.file, cpp, 1, count, rates))
            assertSameBits("${sample.d} 维", kotlin, cpp)
            assertSameBits("前后没点名的行不动", given.copyOf(sample.d), cpp.copyOf(sample.d))
            assertSameBits("前后没点名的行不动", given.copyOfRange((count + 1) * sample.d, given.size), cpp.copyOfRange((count + 1) * sample.d, cpp.size))
            for (r in 0 until count) if (!(rates[r] > 0.01f)) for (j in 0 until sample.d) {
                assertEquals("比例 ${rates[r]} 不查", given[(r + 1) * sample.d + j].toBits(), cpp[(r + 1) * sample.d + j].toBits())
            }
            compared += count * sample.d
        }
        note("C++ 与 Kotlin 逐位一致：$compared 个数")
        val check = VoiceIndexKernel.selfCheck()
        assertEquals("上岗前的自检", HotPathSelfCheck.Result(null, true), check)
    }

    /** 旧实现遇到空着的组会算出 0/0，把整行变成 NaN。 */
    @Test fun anEmptyListIsPassedOver() {
        val sample = Sample(16, 3, 40, 7, empty = 1)
        val index = FaissIvfIndex.of(sample.bytes(), "空组")
        val row = sample.centroids.copyOfRange(16, 32)
        assertTrue("落到最近的、有内容的组里", index.search(row).indices.all { it >= 0 })
        index.mixRows(row, 0, 1, floatArrayOf(1f))
        assertTrue(row.all { it.isFinite() })
    }

    /** 文件是外来数据：截断、改头、改表，Kotlin 要报清楚，C++ 要么拒绝要么当作没有，都不能越界。 */
    @Test fun damagedFilesAreRefusedAndNeverReadOutside() {
        HostNativeBuild.load()
        val sample = Sample(16, 3, 40)
        val good = sample.bytes()
        fun damaged(size: Int = good.capacity(), change: (ByteBuffer) -> Unit = {}): ByteBuffer {
            val out = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until minOf(size, good.capacity())) out.put(i, good.get(i))
            change(out)
            return out
        }
        fun refusal(bytes: ByteBuffer) = assertThrows(IllegalArgumentException::class.java) { FaissIvfIndex.of(bytes, "坏.bin") }.message.orEmpty()
        val rows = sample.rows(4, 3)
        val rates = FloatArray(4) { 1f }
        fun nativeRefuses(bytes: ByteBuffer): Boolean {
            val touched = rows.copyOf()
            val status = VoiceIndexKernel.nativeMix(bytes, touched, 0, 4, rates)
            if (status == 0) return false
            assertSameBits("拒绝了就一行都不动", rows, touched)
            return true
        }
        fun header(why: String, change: (ByteBuffer) -> Unit) {
            val bytes = damaged(change = change)
            assertTrue("$why ← ${refusal(bytes)}", refusal(bytes).contains(why))
            assertTrue(why, nativeRefuses(bytes))
        }
        header("不是 ATRIIDX1") { it.put(7, '2'.code.toByte()) }
        header("维度或向量数无效") { it.putInt(8, -3) }
        header("维度或向量数无效") { it.putInt(12, 5000) }
        header("维度或向量数无效") { it.putInt(16, 0) }
        header("长度不符") { it.putInt(16, 41) }
        header("长度不符") { it.putInt(8, Int.MAX_VALUE) }
        for (cut in listOf(1, 4, 64, good.capacity() - 20)) {
            assertTrue(refusal(damaged(good.capacity() - cut)).contains("长度不符"))
            assertTrue(nativeRefuses(damaged(good.capacity() - cut)))
        }
        assertTrue("多出来的也不认", refusal(damaged(good.capacity() + 4)).contains("长度不符"))
        assertTrue(refusal(damaged(12)).contains("不完整"))
        assertTrue(nativeRefuses(damaged(12)))
        val table = 20
        val ids = 20 + 4 * 4 + 4 * 3 * 16
        for (change in listOf<(ByteBuffer) -> Unit>({ it.putInt(table, 1) }, { it.putInt(table + 4, 99) }, { it.putInt(table + 12, 7) }, { it.putInt(table + 8, -5) })) {
            assertTrue(refusal(damaged(change = change)).contains("倒排表"))
            // 载入之后文件才坏的话，C++ 自己也查范围：能算就算，不能算就不动，总之不越界。
            VoiceIndexKernel.nativeMix(damaged(change = change), rows.copyOf(), 0, 4, rates)
        }
        for (bad in intArrayOf(-1, 40, Int.MIN_VALUE, Int.MAX_VALUE)) {
            val bytes = damaged { for (i in 0 until 40) it.putInt(ids + 4 * i, bad) }
            assertTrue(refusal(bytes).contains("编号"))
            val touched = rows.copyOf()
            assertEquals(0, VoiceIndexKernel.nativeMix(bytes, touched, 0, 4, rates))
            assertSameBits("编号全错 = 一条都找不到", rows, touched)
        }
        // 参数不对同样拒绝。
        assertTrue(VoiceIndexKernel.nativeMix(ByteBuffer.wrap(ByteArray(good.capacity())), rows.copyOf(), 0, 4, rates) < 0)
        for ((first, count) in listOf(-1 to 1, 0 to 0, 1 to 4, 4 to 1, 0 to Int.MAX_VALUE, Int.MAX_VALUE to 1)) {
            assertTrue("$first + $count", VoiceIndexKernel.nativeMix(good, rows.copyOf(), first, count, FloatArray(8) { 1f }) < 0)
        }
        assertTrue("比例给少了", VoiceIndexKernel.nativeMix(good, rows.copyOf(), 0, 4, FloatArray(3)) < 0)
        val index = FaissIvfIndex.of(good, "好")
        assertThrows(IllegalArgumentException::class.java) { index.mixRows(rows, 2, 3, FloatArray(4)) }
        assertThrows(IllegalArgumentException::class.java) { index.mixRows(rows, 0, 4, FloatArray(3)) }
    }

    @Test fun aTruncatedOrEmptyFileOnDiskIsRefused() {
        for (size in listOf(0, 3, 19)) {
            val file = File.createTempFile("voice-index-short", ".bin")
            try {
                file.writeBytes(ByteArray(size))
                assertThrows(java.io.EOFException::class.java) { FaissIvfIndex.load(file) }
            } finally {
                file.delete()
            }
        }
        assertThrows(java.nio.file.NoSuchFileException::class.java) { FaissIvfIndex.load(File("no-such-index.bin")) }
    }

    /** 载入只碰几 KB 的堆；旧实现要把整份特征搬进去。 */
    @Test fun loadingLeavesTheVectorsOutOfTheJavaHeap() = onDisk(Sample(768, 128, 6_000)) { file ->
        val size = file.length()
        FaissIvfIndex.load(file, 768)
        repeat(30) { allocatedBytes() }
        var before = allocatedBytes()
        val started = System.nanoTime()
        val index = FaissIvfIndex.load(file, 768)
        val took = System.nanoTime() - started
        val mapped = allocatedBytes() - before
        before = allocatedBytes()
        val oldStarted = System.nanoTime()
        val old = HeapIvfReference.load(file)
        val oldTook = System.nanoTime() - oldStarted
        val heap = allocatedBytes() - before
        assertEquals(6_000, old.ntotal)
        note("载入 ${size shr 10} KB：Java 堆原来 ${heap shr 10} KB，现在 ${mapped shr 10} KB；用时原来 ${oldTook / 1_000_000} ms，现在 ${"%.1f".format(took / 1e6)} ms（文件都在缓存里）")
        assertTrue("旧实现整份进堆：$heap", heap > size)
        assertTrue("映射之后堆里只剩零碎：$mapped", mapped < 64 * 1024)
        assertEquals("6000 条 × 768 维，32 位，只读映射 18.0 MB（不占 Java 堆）", index.describe())
    }

    /** 没人拿着索引了，映射就要解除（切走一个音色之后不能一直占着地址空间和文件）。 */
    @Test fun droppingTheIndexReleasesTheMapping() = onDisk(Sample(256, 8, 2_000)) { file ->
        val maps = File("/proc/self/maps")
        fun mapped() = maps.readLines().count { it.contains(file.name) }
        var index: FaissIvfIndex? = FaissIvfIndex.load(file)
        assertTrue("映射着：${index?.ntotal}", !maps.isFile || mapped() == 1)
        if (!maps.isFile) return@onDisk
        // 文件被删（删音色、换索引）时正在用的那份不受影响。
        assertTrue(file.delete())
        val row = FloatArray(256) { 0.1f }
        index?.mixRows(row, 0, 1, floatArrayOf(0.5f))
        assertTrue(row.all { it.isFinite() })
        index = null
        val deadline = System.nanoTime() + 20_000_000_000L
        while (mapped() > 0 && System.nanoTime() < deadline) {
            System.gc()
            Thread.sleep(50)
        }
        assertEquals("放手之后映射解除", 0, mapped())
    }

    @Test fun steadyRetrievalAllocatesNothing() {
        HostNativeBuild.load()
        val sample = Sample(256, 8, 400)
        val index = FaissIvfIndex.of(sample.bytes(), "分配")
        val rates = FloatArray(50) { 0.5f }
        val rows = sample.rows(50, 5)
        fun quiet(name: String, run: () -> Unit) {
            repeat(20) { run() }
            repeat(30) { allocatedBytes() }
            val before = allocatedBytes()
            repeat(50) { run() }
            val each = (allocatedBytes() - before) / 50
            assertTrue("$name 每块 $each 字节", each < 64)
        }
        quiet("Kotlin") { index.mixWithKotlin(rows, 0, 50, rates) }
        quiet("C++") { if (VoiceIndexKernel.nativeMix(index.file, rows, 0, 50, rates) != 0) throw AssertionError("被拒的一块不算数") }
    }

    /** 每块 50 行、1 万条、128 组（现在导入时的默认规模）。CI 机器上的比例，不代表手机。 */
    @Test fun retrievalIsMuchFasterThanBefore() {
        HostNativeBuild.load()
        val sample = Sample(768, 128, 10_000)
        onDisk(sample) { file ->
            val old = HeapIvfReference.load(file)
            val index = FaissIvfIndex.load(file)
            val rows = sample.rows(50, 5)
            val split = Array(50) { rows.copyOfRange(it * 768, (it + 1) * 768) }
            val rates = FloatArray(50) { 0.5f }
            fun median(times: Int, run: () -> Unit): Double {
                repeat(times) { run() }
                return LongArray(times) { val t = System.nanoTime(); run(); System.nanoTime() - t }.sorted()[times / 2] / 1e6
            }
            val before = median(15) { old.mixPerFrame(split, rates) }
            val work = rows.copyOf()
            val kotlin = median(15) { index.mixWithKotlin(work, 0, 50, rates) }
            val cpp = median(40) { assertEquals(0, VoiceIndexKernel.nativeMix(index.file, work, 0, 50, rates)) }
            note("每块 50 行、1 万条：原来 ${"%.2f".format(before)} ms，C++ ${"%.2f".format(cpp)} ms，Kotlin 接手时 ${"%.2f".format(kotlin)} ms")
            assertTrue("C++ $cpp ms 要明显快过原来的 $before ms", cpp < before / 2)
        }
    }

    @Test fun sanitizersFindNothing() {
        val (exit, log) = HostNativeBuild.runSanitizedIndexSelfTest()
        assertEquals("ASan / UBSan / LSan 自测：\n$log", 0, exit)
        assertTrue(log, log.contains("voice index selftest OK"))
        note("${log.trim()}（AddressSanitizer + UBSan + LeakSanitizer）")
    }

    @Test fun theKernelLivesInTheExistingLibraryAndTheEngineUsesIt() {
        fun code(rel: String) = HostNativeBuild.appFile(rel).readText().replace("\r\n", "\n")
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("//[^\\n]*"), "")
        val kernel = code("src/main/cpp/whale_voice_index.hpp")
        for (banned in listOf("malloc", "calloc", "std::vector", "std::string", "std::unique_ptr", "std::function", "std::mutex", "throw ", "jni.h", "static ")) {
            assertFalse("内核不得使用 $banned", kernel.contains(banned))
        }
        assertFalse(Regex("\\bnew\\b").containsMatchIn(kernel))
        val bridge = code("src/main/cpp/whale_audio_hotpath_jni.cpp")
        assertTrue(bridge.contains("#include \"whale_voice_index.hpp\""))
        val kotlin = code("src/main/java/com/rvc/app/nativeengine/VoiceIndexKernel.kt")
        assertEquals(listOf("nativeMix"), Regex("external fun (\\w+)\\(").findAll(kotlin).map { it.groupValues[1] }.toList())
        assertEquals(listOf("nativeMix"), Regex("Java_com_rvc_app_nativeengine_VoiceIndexKernel_(\\w+)\\(").findAll(bridge).map { it.groupValues[1] }.toList())
        assertTrue("两边认的维度上限一致", kernel.contains("kMaxDim = ${FaissIvfIndex.MAX_DIM};"))
        assertTrue(kernel.contains("kTop = ${FaissIvfIndex.TOP};"))

        val index = code("src/main/java/com/rvc/app/nativeengine/FaissIvfIndex.kt")
        assertTrue(index.contains("channel.map(FileChannel.MapMode.READ_ONLY, 0, size)"))
        assertFalse("特征不再整份进堆", Regex("FloatArray\\(ntotal").containsMatchIn(index))
        val hubert = code("src/main/java/com/rvc/app/nativeengine/HubertFeature.kt")
        val raw = hubert.indexOf("val raw = if (keepRaw && retrieving)")
        val mix = hubert.indexOf("ix.mixRows(flat, unused, count, rates)")
        assertTrue("先留一份没检索的，再原地检索", raw in 0 until mix && mix < hubert.indexOf("return HubertOut("))
        val load = Regex("FaissIvfIndex\\.load\\(")
        val engine = HostNativeBuild.appFile("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        assertEquals("开始变声和热切换各载入一次", 2, load.findAll(engine).count())
        val submit = engine.substringAfter("fun submitHop(").substringBefore("/** 音高：按当前音高会话")
        assertFalse("都不在逐块处理里", load.containsMatchIn(submit))
        assertTrue(engine.contains("if (indexNote.isNotEmpty()) append(\" · 检索 \").append(indexNote)"))
        assertEquals("开始和热切换都要更新", 2, Regex("\\bindexNote = \\w").findAll(engine).count())
    }
}
