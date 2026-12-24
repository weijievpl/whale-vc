package com.rvc.app.nativeengine

/**
 * 生成器**输出**采样率（P0，Astra 蓝图第 1 节）：与角色的**训练**采样率 `sr` 分开。
 *
 * 背景：`assets/pthkit.zip` 的 12 个 QDQ 模板（v1/v2 × 32/40/48k × L35/L55）在图尾已经重采样到 48 kHz，
 * 每帧输出 480 点；但角色清单的 `sr` 仍是训练率 40,000 / 32,000。旧运行链按 `sr/100` 算帧长：
 * 先把 16,800 点截成 14,000（每块丢末尾 58.3 ms），再把 48k 样本当 40k 升采样一次（慢放 5/6，−3.16 半音；
 * 32k 为 2/3，−7.02 半音）。
 *
 * 规则：
 *  - 每个生成器图的帧数 L 由契约决定：标准 / 高级档图 L=35，省电 / 高音质档图 L=55（[StreamQdqRole.generatorFrames]）。
 *  - 输出率只在「输出末维 ÷ L」**整除且每帧唯一落在 320 / 400 / 480 点**时推定为 32k / 40k / 48k，
 *    否则视为无法判定、拒绝使用该图（不猜）。L=35 与 L=55 在三种每帧点数下没有重叠，不存在歧义。
 *  - 来源优先级：图的静态输出形状（图本身是事实）> 清单 `output_sr` 记录 > 干跑一次实测。
 *  - 档位需要 len 帧；图帧数 L ≥ len 时只保留**尾部** len 帧（图输出与窗口末端对齐）；L < len 拒绝启动。
 *
 * 纯 JVM，无 Android / ORT 依赖，可单测。
 */
object GeneratorOutputRate {
    const val STD_FRAMES = 35
    const val B50_FRAMES = 55
    val SUPPORTED: Set<Int> = setOf(32_000, 40_000, 48_000)

    /** 由输出末维与已知帧数 L 推定输出率；不能唯一判定返回 null。 */
    fun fromOutputLength(outputLength: Long, frames: Int): Int? {
        if (frames <= 0 || outputLength <= 0L || outputLength % frames != 0L) return null
        return when (outputLength / frames) {
            320L -> 32_000
            400L -> 40_000
            480L -> 48_000
            else -> null
        }
    }

    /**
     * 选定生成器的输出率。
     * @param staticLength 会话声明的输出末维（动态维传 null 或 ≤0）。
     * @param recorded 清单里记录的输出率（新转换写入；老包为 null）。
     * @param probe 干跑一次取实际输出末维（仅在前两者都没有时调用）。
     */
    fun resolve(staticLength: Long?, recorded: Int?, frames: Int, probe: () -> Long?): Int? {
        if (staticLength != null && staticLength > 0L) return fromOutputLength(staticLength, frames)
        if (recorded != null && recorded in SUPPORTED) return recorded
        val measured = probe() ?: return null
        return fromOutputLength(measured, frames)
    }

    /** 图帧数不足档位窗口时的拒绝理由；够用返回 null。 */
    fun tierMismatchReason(graphFrames: Int, tierLen: Int, tierName: String): String? =
        if (graphFrames >= tierLen) null
        else "该音色缺少${tierName}所需的生成器（现有生成器只覆盖 ${graphFrames * 10} ms，档位需要 ${tierLen * 10} ms），请切换到标准档或重新导入双档"

    /** 每帧输出点数。 */
    fun samplesPerFrame(outputSampleRate: Int): Int = outputSampleRate / 100

    /**
     * 把生成器原始输出对齐到图长度（长截断、短补零，与旧 fitOutput 同口径），
     * 再只保留档位需要的**尾部** [tierLen] 帧。返回长度恒为 tierLen × 每帧点数。
     */
    fun fitTail(y: FloatArray, graphFrames: Int, tierLen: Int, outputSampleRate: Int): FloatArray {
        val per = samplesPerFrame(outputSampleRate)
        val graphLen = graphFrames * per
        val aligned = if (y.size == graphLen) y else y.copyOf(graphLen)
        val need = tierLen * per
        return if (graphLen == need) aligned else aligned.copyOfRange(graphLen - need, graphLen)
    }

    /** 档位每块交付给拼接的样本数（@48k）：窗口 len×480 两头去掉 cut 与 ahead 后应恰为 block×480 + 前视 XF。 */
    fun deliveredSamples48k(tier: NativeEngineConfig.Tier): Int = (tier.len - tier.cut - tier.ahead) * 480
}
