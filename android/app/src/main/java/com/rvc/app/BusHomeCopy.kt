/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.NativeEngineConfig
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 总线首页的面向用户文案（纯 JVM，可单测；去 AI 味 G4）。
 * 当前音色的参数不再是三颗胶囊，而是一行纯文字。
 */
object BusHomeCopy {
    /** 对当前音色不起作用的那一项传 null，不显示。 */
    fun paramsLine(key: Int?, indexRate: Float?, rmsMix: Float): String = listOfNotNull(
        key?.let { "音调 ${signed(it)}" },
        indexRate?.let { "音色度 ${percent(it)}" },
        "音量比 ${percent(rmsMix)}",
    ).joinToString(" · ")

    /** 【T-119】主卡音色名下面一行：现在用哪一档、耳返开没开。参数本身已在下面的三支滑杆里。 */
    fun tierLine(tierPref: String, earback: Boolean): String =
        EngineStartFailure.tierName(NativeEngineConfig.Tier.fromPref(tierPref)) + if (earback) " · 耳返开" else " · 耳返关"

    /** 带符号的半音数；音色参数弹层与变声工坊共用。 */
    fun signed(value: Int): String = if (value > 0) "+$value" else value.toString()

    /** 带符号、一位小数的半音数（共振峰）；不会显示成「-0.0」。 */
    fun signedTenths(value: Float): String {
        val tenths = if (value.isFinite()) (value * 10f).roundToInt() else 0
        return (if (tenths > 0) "+" else "") + String.format(Locale.ROOT, "%.1f", tenths / 10f)
    }

    /** 0..1 的参数一律显示成整数百分比；音色参数弹层与变声工坊共用。 */
    fun percent(fraction: Float): String {
        val v = if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
        return String.format(Locale.ROOT, "%.0f%%", v * 100f)
    }
}
