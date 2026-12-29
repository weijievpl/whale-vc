/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.DeviceTierAutoTuner
import com.rvc.app.nativeengine.NativeEngineConfig.Tier
import com.rvc.app.nativeengine.Relief
import java.util.Locale

/** 首页那张「这部手机跟不上」的提示卡。 */
internal data class FitHint(val title: String, val detail: String)

/** T-187：手机跟不上实时变声时怎么说（纯 JVM）。量出来多少就说多少，不吓人也不打包票。 */
internal object RealtimeCopy {
    /** 试跑下来算不完才说；吃紧但算得完的不打扰，首页的「有点吃力」已经会报。 */
    fun hint(workMs: Long, blockMs: Int, tier: Tier): FitHint? {
        if (DeviceTierAutoTuner.fit(workMs, blockMs) != DeviceTierAutoTuner.Fit.OVER) return null
        val next = if (tier == Tier.POWER_SAVE) "" else "断得厉害时会自动换到省电档。"
        val way = if (OfflineConvertFeature.ENTRY_VISIBLE) "想要不断的声音，用「文件变声」：先录好，再慢慢转。" else ""
        return FitHint(
            "这部手机实时变声很吃力",
            "刚才试了一段：${seconds(blockMs.toLong())} 秒的声音要算 ${seconds(workMs)} 秒，说话时会断断续续。$next$way",
        )
    }

    /** 让出一步时弹的那一句。[connected] = 声音正送往别的应用。 */
    fun eased(step: Relief, connected: Boolean): String = when (step) {
        Relief.LIGHT_DENOISE -> "手机有点吃力，这次先用轻度降噪"
        Relief.FCPE -> "手机有点吃力，这次先用更省力的音高算法"
        Relief.POWER_SAVE -> "手机跟不上，正在换到省电档，要停几秒"
        Relief.PAUSE -> "手机跟不上，变声已暂停" + if (connected) "；对方听到的是安静，不是你的原声" else ""
    }

    fun switched(lighter: Boolean): String =
        if (lighter) "已换到省电档，变声继续；想换回来，停止变声后到设置里改" else "没能换到省电档，继续用原来那一档"

    /** 换省电档时卡住了，只能停下重开。 */
    fun stuck(connected: Boolean): String =
        "没能换到省电档，变声停在这里了；请停止变声再重新开启" + if (connected) "。这会儿对方听到的是安静，不是你的原声" else ""

    private fun seconds(ms: Long): String = String.format(Locale.US, "%.1f", ms / 1000.0)
}
