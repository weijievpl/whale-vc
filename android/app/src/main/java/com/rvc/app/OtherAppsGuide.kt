/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/** 在别的应用里用变声之前，手机上现在是什么情况。都是现查的，不记在哪儿。 */
internal data class OtherAppsFacts(
    val sdk: Int,
    val rooted: Boolean,
    val installed: Boolean,
    val running: Boolean,
    val allowed: Boolean,
    /** 授权了也用不了的原因（比如系统不让它接管麦克风）；没有为 null。 */
    val blocked: String? = null,
    val notifications: Boolean = true,
    val background: Boolean = true,
)

/** 「用到微信 / QQ / 游戏」要做的事（纯 JVM）：一次只让人做眼下这一步。 */
internal object OtherAppsGuide {
    enum class Step(val title: String, val action: String) {
        INSTALL("装上 Shizuku", "去下载"),
        START("让 Shizuku 跑起来", "打开 Shizuku"),
        ALLOW("允许鲸变使用", "授权"),
    }

    /** 建议给的两项，不给也能用。 */
    enum class Extra(val title: String, val note: String) {
        NOTIFICATIONS("通知", "变声时留在通知栏，随时能停"),
        BACKGROUND("后台不受限制", "切到别的应用时，变声不容易被系统停掉"),
    }

    fun ready(facts: OtherAppsFacts): Boolean = facts.rooted || (facts.allowed && facts.blocked == null)

    /** 授权在就说明前两步都做过；Shizuku 换了别的启动方式时也不误报。 */
    fun done(step: Step, facts: OtherAppsFacts): Boolean = when (step) {
        Step.INSTALL -> facts.installed || facts.running || facts.allowed
        Step.START -> facts.running || facts.allowed
        Step.ALLOW -> facts.allowed
    }

    /** 眼下该做哪一步；都做完了，或者有 Root 用不着 Shizuku，返回 null。 */
    fun next(facts: OtherAppsFacts): Step? = if (facts.rooted) null else Step.entries.firstOrNull { !done(it, facts) }

    fun missingExtras(facts: OtherAppsFacts): List<Extra> = buildList {
        if (!facts.notifications) add(Extra.NOTIFICATIONS)
        if (!facts.background) add(Extra.BACKGROUND)
    }

    fun headline(facts: OtherAppsFacts): String = when {
        facts.rooted -> "手机有 Root，可以直接用"
        ready(facts) -> "都准备好了"
        facts.blocked != null && facts.allowed -> "这台手机暂时用不了"
        else -> "还差 ${Step.entries.count { !done(it, facts) }} 步"
    }

    fun note(step: Step, facts: OtherAppsFacts): String = when (step) {
        Step.INSTALL -> "一个免费的开源工具，让鲸变不用 Root 也能接上别的应用的麦克风"
        Step.START -> when {
            facts.sdk >= WIRELESS_SDK -> "在 Shizuku 里选「通过无线调试启动」，照它的提示做。手机重启后要再做一次"
            else -> "这台手机的系统没有无线调试，要用电脑连数据线启动。手机重启后要再做一次"
        }
        Step.ALLOW -> "点授权，在弹出的窗口里选「始终允许」"
    }

    /** 无线调试从 Android 11 开始有。 */
    const val WIRELESS_SDK = 30
    const val DOWNLOAD_URL = "https://shizuku.rikka.app/download/"
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
}
