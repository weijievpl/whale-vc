/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

/**
 * 声学专项（A 批起）的开发者 A/B 开关键（纯 JVM）。默认值即推荐值；开关只在开发者选项里出现。
 */
object AcousticTuning {
    /** A1：播放端拐点限幅（关 = 旧的全程 tanh 软削）。 */
    const val KEY_PLAYBACK_KNEE_LIMITER = "acoustic_playback_knee_limiter"
    /** A2：F0 后处理（八度纠错 / 清浊滞回 / 孤立跳变 / 中值 / 跨块连续）。 */
    const val KEY_F0_REFINE = "acoustic_f0_refine"
    /** A2：FCPE 严格清浊判定（关 = RVC 实时原值 0.006，气声易被判浊音）。 */
    const val KEY_FCPE_STRICT = "acoustic_fcpe_strict"

    /** A3：块间淡化按相关度自适应（关 = 纯等增益，旧行为）。 */
    const val KEY_ADAPTIVE_CROSSFADE = "acoustic_adaptive_crossfade"

    /** A4：rmsMix 输入包络与输出块时间对齐（关 = 旧取法，晚约 70ms）。 */
    const val KEY_RMS_ALIGN = "acoustic_rms_align"

    /** A5：按帧检索 / 保护（低能量帧降检索，清音且低能量的帧保护拉满）。 */
    const val KEY_FRAME_WEIGHTS = "acoustic_frame_weights"

    /** B1：机架拆成前级（高通 + 门）与后级（EQ / 压缩 / 混响，作用在变声后）。 */
    const val KEY_POST_RACK = "acoustic_post_rack"

    /** T-205：后级在播放线程上跑，一次 20 毫秒（关 = 旧位置：合成线程，一次一整段）。 */
    const val KEY_RACK_PLAYBACK = "acoustic_rack_playback"

    /** T-205：上次在播放线程上跟不上，自动记下的；下次开启变声用旧位置，拨一下上面的开关就清掉。 */
    const val KEY_RACK_OVERLOADED = "acoustic_rack_overloaded"

    /** C2：对数域音域软映射（角色模型锁舒适区）。 */
    const val KEY_RANGE_MAP = "acoustic_range_map"

    /** T-219：手机测出来的参考音高，把握大的直接采用（默认关：只给用户看，点了「使用」才算数）。 */
    const val KEY_REFERENCE_AUTO = "acoustic_reference_auto"

    /** C3：在音色自己的共振峰滑杆之外，再按移调自动补偿（默认关）。 */
    const val KEY_FORMANT_SHIFT = "acoustic_formant_shift"

    /** D1：按帧驱动 AdaptiveVocalTracker（默认关）。 */
    const val KEY_TRACKER = "acoustic_tracker"

    /** D2：语气与气声保留（句尾慢滑音不平滑、耳语 / 气声保护拉满、气泡音判清音）。 */
    const val KEY_PROSODY = "acoustic_prosody"

    /** D3：爆破音 / 清辅音瞬态保护。 */
    const val KEY_TRANSIENT = "acoustic_transient"

    /** T-107 A2：包络增益改为 dB 域平滑（压低 30 ms / 抬高 180 ms、每 10 ms ≤ 0.5 dB、−6…+3 dB；默认关）。 */
    const val KEY_ENVELOPE_SMOOTH = "acoustic_envelope_smooth"

    /** E05：输出重采样（40k / 32k → 48k）用 4 点三次插值（关 = 旧的 2 点线性插值），即时生效。 */
    const val KEY_CUBIC_RESAMPLE = "acoustic_cubic_resample"

    /** T-122：重采样 / 拼接 / 音量包络的逐样本计算整块交给 C++（关 = Kotlin 参考实现，对照耗时与听感），即时生效。 */
    const val KEY_NATIVE_HOTPATH = "acoustic_native_hotpath"

    /** T-134 ①：清辅音与呼吸的高频换成说话人自己的（实验，默认关），下一块生效。 */
    const val KEY_UVB = "acoustic_uvb"

    /** T-140 #13：停顿里只剩平稳底噪时不跑模型（关 = 只有安静到几乎没声音才停）。 */
    const val KEY_ROOM_GATE = "acoustic_room_gate"

    /** T-140 #6：音高突然差一个八度时听原声裁决（关 = 按邻帧多数票折）。 */
    const val KEY_OCTAVE_EAR = "acoustic_octave_ear"

    const val FCPE_THRESHOLD_STRICT = 0.02f
    const val FCPE_THRESHOLD_LEGACY = 0.006f

    /** 引擎侧开关：每次开启变声时读一次，运行中不变。 */
    data class EngineSwitches(
        val f0Refine: Boolean = true,
        /** FCPE 严格阈值 0.02（可选 A/B）；默认 0.006，与 RVC-Project / w-okada 一致，不把轻声 / 气声切碎。 */
        val fcpeStrict: Boolean = false,
        val adaptiveCrossfade: Boolean = true,
        val rmsAlign: Boolean = true,
        val frameWeights: Boolean = true,
        val postRack: Boolean = true,
        val rangeMap: Boolean = true,
        val formantShift: Boolean = false,
        val tracker: Boolean = false,
        val prosody: Boolean = true,
        val transientGuard: Boolean = true,
        /** T-107 A2：dB 域平滑包络增益（默认关；只在 A4 对齐开启时生效）。 */
        val envelopeSmooth: Boolean = false,
        /** T-140 #13：认出平稳底噪就不推理。 */
        val roomGate: Boolean = true,
        /** T-140 #6：八度跳变听原声裁决（F0 后处理开着才有用）。 */
        val octaveEar: Boolean = true,
    ) {
        val fcpeThreshold: Float get() = if (fcpeStrict) FCPE_THRESHOLD_STRICT else FCPE_THRESHOLD_LEGACY
    }

    /** 遥测报告头「声学处理」一行。 */
    fun engineSummary(
        switches: EngineSwitches,
        octaveFixes: Long,
        gapsFilled: Long,
        blipsRemoved: Long,
        spikesSmoothed: Long,
        spliceLabel: String = "",
        trackerLabel: String = "",
        prosodyLabel: String = "",
        /** E05：输出重采样插值核（报告生成时读取的当前值）。 */
        cubicResample: Boolean = true,
        /** 当前生效角色的 C2 映射配置（null = 未生效）。 */
        range: PitchRangeMapper.Config? = null,
        /** T-122：逐样本计算走 C++ 还是 Kotlin、为什么（报告生成时读取）。 */
        hotPath: String = "",
        /** T-133：当前音色共振峰滑杆的值（半音，报告生成时读取）。 */
        formantSt: Float = 0f,
        /** T-133：高音质档的 HuBERT 现在听多长、为什么；别的档位为空。 */
        longContext: String = "",
        /** T-134：辅音与呼吸换真声的开关与用量；从没用过为空。 */
        uvb: String = "",
        /** T-140 #6：起疑去听了几块、认定真跳了几处。 */
        octaveLabel: String = "",
        /** T-217：C3 对这个音色叠不叠。 */
        formantExact: Boolean = false,
        /** T-217：语调活力的强度与用量。 */
        vitality: String = "",
    ): String = buildString {
        append("A2 F0 后处理=").append(if (switches.f0Refine) "开" else "关（对照）")
        if (switches.f0Refine) {
            append("（八度纠错 ").append(octaveFixes)
            append(" · 清音补洞 ").append(gapsFilled)
            append(" · 碎浊音 ").append(blipsRemoved)
            append(" · 孤立跳变 ").append(spikesSmoothed).append('）')
        }
        append(" | FCPE 阈值=").append(String.format(java.util.Locale.US, "%.3f", switches.fcpeThreshold))
        if (spliceLabel.isNotBlank()) {
            append(" | A3 拼接=").append(spliceLabel)
            append(" · 淡化=").append(if (switches.adaptiveCrossfade) "相关度自适应" else "等增益（对照）")
        }
        append(" | A4 包络对齐=").append(if (switches.rmsAlign) "开" else "关（对照）")
        if (switches.envelopeSmooth) append(if (switches.rmsAlign) " · 平滑增益" else " · 平滑增益（未对齐不生效）")
        append(" | A5 按帧检索保护=").append(if (switches.frameWeights) "开" else "关（对照）")
        append(" | B1 后级机架=").append(if (switches.postRack) "开（EQ / 压缩 / 混响在变声后）" else "关（对照：全部在变声前）")
        append(" | C2 音域映射=").append(PitchRangeSession.summary(switches.rangeMap, range))
        append(" | C3 共振峰偏移=").append(formantLabel(formantSt, switches.formantShift && !formantExact))
        if (vitality.isNotBlank()) append(" | 语调活力=").append(vitality)
        append(" | D1 动态磨合=").append(if (switches.tracker) trackerLabel.ifBlank { "开" } else "关")
        append(" | D2 语气保留=").append(if (switches.prosody) prosodyLabel.ifBlank { "开" } else "关（对照）")
        if (switches.f0Refine) append(" | 八度听原声=").append(if (switches.octaveEar) octaveLabel.ifBlank { "开" } else "关（对照：邻帧多数票）")
        append(" | 底噪停算=").append(if (switches.roomGate) "开" else "关（对照）")
        append(" | E05 输出重采样=").append(if (cubicResample) "三次插值" else "线性插值（对照）")
        if (hotPath.isNotBlank()) append(" | 数值热路径=").append(hotPath)
        if (longContext.isNotBlank()) append(" | 高音质档=").append(longContext)
        if (uvb.isNotBlank()) append(" | 辅音用真声=").append(uvb)
    }

    /** 滑杆与自动补偿可以同时有，报告里分开写。 */
    private fun formantLabel(sliderSt: Float, auto: Boolean): String = listOfNotNull(
        if (sliderSt != 0f) String.format(java.util.Locale.US, "滑杆 %+.2f 半音", sliderSt) else null,
        if (auto) "自动补偿（移调 × 0.3，±3 半音内）" else null,
    ).joinToString(" + ").ifEmpty { "关" }
}
