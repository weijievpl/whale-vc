/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.AudioTimelineTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-198：进变声之前的降噪只会有一个在用，体检单写的就是真正在用的那一个。 */
class FrontDenoiserTest {
    @Test fun theLightOneStepsAsideWheneverTheAiOneDidTheWork() {
        for (light in listOf(true, false)) {
            assertEquals(FrontDenoiser.GTCRN, FrontDenoiser.of(aiDone = true, dpdf = false, light = light))
            assertEquals(FrontDenoiser.DPDFNET, FrontDenoiser.of(aiDone = true, dpdf = true, light = light))
        }
        assertEquals("AI 没开、歇着或处理失败，由轻度顶上", FrontDenoiser.RNNOISE, FrontDenoiser.of(aiDone = false, dpdf = false, light = true))
        assertEquals("深度实验那一块没出来，也由轻度顶上", FrontDenoiser.RNNOISE, FrontDenoiser.of(aiDone = false, dpdf = true, light = true))
        assertEquals(FrontDenoiser.OFF, FrontDenoiser.of(aiDone = false, dpdf = false, light = false))
    }

    /** 手机发热让 AI 歇着、凉下来再请回来：每一块都只有一个在用，换手只发生在说话的间隙。 */
    @Test fun heatSwapsOneForTheOtherAndNeverRunsBoth() {
        val rest = DenoiseRest()
        val talking = FloatArray(960) { if (it % 2 == 0) 0.3f else -0.3f }
        val pause = FloatArray(960)
        fun hear(block: FloatArray) = FrontDenoiser.of(aiDone = !rest.follow(block, block.size), dpdf = false, light = true)

        assertEquals(FrontDenoiser.GTCRN, hear(talking))
        rest.request(true)
        repeat(50) { assertEquals("字说到一半不换", FrontDenoiser.GTCRN, hear(talking)) }
        val handover = List(6) { hear(pause) }
        assertEquals(FrontDenoiser.RNNOISE, handover.last())
        assertEquals("只换一次手", 1, handover.zipWithNext().count { (a, b) -> a != b })
        repeat(50) { assertEquals(FrontDenoiser.RNNOISE, hear(talking)) }
        rest.request(false)
        repeat(6) { hear(pause) }
        assertEquals(FrontDenoiser.GTCRN, hear(talking))
    }

    @Test fun theReportNamesExactlyTheOneInUse() {
        val telemetry = AudioTimelineTelemetry(capacity = 4)
        telemetry.beginSession(AudioTimelineTelemetry.SessionMeta(tierName = "STANDARD", blockMs = 300), startNanoTime = 1_000_000L)
        var using: FrontDenoiser? = null
        telemetry.updateFrontDenoiser { using?.label.orEmpty() }
        fun line() = telemetry.formatMarkdownReport().lines().single { it.startsWith("- 前端 DSP:") }
        assertTrue(line(), line().contains("降噪=未上报"))
        for (each in FrontDenoiser.entries) {
            using = each
            val said = line()
            assertTrue(said, said.contains("降噪=${each.label}"))
            assertEquals(said, 1, Regex("降噪=").findAll(said).count())
            assertFalse(said, FrontDenoiser.entries.any { it != each && said.contains("降噪=${it.label}") })
        }
    }
}
