/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * 遥测报告里的机架状态（纯 JVM，可单测）。
 *
 * 机架原生引擎为了让开关与调参无需停机，在整个会话里都常驻（总开关关闭时透明直通），
 * 所以“引擎已加载”恒为 true。旧报告直接打印 `Rack=true`，而界面显示「机架旁路」，排查时会被误导。
 * 这里把三件事分开写：引擎是否加载、rack_enabled 总开关、真正参与处理的模块。
 */
object RackTelemetryLabel {
    const val UNSYNCED = "未同步"

    /** 按机架链路顺序列出已打开的模块。 */
    fun modules(
        highpassOn: Boolean,
        gateOn: Boolean,
        eqOn: Boolean,
        compOn: Boolean,
        reverbOn: Boolean,
    ): List<String> = listOfNotNull(
        if (highpassOn) "高通" else null,
        if (gateOn) "噪声门" else null,
        if (eqOn) "均衡" else null,
        if (compOn) "压缩" else null,
        if (reverbOn) "混响" else null,
    )

    fun format(engineReady: Boolean, masterEnabled: Boolean?, modules: List<String>): String {
        val engine = if (engineReady) "就绪" else "未加载"
        val master = when (masterEnabled) {
            null -> UNSYNCED
            true -> "开"
            false -> "关(旁路)"
        }
        val effective = when {
            masterEnabled == null -> UNSYNCED
            !engineReady -> "无(引擎未加载)"
            masterEnabled == false -> "无(旁路直通)"
            modules.isEmpty() -> "无"
            else -> modules.joinToString("+")
        }
        return "Rack引擎=$engine Rack总开关=$master Rack生效模块=$effective"
    }
}
