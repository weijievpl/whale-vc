/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 底栏的页面（纯 JVM，可单测）。[auditKey] 是界面巡检截图用的稳定名字：只跟页面走，不跟底栏里的次序走，
 * 以后增减席位也不会把工坊拍成设置。
 */
internal enum class GlassTab(val label: String, val auditKey: String) {
    BUS("总线", "bus"),
    MODEL("音色", "model"),
    RACK("机架", "rack"),
    WORKSHOP("工坊", "workshop"),
    SETTINGS("设置", "settings"),
    ;

    companion object {
        /** 离线转换关掉时底栏退回四席，不留一个点进去什么都做不了的工坊（零假功能）。 */
        fun shown(workshop: Boolean): List<GlassTab> = entries.filter { workshop || it != WORKSHOP }

        /** 底栏的席位。 */
        val visible: List<GlassTab> = shown(OfflineConvertFeature.ENTRY_VISIBLE && OfflineConvertFeature.OWN_SEAT)

        /** 能打开的页面：底栏席位在前；没有自己一席的工坊排在最后，只由总线的入口卡打开。 */
        fun pages(seats: List<GlassTab>, busCard: Boolean): List<GlassTab> = if (busCard) seats + WORKSHOP else seats

        val reachable: List<GlassTab> = pages(visible, OfflineConvertFeature.busCardVisible())
    }
}
