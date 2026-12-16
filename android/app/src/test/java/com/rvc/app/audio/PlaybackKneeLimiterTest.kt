/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 A1：播放端拐点限幅替换恒开 tanh（−3dBFS 以下逐位透明，峰值不超 −1dBFS，可 A/B）。 */
class PlaybackKneeLimiterTest {

    private val sr = 48_000

    private fun sine(amp: Float, hz: Int = 1_000, n: Int = sr / 2) = FloatArray(n) { (amp * sin(2 * PI * hz * it / sr)).toFloat() }

    /** 稳态段的总谐波失真（%），2..7 次谐波。 */
    private fun thdPercent(x: FloatArray, from: Int, hz: Int = 1_000): Double {
        fun h(k: Int): Double {
            var re = 0.0
            var im = 0.0
            for (n in from until x.size) {
                val w = 2 * PI * k * hz * n / sr
                re += x[n] * cos(w)
                im += x[n] * sin(w)
            }
            return hypot(re, im)
        }
        val h1 = h(1)
        return 100 * sqrt(listOf(2, 3, 4, 5, 7).sumOf { h(it) * h(it) }) / h1
    }

    private fun processInBlocks(limiter: PlaybackKneeLimiter, x: FloatArray, block: Int = 960) {
        var at = 0
        val buf = FloatArray(block)
        while (at < x.size) {
            val n = minOf(block, x.size - at)
            System.arraycopy(x, at, buf, 0, n)
            limiter.process(buf, n)
            System.arraycopy(buf, 0, x, at, n)
            at += n
        }
    }

    @Test
    fun belowMinusThreeDbfsTheOutputIsBitExact() {
        val x = sine(0.5f)
        val y = x.copyOf()
        processInBlocks(PlaybackKneeLimiter(sr), y)
        assertArrayEquals("−6dBFS 正弦逐位不变", x, y, 0f)
        val legacy = x.copyOf().also { for (i in it.indices) it[i] = (0.95 * tanh(it[i] / 0.95)).toFloat() }
        assertTrue("旧 tanh 在同一电平已有约 2% 失真", thdPercent(legacy, sr / 4) > 1.5)
    }

    @Test
    fun loudVowelsGetFarLessDistortionThanTheOldTanh() {
        val y = sine(1.0f)
        processInBlocks(PlaybackKneeLimiter(sr), y)
        val thd = thdPercent(y, sr / 4)
        val legacy = sine(1.0f).also { for (i in it.indices) it[i] = (0.95 * tanh(it[i] / 0.95)).toFloat() }
        val legacyThd = thdPercent(legacy, sr / 4)
        assertTrue("0dBFS 稳态增益恒定，失真 < 0.5%：$thd", thd < 0.5)
        assertTrue("旧 tanh 约 7%：$legacyThd", legacyThd > 6.0)
        val settledPeak = (sr / 4 until y.size).maxOf { abs(y[it]) }
        assertTrue("稳态不碰安全级：$settledPeak", settledPeak <= PlaybackKneeLimiter.SAFETY_KNEE + 1e-4f)
    }

    @Test
    fun peaksNeverExceedMinusOneDbfsEvenForTransientsAndGarbage() {
        val square = FloatArray(4_800) { if ((it / 24) % 2 == 0) 2f else -2f }
        processInBlocks(PlaybackKneeLimiter(sr), square)
        assertTrue(square.all { abs(it) <= PlaybackKneeLimiter.CEILING + 1e-6f })
        val garbage = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, -3f, 0.1f)
        PlaybackKneeLimiter(sr).process(garbage, garbage.size)
        assertEquals(0f, garbage[0], 0f)
        assertEquals(0f, garbage[1], 0f)
        assertTrue(abs(garbage[2]) <= PlaybackKneeLimiter.CEILING + 1e-6f)
        assertTrue("瞬态后的小样本只会被稍压、不会被放大：${garbage[3]}", garbage[3] > 0.09f && garbage[3] <= 0.1f)
    }

    @Test
    fun statsRecordLimitingAndResetIsAppliedByThePlaybackThread() {
        val limiter = PlaybackKneeLimiter(sr)
        limiter.enabled = true
        limiter.requestReset()
        limiter.process(FloatArray(8), 8)
        assertEquals(0L, PlaybackLimiterStats.limitedBlocks)
        val loud = sine(1.0f, n = 9_600)
        processInBlocks(limiter, loud)
        assertTrue(PlaybackLimiterStats.limitedBlocks > 0)
        assertTrue(PlaybackLimiterStats.maxReductionDb > 1f)
        assertTrue(PlaybackLimiterStats.summary().startsWith("开 | 压缩块 "))
        limiter.requestReset()
        limiter.process(FloatArray(8), 8)
        assertEquals("会话重置在块边界清零", 0L, PlaybackLimiterStats.limitedBlocks)
        limiter.enabled = false
        assertTrue(PlaybackLimiterStats.summary().startsWith("关（对照"))
        limiter.enabled = true
    }

    @Test
    fun busSwitchesBetweenLimiterAndLegacyAndTheHotLoopDoesNotAllocate() {
        val bus = File("src/main/java/com/rvc/app/AudioMixBus.kt").readText().replace("\r\n", "\n")
        assertTrue(bus.contains("if (playbackLimiter.enabled) playbackLimiter.process(buffer, length) else BgmSoftLimiter.limitInPlace(buffer, length)"))
        assertTrue("会话重置随总线请求下发", bus.substringAfter("fun requestSessionReset()").substringBefore("\n    }").contains("playbackLimiter.requestReset()"))
        val src = File("src/main/java/com/rvc/app/audio/PlaybackKneeLimiter.kt").readText().replace("\r\n", "\n")
        val process = src.substringAfter("fun process(buffer: FloatArray, length: Int) {").substringBefore("\n    companion object")
        for (alloc in listOf("FloatArray(", "listOf(", "arrayOf(", "String.format", "\"")) {
            assertFalse("播放线程热循环不得分配：$alloc", process.contains(alloc))
        }
        val vm = File("src/main/java/com/rvc/app/RvcViewModel.kt").readText()
        assertTrue(vm.contains("restoreAcousticTuning()"))
        val settings = File("src/main/java/com/rvc/app/GlassSettingsScreen.kt").readText().replace("\r\n", "\n")
        assertTrue("开关只在开发者选项", settings.substringAfter("if (developerUnlocked)").contains("AcousticTuningSwitches()"))
        assertTrue(settings.contains("prefs.edit().putBoolean(com.rvc.app.audio.AcousticTuning.KEY_PLAYBACK_KNEE_LIMITER, on)"))
        val telemetry = File("src/main/java/com/rvc/app/nativeengine/AudioTimelineTelemetry.kt").readText()
        assertTrue("报告头打印限幅状态", telemetry.contains("com.rvc.app.audio.PlaybackLimiterStats.summary()"))
    }
}
