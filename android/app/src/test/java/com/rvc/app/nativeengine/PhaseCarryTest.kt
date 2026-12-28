/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-133：相位锁定的跨块承接——相邻两块在播出起点必须对上，不管解码器在前面多解了几帧。 */
class PhaseCarryTest {

    private val t = NativeRvcEngine.T
    private val xf = NativeRvcEngine.XF_FR
    private val upp = NativeRvcEngine.UPP

    /** 一张图解的帧数配一个档位（块长、播出的第一帧在哪）。 */
    private class Layout(val name: String, val decodedFrames: Int, tier: NativeEngineConfig.Tier) {
        val block = tier.block
        val emitted = tier.emittedStart
    }

    /** 真实会出现的组合：每一档用自己的图，外加只有 55 帧图的角色跑标准档。 */
    private val layouts = NativeEngineConfig.Tier.entries.map { Layout("${it.name} 用 ${it.len} 帧图", it.len, it) } +
        Layout("标准档用 55 帧图", 55, NativeEngineConfig.Tier.STANDARD)

    /** 每 10 ms 一帧的音高线。 */
    private val lines: Map<String, (Int) -> Double> = mapOf(
        "说话 200±40 Hz" to { i -> 200 + 40 * sin(2 * PI * 0.6 * i / 100) },
        "颤音 440 Hz ±50 音分" to { i -> 440 * 2.0.pow(0.5 / 12 * sin(2 * PI * 5.5 * i / 100)) },
        "滑音 200→400 Hz" to { i -> 200 * 2.0.pow(abs(i % 200 / 100.0 - 1)) },
    )

    private class Block(val ph0: Float, val pitchf: FloatArray)

    /** 照引擎的顺序逐块走：取 ph0 → 合成 → 推进。[backUp] = false 就是旧版：播出处的相位直接当成第一帧的。 */
    private fun blocks(layout: Layout, line: (Int) -> Double, backUp: Boolean, count: Int = 24): List<Block> {
        val carry = PhaseCarry()
        val emitted = layout.emitted
        return List(count) { k ->
            val pitchf = FloatArray(t) { line(k * layout.block + it).toFloat() }
            val ph0 = carry.startPhase(pitchf, if (backUp) t - layout.decodedFrames else emitted, emitted)
            carry.advance(pitchf, emitted, layout.block)
            Block(ph0, pitchf)
        }
    }

    /** 相邻两块在同一时刻（后一块的播出起点）的相位差，单位周，折到半周以内。 */
    private fun gaps(layout: Layout, line: (Int) -> Double, backUp: Boolean): List<Double> {
        val decoded = t - layout.decodedFrames
        val emitted = layout.emitted
        fun phaseAt(block: Block, frame: Int) = block.ph0 + (decoded until frame).sumOf { block.pitchf[it] / 100.0 }
        return blocks(layout, line, backUp).zipWithNext { a, b ->
            val d = phaseAt(a, emitted + layout.block) - phaseAt(b, emitted)
            abs(d - Math.rint(d))
        }
    }

    @Test fun neighbouringBlocksMeetAtTheSamePhaseInEveryTier() {
        for (layout in layouts) for ((name, line) in lines) {
            val worst = gaps(layout, line, backUp = true).max()
            assertTrue("${layout.name}，$name：接缝错开 $worst 周", worst < 1e-5)
        }
    }

    /** 旧版的问题确实存在，而且只在「开头多解了几帧」的组合里；这条也证明上一条测得出来。 */
    @Test fun ignoringTheDiscardedHeadPutsTheSeamsAQuarterTurnOff() {
        for (layout in layouts) for ((name, line) in lines) {
            val median = gaps(layout, line, backUp = false).sorted().let { it[it.size / 2] }
            val discards = t - layout.decodedFrames < layout.emitted
            if (discards) assertTrue("${layout.name}，$name：旧规则应当错开，实得 $median 周", median > 0.1)
            else assertTrue("${layout.name}，$name：本来就对得上，实得 $median 周", median < 1e-5)
        }
    }

    /** 听感：上一块的尾巴和这一块的开头是同一时刻的声音，波形要一致，淡化才不会叠出两个声音。 */
    @Test fun bothSidesOfASeamAreTheSameWaveform() {
        val advanced = layouts.first { it.name.startsWith("ADVANCED") }
        fun similarity(backUp: Boolean): Double {
            val decoded = t - advanced.decodedFrames
            val head = (advanced.emitted - decoded) * upp
            val voices = blocks(advanced, lines.getValue("说话 200±40 Hz"), backUp, count = 14).map { voice(it, decoded) }
            return voices.zipWithNext { a, b ->
                val from = head + advanced.block * upp
                NativeSola.correlation(a.copyOfRange(from, from + xf * upp), b.copyOfRange(head, head + xf * upp), xf * upp)
            }.sorted().let { it[it.size / 2] }
        }
        assertTrue("现在：${similarity(true)}", similarity(true) > 0.999)
        assertTrue("旧版：${similarity(false)}", similarity(false) < 0.5)
    }

    /** 与模型里的正弦激励同一个算法：从解码的第一帧起逐样本累进；取 12 个谐波。 */
    private fun voice(block: Block, decoded: Int): FloatArray {
        var phase = block.ph0.toDouble()
        return FloatArray((t - decoded) * upp) { i ->
            phase += block.pitchf[decoded + i / upp] / 48_000.0
            var v = 0.0
            for (h in 1..12) v += sin(2 * PI * h * phase) / h
            (0.2 * v).toFloat()
        }
    }

    /** 标准档与省电档没有多解的帧：喂给模型的相位和旧版逐位相同（清音帧也算在内）。 */
    @Test fun tiersThatPlayEverythingTheyDecodeAreBitIdentical() {
        for (tier in listOf(NativeEngineConfig.Tier.STANDARD, NativeEngineConfig.Tier.POWER_SAVE)) {
            val emitted = tier.emittedStart
            assertEquals(t - tier.len, emitted)
            val carry = PhaseCarry()
            val random = java.util.Random(133)
            var old = 0f
            repeat(200) {
                val pitchf = FloatArray(t) { if (random.nextInt(5) == 0) 0f else 50f + random.nextFloat() * 1000f }
                assertEquals(old.toRawBits(), carry.startPhase(pitchf, t - tier.len, emitted).toRawBits())
                var a = old.toDouble()
                for (j in 0 until tier.block) {
                    val r = pitchf[emitted + j] / 100.0 + 0.5
                    a += r - Math.floor(r) - 0.5
                }
                old = (a - Math.floor(a)).toFloat()
                carry.advance(pitchf, emitted, tier.block)
            }
            carry.reset()
            assertEquals("开始变声从 0 起", 0f, carry.startPhase(FloatArray(t), t - tier.len, emitted), 0f)
        }
    }

    @Test fun engineStartsTheOscillatorAtTheFirstDecodedFrame() {
        val engine = File("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt").readText().replace("\r\n", "\n")
        val task = engine.substringAfter("val generator = generatorAtFeature").substringBefore("val written = emit(")
        val order = listOf(
            "val emittedStart = config.tier.emittedStart",
            "ph0Now = phaseCarry.startPhase(pitchf, T - generator.frames, emittedStart)",
            "runNetG(generator, id, phone, pitch, pitchf, hop, stream)",
            "phaseCarry.advance(pitchf, emittedStart, config.tier.block)",
        ).map { task.indexOf(it) }
        assertTrue("取相位 → 合成 → 推进：$order", order.all { it >= 0 } && order == order.sorted())
        assertTrue("开始变声时清零", engine.substringAfter("smoothedGain.reset()").substringBefore("speechGate.reset()").contains("phaseCarry.reset()"))
    }
}
