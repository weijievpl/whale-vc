package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 core/src/main/kotlin/micmask/core/FaissIvfIndex.kt，208 行，全文移植，只改包名）。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import kotlin.math.max

/**
 * 把 faiss IndexIVFFlat 导出成移动端可直接加载的结构，并在 Kotlin 侧复现
 * nprobe=1 / k=8 的检索语义（与 RVC 的 feature retrieval 完全一致）。
 *
 * 文件格式（小端）：
 *   char[8]  "ATRIIDX1"
 *   int32    nlist, d, ntotal
 *   int32    starts[nlist+1]        倒排表 CSR 偏移
 *   float32  centroids[nlist*d]
 *   int32    ids[ntotal]            每个槽位对应的原始向量下标
 *   float32  vectors[ntotal*d]
 *
 * 距离口径是 faiss 的 L2²（metric_type=1）。
 */
internal class FaissIvfIndex private constructor(
    val nlist: Int,
    val d: Int,
    val ntotal: Int,
    private val starts: IntArray,
    private val centroids: FloatArray,
    private val ids: IntArray,
    private val vectors: FloatArray,
) {

    /** 预计算每个向量的 ||v||²，把距离改成一次点积 */
    private val vecNormSq: FloatArray = FloatArray(ntotal) { i ->
        var s = 0f
        val off = i * d
        for (k in 0 until d) { val v = vectors[off + k]; s += v * v }
        s
    }
    private val centNormSq: FloatArray = FloatArray(nlist) { i ->
        var s = 0f
        val off = i * d
        for (k in 0 until d) { val v = centroids[off + k]; s += v * v }
        s
    }

    class Result(val distances: FloatArray, val indices: IntArray)

    /**
     * 复刻 faiss 的 IVFFlat 检索：
     *  1. 对 256 个聚类中心做 L2² 最近邻，取 argmin（nprobe=1 只看 1 个倒排表）
     *  2. 扫该表，取 k 个 L2² 最小的
     * 表内不足 k 个时用 (-1, +inf) 补齐，语义与 faiss 的堆初始化一致。
     */
    fun search(query: FloatArray, k: Int = 8): Result {
        require(query.size == d)
        var qs = 0f
        for (i in 0 until d) { val v = query[i]; qs += v * v }

        // --- 1. 找最近的倒排表 ---
        var bestList = 0
        var bestDist = Float.MAX_VALUE
        for (li in 0 until nlist) {
            val cOff = li * d
            var dot = 0f
            for (j in 0 until d) dot += query[j] * centroids[cOff + j]
            val dist = qs - 2f * dot + centNormSq[li]
            if (dist < bestDist) { bestDist = dist; bestList = li }
        }

        // --- 2. 扫表取 top-k ---
        val from = starts[bestList]
        val to = starts[bestList + 1]
        val dists = FloatArray(k) { Float.MAX_VALUE }
        val idxs = IntArray(k) { -1 }
        var filled = 0

        for (slot in from until to) {
            val vid = ids[slot]
            val vOff = vid * d
            var dot = 0f
            for (j in 0 until d) dot += query[j] * vectors[vOff + j]
            val dist = qs - 2f * dot + vecNormSq[vid]

            if (filled < k) {
                dists[filled] = dist
                idxs[filled] = vid
                filled++
                if (filled == k) {
                    // 插入排序一次
                    for (a in 1 until k) {
                        val dv = dists[a]; val iv = idxs[a]
                        var b = a - 1
                        while (b >= 0 && dists[b] > dv) { dists[b + 1] = dists[b]; idxs[b + 1] = idxs[b]; b-- }
                        dists[b + 1] = dv; idxs[b + 1] = iv
                    }
                }
            } else if (dist < dists[k - 1]) {
                dists[k - 1] = dist
                idxs[k - 1] = vid
                var b = k - 2
                while (b >= 0 && dists[b] > dists[b + 1]) {
                    val td = dists[b]; dists[b] = dists[b + 1]; dists[b + 1] = td
                    val ti = idxs[b]; idxs[b] = idxs[b + 1]; idxs[b + 1] = ti
                    b--
                }
            }
        }
        return Result(dists, idxs)
    }

    /**
     * RVC 的复现：k=8 加权平均后与原始特征按 indexRate 混合。
     * numpy 的 `big_npy[ix]` 在 ix=-1 时会取最后一行，这里保持一致。
     * @return 混合后的特征 (T, d)
     */
    fun mix(feats: Array<FloatArray>, indexRate: Float, k: Int = 8): Array<FloatArray> {
        val t = feats.size
        val out = Array(t) { FloatArray(d) }
        val w = FloatArray(k)
        val blended = FloatArray(d)

        for (f in 0 until t) {
            val r = search(feats[f], k)
            var wsum = 0.0
            for (i in 0 until k) {
                // weight = (1/score)^2
                val s = max(r.distances[i], 1e-12f).toDouble()
                val inv = 1.0 / s
                w[i] = (inv * inv).toFloat()
                wsum += w[i]
            }
            java.util.Arrays.fill(blended, 0f)
            for (i in 0 until k) {
                val wi = (w[i] / wsum).toFloat()
                val vi = if (r.indices[i] < 0) ntotal - 1 else r.indices[i]
                val vOff = vi * d
                for (j in 0 until d) blended[j] += vectors[vOff + j] * wi
            }
            val src = feats[f]
            val dst = out[f]
            for (j in 0 until d) dst[j] = blended[j] * indexRate + (1f - indexRate) * src[j]
        }
        return out
    }

    /**
     * 【声学 A5】按帧比例的检索混合：rates[f] ≤ 0.01 的帧不搜索、原样保留（低能量帧同时省掉检索耗时），
     * 其余帧与 [mix] 完全同一算法。
     */
    fun mixPerFrame(feats: Array<FloatArray>, rates: FloatArray, k: Int = 8): Array<FloatArray> {
        require(rates.size >= feats.size) { "rates 长度不足" }
        val t = feats.size
        val out = Array(t) { FloatArray(d) }
        val w = FloatArray(k)
        val blended = FloatArray(d)
        for (f in 0 until t) {
            val src = feats[f]
            val dst = out[f]
            val rate = rates[f].coerceIn(0f, 1f)
            if (rate <= 0.01f) {
                System.arraycopy(src, 0, dst, 0, minOf(d, src.size))
                continue
            }
            val r = search(src, k)
            var wsum = 0.0
            for (i in 0 until k) {
                val s = max(r.distances[i], 1e-12f).toDouble()
                val inv = 1.0 / s
                w[i] = (inv * inv).toFloat()
                wsum += w[i]
            }
            java.util.Arrays.fill(blended, 0f)
            for (i in 0 until k) {
                val wi = (w[i] / wsum).toFloat()
                val vi = if (r.indices[i] < 0) ntotal - 1 else r.indices[i]
                val vOff = vi * d
                for (j in 0 until d) blended[j] += vectors[vOff + j] * wi
            }
            for (j in 0 until d) dst[j] = blended[j] * rate + (1f - rate) * src[j]
        }
        return out
    }

    companion object {
        private val MAGIC = "ATRIIDX1".toByteArray(Charsets.US_ASCII)

        /** T-133：只读文件头，看索引里有几条特征；不是这种文件就抛异常。 */
        fun vectorCount(file: File): Int {
            val head = ByteArray(20)
            java.io.DataInputStream(file.inputStream()).use { it.readFully(head) }
            require(head.copyOf(MAGIC.size).contentEquals(MAGIC)) { "不是 ATRIIDX1 格式: ${file.name}" }
            return ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).getInt(16)
        }

        /**
         * 分块读（MicMask alpha.27 起；PR #3 同样改为分块并加了长度/倒排表/编号校验）：不再把整个文件读进一个 ByteBuffer 再拷一遍
         * （峰值约 2× 文件大小，且文件 > 2 GB 时 size.toInt() 溢出）。[expectedDim] 非空时校验维度与模型一致。
         */
        @JvmOverloads
        fun load(file: File, expectedDim: Int? = null): FaissIvfIndex {
            FileChannel.open(file.toPath(), StandardOpenOption.READ).use { ch ->
                fun fill(buffer: ByteBuffer) {
                    while (buffer.hasRemaining()) {
                        if (ch.read(buffer) < 0) throw java.io.EOFException("索引数据不完整")
                    }
                    buffer.flip()
                }
                val header = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                fill(header)
                val magic = ByteArray(8)
                header.get(magic)
                require(magic.contentEquals(MAGIC)) { "不是 ATRIIDX1 格式: ${file.name}" }

                val nlist = header.int
                val d = header.int
                val ntotal = header.int
                require(expectedDim == null || d == expectedDim) { "检索索引维度 $d 与模型 $expectedDim 不符" }
                require(nlist > 0 && d > 0 && ntotal > 0) { "索引维度或向量数无效" }
                val words = (nlist.toLong() + ntotal) * (d + 1L) + 1L
                val bytes = ch.size() - 20
                require(bytes % 4 == 0L && bytes / 4 == words && nlist < Int.MAX_VALUE &&
                    nlist.toLong() * d <= Int.MAX_VALUE && ntotal.toLong() * d <= Int.MAX_VALUE) { "索引文件长度不符" }

                // Keep one small transfer buffer even for indices with tens of megabytes of vectors.
                val buf = ByteBuffer.allocate(minOf(64 * 1024L, bytes).toInt()).order(ByteOrder.LITTLE_ENDIAN)
                fun readWords(count: Int, copy: (Int, Int) -> Unit) {
                    var offset = 0
                    while (offset < count) {
                        val n = minOf(count - offset, buf.capacity() / 4)
                        buf.clear().limit(n * 4)
                        fill(buf)
                        copy(offset, n)
                        offset += n
                    }
                }
                fun ints(n: Int) = IntArray(n).also { a -> readWords(n) { at, size -> buf.asIntBuffer().get(a, at, size) } }
                fun floats(n: Int) = FloatArray(n).also { a -> readWords(n) { at, size -> buf.asFloatBuffer().get(a, at, size) } }
                val starts = ints(nlist + 1)
                require(starts.first() == 0 && starts.last() == ntotal && (1..nlist).all { starts[it] >= starts[it - 1] }) { "索引倒排表无效" }
                val centroids = floats(nlist * d)
                val ids = ints(ntotal)
                require(ids.all { it in 0 until ntotal }) { "索引向量编号无效" }
                val vectors = floats(ntotal * d)

                return FaissIvfIndex(nlist, d, ntotal, starts, centroids, ids, vectors)
            }
        }
    }
}
