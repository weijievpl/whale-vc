/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import java.util.Locale
import kotlin.math.log10

/**
 * 录音机式声纹标定的纯 JVM 部件（可单测）：计时文字、波形电平环、电平 → 柱高、时间刻度与机架卡片摘要。
 * 绘制全部在 Canvas 的绘制阶段读这些数据，录音中不触发 Compose 重组。
 */
object RecorderClock {
    /**
     * 计时 mm:ss.cc（百分之一秒）用到的十二个字形。界面把它们各排一次版存着，每帧只挑来摆：
     * 录音时每一帧读数都在变，逐帧拼字符串再重新排版，垃圾回收的压力都落在绘制里。
     */
    const val GLYPHS = "0123456789:."
    const val SLOTS = 8

    /** 读数从左数第 [slot] 位（0 起）是 [GLYPHS] 里的第几个。 */
    fun glyphAt(ms: Long, slot: Int): Int {
        val t = ms.coerceAtLeast(0L)
        val minutes = (t / 60_000L).coerceAtMost(99L).toInt()
        val seconds = ((t / 1_000L) % 60L).toInt()
        val hundredths = ((t / 10L) % 100L).toInt()
        return when (slot) {
            0 -> minutes / 10
            1 -> minutes % 10
            2 -> 10
            3 -> seconds / 10
            4 -> seconds % 10
            5 -> 11
            6 -> hundredths / 10
            else -> hundredths % 10
        }
    }

    /** 波形底部的整秒刻度：00:00、00:01 …… */
    fun tickLabel(second: Int): String = String.format(Locale.US, "%02d:%02d", second.coerceAtLeast(0) / 60, second.coerceAtLeast(0) % 60)

    /** 播放头左侧 [visibleMs] 内第一个整秒刻度（含 0）；从它起每秒一格画到 elapsed。 */
    fun firstTickSecond(elapsedMs: Long, visibleMs: Long): Int {
        val start = (elapsedMs - visibleMs).coerceAtLeast(0L)
        return ((start + 999L) / 1_000L).toInt()
    }
}

/**
 * 波形电平环。单写者（录音线程每 [VoiceCalibrationLevel.CHUNK_MS] 写一格），读者是界面绘制；零分配。
 * 先写数据再写 @Volatile 的 [count]，读者先读 [count] 再读数据，保证读到的格子已写完。
 */
class WaveformRing(val capacity: Int = 512) {
    private val levels = FloatArray(capacity)

    @Volatile var lastPushNanos: Long = 0L
        private set

    @Volatile var count: Int = 0
        private set

    fun push(level: Float, nowNanos: Long) {
        levels[count % capacity] = if (level.isFinite()) level.coerceIn(0f, 1f) else 0f
        lastPushNanos = nowNanos
        count += 1
    }

    /** 从最新往回第 [back] 格（0 = 最新）；还没有那么多格时返回 0。 */
    fun fromNewest(back: Int): Float {
        val c = count
        if (back < 0 || back >= minOf(c, capacity)) return 0f
        return levels[(c - 1 - back) % capacity]
    }

    /** 从头数第 [index] 格（0 起）；还没写到、或已经被盖掉时返回 0。 */
    fun at(index: Int): Float {
        val c = count
        return if (index < 0 || index >= c || index < c - capacity) 0f else levels[index % capacity]
    }

    /** 只在不录音时调用（新一轮开始前）。 */
    fun clear() {
        count = 0
        lastPushNanos = 0L
    }
}

object VoiceCalibrationLevel {
    /** 一格波形 = 40ms（48kHz 下 1920 样本），每秒 25 格。 */
    const val CHUNK_MS = 40
    const val CHUNK_SAMPLES = 1_920
    const val FLOOR_DB = -60f
    const val MIN_BAR = 0.06f

    /** RMS（0..1）→ 柱高比例：−60dB 以下画最短的一格，0dB 顶满；按 dB 线性，轻声也看得见起伏。 */
    fun barFraction(rms: Float): Float {
        if (!(rms > 0f) || !rms.isFinite()) return MIN_BAR
        val db = 20f * log10(rms)
        return ((db - FLOOR_DB) / -FLOOR_DB).coerceIn(MIN_BAR, 1f)
    }
}

/** 机架卡片上的声纹摘要与目标音高快捷档。 */
object VoiceprintCard {
    /** 目标音高快捷档：一行四格等分，名字一行、赫兹一行，四个都完整显示，绝不裁半个字。 */
    val TARGETS: List<Pair<String, Int>> = listOf("萝莉" to 245, "女声" to 210, "少年" to 160, "磁性男" to 115)

    /** 一行：音高中位 + 完整区间；没建立时给一句行动提示。 */
    fun rangeLine(profile: VoiceProfile?): String = if (profile == null) {
        "还没建立 · 对着麦克风念 5 秒即可"
    } else {
        String.format(Locale.US, "%.0f Hz · 区间 %.0f–%.0f Hz · %s", profile.f0P50, profile.f0P10, profile.f0P90, profile.mode.label)
    }

    fun primaryLabel(profile: VoiceProfile?): String = if (profile == null) "开始录制" else "重新标定"
}
