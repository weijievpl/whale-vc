/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.GtcrnDenoiser
import kotlin.math.min
import kotlin.math.roundToInt

/** 降噪档位（T-130）。存的是用户的选择；AI 档没有模型或跑不动时，真正在跑的是轻度。 */
enum class DenoiseLevel(val pref: String, val label: String) {
    OFF("off", "关闭"),
    LIGHT("light", "轻度"),
    AI("ai", "AI");

    companion object {
        const val KEY = "denoise_level"

        /** 没选过时用 AI 档。[lightWasOn] 是旧版那个只有开和关的降噪开关：关掉过的人保持关闭。 */
        fun saved(value: String?, lightWasOn: Boolean): DenoiseLevel =
            entries.firstOrNull { it.pref == value } ?: if (lightWasOn) AI else OFF

        /** 转文件时想用 [asked]，最后用的是 [used]：没用上就说一声，用上了是 null。 */
        fun missed(asked: DenoiseLevel, used: DenoiseLevel): String? = if (asked == used) null else {
            (if (asked == AI) "AI 降噪没用上，" else "轻度降噪没用上，") + if (used == OFF) "这次没有降噪" else "这次用的是${used.label}"
        }
    }
}

enum class DenoiseModel { UNKNOWN, MISSING, READY }

/** 界面要看的全部：选了哪一档、AI 模型在不在、下到哪了（null = 没在下）、尾音收口、人声检测和环境音各是什么样、AI 是不是因为手机热先歇着。 */
data class DenoiseState(
    val level: DenoiseLevel,
    val tailGate: Boolean = true,
    val model: DenoiseModel = DenoiseModel.UNKNOWN,
    val percent: Int? = null,
    val resting: Boolean = false,
    val speechOnly: Boolean = false,
    val ambient: Float = 0f,
) {
    val offersDownload: Boolean get() = level == DenoiseLevel.AI && model == DenoiseModel.MISSING

    /** 档位下面那一行，说清此刻真正在跑的是什么。 */
    fun note(gaveUp: Boolean): String = when (level) {
        DenoiseLevel.OFF -> "不处理，房间里的杂音会一起进变声"
        DenoiseLevel.LIGHT -> "内置，压住平稳的底噪"
        DenoiseLevel.AI -> when {
            percent != null -> "正在下载模型 $percent%，先用轻度"
            model == DenoiseModel.MISSING -> "模型还没下载（523 KB），先用轻度"
            gaveUp -> "没跑起来，已换回轻度；再点一下 AI 重试"
            resting -> "手机有点热，先用轻度；凉下来自动换回 AI"
            else -> "键盘、风扇声也能压住，比轻度多 $AI_EXTRA_MS 毫秒延迟"
        }
    }

    /** 转文件时那个开关下面的一行：打开以后这一遍会怎么降噪。 */
    fun fileNote(follow: Boolean): String = when {
        !follow -> "不降噪，文件里的杂音会一起变声"
        level == DenoiseLevel.OFF -> "实时变声的降噪关着，这里也不降噪"
        level == DenoiseLevel.LIGHT -> "先用轻度降噪去掉杂音，再变声"
        model == DenoiseModel.MISSING -> "AI 降噪的模型还没下载，先用轻度"
        else -> "先用 AI 降噪去掉杂音，再变声"
    }

    /** 环境音就是被降噪去掉的那部分，关掉降噪就没有可留的。 */
    val keepsAmbient: Boolean get() = level != DenoiseLevel.OFF

    val ambientText: String get() = if (ambient > 0f) "${(ambient * 100f).roundToInt()}%" else "关"

    /** 「更多」收着的时候也看得见里面开了什么；没在起作用的不算。 */
    fun folded(): String {
        val on = listOfNotNull(
            "尾音收口".takeIf { tailGate },
            "人声检测".takeIf { speechOnly },
            "环境音 $ambientText".takeIf { ambient > 0f && keepsAmbient },
        )
        return if (on.isEmpty()) "尾音收口、人声检测、环境音，都关着" else "开着：${on.joinToString("、")}"
    }

    companion object {
        val AI_EXTRA_MS = ((GtcrnDenoiser.LATENCY_SAMPLES - RNNoiseDenoiser.LATENCY_SAMPLES) / 48f).roundToInt()
    }
}

/**
 * 一道工序长期花掉这段声音 [limit] 以上的时间，就该让路。按约 [seconds] 秒的滑动平均看，偶尔慢一次不算。
 * AI 降噪就跑在采集线程上，占到一半录音就会丢；高音质档的 HuBERT 也用它。
 * 只由做这道工序的线程写，零分配；诊断报告从别的线程读 [share]。
 */
internal class LoadFuse(private val limit: Float = 0.5f, seconds: Int = 1) {
    private val span = SAMPLE_RATE * seconds

    /** 处理一段声音花掉的时间占这段声音的几成。 */
    @Volatile var share = 0f
        private set
    private var seen = 0

    fun reset() {
        share = 0f
        seen = 0
    }

    /** 返回 true = 长期跟不上，该让路了。 */
    fun onBlock(costNs: Long, samples: Int): Boolean {
        if (samples <= 0) return false
        val now = costNs * SAMPLE_RATE / (samples * 1e9f)
        share += (now - share) * min(1f, samples.toFloat() / span)
        seen = min(span, seen + samples)
        return seen == span && share > limit
    }

    private companion object {
        const val SAMPLE_RATE = 48_000
    }
}
