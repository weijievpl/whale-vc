/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.DeviceTierAutoTuner
import com.rvc.app.nativeengine.F0Choice
import com.rvc.app.nativeengine.F0Core
import com.rvc.app.nativeengine.F0Plan
import com.rvc.app.nativeengine.GtcrnAssets
import com.rvc.app.nativeengine.NativeBaseModels
import com.rvc.app.nativeengine.NativeEngineConfig.Tier
import com.rvc.app.nativeengine.StreamEar
import com.rvc.app.nativeengine.StreamEarMode
import com.rvc.app.nativeengine.StreamListener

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

    /** 音高算法的四格：前一项存进偏好，后一项是格子上的字。 */
    val pitches: List<Pair<String, String>> = listOf(F0Choice.AUTO to "自动") + F0Core.entries.asReversed().map { it.key to it.label }

    /** 那一格下面的小字：「自动」在这部手机上先用哪个。 */
    fun pitchNote(option: String, bigCores: Int, astraFirst: Boolean): String {
        val first = F0Choice.order(null, bigCores, astraFirst).first()
        return when {
            option == F0Choice.AUTO -> "默认"
            option == first.key -> "自动时先用它"
            option == F0Core.ASTRA.key -> "试用"
            else -> "可选"
        }
    }

    /** 四格下面那一句：现在真正在用的，或者开始以后会用的。[inUse] 是变声中正在用的那个，没在变声就是 null。 */
    fun pitchLine(plan: F0Plan, inUse: String?): String = when {
        inUse != null -> "正在用 $inUse" + if (plan.reason.isNotEmpty() && inUse == plan.effective?.label) "（${plan.reason}）" else ""
        plan.effective == null -> plan.reason + "，下载后才能变声"
        plan.reason.isNotEmpty() -> plan.reason
        else -> "开始变声时用 ${plan.effective?.label}"
    }

    /** 最想用的那个手机里没有：就在这里能补上。 */
    fun pitchToFetch(plan: F0Plan, ready: Set<F0Core>): NativeBaseModels.Kind? = plan.order.first().takeIf { it !in ready }?.kind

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

    const val EAR = "流式新耳朵（极速版）"

    /** 普通设置里只有开和关：开 = 用它出声，关 = 照旧。「只对照」只在开发者选项里选，这里看着是关的，由 [earNote] 说明。 */
    fun earOn(mode: StreamEarMode): Boolean = mode == StreamEarMode.LIVE

    fun earMode(on: Boolean): StreamEarMode = if (on) StreamEarMode.LIVE else StreamEarMode.OFF

    /** 那一行下面的小字。[ready] = 手机里有模型。开着却用不上、或者正在只对照，都照实说。 */
    fun earNote(ready: Boolean, mode: StreamEarMode, tierPref: String): String = when {
        !ready -> "识别说话内容的新模型，还在试用，不下载也能变声"
        mode == StreamEarMode.SHADOW -> "现在是「只对照」：出声的还是原来的，更费电"
        mode == StreamEarMode.OFF -> "还在试用，只配「标准」档，用不上时自动用原来的"
        StreamListener.unfit(Tier.fromPref(tierPref), StreamEar.WIDTH) != null -> "现在这一档用不上它，换回「标准」才生效"
        else -> "下次开始变声时生效，用不上时自动用原来的"
    }

    fun earDownload(): String = "下载 ${MissingModels.megabytes(listOf(NativeBaseModels.Kind.STREAM_EAR))} MB"
}
