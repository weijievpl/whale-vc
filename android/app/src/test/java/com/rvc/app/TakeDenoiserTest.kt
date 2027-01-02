/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.HotPathSignals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** T-135：录音过降噪以后，长度不变、对在同一时刻，尾巴一个样本也不丢。 */
class TakeDenoiserTest {
    @Test fun theResultLinesUpWithTheTakeToTheLastSample() {
        for (size in listOf(1, 959, 960, 4_000)) for ((latency, frame) in listOf(960 to 480, 1_581 to 1, 960 to 700)) {
            val take = HotPathSignals.noise(size, 3)
            val net = FakeDenoiser(latency, frame, 0.5f)
            val clean = TakeDenoiser.clean(DenoiseLevel.LIGHT, take) { net }
            assertArrayEquals("长 $size 晚 $latency 每帧 $frame", FloatArray(size) { take[it] * 0.5f }, clean, 0f)
            assertEquals("用完就关", 1, net.closed)
        }
    }

    @Test fun aBrokenDenoiserLeavesTheTakeAlone() {
        val take = HotPathSignals.noise(4_000, 5)
        assertSame("报错", take, TakeDenoiser.clean(DenoiseLevel.LIGHT, take) { FakeDenoiser(960, breaksAt = 3) })
        assertSame("一直不出声也要停得下来", take, TakeDenoiser.clean(DenoiseLevel.LIGHT, take) { FakeDenoiser(960, breaksAt = 1, how = { 0 }) })
        assertSame("降噪关着就原样用", take, TakeDenoiser.clean(DenoiseLevel.OFF, null, take))
        // 单测里没有降噪库：没有 AI 模型就用轻度，轻度也起不来时退回原声，不报错。
        for (level in listOf(DenoiseLevel.LIGHT, DenoiseLevel.AI)) assertSame(take, TakeDenoiser.clean(level, null, take))
    }
}
