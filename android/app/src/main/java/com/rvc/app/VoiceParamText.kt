/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.Locale
import kotlin.math.roundToInt

/**
 * 音色参数在 StateFlow / SharedPreferences 里以文本保存；这里统一格式化与解析（纯 JVM）。
 * 固定用 Locale.US 写小数点，解析时兼容逗号，避免在小数逗号地区把 "0,25" 解析失败后回落默认值。
 */
object VoiceParamText {
    /** P2-13 起改存的新键：旧的 rms/idx 键里的值从未真正进入引擎。 */
    const val RMS_MIX_KEY = "rmsmix"
    const val INDEX_RATE_KEY = "idxrate"
    /** T-133：共振峰偏移（半音，一位小数）。 */
    const val FORMANT_KEY = "formant"

    fun format(value: Float, decimals: Int = 2): String =
        if (decimals <= 0) value.roundToInt().toString() else String.format(Locale.US, "%.${decimals}f", value)

    fun parse(text: String?, fallback: Float): Float =
        text?.trim()?.replace(',', '.')?.toFloatOrNull()?.takeIf { it.isFinite() } ?: fallback

    fun parseKey(text: String?): Int {
        val t = text?.trim() ?: return 0
        return t.toIntOrNull() ?: t.replace(',', '.').toFloatOrNull()?.takeIf { it.isFinite() }?.roundToInt() ?: 0
    }
}
