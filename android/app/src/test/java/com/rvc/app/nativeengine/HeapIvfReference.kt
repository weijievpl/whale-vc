package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，原文件 core/src/main/kotlin/micmask/core/FaissIvfIndex.kt）。
 * T-141 把正式实现改成只读映射之后，这份整份读进堆里的旧实现只留在单测里当对照。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import kotlin.math.max

/** T-141 之前的检索：所有特征读成一个大 FloatArray，单路累加，每帧新建结果。算法一行未动。 */
internal class HeapIvfReference private constructor(
    val nlist: Int,
    val d: Int,
    val ntotal: Int,
    private val starts: IntArray,
    private val centroids: FloatArray,
    private val ids: IntArray,
    private val vectors: FloatArray,
) {
    private val vecNormSq = FloatArray(ntotal) { norm(vectors, it) }
    private val centNormSq = FloatArray(nlist) { norm(centroids, it) }

    private fun norm(rows: FloatArray, which: Int): Float {
        var s = 0f
        val off = which * d
        for (k in 0 until d) { val v = rows[off + k]; s += v * v }
        return s
    }

    fun search(query: FloatArray, k: Int = 8): FaissIvfIndex.Result {
        require(query.size == d)
        var qs = 0f
        for (i in 0 until d) { val v = query[i]; qs += v * v }
        var bestList = 0
        var bestDist = Float.MAX_VALUE
        for (li in 0 until nlist) {
            val cOff = li * d
            var dot = 0f
            for (j in 0 until d) dot += query[j] * centroids[cOff + j]
            val dist = qs - 2f * dot + centNormSq[li]
            if (dist < bestDist) { bestDist = dist; bestList = li }
        }
        val dists = FloatArray(k) { Float.MAX_VALUE }
        val idxs = IntArray(k) { -1 }
        var filled = 0
        for (slot in starts[bestList] until starts[bestList + 1]) {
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
        return FaissIvfIndex.Result(dists, idxs)
    }

    fun mixPerFrame(feats: Array<FloatArray>, rates: FloatArray, k: Int = 8): Array<FloatArray> {
        val out = Array(feats.size) { FloatArray(d) }
        val w = FloatArray(k)
        val blended = FloatArray(d)
        for (f in feats.indices) {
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
        fun load(file: File): HeapIvfReference = FileChannel.open(file.toPath(), StandardOpenOption.READ).use { ch ->
            fun fill(buffer: ByteBuffer) {
                while (buffer.hasRemaining()) check(ch.read(buffer) >= 0)
                buffer.flip()
            }
            val header = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            fill(header)
            val nlist = header.getInt(8)
            val d = header.getInt(12)
            val ntotal = header.getInt(16)
            val buf = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)
            fun readWords(count: Int, copy: (Int, Int) -> Unit) {
                var offset = 0
                while (offset < count) {
                    val n = minOf(count - offset, buf.capacity() / 4)
                    buf.clear()
                    buf.limit(n * 4)
                    fill(buf)
                    copy(offset, n)
                    offset += n
                }
            }
            fun ints(n: Int) = IntArray(n).also { a -> readWords(n) { at, size -> buf.asIntBuffer().get(a, at, size) } }
            fun floats(n: Int) = FloatArray(n).also { a -> readWords(n) { at, size -> buf.asFloatBuffer().get(a, at, size) } }
            HeapIvfReference(nlist, d, ntotal, ints(nlist + 1), floats(nlist * d), ints(ntotal), floats(ntotal * d))
        }
    }
}
