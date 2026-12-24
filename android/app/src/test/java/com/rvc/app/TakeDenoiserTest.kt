/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.HotPathSignals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** T-135：录音过降噪以后，长度不变、对在同一时刻，尾巴一个样本也不丢。 */
class TakeDenoiserTest {
    /** 只会推迟、不改声音的假降噪器；攒够 [frame] 个样本才出声。 */
    private class Late(latency: Int, private val frame: Int) {
        private val waiting = ArrayDeque<Float>(List(latency) { 0f })
        private var held = 0

        fun step(input: FloatArray, output: FloatArray): Int {
            for (v in input) waiting.addLast(v)
            held += input.size
            val out = held / frame * frame
            held -= out
            for (i in 0 until out) output[i] = waiting.removeFirst()
            return out
        }
    }

    @Test fun theResultLinesUpWithTheTakeToTheLastSample() {
        for (size in listOf(1, 959, 960, 4_000)) for ((latency, frame) in listOf(960 to 480, 1_581 to 1, 960 to 700)) {
            val take = HotPathSignals.noise(size, 3)
            val late = Late(latency, frame)
            assertArrayEquals("长 $size 晚 $latency 每帧 $frame", take, TakeDenoiser.inStep(take, latency, late::step), 0f)
        }
    }

    @Test fun aBrokenDenoiserLeavesTheTakeAlone() {
        val take = HotPathSignals.noise(4_000, 5)
        assertNull("报错", TakeDenoiser.inStep(take, 960) { _, _ -> -1 })
        assertNull("一直不出声也要停得下来", TakeDenoiser.inStep(take, 960) { _, _ -> 0 })
        assertSame("降噪关着就原样用", take, TakeDenoiser.clean(DenoiseLevel.OFF, null, take))
        // 单测里没有降噪库：没有 AI 模型就用轻度，轻度也起不来时退回原声，不报错。
        for (level in listOf(DenoiseLevel.LIGHT, DenoiseLevel.AI)) assertSame(take, TakeDenoiser.clean(level, null, take))
    }
}
