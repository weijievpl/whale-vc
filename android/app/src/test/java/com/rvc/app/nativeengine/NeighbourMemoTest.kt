/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** T-216：同一行特征不重查索引。底下真的在跑出货的 C++ 检索；手机上到底有多少行会重复，要看真机报告里的那一行。 */
class NeighbourMemoTest {
    private val d = 40
    private val sample = VoiceIndexTest.Sample(d, 5, 300)

    private fun index(from: VoiceIndexTest.Sample = sample): FaissIvfIndex {
        HostNativeBuild.load()
        return FaissIvfIndex.of(from.bytes(), "对照")
    }

    /**
     * 假的钟：查一次索引花 1 毫秒，存取那一圈花 [fussNs]。这样只看判断对不对，不看机器快慢。
     * 在用的时候一块里读钟的次序是「开始、（查之前、查之后）若干次、结束」，在看的时候只有查之前、查之后。
     */
    private class Bench(private val index: FaissIvfIndex) : NeighbourMemo.Clock {
        val memo = NeighbourMemo(this)
        var fussNs = 0L
        var keeping = false
        private var at = 0L
        private var call = 0

        override fun now(): Long {
            val searched = if (keeping) call > 0 && call % 2 == 0 else call == 1
            at += if (searched) 1_000_000L else if (call > 0) fussNs else 0L
            call++
            return at
        }

        fun state(): String = memo.describe().substringBefore('（')

        /** [keeping] 由调用方说了算，量分配的时候才不会算进拼字的那一份。 */
        fun bare(rows: FloatArray, first: Int, count: Int, rates: FloatArray, end: Long, on: FaissIvfIndex = index) {
            call = 0
            memo.mix(on, rows, first, count, rates, end)
        }

        fun mix(rows: FloatArray, first: Int, count: Int, rates: FloatArray, end: Long, on: FaissIvfIndex = index) {
            keeping = state() == "在用"
            bare(rows, first, count, rates, end, on)
        }
    }

    /**
     * 一段录音切成窗口喂进去：[same] 说第几块、录音里第几行（20 毫秒一行）的特征和上一块比变没变。
     * 每一块都拿一份没有缓存的对照，逐位比。
     */
    private fun play(bench: Bench, index: FaissIvfIndex, blocks: Int, seed: Int, hop: Int = 15, count: Int = 50, extra: Int = 3, same: (Int, Long) -> Boolean) {
        val random = Random(seed)
        val spoken = HashMap<Long, FloatArray>()
        for (block in 0 until blocks) {
            val end = 2L * hop * (block + 1)
            val rows = FloatArray((extra + count) * d)
            for (r in 0 until extra + count) {
                val place = end / 2 - (extra + count - r)
                val row = spoken[place]?.takeIf { same(block, place) } ?: sample.rows(1, random.nextLong()).also { row ->
                    // 有的行正好就是索引里的一条，有的坏掉了，有的大得离谱。
                    when (random.nextInt(20)) {
                        0 -> System.arraycopy(sample.vectors, random.nextInt(sample.ntotal) * d, row, 0, d)
                        1 -> row[random.nextInt(d)] = Float.NaN
                        2 -> row.fill(1e18f)
                        3 -> row[0] = -0f
                    }
                }
                spoken[place] = row
                row.copyInto(rows, r * d)
            }
            // 比例每块都变；不查的、超过 1 的、不是数的都有。
            val rates = FloatArray(count) { floatArrayOf(0f, 0.01f, 0.3f, 0.75f, 1f, 1.7f, Float.NaN, 0.5f)[random.nextInt(8)] }
            val expected = rows.copyOf()
            index.mixRows(expected, extra, count, rates)
            bench.mix(rows, extra, count, rates, end)
            assertSameBits("第 $block 块", expected, rows)
        }
    }

    @Test fun resultsAreTheSameBitForBitWhicheverRowsRepeat() {
        val index = index()
        for (seed in 1..4) {
            val bench = Bench(index)
            play(bench, index, blocks = 60, seed = seed) { block, place -> (block * 7 + place) % 10 != 0L }
            assertEquals(bench.memo.describe(), "在用", bench.state())
        }
    }

    @Test fun rowsThatNeverRepeatSwitchItOffAfterEightBlocks() {
        val index = index()
        val bench = Bench(index)
        play(bench, index, blocks = 7, seed = 5) { _, _ -> false }
        assertTrue(bench.memo.describe(), bench.state().startsWith("在看"))
        play(bench, index, blocks = 1, seed = 5) { _, _ -> false }
        assertEquals("用不上，已停", bench.state())
        // 停了就是停了，后来全都重复也不再试，结果照样对。
        play(bench, index, blocks = 20, seed = 6) { _, _ -> true }
        assertEquals("用不上，已停", bench.state())
        assertTrue(bench.memo.describe(), bench.memo.describe().contains("重复 0.0%"))
        val rows = sample.rows(50, 3)
        val rates = FloatArray(50) { 0.5f }
        repeat(20) { bench.bare(rows, 0, 50, rates, 100L + it) }
        val before = allocatedBytes()
        repeat(200) { bench.bare(rows, 0, 50, rates, 130L + it) }
        assertTrue("停了以后不留开销", allocatedBytes() - before < 4_096)
    }

    @Test fun itStopsWhenKeepingRowsCostsMoreThanSearching() {
        val index = index()
        val bench = Bench(index)
        play(bench, index, blocks = 24, seed = 7) { _, _ -> true }
        assertEquals("省得多就一直用", "在用", bench.state())
        bench.fussNs = 50_000_000L
        play(bench, index, blocks = 8, seed = 8) { _, _ -> true }
        assertEquals("用不上，已停", bench.state())
    }

    @Test fun theFirstRoundOfKeepingIsNotJudgedByItsColdCode() {
        val index = index()
        val bench = Bench(index).apply { fussNs = 50_000_000L }
        play(bench, index, blocks = 16, seed = 9) { _, _ -> true }
        assertEquals("第一轮只看重复得够不够多", "在用", bench.state())
        play(bench, index, blocks = 8, seed = 10) { _, _ -> true }
        assertEquals("还是慢才停", "用不上，已停", bench.state())
    }

    @Test fun anotherVoiceNeverSeesTheOldNeighbours() {
        val first = index()
        val second = index(VoiceIndexTest.Sample(d, 5, 300, seed = 77))
        val bench = Bench(first)
        val rows = sample.rows(50, 3)
        val rates = FloatArray(50) { 0.6f }
        fun check(which: FaissIvfIndex) {
            val expected = rows.copyOf().also { which.mixRows(it, 0, 50, rates) }
            val got = rows.copyOf().also { bench.mix(it, 0, 50, rates, 100, on = which) }
            assertSameBits("换音色", expected, got)
        }
        // 同样的位置、同样的特征，只有索引不同。
        repeat(20) { check(first) }
        assertEquals("在用", bench.state())
        repeat(20) { check(second) }
        assertEquals("在用", bench.state())
        check(first)
        assertTrue("换了索引就从头看起", bench.state().startsWith("在看"))
        repeat(20) { check(first) }
        assertEquals("在用", bench.state())
        bench.memo.forget()
        assertTrue("换到没有索引的音色也放掉", bench.state().startsWith("在看"))
        check(first)
    }

    @Test fun oneChangedBitIsADifferentRow() {
        val index = index()
        val bench = Bench(index)
        val rows = sample.rows(50, 3)
        val rates = FloatArray(50) { 0.6f }
        repeat(20) { bench.mix(rows.copyOf(), 0, 50, rates, 100) }
        assertEquals("在用", bench.state())
        for (r in 0 until 50) rows[r * d + r % d] = Float.fromBits(rows[r * d + r % d].toRawBits() xor 1)
        val expected = rows.copyOf().also { index.mixRows(it, 0, 50, rates) }
        val got = rows.copyOf().also { bench.mix(it, 0, 50, rates, 100) }
        assertSameBits("差一位", expected, got)
    }

    @Test fun oncePreparedItAllocatesNothing() {
        val bench = Bench(index())
        val rows = sample.rows(50, 3)
        val rates = FloatArray(50) { 0.6f }
        val work = rows.copyOf()
        repeat(40) { bench.mix(rows.copyInto(work), 0, 50, rates, 100) }
        assertEquals("在用", bench.state())
        val before = allocatedBytes()
        repeat(200) { bench.bare(rows.copyInto(work), 0, 50, rates, 100) }
        val used = allocatedBytes() - before
        assertTrue("200 块分配了 $used 字节", used < 4_096)
        assertEquals("在用", bench.state())
    }
}
