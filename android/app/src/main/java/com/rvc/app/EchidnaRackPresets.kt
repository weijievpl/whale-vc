/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlin.math.pow

/**
 * WhaleVC 自研 DSP 机架预设；总线性增益估算上限为 2 倍。
 *
 * 【声学 B3】「音色搭子」场景预设 v2：机架拆成前后两级后（B1），EQ / 去齿音 / 压缩 / 混响作用在**变声后**的声音上，
 * 预设才真正能塑造输出音色。每个场景预设包含：
 * - 机架参数（点选即套用，与以前一样）；
 * - 推荐的检索 / 保护 / 包络与移调方向（[VoiceHint]）：用户在「场景预设」卡点选该预设时一并写入当前音色，绝不静默覆盖；
 *   具体移调半音数按个人声纹计算（见 [RackGuidePolicy]）。
 * 文案诚实：副标题只写机架真正做了什么，用听得到的效果说，不写频率和术语；「老人 / 童声」写明年龄感主要靠音色本身。
 */
object EchidnaRackPresets {
    enum class Id { BYPASS, M2F, F2M, CLEAN, ANCHOR, ELDER, CHILD, GAME_NOISE, NIGHT, CLEAR }

    /** 推荐的音色参数：pitchMin..pitchMax 是移调方向与常见范围（半音），实际值由校准计算。 */
    data class VoiceHint(
        val pitchMin: Int,
        val pitchMax: Int,
        val indexRate: Float,
        val protect: Float,
        val rmsMix: Float,
    ) {
        fun pitchText(): String = when {
            pitchMin == 0 && pitchMax == 0 -> "不移调"
            else -> "移调 ${signed(pitchMin)}~${signed(pitchMax)} 半音"
        }

        fun summary(): String =
            "建议：${pitchText()} · 检索 ${fmt(indexRate)} · 保护 ${fmt(protect)} · 包络 ${fmt(rmsMix)}"

        private fun signed(v: Int) = if (v > 0) "+$v" else "$v"
        private fun fmt(v: Float) = String.format(java.util.Locale.US, "%.2f", v)
    }

    /**
     * @param subtitle 一句人话副说明（UI 在预设行下方展示；为空表示不展示）。
     * @param voice 场景预设的推荐音色参数；纯机架预设为 null。
     */
    data class Preset(
        val id: Id,
        val title: String,
        val params: EchidnaRack.Params,
        val maxLinearGain: Float,
        val subtitle: String = "",
        val voice: VoiceHint? = null,
    )

    val all: List<Preset> = listOf(
        Preset(Id.BYPASS, "不加效果", EchidnaRack.Params(highpassOn = false), 1.00f, "关掉机架，只听音色本身"),
        Preset(
            Id.M2F, "男变女 · 通透",
            EchidnaRack.Params(
                highpassOn = true, highpassHz = 110f,
                eqOn = true, eqGains = listOf(-2f, -2f, 0f, 1.5f, 1f),
                compOn = true, compThresholdDb = -24f, compRatio = 2f, compMakeupDb = 1f,
                deesserOn = true, deesserThresholdDb = -30f,
            ),
            2.00f,
            "变声后去闷、提亮，收住刺耳的齿音",
            // 跨性别甜点：98Hz 男低音到 210Hz 女声要 +13，范围放到 +16；检索 / 保护 / 包络取甜点。
            VoiceHint(8, 16, 0.50f, 0.40f, 0.30f),
        ),
        Preset(
            Id.F2M, "女变男 · 增厚",
            EchidnaRack.Params(
                highpassOn = true, highpassHz = 70f,
                eqOn = true, eqGains = listOf(2.5f, 1f, 0f, -1f, -1.5f),
                compOn = true, compThresholdDb = -24f, compRatio = 2.5f, compMakeupDb = 1f,
            ),
            2.00f,
            "变声后加厚低音，收掉尖亮",
            VoiceHint(-16, -8, 0.50f, 0.40f, 0.30f),
        ),
        Preset(
            Id.CLEAN, "降电音 · 干净底声",
            EchidnaRack.Params(
                highpassOn = true, highpassHz = 90f,
                gateOn = true, gateThresholdDb = -50f, gateReleaseMs = 200f,
                eqOn = true, eqGains = listOf(0f, 0f, 0f, -1f, -2f),
                compOn = true, compThresholdDb = -26f, compRatio = 2f, compMakeupDb = 1f,
                deesserOn = true, deesserThresholdDb = -32f,
            ),
            2.00f,
            "变声前压住底噪，变声后收掉电流嘶声",
            VoiceHint(0, 0, 0.15f, 0.20f, 1.00f),
        ),
        Preset(
            Id.ANCHOR, "播音旁白",
            EchidnaRack.Params(
                eqOn = true, eqGains = listOf(2f, 1f, -1f, 1f, 0.5f),
                compOn = true, compThresholdDb = -22f, compRatio = 3f, compMakeupDb = 1.5f,
                reverbOn = true, reverbWetPercent = 8f,
            ),
            2.00f,
            "变声后更饱满，带一点点混响",
            VoiceHint(0, 0, 0.30f, 0.33f, 1.00f),
        ),
        Preset(
            Id.ELDER, "老人 · 沧桑",
            EchidnaRack.Params(
                highpassOn = true, highpassHz = 70f,
                eqOn = true, eqGains = listOf(1f, 2f, 0f, -1f, -2f),
                compOn = true, compThresholdDb = -24f, compRatio = 3f, compMakeupDb = 1f,
            ),
            2.00f,
            "变声后更厚更暗；年龄感主要靠音色本身",
            VoiceHint(-6, -3, 0.35f, 0.30f, 1.00f),
        ),
        Preset(
            Id.CHILD, "童声 · 稚嫩",
            EchidnaRack.Params(
                highpassOn = true, highpassHz = 150f,
                eqOn = true, eqGains = listOf(-3f, -2f, 0f, 1f, 1.5f),
                compOn = true, compThresholdDb = -24f, compRatio = 2f, compMakeupDb = 1f,
                deesserOn = true, deesserThresholdDb = -30f,
            ),
            2.00f,
            "变声后更轻更清；年龄感主要靠音色本身",
            VoiceHint(5, 10, 0.30f, 0.33f, 1.00f),
        ),
        Preset(
            Id.GAME_NOISE, "嘈杂环境",
            EchidnaRack.Params(gateOn = true, gateThresholdDb = -50f, gateReleaseMs = 220f, eqOn = true, eqGains = listOf(-3f, 0f, 1f, 1f, 0f), compOn = true, compThresholdDb = -28f, compRatio = 2.0f, compMakeupDb = 1f),
            1.58f,
            "不说话时压住键盘声和环境声",
        ),
        Preset(
            Id.NIGHT, "深夜轻声",
            EchidnaRack.Params(gateOn = true, gateThresholdDb = -55f, gateReleaseMs = 300f, compOn = true, compThresholdDb = -34f, compRatio = 2.5f, compMakeupDb = 2f),
            2.00f,
            "小声说话也听得清",
        ),
        // T-198：都是小幅度。400 Hz 那一段又宽又缓，250–400 Hz 一起低 1.4–2.5 dB；3 kHz 以上高 2 dB 上下，
        // 8 kHz 处最多，到 16 kHz 已经收回来。高通停在 60 Hz，只滤麦克风那一头，变声后的低音不动。压缩很轻，去齿音门限比别的预设高一点，只收真正冒尖的齿音。
        Preset(
            Id.CLEAR, "自然清亮（去闷）",
            EchidnaRack.Params(
                highpassOn = true, highpassHz = EchidnaRack.PRE_HIGHPASS_MAX_HZ,
                eqOn = true, eqGains = listOf(0f, -2.5f, 0f, 1.5f, 2.5f),
                compOn = true, compThresholdDb = -22f, compRatio = 1.8f, compMakeupDb = 1f,
                deesserOn = true, deesserThresholdDb = -28f,
            ),
            1.80f,
            "收掉一点闷，咬字清楚些，音量更稳",
        ),
    )

    /** 场景预设（带推荐音色参数）：点选时连同移调一起套用。 */
    val scenes: List<Preset> get() = all.filter { it.voice != null }

    fun validate(preset: Preset): Boolean {
        val q = preset.params
        val positiveEqDb = if (q.eqOn) q.eqGains.sumOf { it.coerceAtLeast(0f).toDouble() }.toFloat() else 0f
        val maxEq = positiveEqDb.coerceAtLeast(0f)
        val maxEqLinear = 10f.pow(maxEq / 20f)
        val compressorLinear = if (q.compOn) 10f.pow((q.compMakeupDb.coerceAtLeast(0f)) / 20f) else 1f
        val estimated = maxEqLinear * compressorLinear
        val voiceOk = preset.voice?.let { v ->
            v.pitchMin <= v.pitchMax && v.pitchMin in -24..24 && v.pitchMax in -24..24 &&
                v.indexRate in 0f..1f && v.protect in 0f..0.45f && v.rmsMix in 0f..1f
        } ?: true
        return q.eqGains.size == 5 && q.eqGains.all { it.isFinite() && it in -12f..12f } &&
            q.compMakeupDb.isFinite() && estimated <= minOf(2f, preset.maxLinearGain) && preset.maxLinearGain <= 2f &&
            q.gateThresholdDb.isFinite() && q.compRatio.isFinite() && q.compRatio >= 1f && voiceOk
    }

    fun safeParams(preset: Preset): EchidnaRack.Params = if (validate(preset)) preset.params else EchidnaRack.Params()

    /**
     * 实时参数是否等于某个预设。
     *
     * 只比用户在界面上能改的字段：`gateReleaseMs` 没有界面滑块，只随预设写入，不参与比对。
     * 审查 C11：去齿音开着时，它的门限也是用户可调的参数，改了就应显示「自定义」。
     */
    fun matches(preset: Preset, live: EchidnaRack.Params): Boolean {
        val p = preset.params
        // 高通按两头真正用的比：分开记过的和没分开的是同一个意思。
        val mine = live.split()
        val theirs = p.split()
        return live.gateOn == p.gateOn &&
            live.gateThresholdDb == p.gateThresholdDb &&
            live.eqOn == p.eqOn &&
            live.eqGains == p.eqGains &&
            live.compOn == p.compOn &&
            live.compThresholdDb == p.compThresholdDb &&
            live.compRatio == p.compRatio &&
            live.compMakeupDb == p.compMakeupDb &&
            mine.captureHighpassHz == theirs.captureHighpassHz &&
            mine.highpassOn == theirs.highpassOn &&
            (!theirs.highpassOn || mine.highpassHz == theirs.highpassHz) &&
            live.deesserOn == p.deesserOn &&
            (!p.deesserOn || live.deesserThresholdDb == p.deesserThresholdDb) &&
            live.reverbOn == p.reverbOn &&
            live.eqHz == p.eqHz && live.eqQ == p.eqQ &&
            live.deesserHz == p.deesserHz && live.deesserMaxCutDb == p.deesserMaxCutDb &&
            live.compAttackMs == p.compAttackMs && live.compReleaseMs == p.compReleaseMs && live.pro == p.pro
    }

    /** 当前实时参数命中的内置预设；自定义参数返回 null（UI 据此熄灭全部选中态）。 */
    fun activeId(live: EchidnaRack.Params): Id? = all.firstOrNull { matches(it, live) }?.id
}
