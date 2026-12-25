/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * T-141 #7：把检索索引里的特征从每个数 32 位压到 8 位，文件和检索时要读的内存都只剩四分之一左右。
 *
 * 压的不是特征本身，而是它与所在组聚类中心的差：差比原值小得多，8 位才够细。每一维先除以自己的平均幅度
 * （特征里总有几维特别大），每一条再配一个自己的增益，让最大的那个数正好落在 ±127，离群的一两条就不会拖累别的。
 * 写法见 [FaissIvfIndex] 的 WHLIDXQ8。
 *
 * 压完当场拿这份索引自己对一遍答案：最近的 8 条找对不到 98 % 的不要。
 */
internal object IndexPacker {
    const val LOWEST_RECALL = 0.98
    /** 小于 1 MB 的不值得压。 */
    const val WORTH_BYTES = 1L shl 20
    private const val PROBES = 256
    private const val TOP_CODE = 127

    /** @property recall 最近的 8 条里找对的比例，0～1；一样近的算找对。 */
    class Report(val before: Long, val after: Long, val recall: Double) {
        val good: Boolean get() = recall >= LOWEST_RECALL && after < before
    }

    /** 把 32 位的 [source] 压成 8 位写进 [target]，[source] 不动。特征里有 NaN 或无穷大时抛异常。 */
    fun pack(source: File, target: File): Report {
        val wide = FaissIvfIndex.load(source)
        require(!wide.packed) { "已经是 8 位的了" }
        write(wide, target)
        return Report(source.length(), target.length(), recall(wide, FaissIvfIndex.load(target, wide.d)))
    }

    private fun write(wide: FaissIvfIndex, target: File) {
        val d = wide.d
        val centroids = FloatArray(wide.nlist * d).also { wide.centroidValues().get(it) }
        val power = DoubleArray(d)
        eachGap(wide, centroids) { _, gap -> for (j in 0 until d) power[j] += gap[j].toDouble() * gap[j] }
        val scales = FloatArray(d) { sqrt(power[it] / wide.ntotal).toFloat() }
        require(scales.all { it.isFinite() }) { "索引里有无效的数" }
        val gains = FloatArray(wide.ntotal)
        val norms = FloatArray(wide.ntotal)
        val head = ByteBuffer.allocate(FaissIvfIndex.HEADER_BYTES + 4 * (wide.nlist + 1 + centroids.size + d + 2 * wide.ntotal)).order(ByteOrder.LITTLE_ENDIAN)
        RandomAccessFile(target, "rw").use { file ->
            file.setLength(0)
            // 增益和平方和排在码的前面，却要压完才知道：先写后半截，再回头写前半截。
            file.channel.position(head.capacity().toLong())
            val codes = ByteBuffer.allocate(d * 256)
            eachGap(wide, centroids) { slot, gap ->
                var peak = 0f
                for (j in 0 until d) if (scales[j] > 0f) peak = max(peak, abs(gap[j]) / scales[j])
                val gain = peak / TOP_CODE
                var norm = 0.0
                for (j in 0 until d) {
                    val step = scales[j] * gain
                    val code = if (step > 0f) (gap[j] / step).roundToInt().coerceIn(-TOP_CODE, TOP_CODE) else 0
                    codes.put(code.toByte())
                    val value = step.toDouble() * code
                    norm += value * value
                }
                gains[slot] = gain
                norms[slot] = norm.toFloat()
                if (!codes.hasRemaining()) flush(codes, file.channel)
            }
            flush(codes, file.channel)

            head.put(FaissIvfIndex.PACKED_MAGIC).putInt(wide.nlist).putInt(d).putInt(wide.ntotal)
            for (list in 0..wide.nlist) head.putInt(wide.start(list))
            for (values in arrayOf(centroids, scales, gains, norms)) for (v in values) head.putFloat(v)
            file.channel.position(0)
            flush(head, file.channel)
        }
    }

    private fun flush(buffer: ByteBuffer, channel: FileChannel) {
        buffer.flip()
        while (buffer.hasRemaining()) channel.write(buffer)
        buffer.clear()
    }

    /** 按槽位的次序给出每条特征与所在组聚类中心的差；数组是同一个，用完就作废。 */
    private inline fun eachGap(wide: FaissIvfIndex, centroids: FloatArray, use: (slot: Int, gap: FloatArray) -> Unit) {
        val vectors = wide.wideVectors()
        val gap = FloatArray(wide.d)
        for (list in 0 until wide.nlist) for (slot in wide.start(list) until wide.start(list + 1)) {
            vectors.position(wide.idAt(slot) * wide.d)
            vectors.get(gap)
            for (j in gap.indices) gap[j] -= centroids[list * wide.d + j]
            use(slot, gap)
        }
    }

    /**
     * 拿同一组里两条特征的中点去问，看 8 位和 32 位答得一不一样。中点离谁都不近，比真说话时更难答对
     * （研究时：中点 99.3～99.7 %，真人语音 99.7～99.8 %）。
     */
    private fun recall(wide: FaissIvfIndex, packed: FaissIvfIndex): Double {
        val d = wide.d
        val vectors = wide.wideVectors()
        val one = FloatArray(d)
        val two = FloatArray(d)
        fun read(slot: Int, into: FloatArray) {
            vectors.position(wide.idAt(slot) * d)
            vectors.get(into)
        }
        val probes = minOf(PROBES, wide.ntotal)
        var list = 0
        var asked = 0
        var right = 0
        for (probe in 0 until probes) {
            val slot = (probe.toLong() * wide.ntotal / probes).toInt()
            while (wide.start(list + 1) <= slot) list++
            val from = wide.start(list)
            val size = wide.start(list + 1) - from
            read(slot, one)
            read(from + (slot - from + size / 2) % size, two)
            val query = FloatArray(d) { (one[it] + two[it]) * 0.5f }
            val exact = wide.search(query)
            val wanted = exact.indices.count { it >= 0 }
            if (wanted == 0) continue
            asked += wanted
            for (found in packed.search(query).indices) {
                if (found < 0) continue
                if (wide.idAt(found) in exact.indices) {
                    right++
                    continue
                }
                read(found, one)
                var gap = 0.0
                for (j in 0 until d) gap += (query[j] - one[j]).toDouble() * (query[j] - one[j])
                if (gap <= exact.distances[wanted - 1]) right++
            }
        }
        return if (asked == 0) 0.0 else right.toDouble() / asked
    }
}
