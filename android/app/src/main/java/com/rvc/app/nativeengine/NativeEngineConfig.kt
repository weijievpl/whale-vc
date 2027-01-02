package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 WhaleVC Contributors.
 * 本文件为 WhaleVC M3 新写（档位思想源自 MicMask LiveRvc.kt:82-100 的 LEN/CUT/BLOCK 与
 * RvcTuning.kt:12-24 的 RvcProfile blockMs ∈ {250,300,500}；其余字段为 WhaleVC 侧配置）。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import android.content.Context
import java.io.File

/** 原生引擎启动失败（配置非法、模型缺失、会话建立失败等）。调用方据此停 AudioRecord 并报状态。 */
class NativeEngineException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * 原生流式 RVC 引擎配置（启动后不可变；换档位 / 换后端须停引擎重建——运行中换档是 M3b 项，U-M3-11）。
 *
 * 默认值口径：
 *  - tier = STANDARD（300 ms）；f0Kind = 0（RMVPE）；gateDb = -60 dBFS（MicMask GATE_DB）；
 *  - indexRate = 0.3（MicMask 实时口径；旧 Python 链路的 0.2 不得混用，见 §0.4 第 7 条）；
 *  - protect = 0.33（MicMask LiveRvc.kt:484）；phaseLock = true（MicMask 默认开）；
 *  - featThreads / synThreads = 0 表示自适应（见 NativeRvcEngine.effThreads 的核数查表）；
 *  - backend = ORT（QNN 默认关闭，仅 V75 验证过，见 §0.2 R3）；
 *  - splice = AUTO（默认，声学 A3）：相位锁定生效的模型用固定淡化，没有相位锁定的模型用 48k SOLA2。
 */
data class NativeEngineConfig(
    /** M2 导出的 stream-qdq 角色包目录（filesDir/roles/<vid>/）。 */
    val roleDir: File,
    val tier: Tier = Tier.STANDARD,
    val modelStore: NativeModelStore = NativeModelStore(),
    /** 先开哪个音高模型：0 = RMVPE，1 = FCPE，2 = AstraF0，见 [F0Core.id]。 */
    val f0Kind: Int = 0,
    /** T-218：它不行时按什么顺序换、用户点名要的是哪个，见 [F0Choice.plan]。 */
    val f0Plan: F0Plan? = null,
    /** 变调半音数（f0_up_key），在 f0→pitch 转换前作用。 */
    val pitchShift: Float = 0f,
    /** 静音门限 dBFS：块响度低于它跳过推理（MicMask GATE_DB = -60；上限 GATE_MAX = -40，见 §1.13）。 */
    val gateDb: Float = -60f,
    /** 检索混合比例（RVC index_rate）；0 = 不用。音色带 _stream_index.bin 才生效。 */
    val indexRate: Float = 0.3f,
    /** 无声段保护（RVC protect）；0.5 = 关闭。 */
    val protect: Float = 0.33f,
    /** 音量包络混合（RVC rms_mix_rate）；1 = 完全保留模型包络（直通），0 = 完全贴合输入包络。 */
    val rmsMix: Float = VoiceParamDefaults.RMS_MIX,
    /** T-133：共振峰偏移（半音，±[VoiceParamDefaults.FORMANT_LIMIT]）；0 = 不处理。 */
    val formantShift: Float = VoiceParamDefaults.FORMANT,
    /** T-217：语调活力与共振峰的补偿方式，见 [LiveVoiceParams]。 */
    val vitality: Int = 0,
    val formantExact: Boolean = false,
    /** T-236：韵律细杆和这个音色自己的音高算法，见 [LiveVoiceParams]。 */
    val prosody: com.rvc.app.audio.Prosody = com.rvc.app.audio.Prosody.PLAIN,
    val pitchBy: PitchBy = PitchBy.INHERIT,
    /** T-236：换了音色、改了 [pitchBy] 时拿它重新算该用谁；null = 从头到尾照 [f0Plan]。要翻文件，不在实时线程上叫。 */
    val pitchRoute: ((PitchBy) -> F0Plan)? = null,
    /** 相位锁定：把生成器 l_sin_gen 的初相换成 ph0 输入（MicMask 默认开）。 */
    val phaseLock: Boolean = true,
    /** true = 特征与合成串行（等这块合成完才接下一块）；false = 两段并行流水。 */
    val serial: Boolean = false,
    /** 特征线程数（0 = 自适应；1..8 = 手动）。 */
    val featThreads: Int = 0,
    /** 合成线程数（0 = 自适应；1..8 = 手动）。 */
    val synThreads: Int = 0,
    /** 合成后端：ORT（默认）或 QNN（整图上 NPU，需先下载 QnnPack，见 §2）。 */
    val backend: BackendPreference = BackendPreference.ORT,
    /** 块间拼接：AUTO（默认，按相位锁定是否生效自动选）、SOLA（SOLA2）或 FIXED_FADE（MicMask 50 ms 固定淡化）。 */
    val splice: SpliceMode = SpliceMode.AUTO,
    /** 应用 Context（仅 QNN 路径需要：定位 QnnPack 私有目录；ORT 路径可传 null）。 */
    val qnnContext: Context? = null,
    /** T-107 F3：用途（默认实时）。附图精度按用途准入，见 [GeneratorSelection.admissible]。 */
    val purpose: GeneratorPurpose = GeneratorPurpose.LIVE,
    /** T-107 F3：请求的生成器精度（默认基础 QDQ，永远可回退）。T-116：LIVE_TAIL19 = 基础 QDQ 常驻 + 末级 FP32 候选。 */
    val precision: com.rvc.app.pthimport.Precision = com.rvc.app.pthimport.Precision.QDQ,
    /** T-107 F3：已验收的候选附图；冷启动时再按角色逐项核对，不合即退基础图。 */
    val variant: com.rvc.app.pthimport.GeneratorAsset? = null,
    /** T-116 P2-A1：本角色的音域快照（C2 映射、参考音高、声纹修订）；引擎启动时冻结，之后只随角色更新。 */
    val roleRange: com.rvc.app.audio.RoleRange? = null,
) {
    /** 换上一套音色参数，其余不动；和 [LiveVoiceParams.from] 互为反向，实时、文件、试衣间都从这里进引擎。 */
    fun with(voice: LiveVoiceParams): NativeEngineConfig = copy(
        pitchShift = voice.pitchShift, indexRate = voice.indexRate, rmsMix = voice.rmsMix, protect = voice.protect,
        formantShift = voice.formantShift, vitality = voice.vitality, formantExact = voice.formantExact,
        prosody = voice.prosody, pitchBy = voice.pitchBy,
    )

    /** 音高模型按 [plan] 来。 */
    fun withPitch(plan: F0Plan): NativeEngineConfig = copy(f0Kind = plan.needed.id, f0Plan = plan)

    /** 音高模型按 [route] 给这个音色算的来，跑起来以后换了音色也照它重新算。先 [with] 再叫它。 */
    fun withPitch(route: (PitchBy) -> F0Plan): NativeEngineConfig = copy(pitchRoute = route).withPitch(route(pitchBy))

    /**
     * 档位（MicMask LiveRvc.kt:82-100 同构；blockMs = block×10，blockSamples = block×480）。
     * 解码的 [len] 帧依次是：丢掉的 [cut]、播出的 [block]、和下一块淡化用的 [NativeRvcEngine.XF_FR]、丢掉的 [ahead]。
     */
    enum class Tier(val len: Int, val cut: Int, val block: Int, val ahead: Int = 0) {
        /** 标准 300 ms：LEN=35，CUT=0，BLOCK=30。 */
        STANDARD(35, 0, 30),
        /** 省电 500 ms：LEN=55，CUT=0，BLOCK=50，用 _stream_b50_qdq.onnx。 */
        POWER_SAVE(55, 0, 50),
        /** 高级 250 ms：LEN=35，CUT=5，BLOCK=25，用标准模型。 */
        ADVANCED(35, 5, 25),
        /**
         * T-133 高音质 400 ms：LEN=55，CUT=5，BLOCK=40，AHEAD=5。解码器越靠近一段的两头越不准，因为它看不到外面；
         * 两头各多解 5 帧再丢掉，接缝就落在看得全的地方。HuBERT 也多听前面半秒，见 [LongHubertWindow]。
         * 比标准档每块多等 100 ms，播出位置再往后退 50 ms。
         */
        LONG_CONTEXT(55, 5, 40, ahead = 5);

        /** 播出的第一帧在 [NativeRvcEngine.T] 帧窗口里的位置；音高承接、输入包络、相位都以它为准。 */
        val emittedStart: Int get() = NativeRvcEngine.T - NativeRvcEngine.XF_FR - ahead - block
        val blockMs: Int get() = block * 10
        val blockSamples: Int get() = block * (NativeRvcEngine.UPP)
        /** 每次推理的窗口时长（含前瞻上下文），毫秒；步进为 [blockMs]。 */
        val windowMs: Int get() = len * 10

        companion object {
            /** 设置项 `tier` 的字符串 → 档位（与引擎启动时同一映射，审查 C07：设置页显示也从这里取）。 */
            fun fromPref(key: String?): Tier = when (key?.lowercase()) {
                "power_save" -> POWER_SAVE
                "advanced" -> ADVANCED
                "long_context" -> LONG_CONTEXT
                else -> STANDARD
            }
        }
    }

    /** 合成后端：只有 ORT 整图与 QNN EP 整图两档；NEON 分离声码器是 M3b 项，不留第三档。 */
    enum class BackendPreference { ORT, QNN }

    /** 块间拼接模式（AUTO 见 SplicePolicy）。 */
    enum class SpliceMode { AUTO, SOLA, FIXED_FADE }

    init {
        require(f0Kind in F0Core.entries.indices) { "f0Kind 须为 0（RMVPE）、1（FCPE）或 2（AstraF0）" }
        require(gateDb in -80f..-40f) { "gateDb 须在 -80..-40 dBFS 内" }
        require(indexRate in 0f..1f) { "indexRate 须在 0..1 内" }
        require(protect in 0f..0.5f) { "protect 须在 0..0.5 内（0.5 = 关闭）" }
        require(rmsMix in 0f..1f) { "rmsMix 须在 0..1 内（1 = 直通）" }
        require(formantShift in -VoiceParamDefaults.FORMANT_LIMIT..VoiceParamDefaults.FORMANT_LIMIT) { "formantShift 须在 ±2 半音内" }
        require(vitality in 0..com.rvc.app.audio.VitalityCurve.FULL) { "vitality 须在 0..100 内" }
        require(featThreads in 0..8 && synThreads in 0..8) { "线程数须为 0（自适应）或 1..8" }
        require(backend != BackendPreference.QNN || qnnContext != null) { "backend=QNN 时须传 qnnContext" }
        GeneratorSelection.admissible(purpose, precision, backend)?.let { throw IllegalArgumentException(it) }
        require(variant == null || precision != com.rvc.app.pthimport.Precision.QDQ) { "基础 QDQ 不带附图" }
        // T-116：实时末级 FP32 只能作为路由候选（引擎自己按角色查附图），绝不顶替常驻的基础图。
        require(variant == null || precision != com.rvc.app.pthimport.Precision.LIVE_TAIL19) { "实时末级 FP32 不能顶替基础图" }
    }
}
