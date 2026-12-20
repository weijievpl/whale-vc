package com.rvc.app.nativeengine

/**
 * P0 升级提示（纯 JVM）：旧版把 pthkit 转换的 32k / 40k 角色当成低采样率输出，
 * 音高分别偏低约 7 / 3 个半音、每块丢掉末尾一段。本版修正后，曾为此手动调高移调的用户会听到偏高的声音。
 * 只提示一次，**不改**用户保存的移调值。
 */
object OutputRateUpgradeNotice {
    const val PREF_KEY = "p0_output_rate_notice_shown"

    /** 装有 32k / 40k 训练率角色时返回提示文案；否则 null（不打扰）。 */
    fun message(trainingRates: List<Int>): String? {
        val affected = trainingRates.count { it == 32_000 || it == 40_000 }
        if (affected == 0) return null
        return "本版修正了 32k / 40k 音色变声后音高偏低、断续的问题（共 $affected 个音色受影响）。" +
            "如果你之前为此手动调高过移调，请重新校准或把移调调回；你保存的数值没有被改动。"
    }
}
