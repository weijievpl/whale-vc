/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

/** 灵动岛此刻该是什么样子。 */
internal enum class IslandPresence { HIDDEN, CAPSULE, PANEL }

/** 该不该出现、以什么样子出现（纯 JVM，可单测；T-120）。总开关、权限、展开状态和前后台只在这里合成一次。 */
internal object IslandPresencePolicy {
    /** 「在鲸变应用内自动隐藏灵动岛」，默认开启。 */
    const val KEY_AUTO_HIDE = "auto_hide_in_app"
    const val AUTO_HIDE_DEFAULT = true

    /**
     * 展开优先于自动隐藏：在鲸变里按音量键唤出控制台是用户当场的意思，照样打开；收起之后再回到隐藏。
     */
    fun target(
        floating: Boolean,
        canDrawOverlays: Boolean,
        mode: IslandTriggerMode,
        expanded: Boolean,
        autoHideInApp: Boolean,
        inApp: Boolean,
    ): IslandPresence = when {
        !IslandTriggerPolicy.shouldShowVisibleOverlay(floating, canDrawOverlays, mode, expanded) -> IslandPresence.HIDDEN
        expanded -> IslandPresence.PANEL
        autoHideInApp && inApp -> IslandPresence.HIDDEN
        else -> IslandPresence.CAPSULE
    }

    /** 回到鲸变的那一刻，还展开着的控制台也一起收走。 */
    fun collapseOnReturn(autoHideInApp: Boolean, inApp: Boolean, expanded: Boolean): Boolean =
        autoHideInApp && inApp && expanded
}

/**
 * 从屏幕上现在的样子走到想要的样子，下一步做什么（纯 JVM，可单测；T-120）。
 *
 * 胶囊和控制台各用一扇窗口。胶囊 → 控制台是在胶囊上面挂一扇新窗口；其余的离开都先原地缩回挖孔，缩完再决定留什么。
 * 缩到一半改主意（又点开、又切出去）只是掉头，不重建窗口。
 */
internal object IslandStagePolicy {
    enum class Step { NOTHING, STAY, ATTACH, LEAVE }

    /** [window] 是屏幕上那扇窗口的样子，没有窗口传 null；正在缩回去的也还算在屏幕上。 */
    fun step(window: IslandPresence?, wanted: IslandPresence): Step = when {
        window == null -> if (wanted == IslandPresence.HIDDEN) Step.NOTHING else Step.ATTACH
        window == wanted -> Step.STAY
        window == IslandPresence.CAPSULE && wanted == IslandPresence.PANEL -> Step.ATTACH
        else -> Step.LEAVE
    }

    /** 缩回去之后留下什么：控制台收起后接上胶囊，其余情况什么也不留。 */
    fun afterLeaving(window: IslandPresence, wanted: IslandPresence): IslandPresence =
        if (window == IslandPresence.PANEL && wanted == IslandPresence.CAPSULE) IslandPresence.CAPSULE else IslandPresence.HIDDEN
}
