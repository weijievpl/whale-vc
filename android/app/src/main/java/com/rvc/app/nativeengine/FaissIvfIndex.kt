package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 core/src/main/kotlin/micmask/core/FaissIvfIndex.kt，208 行）。
 * T-141 改动：文件改成只读映射，特征不再整份拷进 Java 堆；检索一次做完一整块、原地改写，优先交给 C++；
 * 距离直接按差的平方累加，不再预先算每条特征的平方和；空着的组不再被选中。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.Locale
import kotlin.math.max

/**
 * 音色的检索索引（faiss IndexIVFFlat 的导出件），检索口径与 RVC 相同：只看最近的一组（nprobe = 1）、取最近的 8 条。
 *
 * 文件格式（小端），两种都认，后半段不同：
 *   char[8]  "ATRIIDX1"             或 "WHLIDXQ8"
 *   int32    nlist, d, ntotal
 *   int32    starts[nlist+1]        倒排表 CSR 偏移
 *   float32  centroids[nlist*d]
 * ATRIIDX1（特征是 32 位浮点；内置音色和以前导入的都是它）：
 *   int32    ids[ntotal]            每个槽位对应的原始向量下标
 *   float32  vectors[ntotal*d]
 * WHLIDXQ8（特征压成 8 位，只有四分之一大；由 [IndexPacker] 写出，编号就是槽位）：
 *   float32  scales[d], gains[ntotal], norms[ntotal]
 *   int8     codes[ntotal*d]        特征 = 所在组的聚类中心 + scales · gain · code，norm 是后一项的平方和
 *
 * 距离口径是 faiss 的 L2²（metric_type=1）。
 *
 * T-141：整个文件只读映射，由系统按页读入、缺内存时随时收走，不占 Java 堆。映射跟着 [file] 走，
 * 没人再拿着这个对象时由系统解除，所以正在检索时不会被抽走。索引文件只会整个换掉，不会就地改写。
 * 一个对象同一时间只给一个线程用。
 */
internal class FaissIvfIndex private constructor(
    internal val file: ByteBuffer,
    val nlist: Int,
    val d: Int,
    val ntotal: Int,
    /** 特征压成了 8 位。 */
    val packed: Boolean,
) {
    private val centroidsAt = HEADER_BYTES + 4 * (nlist + 1)
    private val afterCentroids = centroidsAt + 4 * nlist * d
    /** 32 位的后半段。 */
    private val idsAt = afterCentroids
    private val vectorsAt = idsAt + 4 * ntotal
    /** 8 位的后半段。 */
    private val scalesAt = afterCentroids
    private val gainsAt = scalesAt + 4 * d
    private val normsAt = gainsAt + 4 * ntotal
    private val codesAt = normsAt + 4 * ntotal

    class Result(val distances: FloatArray, val indices: IntArray)

    /** 诊断报告里的一段：多大、占的是什么内存。 */
    fun describe(): String =
        "$ntotal 条 × $d 维，${if (packed) "8 位" else "32 位"}，只读映射 ${"%.1f".format(Locale.ROOT, file.capacity() / 1048576.0)} MB（不占 Java 堆）"

    internal fun start(list: Int): Int = file.getInt(HEADER_BYTES + 4 * list)
    /** 第 [slot] 个槽位放的是几号特征。 */
    internal fun idAt(slot: Int): Int = if (packed) slot else file.getInt(idsAt + 4 * slot)
    internal fun centroidValues(): FloatBuffer = floatsAt(centroidsAt)
    /** 按编号排的原样特征；只有 32 位的才有。 */
    internal fun wideVectors(): FloatBuffer {
        check(!packed) { "8 位的索引里没有原样的特征" }
        return floatsAt(vectorsAt)
    }

    /** 第 [list] 组里第 [slot] 个槽位的特征，还原成浮点写进 [into]。两种存法都认；不快，只在后台用。 */
    internal fun feature(list: Int, slot: Int, into: FloatArray) {
        if (!packed) {
            val from = vectorsAt + 4 * idAt(slot) * d
            for (j in 0 until d) into[j] = file.getFloat(from + 4 * j)
            return
        }
        val gain = file.getFloat(gainsAt + 4 * slot)
        for (j in 0 until d) {
            into[j] = file.getFloat(centroidsAt + 4 * (list * d + j)) + file.getFloat(scalesAt + 4 * j) * gain * file.get(codesAt + slot * d + j)
        }
    }

    private fun bytesAt(at: Int): ByteBuffer = file.duplicate().also { it.position(at) }.slice().order(ByteOrder.LITTLE_ENDIAN)
    private fun floatsAt(at: Int): FloatBuffer = bytesAt(at).asFloatBuffer()

    /** 离 [query] 最近的 8 条，由近到远；不够 8 条时用 (-1, +inf) 补齐。 */
    fun search(query: FloatArray): Result {
        require(query.size == d)
        kotlinSide.find(query, 0)
        return Result(kotlinSide.distance.copyOf(), kotlinSide.id.copyOf())
    }

    /**
     * 把 [rows] 里从第 [first] 行起的 [count] 行（每行 [d] 个数）往索引里最像的特征上靠，原地改写。
     * 第 i 行靠 `rates[i]` 这么多：不超过 0.01 的行不查、原样保留，低能量的行因此还省下检索的时间。
     */
    fun mixRows(rows: FloatArray, first: Int, count: Int, rates: FloatArray) {
        require(first >= 0 && count >= 0 && (first.toLong() + count) * d <= rows.size && rates.size >= count) { "检索的行数不对" }
        if (count == 0) return
        if (VoiceIndexKernel.mix(file, rows, first, count, rates) == WhaleHotPath.REJECTED) mixWithKotlin(rows, first, count, rates)
    }

    /** [mixRows] 的 Kotlin 参考实现：C++ 用不了时由它接手，结果逐位相同。 */
    internal fun mixWithKotlin(rows: FloatArray, first: Int, count: Int, rates: FloatArray) {
        for (r in 0 until count) kotlinSide.mix(rows, (first + r) * d, rates[r])
    }

    /** 只有 Kotlin 自己检索时才建：聚类中心读进堆里，特征一次只取一条。 */
    private val kotlinSide by lazy(LazyThreadSafetyMode.NONE) { KotlinSide() }

    private inner class KotlinSide {
        private val centroids = FloatArray(nlist * d).also { centroidValues().get(it) }
        private val vectors = if (packed) null else wideVectors()
        private val codes = if (packed) bytesAt(codesAt) else null
        private val scales = FloatArray(if (packed) d else 0).also { if (packed) floatsAt(scalesAt).get(it) }
        private val vector = FloatArray(d)
        private val code = ByteArray(if (packed) d else 0)
        /** 这一行减掉聚类中心、乘上每维缩放之后的样子；只有 8 位的用。 */
        private val scaled = FloatArray(if (packed) d else 0)
        private val lanes = FloatArray(LANES)
        private val weight = FloatArray(TOP)
        private val blended = FloatArray(d)
        val distance = FloatArray(TOP)
        val id = IntArray(TOP)
        private var found = 0
        private var list = -1

        /** 取一条：32 位的原样放进 [vector]，8 位的把码放进去。 */
        private fun read(which: Int): FloatArray {
            if (vectors != null) {
                vectors.position(which * d)
                vectors.get(vector)
            } else if (codes != null) {
                codes.position(which * d)
                codes.get(code)
                for (j in 0 until d) vector[j] = code[j].toFloat()
            }
            return vector
        }

        /** Σ(a − b)²，固定分 [LANES] 路累加：C++ 用同样的次序，结果才能逐位相同。 */
        private fun squaredGap(a: FloatArray, aAt: Int, b: FloatArray, bAt: Int): Float {
            lanes.fill(0f)
            var i = 0
            while (i + LANES <= d) {
                for (k in 0 until LANES) {
                    val gap = a[aAt + i + k] - b[bAt + i + k]
                    lanes[k] += gap * gap
                }
                i += LANES
            }
            var sum = gather()
            while (i < d) {
                val gap = a[aAt + i] - b[bAt + i]
                sum += gap * gap
                i++
            }
            return sum
        }

        /** Σ a·b，同样分路。 */
        private fun dot(a: FloatArray, b: FloatArray): Float {
            lanes.fill(0f)
            var i = 0
            while (i + LANES <= d) {
                for (k in 0 until LANES) lanes[k] += a[i + k] * b[i + k]
                i += LANES
            }
            var sum = gather()
            while (i < d) {
                sum += a[i] * b[i]
                i++
            }
            return sum
        }

        private fun gather(): Float {
            for (k in 0 until 4) lanes[k] = (lanes[k] + lanes[k + 4]) + (lanes[k + 8] + lanes[k + 12])
            return (lanes[0] + lanes[1]) + (lanes[2] + lanes[3])
        }

        fun find(rows: FloatArray, at: Int) {
            found = 0
            distance.fill(Float.MAX_VALUE)
            id.fill(-1)
            list = -1
            var closest = Float.MAX_VALUE
            for (candidate in 0 until nlist) {
                if (start(candidate) >= start(candidate + 1)) continue
                val gap = squaredGap(rows, at, centroids, candidate * d)
                if (gap < closest) {
                    closest = gap
                    list = candidate
                }
            }
            if (list < 0) return
            if (packed) return findPacked(rows, at, energy = closest)
            for (slot in start(list) until start(list + 1)) {
                val which = idAt(slot)
                offer(squaredGap(rows, at, read(which), 0), which)
            }
        }

        /** |差 − 缩放·增益·码|² 拆开算：[energy] = |差|²，后两项里只有一次点积要现算。 */
        private fun findPacked(rows: FloatArray, at: Int, energy: Float) {
            for (j in 0 until d) scaled[j] = (rows[at + j] - centroids[list * d + j]) * scales[j]
            for (slot in start(list) until start(list + 1)) {
                offer(energy + file.getFloat(normsAt + 4 * slot) - 2f * file.getFloat(gainsAt + 4 * slot) * dot(scaled, read(slot)), slot)
            }
        }

        /** 插进由近到远的前 8 名；一样近的，先遇到的在前。 */
        private fun offer(gap: Float, which: Int) {
            if (!(gap < Float.MAX_VALUE)) return
            var at = TOP - 1
            if (found < TOP) at = found++ else if (!(gap < distance[at])) return
            while (at > 0 && distance[at - 1] > gap) {
                distance[at] = distance[at - 1]
                id[at] = id[at - 1]
                at--
            }
            distance[at] = gap
            id[at] = which
        }

        fun mix(rows: FloatArray, at: Int, wanted: Float) {
            if (!(wanted > LOWEST_RATE)) return
            val rate = if (wanted > 1f) 1f else wanted
            find(rows, at)
            var sum = 0.0
            for (i in 0 until found) {
                // weight = (1/score)^2
                val inverse = 1.0 / max(distance[i], 1e-12f).toDouble()
                weight[i] = (inverse * inverse).toFloat()
                sum += weight[i]
            }
            if (!(sum > 0.0)) return
            blended.fill(0f)
            for (i in 0 until found) {
                var share = (weight[i] / sum).toFloat()
                if (packed) share *= file.getFloat(gainsAt + 4 * id[i])
                read(id[i])
                for (j in 0 until d) blended[j] += vector[j] * share
            }
            if (packed) for (j in 0 until d) blended[j] = centroids[list * d + j] + scales[j] * blended[j]
            val keep = 1f - rate
            for (j in 0 until d) rows[at + j] = blended[j] * rate + keep * rows[at + j]
        }
    }

    companion object {
        /** RVC 固定取最近的 8 条。 */
        const val TOP = 8
        const val HEADER_BYTES = 20
        private const val LANES = 16
        /** 靠得不到这么多的行不查。 */
        const val LOWEST_RATE = 0.01f
        /** 与 `cpp/whale_voice_index.hpp` 的 kMaxDim 一致。 */
        const val MAX_DIM = 4096
        internal val MAGIC = "ATRIIDX1".toByteArray(Charsets.US_ASCII)
        internal val PACKED_MAGIC = "WHLIDXQ8".toByteArray(Charsets.US_ASCII)

        /** T-133：只读文件头，看索引里有几条特征；不是这种文件就抛异常。 */
        fun vectorCount(file: File): Int {
            val head = ByteArray(HEADER_BYTES)
            java.io.DataInputStream(file.inputStream()).use { it.readFully(head) }
            val kind = head.copyOf(MAGIC.size)
            require(kind.contentEquals(MAGIC) || kind.contentEquals(PACKED_MAGIC)) { "不是 ATRIIDX1 格式: ${file.name}" }
            return ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).getInt(16)
        }

        /**
         * 映射并查一遍文件头、长度、倒排表和编号。[expectedDim] 非空时校验维度与模型一致。
         * 查过之后在这个线程上把各页都碰一遍，免得推理线程头几块等闪存；读进来的是系统的文件缓存。
         */
        @JvmOverloads
        fun load(file: File, expectedDim: Int? = null): FaissIvfIndex {
            val mapped = FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
                val size = channel.size()
                if (size < HEADER_BYTES) throw EOFException("索引数据不完整")
                require(size <= Int.MAX_VALUE) { "索引文件太大" }
                channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
            }
            val index = of(mapped, file.name, expectedDim)
            mapped.load()
            VoiceIndexKernel.prepare()
            return index
        }

        /** [buffer] 是整个索引文件；C++ 只认直接缓冲区，普通缓冲区照样能用，只是全程走 Kotlin。 */
        internal fun of(buffer: ByteBuffer, name: String, expectedDim: Int? = null): FaissIvfIndex {
            val whole = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            require(whole.capacity() >= HEADER_BYTES) { "索引数据不完整" }
            val packed = PACKED_MAGIC.indices.all { whole.get(it) == PACKED_MAGIC[it] }
            require(packed || MAGIC.indices.all { whole.get(it) == MAGIC[it] }) { "不是 ATRIIDX1 格式: $name" }
            val nlist = whole.getInt(8)
            val d = whole.getInt(12)
            val ntotal = whole.getInt(16)
            require(expectedDim == null || d == expectedDim) { "检索索引维度 $d 与模型 $expectedDim 不符" }
            require(nlist > 0 && d in 1..MAX_DIM && ntotal > 0) { "索引维度或向量数无效" }
            // d 不超过 4096，另外两个不超过 2^31，乘起来也在 64 位以内；整个文件不到 2 GB，对得上之后各段位置都放得进 Int。
            val head = HEADER_BYTES + 4 * (nlist + 1L) + 4L * nlist * d
            val rest = if (packed) 4L * d + (8L + d) * ntotal else 4L * (1L + d) * ntotal
            require(head + rest == whole.capacity().toLong()) { "索引文件长度不符" }
            var last = whole.getInt(HEADER_BYTES)
            require(last == 0) { "索引倒排表无效" }
            for (list in 1..nlist) {
                val next = whole.getInt(HEADER_BYTES + 4 * list)
                require(next >= last) { "索引倒排表无效" }
                last = next
            }
            require(last == ntotal) { "索引倒排表无效" }
            val index = FaissIvfIndex(whole, nlist, d, ntotal, packed)
            if (packed) {
                val sizes = index.floatsAt(index.scalesAt)
                for (i in 0 until d + 2 * ntotal) require(sizes.get(i) in 0f..Float.MAX_VALUE) { "索引的缩放系数无效" }
                return index
            }
            for (slot in 0 until ntotal) require(whole.getInt(index.idsAt + 4 * slot) in 0 until ntotal) { "索引向量编号无效" }
            return index
        }
    }
}
