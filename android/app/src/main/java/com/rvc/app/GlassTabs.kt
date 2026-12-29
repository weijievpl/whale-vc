/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 能打开的页面（纯 JVM，可单测）。底栏只有前三个；机架与工坊没有席位，从「设置 → 更多工具」或相关的卡片打开。
 * [auditKey] 是界面巡检截图用的稳定名字：只跟页面走，不跟底栏里的次序走。
 */
internal enum class GlassTab(val label: String, val auditKey: String) {
    BUS("变声", "bus"),
    MODEL("音色", "model"),
    SETTINGS("设置", "settings"),
    RACK("机架", "rack"),
    WORKSHOP("工坊", "workshop"),
    ;

    companion object {
        /** 底栏的席位。 */
        val visible: List<GlassTab> = listOf(BUS, MODEL, SETTINGS)

        /** 没有席位的页面。离线转换关掉时工坊一起消失，不留一个点进去什么都做不了的入口（零假功能）。 */
        fun tools(workshop: Boolean): List<GlassTab> = if (workshop) listOf(RACK, WORKSHOP) else listOf(RACK)

        /** 能打开的页面：席位在前，工具在后。 */
        val reachable: List<GlassTab> = visible + tools(OfflineConvertFeature.ENTRY_VISIBLE)
    }
}

/**
 * 一路是怎么点进来的（纯 JVM，可单测）。第一项永远是底栏席位，后面是从它打开的工具页；返回就是退掉最后一项。
 * 底栏亮的是 [seat]，所以从哪一席进的机架，哪一席就一直亮着，返回也回到哪一席。
 */
internal data class GlassTrail(val pages: List<GlassTab>) {
    val current: GlassTab get() = pages.last()
    val seat: GlassTab get() = pages.first()
    val canGoBack: Boolean get() = pages.size > 1

    /** 点席位就从头开始；已经在路上的页面退回到它，不叠第二层；打不开的页面不动。 */
    fun open(tab: GlassTab, reachable: List<GlassTab> = GlassTab.reachable): GlassTrail = when {
        tab !in reachable -> this
        tab in GlassTab.visible -> GlassTrail(listOf(tab))
        tab in pages -> GlassTrail(pages.take(pages.indexOf(tab) + 1))
        else -> GlassTrail(pages + tab)
    }

    fun back(): GlassTrail = if (canGoBack) GlassTrail(pages.dropLast(1)) else this

    /** 收起上面盖着的工具页，露出底下那一席。 */
    fun seated(): GlassTrail = if (canGoBack) GlassTrail(listOf(seat)) else this

    /** 转屏、进程被回收以后还认得回来：只记名字，见 [restore]。 */
    fun names(): List<String> = pages.map { it.name }

    companion object {
        val HOME = GlassTrail(listOf(GlassTab.BUS))

        /** 照名字一步步走回去。名字对不上的（换过版本、那一页已经没有了）跳过，一个都不认得就回首页。 */
        fun restore(names: List<String>, reachable: List<GlassTab> = GlassTab.reachable): GlassTrail =
            names.mapNotNull { name -> GlassTab.entries.firstOrNull { it.name == name } }.fold(HOME) { trail, tab -> trail.open(tab, reachable) }

        /** 新页面从哪边滑进来：往里走、往右边的席位走是 1，返回、往左是 -1。 */
        fun direction(from: GlassTrail, to: GlassTrail): Int = when {
            from.seat != to.seat -> if (to.seat > from.seat) 1 else -1
            else -> if (to.pages.size >= from.pages.size) 1 else -1
        }
    }
}
