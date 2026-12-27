/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/** 音色页停在哪：看的是哪一段、各自打了什么字、各自滚到哪。跟着 ViewModel 走，页面重建后还在原处。 */
internal class LibraryPlace {
    var tab by mutableIntStateOf(ModelSearchPolicy.MINE)

    /** 两个标签各记各的搜索词：「我的音色」边打边筛，「社区广场」按它去搜（留空则搜默认词）。 */
    var queries by mutableStateOf(ModelSearchPolicy.Queries())

    /** 滚到了第几个、又往下多少像素。 */
    data class Spot(val index: Int = 0, val offset: Int = 0)

    private val spots = HashMap<Int, Spot>()

    fun spot(tab: Int): Spot = spots[tab] ?: Spot()

    fun leave(tab: Int, spot: Spot) {
        spots[tab] = spot
    }
}

/** 两段各滚各的；页面拆掉时把位置记回 [place]。只记数字，不把界面上的东西留在 ViewModel 里。 */
@Composable
internal fun rememberLibraryGrid(place: LibraryPlace): LazyGridState {
    val grids = remember(place) { ModelSearchPolicy.TABS.indices.map { tab -> place.spot(tab).let { LazyGridState(it.index, it.offset) } } }
    DisposableEffect(grids) {
        onDispose { grids.forEachIndexed { tab, grid -> place.leave(tab, LibraryPlace.Spot(grid.firstVisibleItemIndex, grid.firstVisibleItemScrollOffset)) } }
    }
    return grids[place.tab]
}
