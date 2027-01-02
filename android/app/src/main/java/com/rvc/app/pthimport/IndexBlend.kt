/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.nativeengine.FaissIvfIndex
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * T-239：几份检索索引按份额合成一份（纯 JVM）。
 *
 * 每份按它的份额拿走一部分名额，在自己的各组里均匀地挑，所以原来哪种发音多、挑出来还是多；同样的输入每次挑的都一样。
 * 挑出来的留在原来的组里，组太多了再把相近的并起来，聚类中心按挑中的重算。
 */
internal object IndexBlend {
    /** 合成以后最多这么多条：检索快慢和文件大小都跟着它走。 */
    const val MOST = 12_000
    private const val LISTS = 128

    class Source(val file: File, val share: Double)

    /** [taken] 是每一份各挑了几条，和给进来的次序一样。 */
    class Made(val lists: Int, val taken: List<Int>) {
        val rows: Int get() = taken.sum()
    }

    private class Pick(val index: FaissIvfIndex, val list: Int, val slots: IntArray)

    /** 每一份挑几条：名额按份额分，自己没有那么多的就全要。 */
    internal fun quotas(sizes: List<Int>, shares: List<Double>, most: Int = MOST): List<Int> {
        val sum = shares.sum()
        return sizes.zip(shares) { size, share -> (most * (share / sum) + 1e-6).toInt().coerceIn(0, size) }
    }

    fun write(sources: List<Source>, dim: Int, out: File, most: Int = MOST, step: () -> Unit = {}): Made {
        val opened = sources.map { FaissIvfIndex.load(it.file, dim) }
        val quotas = quotas(opened.map { it.ntotal }, sources.map { it.share }, most)
        val picks = opened.flatMapIndexed { i, index -> picks(index, quotas[i]) }
        require(picks.isNotEmpty()) { "索引里没有可以用的特征" }
        step()
        val (group, groups) = if (picks.size <= LISTS) IntArray(picks.size) { it } to picks.size else {
            val centres = FloatArray(picks.size * dim)
            picks.forEachIndexed { p, pick -> pick.index.centroidValues().let { it.position(pick.list * dim); it.get(centres, p * dim, dim) } }
            FaissImport.regroup(centres, IntArray(picks.size) { picks[it].slots.size }, picks.size, dim, LISTS, step = step)
        }
        val members = (0 until groups).map { g -> picks.filterIndexed { p, _ -> group[p] == g } }.filter { it.isNotEmpty() }
        val rows = quotas.sum()
        val head = ByteBuffer.allocate(FaissIvfIndex.HEADER_BYTES + 4 * (members.size + 1 + members.size * dim + rows)).order(ByteOrder.LITTLE_ENDIAN)
        head.put(FaissIvfIndex.MAGIC).putInt(members.size).putInt(dim).putInt(rows)
        var at = 0
        head.putInt(0)
        for (picked in members) { at += picked.sumOf { it.slots.size }; head.putInt(at) }
        val row = FloatArray(dim)
        for (picked in members) {
            step()
            val sum = DoubleArray(dim)
            for (pick in picked) for (slot in pick.slots) { pick.index.feature(pick.list, slot, row); for (j in 0 until dim) sum[j] += row[j].toDouble() }
            val n = picked.sumOf { it.slots.size }
            for (j in 0 until dim) head.putFloat((sum[j] / n).toFloat())
        }
        for (id in 0 until rows) head.putInt(id)
        FileOutputStream(out).buffered(1 shl 18).use { file ->
            file.write(head.array())
            val bytes = ByteBuffer.allocate(4 * dim).order(ByteOrder.LITTLE_ENDIAN)
            for (picked in members) {
                step()
                for (pick in picked) for (slot in pick.slots) {
                    pick.index.feature(pick.list, slot, row)
                    bytes.clear()
                    bytes.asFloatBuffer().put(row)
                    file.write(bytes.array())
                }
            }
        }
        return Made(members.size, quotas)
    }

    /** 从 [index] 里挑 [quota] 条：槽位本来就是按组排的，隔一样远挑一条，每组挑到的就和它的大小成比例。 */
    private fun picks(index: FaissIvfIndex, quota: Int): List<Pick> {
        fun slot(k: Int) = ((2L * k + 1) * index.ntotal / (2L * quota)).toInt()
        var next = 0
        return (0 until index.nlist).mapNotNull { list ->
            val from = next
            while (next < quota && slot(next) < index.start(list + 1)) next++
            if (next == from) null else Pick(index, list, IntArray(next - from) { slot(from + it) })
        }
    }
}
