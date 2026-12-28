/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.DeviceTierAutoTuner
import com.rvc.app.nativeengine.F0Choice
import com.rvc.app.nativeengine.GtcrnAssets
import com.rvc.app.nativeengine.NativeBaseModels
import com.rvc.app.nativeengine.NativeEngineConfig.Tier

/** 设置页「引擎与资源」给哪几个选、每样写什么（纯 JVM）。 */
internal object EngineSettingsCopy {
    class TierChoice(val pref: String, val title: String)

    /** 平时只在这三档里选。 */
    val tiers = listOf(TierChoice("power_save", "省电"), TierChoice("standard", "标准（推荐）"), TierChoice("advanced", "低延迟"))

    /** 三档下面那一句，只说选中的这一档。 */
    fun tierLine(pref: String): String = when (Tier.fromPref(pref)) {
        Tier.POWER_SAVE -> "手机不容易发烫，出声会慢一点。"
        Tier.STANDARD -> "声音和快慢都合适，多数手机用这一档。"
        Tier.ADVANCED -> "出声更快，手机也更费力，断断续续就换回「标准」。"
        Tier.LONG_CONTEXT -> "现在用的是开发者选项里的「高音质档」，想换回来就点「标准」。"
    }

    /**
     * 开发者选项里给不给「高音质档」：它算得更多，只在跟得上的旗舰芯片上给；
     * 已经选了它的（以前选的、换机恢复来的）也要看得到、关得掉。
     */
    fun offersQuality(soc: String?, pref: String): Boolean = usesQuality(pref) || DeviceTierAutoTuner.offersLongContext(soc)

    fun usesQuality(pref: String): Boolean = Tier.fromPref(pref) == Tier.LONG_CONTEXT

    /** 开关拨到 [on] 以后用哪一档。关掉就是回到标准档。 */
    fun qualityPref(on: Boolean): String = if (on) "long_context" else "standard"

    const val DOWNLOAD_ALL = "一键下载必备资源"

    /** 必备的就两个文件：识别内容的一个，识别音高的一个。 */
    private const val REQUIRED_FILES = 2

    /** 音高算法那一格下面的小字：哪个是这部手机的默认。 */
    fun pitchNote(option: String, bigCores: Int): String = if (option == F0Choice.default(bigCores)) "默认" else "可选"

    /** 「必备资源」那一行右边的字。[lacking] 是还缺的必备文件。 */
    fun resourceState(lacking: List<NativeBaseModels.Kind>, denoiseMissing: Boolean): String = when {
        lacking.size == REQUIRED_FILES -> "还没下载"
        lacking.isNotEmpty() -> "还差一个文件"
        denoiseMissing -> "还差 AI 降噪"
        else -> "已就绪"
    }

    /** 那一个下载按钮上的字：要下多少写在上面。都齐了返回 null，不摆按钮。 */
    fun download(lacking: List<NativeBaseModels.Kind>, denoiseMissing: Boolean): String? = when {
        lacking.isNotEmpty() -> "$DOWNLOAD_ALL（约 ${MissingModels.megabytes(lacking)} MB）"
        denoiseMissing -> "$DOWNLOAD_ALL（${GtcrnAssets.SIZE / 1024} KB）"
        else -> null
    }
}
