/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow

/**
 * AI 动态贴合（防破音与清浊音自适应）纯算法模块。
 *
 * 本文件是 v1.0.0 打基础阶段的独立算法单元：纯 Kotlin、零 Android 依赖
 * （不 import 任何 android.*），可纯 JVM 单元测试；**暂不接入现有引擎**，
 * 不改变任何现有调用路径。接入方式（每帧把 [Output] 写回引擎参数）留待
 * 技术大脑终审后另行立项。
 *
 * ## 三项自适应（均为逐帧纯数值计算）
 *
 * 1. **音域柔限位（Anti-Scream Soft-Knee）**：以 20–30 秒滑动窗口内
 *    有声帧 F0 的中位数慢速跟随说话人音域，推导「目标角色舒适基频区上限」
 *    （舒适上限 = max(角色中心 + 固定余量, 移调后用户中位数 + 动态余量)）。
 *    正常说话时移调后 F0 不超过上限，修正量恒为 0，语调起伏 100% 保留；
 *    仅当突发喊叫 / 大笑使移调后 F0 冲出上限时，才在半音域用软拐点
 *    （soft-knee）平滑压缩超出部分，输出动态 pitchShift 修正（恒 ≤ 0），
 *    避免目标角色音域被冲破导致的破音 / 尖叫感。修正量带攻击 / 释放
 *    时间常数平滑，不产生逐帧跳变。
 * 2. **清浊音动态 indexRate / protect**：由 F0 置信度与 VAD 概率合成
 *    「浊音度」并平滑。饱满元音（浊音度 ≈ 1）吃满用户设定的 indexRate；
 *    清辅音 / 气声 / 笑声（浊音度 → 0）时 indexRate 柔降至基值的
 *    [Config.unvoicedIndexFactor] 倍，protect 向 0 方向降低（保护增强）。
 *
 *    **protect 方向说明（与任务书字面表述的差异，须终审裁决）**：任务书
 *    写「清辅音平滑抬高 protect」，但现有引擎源码的 protect 语义是
 *    数值越小保护越强——`NativeRvcEngine.kt` 中 NativeProtect 的混合为
 *    `w = (f0 > 0) ? 1 : protect; feat = 检索特征·w + 原特征·(1-w)`，
 *    protect = 0 时清音帧完全使用原特征（保护最强），protect = 0.5
 *    等于关闭保护（RVC 原版约定，见 NativeEngineConfig 的
 *    `protect in 0f..0.5f` 校验）。若按字面把 protect 抬向 0.5，清音帧
 *    反而会吃进更多检索特征，与「防咬字抹糊 / 防气声被唱成音高」的目标
 *    相反。故本模块按引擎真实语义实现：清音时 protect 数值降低 =
 *    保护强度抬高。此方向请技术大脑终审确认。
 * 3. **动态 rmsMixRate 距离贴合**：以输入 RMS 相对参考电平的 dB 偏差
 *    衡量麦克风距离变化。偏差在死区内时保持用户基值（保留自然动态）；
 *    大声近麦（偏差为正且超死区）或轻声远麦（偏差为负且超死区）时
 *    平滑抬高 rmsMixRate，使输出响度逐步脱离输入包络的直接牵引：
 *    近麦防炸麦、远麦防发闷 / 声小。静音帧保持上一值，不追逐噪声底。
 *
 *    rmsMixRate 语义假设：0 = 输出响度完全跟随输入包络，1 = 保持模型
 *    自身响度（RVC 上游 rms_mix_rate 约定）。现有原生引擎尚无 rmsMix
 *    参数（仅旧离线路径有 rmsMix 入参、默认 0.25），此约定在接入时
 *    须与届时引擎实现再次核对，属未验证边界。
 *
 * ## 延迟口径
 *
 * 「+0 ms 延迟」是**算法结构结论**，不是真机实测：本模块无前视
 * （只用当前帧与历史帧）、无额外模型、逐帧 O(log n + 窗口移位) 纯数值
 * 运算，不引入任何帧级缓冲。真机 CPU 占用与听感效果未经实测。
 *
 * ## 参数范围（与现有引擎一致，2026-12-11 核查 main 1cfe0360）
 *
 * - indexRate ∈ [0, 1]（NativeEngineConfig init 校验；实时默认 0.3）。
 * - protect ∈ [0, 0.5]，0.5 = 关闭（NativeEngineConfig init 校验；
 *   NativeProtect 内部亦 coerceIn(0f, 0.5f)）。
 * - rmsMixRate ∈ [0, 1]（旧离线路径默认 0.25；原生引擎暂无此参数，
 *   范围按 RVC 约定与仓库审计文档的 0…1 口径钳制）。
 * - pitchShift 为半音数 Float（NativeEngineConfig 无范围校验；
 *   校准计划钳制在 ±12 半音）。本模块输出钳制在 ±24 半音内。
 * - 角色参考基频 refF0Hz ∈ [70, 500] Hz（UniversalVoiceCatalog 的
 *   MIN/MAX_REF_F0_HZ）；有效 F0 帧口径 50–1000 Hz
 *   （RoleReferenceProfiler / VoiceAutoCalibrator 的过滤范围）。
 *
 * ## 安全与透传
 *
 * - 总开关 [Config.enabled] 关闭时 100% 透传原参数：有限值原样返回
 *   （含超出上述范围的有限值，不做钳制），仅非有限值（NaN/Inf）以
 *   安全默认值替代——这是「透传」与「输出严格有限」两条要求之间唯一
 *   的例外，原因是非有限值透传会直接污染引擎。
 * - 开关开启时所有输出严格有限（无 NaN/Inf）并钳制在安全上下界内；
 *   任意非法输入（NaN/Inf/负数/超界）都不会使输出非有限或抛异常。
 * - 本类非线程安全：须在单一音频线程上逐帧调用；换角色 / 重启会话时
 *   调用 [reset]。
 *
 * ## 帧率参数化
 *
 * 滑动中位数窗口以秒定义（[Config.medianWindowSeconds]，钳制 20–30 秒），
 * 内部按 [Config.frameRateHz] 换算为帧数，不写死帧长假设。默认
 * frameRateHz = 100 对应 10 ms F0 帧移（与现有 RMVPE/FCPE 前端及
 * VoiceAutoCalibrator 的 10 ms hop 口径一致）；若接入时调用节奏不同
 * （如按 250–500 ms 音频块调用），必须传入真实调用频率，否则窗口
 * 时长与全部时间常数都会按比例失真。
 */
class AdaptiveVocalTracker(private val config: Config = Config()) {

    /**
     * 模块配置。所有数值在构造时净化：非有限值回退默认值，超界值钳制
     * 到注释标注的安全范围，因此任意入参都不会产生非法内部状态。
     */
    data class Config(
        /** 总开关。false 时 100% 透传原参数（见类 KDoc 的透传例外说明）。 */
        val enabled: Boolean = true,
        /**
         * 调用频率（帧/秒）。默认 100 = 10 ms F0 帧移；按块调用时须传
         * 真实块频率。钳制 [1, 1000]。
         */
        val frameRateHz: Float = 100f,
        /** 滑动中位数窗口时长（秒），钳制 [20, 30]。 */
        val medianWindowSeconds: Float = 25f,
        /**
         * 目标角色舒适基频中心（Hz），通常取角色 refF0Hz。钳制 [70, 500]，
         * 与 UniversalVoiceCatalog 的 refF0Hz 合法范围一致。
         */
        val targetCenterHz: Float = 180f,
        /** 舒适上限高出角色中心的固定余量（半音），钳制 [0, 24]。 */
        val ceilingHeadroomSemitones: Float = 7f,
        /**
         * 舒适上限高出「移调后用户中位数」的动态余量（半音），钳制 [0, 24]。
         * 与固定余量取 max，保证用户正常音域（哪怕与角色中心不完全对齐）
         * 不被日常压缩，仅突发冲高才触发。
         */
        val dynamicHeadroomSemitones: Float = 5f,
        /**
         * 软拐点宽度（半音），钳制 [0.5, 24]。超出上限的半音数 x 被压缩为
         * knee·x/(knee+x)，渐近上限为 knee 半音：喊得再高，输出也至多
         * 高出舒适上限 knee 半音，且全程平滑无硬切。
         */
        val softKneeSemitones: Float = 4f,
        /** 柔限位修正的攻击时间常数（秒），钳制 [0.005, 2]。 */
        val limitAttackSeconds: Float = 0.05f,
        /** 柔限位修正的释放时间常数（秒），钳制 [0.01, 5]。 */
        val limitReleaseSeconds: Float = 0.25f,
        /** 舒适上限本身的平滑时间常数（秒），钳制 [0.05, 10]，防上限阶跃。 */
        val ceilingSmoothSeconds: Float = 1.5f,
        /**
         * 中位数生效所需的最少有声帧数（秒折算），钳制 [0, 10] 秒。
         * 此前舒适上限仅由角色中心决定，避免开局几帧噪声污染音域估计。
         */
        val medianWarmupSeconds: Float = 0.5f,
        /** 浊音度平滑时间常数（秒），钳制 [0.005, 2]，防参数拉链噪声。 */
        val voicednessSmoothSeconds: Float = 0.06f,
        /**
         * 完全清音时 indexRate 相对基值的保留比例，钳制 [0, 1]。
         * 0.35 表示清辅音帧仍保留 35% 检索混合，避免音色完全脱离角色。
         */
        val unvoicedIndexFactor: Float = 0.35f,
        /**
         * 完全清音时 protect 相对基值的保留比例，钳制 [0, 1]。
         * protect 数值越小保护越强（见类 KDoc），0.15 表示清音时把
         * protect 压到基值的 15%（保护显著增强）。
         */
        val unvoicedProtectFactor: Float = 0.15f,
        /** rmsMixRate 参考输入电平（dBFS），钳制 [-60, 0]。 */
        val rmsReferenceDbfs: Float = -24f,
        /** rmsMixRate 死区半宽（dB），钳制 [0, 24]：偏差在此内不调节。 */
        val rmsDeadZoneDb: Float = 6f,
        /**
         * rmsMixRate 满幅调节所需超出死区的偏差（dB），钳制 [1, 48]：
         * 超出死区再偏离此值时调节量达到最大。
         */
        val rmsFullScaleDb: Float = 12f,
        /** rmsMixRate 自适应上限，钳制 [0, 1]。 */
        val rmsMixMax: Float = 0.85f,
        /** rmsMixRate 上调（脱离输入牵引）时间常数（秒），钳制 [0.005, 5]。 */
        val rmsAttackSeconds: Float = 0.08f,
        /** rmsMixRate 回落（恢复自然动态）时间常数（秒），钳制 [0.01, 10]。 */
        val rmsReleaseSeconds: Float = 0.4f,
    )

    /**
     * 一帧的自适应输出。全部字段严格有限；开关开启时钳制在安全范围内，
     * 开关关闭时为原参数透传（诊断字段仍反映内部估计，可为 0）。
     */
    data class Output(
        /** 动态 pitchShift（半音）= 基值 + 柔限位修正（修正恒 ≤ 0）。 */
        val pitchShiftSemitones: Float,
        /** 柔限位修正量（半音，≤ 0）；0 表示未触发限位、语调全保留。 */
        val pitchCorrectionSemitones: Float,
        /** 动态 indexRate ∈ [0, 1]。 */
        val indexRate: Float,
        /** 动态 protect ∈ [0, 0.5]（数值越小保护越强，0.5 = 关闭）。 */
        val protect: Float,
        /** 动态 rmsMixRate ∈ [0, 1]。 */
        val rmsMixRate: Float,
        /** 平滑后浊音度 ∈ [0, 1]（诊断）：1 = 饱满元音，0 = 清音/气声。 */
        val voicedness: Float,
        /** 当前舒适上限（Hz，诊断）；尚无估计时为角色中心推导值。 */
        val comfortCeilingHz: Float,
        /** 滑动窗口有声 F0 中位数（Hz，诊断）；样本不足时为 0。 */
        val medianF0Hz: Float,
    )

    // ---- 净化后的配置（构造时一次性钳制，运行期不再校验） ----
    private val frameRateHz = sanitize(config.frameRateHz, 100f, 1f, 1000f)
    private val windowFrames =
        (sanitize(config.medianWindowSeconds, 25f, 20f, 30f) * frameRateHz).toInt().coerceAtLeast(1)
    private val targetCenterHz = sanitize(config.targetCenterHz, 180f, 70f, 500f).toDouble()
    private val ceilingHeadroomSt = sanitize(config.ceilingHeadroomSemitones, 7f, 0f, 24f).toDouble()
    private val dynamicHeadroomSt = sanitize(config.dynamicHeadroomSemitones, 5f, 0f, 24f).toDouble()
    private val softKneeSt = sanitize(config.softKneeSemitones, 4f, 0.5f, 24f).toDouble()
    private val limitAttackSec = sanitize(config.limitAttackSeconds, 0.05f, 0.005f, 2f).toDouble()
    private val limitReleaseSec = sanitize(config.limitReleaseSeconds, 0.25f, 0.01f, 5f).toDouble()
    private val ceilingSmoothSec = sanitize(config.ceilingSmoothSeconds, 1.5f, 0.05f, 10f).toDouble()
    private val medianWarmupFrames =
        (sanitize(config.medianWarmupSeconds, 0.5f, 0f, 10f) * frameRateHz).toInt()
    private val voicednessSmoothSec = sanitize(config.voicednessSmoothSeconds, 0.06f, 0.005f, 2f).toDouble()
    private val unvoicedIndexFactor = sanitize(config.unvoicedIndexFactor, 0.35f, 0f, 1f).toDouble()
    private val unvoicedProtectFactor = sanitize(config.unvoicedProtectFactor, 0.15f, 0f, 1f).toDouble()
    private val rmsReferenceDbfs = sanitize(config.rmsReferenceDbfs, -24f, -60f, 0f).toDouble()
    private val rmsDeadZoneDb = sanitize(config.rmsDeadZoneDb, 6f, 0f, 24f).toDouble()
    private val rmsFullScaleDb = sanitize(config.rmsFullScaleDb, 12f, 1f, 48f).toDouble()
    private val rmsMixMax = sanitize(config.rmsMixMax, 0.85f, 0f, 1f).toDouble()
    private val rmsAttackSec = sanitize(config.rmsAttackSeconds, 0.08f, 0.005f, 5f).toDouble()
    private val rmsReleaseSec = sanitize(config.rmsReleaseSeconds, 0.4f, 0.01f, 10f).toDouble()

    private val frameDurationSec = 1.0 / frameRateHz.toDouble()

    // ---- 滑动中位数状态：按帧号过期的有声 log2(F0) 样本 + 有序表 ----
    private val sampleFrameIndex = LongArray(windowFrames + 1)
    private val sampleLogF0 = DoubleArray(windowFrames + 1)
    private var sampleHead = 0
    private var sampleCount = 0
    private val sortedLogF0 = ArrayList<Double>(windowFrames + 1)

    private var frameCounter = 0L
    private var smoothedCeilingHz = 0.0
    private var ceilingInitialized = false
    private var smoothedCorrectionSt = 0.0
    private var smoothedVoicedness = 0.0
    private var voicednessInitialized = false
    private var smoothedRmsMix = Double.NaN

    /**
     * 处理一帧并返回自适应参数。无前视：只使用本帧输入与历史状态。
     *
     * @param f0Hz 本帧基频（Hz）；0 / 负数 / 非有限 / 超出 [50, 1000]
     *   视为清音或无效帧（与现有 F0 过滤口径一致），不进入中位数窗口。
     * @param f0Confidence F0 置信度 ∈ [0, 1]。非有限表示调用方无此信号，
     *   此时按「有有效 F0 即置信」推导（有效 F0 → 1，否则 0）。
     * @param vadProbability VAD 语音概率 ∈ [0, 1]。非有限表示无此信号，
     *   推导方式同 [f0Confidence]。
     * @param inputRms 本帧输入 RMS（线性，0 = 静音，1 = 满幅）。非有限
     *   或 ≤ 0 视为静音帧：rmsMixRate 保持上一值。
     * @param basePitchShiftSemitones 用户设定的移调基值（半音）。
     * @param baseIndexRate 用户设定的 indexRate 基值，引擎范围 [0, 1]。
     * @param baseProtect 用户设定的 protect 基值，引擎范围 [0, 0.5]。
     * @param baseRmsMixRate 用户设定的 rmsMixRate 基值，范围 [0, 1]。
     */
    fun process(
        f0Hz: Float,
        f0Confidence: Float,
        vadProbability: Float,
        inputRms: Float,
        basePitchShiftSemitones: Float,
        baseIndexRate: Float,
        baseProtect: Float,
        baseRmsMixRate: Float,
    ): Output {
        if (!config.enabled) {
            // 100% 透传：有限值原样返回；非有限值以安全默认值替代，
            // 保证「输出严格有限」在透传模式下同样成立。内部状态不推进，
            // 重新开启时从 reset 后的干净状态开始（见 reset 说明）。
            return Output(
                pitchShiftSemitones = finiteOr(basePitchShiftSemitones, 0f),
                pitchCorrectionSemitones = 0f,
                indexRate = finiteOr(baseIndexRate, DEFAULT_INDEX_RATE),
                protect = finiteOr(baseProtect, DEFAULT_PROTECT),
                rmsMixRate = finiteOr(baseRmsMixRate, DEFAULT_RMS_MIX_RATE),
                voicedness = 0f,
                comfortCeilingHz = 0f,
                medianF0Hz = 0f,
            )
        }

        val basePitch = sanitize(basePitchShiftSemitones, 0f, -24f, 24f).toDouble()
        val baseIndex = sanitize(baseIndexRate, DEFAULT_INDEX_RATE, 0f, 1f).toDouble()
        val baseProt = sanitize(baseProtect, DEFAULT_PROTECT, 0f, 0.5f).toDouble()
        val baseRmsMix = sanitize(baseRmsMixRate, DEFAULT_RMS_MIX_RATE, 0f, 1f).toDouble()

        frameCounter++

        // ---- 1. 浊音度：置信度 × VAD 概率，平滑防拉链 ----
        val f0Valid = f0Hz.isFinite() && f0Hz in MIN_F0_HZ..MAX_F0_HZ
        val confidence = probabilityOrDerived(f0Confidence, f0Valid)
        val vad = probabilityOrDerived(vadProbability, f0Valid)
        val rawVoicedness = if (f0Valid) confidence * vad else 0.0
        smoothedVoicedness = if (!voicednessInitialized) {
            voicednessInitialized = true
            rawVoicedness
        } else {
            ema(smoothedVoicedness, rawVoicedness, voicednessSmoothSec)
        }
        val voicedness = smoothedVoicedness.coerceIn(0.0, 1.0)

        // ---- 2. 滑动中位数：仅有声且置信的帧进入窗口 ----
        if (f0Valid && rawVoicedness >= MEDIAN_MIN_VOICEDNESS) {
            pushSample(log2(f0Hz.toDouble()))
        }
        evictExpiredSamples()
        val medianF0Hz = currentMedianF0Hz()

        // ---- 3. 舒适上限 + 软拐点柔限位 ----
        val targetCeilingHz = targetCenterHz * semitoneRatio(ceilingHeadroomSt)
        val dynamicCeilingHz = if (medianF0Hz > 0.0) {
            medianF0Hz * semitoneRatio(basePitch + dynamicHeadroomSt)
        } else {
            0.0
        }
        val rawCeilingHz = maxOf(targetCeilingHz, dynamicCeilingHz)
        smoothedCeilingHz = if (!ceilingInitialized) {
            ceilingInitialized = true
            rawCeilingHz
        } else {
            // 上限在对数域平滑，保证升降对称且恒为正。
            exp(ema(ln(smoothedCeilingHz), ln(rawCeilingHz), ceilingSmoothSec))
        }
        val ceilingHz = smoothedCeilingHz.coerceIn(MIN_CEILING_HZ, MAX_CEILING_HZ)

        val targetCorrectionSt = if (f0Valid) {
            val shiftedF0Hz = f0Hz.toDouble() * semitoneRatio(basePitch)
            val excessSt = 12.0 * log2(shiftedF0Hz / ceilingHz)
            if (excessSt <= 0.0) {
                0.0 // 正常音域：零修正，语调起伏 100% 保留
            } else {
                val compressedExcessSt = softKneeSt * excessSt / (softKneeSt + excessSt)
                -(excessSt - compressedExcessSt)
            }
        } else {
            0.0
        }
        val correctionTau =
            if (targetCorrectionSt < smoothedCorrectionSt) limitAttackSec else limitReleaseSec
        smoothedCorrectionSt = ema(smoothedCorrectionSt, targetCorrectionSt, correctionTau)
        val correctionSt = smoothedCorrectionSt.coerceIn(-MAX_CORRECTION_ST, 0.0)

        // ---- 4. 清浊音动态 indexRate / protect ----
        val indexRate = baseIndex * (unvoicedIndexFactor + (1.0 - unvoicedIndexFactor) * voicedness)
        val protect = baseProt * (unvoicedProtectFactor + (1.0 - unvoicedProtectFactor) * voicedness)

        // ---- 5. 动态 rmsMixRate 距离贴合 ----
        if (smoothedRmsMix.isNaN()) smoothedRmsMix = baseRmsMix
        val rmsDbfs = rmsToDbfs(inputRms)
        val isSilence = rmsDbfs == null || (vad < SILENCE_VAD_MAX && rmsDbfs < SILENCE_DBFS)
        if (!isSilence && rmsDbfs != null) {
            val deviationDb = kotlin.math.abs(rmsDbfs - rmsReferenceDbfs)
            val beyondDeadZone = ((deviationDb - rmsDeadZoneDb) / rmsFullScaleDb).coerceIn(0.0, 1.0)
            // smoothstep 让死区边缘的调节从 0 平滑起步，无拐点跳变。
            val amount = beyondDeadZone * beyondDeadZone * (3.0 - 2.0 * beyondDeadZone)
            val ceiling = maxOf(baseRmsMix, rmsMixMax)
            val targetRmsMix = baseRmsMix + (ceiling - baseRmsMix) * amount
            val tau = if (targetRmsMix > smoothedRmsMix) rmsAttackSec else rmsReleaseSec
            smoothedRmsMix = ema(smoothedRmsMix, targetRmsMix, tau)
        }
        // 静音帧：保持 smoothedRmsMix 不变，不追逐噪声底。

        return Output(
            pitchShiftSemitones = (basePitch + correctionSt).coerceIn(-24.0, 24.0).toFloat(),
            pitchCorrectionSemitones = correctionSt.toFloat(),
            indexRate = indexRate.coerceIn(0.0, 1.0).toFloat(),
            protect = protect.coerceIn(0.0, 0.5).toFloat(),
            rmsMixRate = smoothedRmsMix.coerceIn(0.0, 1.0).toFloat(),
            voicedness = voicedness.toFloat(),
            comfortCeilingHz = ceilingHz.toFloat(),
            medianF0Hz = medianF0Hz.toFloat(),
        )
    }

    /**
     * 清空全部内部状态（中位数窗口、平滑器）。换角色、重启会话或
     * 总开关由关转开时应调用，避免旧音域估计污染新会话。
     */
    fun reset() {
        sampleHead = 0
        sampleCount = 0
        sortedLogF0.clear()
        frameCounter = 0L
        smoothedCeilingHz = 0.0
        ceilingInitialized = false
        smoothedCorrectionSt = 0.0
        smoothedVoicedness = 0.0
        voicednessInitialized = false
        smoothedRmsMix = Double.NaN
    }

    private fun pushSample(logF0: Double) {
        val capacity = sampleFrameIndex.size
        if (sampleCount == capacity) {
            // 环形缓冲满：最旧样本必已过期（容量 = 窗口帧数 + 1），先逐出。
            removeSorted(sampleLogF0[sampleHead])
            sampleHead = (sampleHead + 1) % capacity
            sampleCount--
        }
        val tail = (sampleHead + sampleCount) % capacity
        sampleFrameIndex[tail] = frameCounter
        sampleLogF0[tail] = logF0
        sampleCount++
        val insertAt = sortedLogF0.binarySearch(logF0).let { if (it < 0) -it - 1 else it }
        sortedLogF0.add(insertAt, logF0)
    }

    private fun evictExpiredSamples() {
        val capacity = sampleFrameIndex.size
        while (sampleCount > 0 && frameCounter - sampleFrameIndex[sampleHead] > windowFrames) {
            removeSorted(sampleLogF0[sampleHead])
            sampleHead = (sampleHead + 1) % capacity
            sampleCount--
        }
    }

    private fun removeSorted(logF0: Double) {
        val index = sortedLogF0.binarySearch(logF0)
        if (index >= 0) sortedLogF0.removeAt(index)
    }

    /** 窗口有声样本达到预热帧数后返回中位数 Hz，否则返回 0（尚无估计）。 */
    private fun currentMedianF0Hz(): Double {
        if (sortedLogF0.size < medianWarmupFrames.coerceAtLeast(1)) return 0.0
        val mid = sortedLogF0.size / 2
        val medianLog = if (sortedLogF0.size % 2 == 1) {
            sortedLogF0[mid]
        } else {
            (sortedLogF0[mid - 1] + sortedLogF0[mid]) / 2.0
        }
        return 2.0.pow(medianLog)
    }

    /** 一阶指数平滑：alpha 由帧时长与时间常数推导，与帧率无关地表达秒级动态。 */
    private fun ema(previous: Double, target: Double, tauSeconds: Double): Double {
        val alpha = 1.0 - exp(-frameDurationSec / tauSeconds)
        return previous + (target - previous) * alpha
    }

    private fun probabilityOrDerived(value: Float, f0Valid: Boolean): Double =
        if (value.isFinite()) value.toDouble().coerceIn(0.0, 1.0) else if (f0Valid) 1.0 else 0.0

    private fun rmsToDbfs(rms: Float): Double? {
        if (!rms.isFinite() || rms <= 0f) return null
        return (20.0 * log10(rms.toDouble())).coerceIn(-120.0, 24.0)
    }

    companion object {
        /** 有效 F0 下限（Hz），与 RoleReferenceProfiler 的 50–1000 过滤口径一致。 */
        const val MIN_F0_HZ = 50f

        /** 有效 F0 上限（Hz），与 RoleReferenceProfiler 的 50–1000 过滤口径一致。 */
        const val MAX_F0_HZ = 1000f

        /** indexRate 安全默认值：NativeEngineConfig 实时口径 0.3。 */
        const val DEFAULT_INDEX_RATE = 0.3f

        /** protect 安全默认值：NativeEngineConfig 默认 0.33。 */
        const val DEFAULT_PROTECT = 0.33f

        /** rmsMixRate 安全默认值：旧离线路径 paramsRms 回退值 0.25。 */
        const val DEFAULT_RMS_MIX_RATE = 0.25f

        /** 进入中位数窗口所需的最低原始浊音度，防清音伪 F0 污染音域估计。 */
        private const val MEDIAN_MIN_VOICEDNESS = 0.5

        /** 静音判定：VAD 概率低于此值且电平低于 SILENCE_DBFS 时保持 rmsMix。 */
        private const val SILENCE_VAD_MAX = 0.3
        private const val SILENCE_DBFS = -50.0

        /** 舒适上限安全钳制（Hz）：角色中心 70–500 加最大余量后仍在此内。 */
        private const val MIN_CEILING_HZ = 50.0
        private const val MAX_CEILING_HZ = 4000.0

        /** 柔限位修正绝对上限（半音），防极端输入产生荒谬移调。 */
        private const val MAX_CORRECTION_ST = 24.0

        private fun sanitize(value: Float, fallback: Float, min: Float, max: Float): Float =
            if (value.isFinite()) value.coerceIn(min, max) else fallback

        private fun finiteOr(value: Float, fallback: Float): Float =
            if (value.isFinite()) value else fallback

        private fun log2(value: Double): Double = ln(value) / ln(2.0)

        private fun semitoneRatio(semitones: Double): Double = 2.0.pow(semitones / 12.0)
    }
}
