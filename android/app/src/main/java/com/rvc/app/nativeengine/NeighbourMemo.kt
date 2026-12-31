/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.util.Locale

/**
 * T-216：同一行特征再出现时，不重查索引。只记「没乘比例的近邻」，比例每块都在变，每次现乘，保护也照旧在后面做。
 *
 * 一行算不算同一行，看三样：同一份索引、录音里的同一个位置、每个数的每一位都相同。差一点就重查，所以结果和不缓存逐位相同。
 * HuBERT 每块都把整个窗口重算一遍，前后文一变，同一个位置的数也会跟着变，很可能一行都碰不上。所以先只对指纹看 [LOOK_BLOCKS] 块，
 * 够多才真的开始存；存了以后省下的时间抵不过花掉的，也停。停了以后这份索引不再试，每块只多一次判断。
 *
 * 只由特征线程调用；[describe] 任意线程读。
 */
internal class NeighbourMemo(private val clock: Clock = Clock(System::nanoTime)) {
    fun interface Clock { fun now(): Long }

    private enum class Mode(val label: String) { LOOKING("在看有没有重复的"), KEEPING("在用"), OFF("用不上，已停") }

    @Volatile private var mode = Mode.LOOKING
    private var index: FaissIvfIndex? = null

    /** 每个槽放的是录音里哪个位置的那一行。 */
    private val places = LongArray(SLOTS)
    private val prints = LongArray(SLOTS)
    private var queries = FloatArray(0)
    private var neighbours = FloatArray(0)
    /** 这一块没碰上的行抄到这里一起查。 */
    private var work = FloatArray(0)
    private val missing = IntArray(SLOTS)
    private val whole = FloatArray(SLOTS) { 1f }
    private val single = FloatArray(1)

    /** 这一轮（[LOOK_BLOCKS] 块）的账。 */
    private var blocks = 0
    private var rows = 0
    private var hits = 0
    private var spentNs = 0L
    private var searchNs = 0L
    private var searched = 0
    /** 查一行要多久。 */
    private var rowNs = 0L
    /** 刚开始存的那一轮代码还没热起来，花的时间不作数。 */
    private var fresh = false

    @Volatile private var allRows = 0L
    @Volatile private var allHits = 0L

    /**
     * 等同于 `index.mixRows(rows, first, count, rates)`。
     * [end] 是这个窗口的末尾在录音里的位置（10 毫秒一格）；一行管 20 毫秒，最后一行挨着末尾。
     */
    fun mix(index: FaissIvfIndex, rows: FloatArray, first: Int, count: Int, rates: FloatArray, end: Long) {
        if (index !== this.index) startOver(index)
        if (mode == Mode.OFF || 2 * count > SLOTS) return index.mixRows(rows, first, count, rates)
        if (mode == Mode.LOOKING) look(index, rows, first, count, rates, end) else keep(index, rows, first, count, rates, end)
        if (++blocks == LOOK_BLOCKS) judge(index.d)
    }

    /** 换到没有索引的音色：旧索引和存下的都放掉。 */
    fun forget() {
        if (index != null) startOver(null)
    }

    private fun startOver(next: FaissIvfIndex?) {
        index = next
        mode = Mode.LOOKING
        fresh = false
        release()
        newRound()
    }

    private fun release() {
        places.fill(NOWHERE)
        queries = FloatArray(0)
        neighbours = FloatArray(0)
        work = FloatArray(0)
    }

    private fun newRound() {
        blocks = 0
        rows = 0
        hits = 0
        spentNs = 0L
        searchNs = 0L
        searched = 0
    }

    private fun placeOf(row: Int, count: Int, end: Long): Long = end - 2L * (count - row)
    private fun slotOf(place: Long): Int = (place and (SLOTS - 1L)).toInt()

    private fun look(index: FaissIvfIndex, rows: FloatArray, first: Int, count: Int, rates: FloatArray, end: Long) {
        for (r in 0 until count) {
            if (!(rates[r] > FaissIvfIndex.LOWEST_RATE)) continue
            val place = placeOf(r, count, end)
            val slot = slotOf(place)
            val print = fingerprint(rows, (first + r) * index.d, index.d)
            if (places[slot] == place && prints[slot] == print) hits++
            places[slot] = place
            prints[slot] = print
            this.rows++
        }
        val from = clock.now()
        index.mixRows(rows, first, count, rates)
        searchNs += clock.now() - from
        searched = this.rows
    }

    private fun keep(index: FaissIvfIndex, rows: FloatArray, first: Int, count: Int, rates: FloatArray, end: Long) {
        val started = clock.now()
        val searchedBefore = searchNs
        val d = index.d
        var misses = 0
        for (r in 0 until count) {
            if (!(rates[r] > FaissIvfIndex.LOWEST_RATE)) continue
            this.rows++
            val at = (first + r) * d
            val place = placeOf(r, count, end)
            val slot = slotOf(place)
            if (places[slot] == place && sameBits(rows, at, queries, slot * d, d)) {
                hits++
                blend(rows, at, neighbours, slot * d, d, rates[r])
            } else {
                System.arraycopy(rows, at, work, misses * d, d)
                missing[misses++] = r
            }
        }
        if (misses > 0) {
            // 比例给 1，查出来的就是近邻本身：近邻 × 1 + 原来的 × 0。
            search(index, work, 0, misses, whole)
            for (m in 0 until misses) {
                val r = missing[m]
                val at = (first + r) * d
                val slot = slotOf(placeOf(r, count, end))
                if (sameBits(rows, at, work, m * d, d)) {
                    // 原样回来的有两种：没有近邻、这一行该原样留着；或者近邻正好就是它。分不清，不存，按老办法算。
                    places[slot] = NOWHERE
                    single[0] = rates[r]
                    search(index, rows, first + r, 1, single)
                    continue
                }
                places[slot] = placeOf(r, count, end)
                System.arraycopy(rows, at, queries, slot * d, d)
                System.arraycopy(work, m * d, neighbours, slot * d, d)
                blend(rows, at, work, m * d, d, rates[r])
            }
        }
        spentNs += clock.now() - started - (searchNs - searchedBefore)
    }

    private fun search(index: FaissIvfIndex, rows: FloatArray, first: Int, count: Int, rates: FloatArray) {
        val from = clock.now()
        index.mixRows(rows, first, count, rates)
        searchNs += clock.now() - from
        searched += count
    }

    private fun judge(d: Int) {
        allRows += rows
        allHits += hits
        if (searched > 0) rowNs = searchNs / searched
        val worth = rows > 0 && hits * 100 >= rows * WORTH_PERCENT && (fresh || hits * rowNs > spentNs)
        fresh = false
        if (!worth) {
            mode = Mode.OFF
            release()
        } else if (mode == Mode.LOOKING) {
            mode = Mode.KEEPING
            fresh = true
            places.fill(NOWHERE)
            queries = FloatArray(SLOTS * d)
            neighbours = FloatArray(SLOTS * d)
            work = FloatArray(SLOTS / 2 * d)
        }
        newRound()
    }

    fun describe(): String {
        val seen = allRows
        return mode.label + if (seen == 0L) "" else "（看了 $seen 行，重复 ${"%.1f".format(Locale.ROOT, allHits * 100.0 / seen)}%）"
    }

    companion object {
        /** 10 毫秒一格的位置取低 7 位当槽号：一块最多 50 行、跨 100 格，自己人不会撞在一起。 */
        private const val SLOTS = 128
        private const val NOWHERE = Long.MIN_VALUE
        const val LOOK_BLOCKS = 8
        /** 不到四分之一的行重复，就不值得。 */
        private const val WORTH_PERCENT = 25

        private fun fingerprint(x: FloatArray, at: Int, d: Int): Long {
            var h = 1125899906842597L
            for (i in at until at + d) h = h * 31 + x[i].toRawBits()
            return h
        }

        private fun sameBits(a: FloatArray, aAt: Int, b: FloatArray, bAt: Int, d: Int): Boolean {
            for (i in 0 until d) if (a[aAt + i].toRawBits() != b[bAt + i].toRawBits()) return false
            return true
        }

        /** 和 [FaissIvfIndex] 最后那一步同一个式子。 */
        private fun blend(rows: FloatArray, at: Int, near: FloatArray, nearAt: Int, d: Int, wanted: Float) {
            val rate = if (wanted > 1f) 1f else wanted
            val keep = 1f - rate
            for (j in 0 until d) rows[at + j] = near[nearAt + j] * rate + keep * rows[at + j]
        }
    }
}
