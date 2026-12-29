/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/** 音色页停在哪：看的是哪一段、各自打了什么字、各自滚到哪。跟着 ViewModel 走，页面重建后还在原处。 */
internal class LibraryPlace(
    /** 社区搜索框里的字被别处换掉了，告诉 [SearchDesk]。[drafting] 是替人填进来、还没搜的。 */
    private val told: (text: String, drafting: Boolean) -> Unit = { _, _ -> },
) {
    var tab by mutableIntStateOf(ModelSearchPolicy.MINE)

    /** 两个标签各记各的搜索词：「我的音色」边打边筛，「社区广场」点了搜索才按它去搜（留空则搜默认词）。 */
    var queries by mutableStateOf(ModelSearchPolicy.Queries())

    /** 从导入成功卡上点来的搜索词，替人填在社区的搜索框里，还没搜。后两样是原来停在哪一段、框里原来写着什么。 */
    data class Draft(val words: String, val tab: Int, val typed: String)

    var draft by mutableStateOf<Draft?>(null)
        private set

    /** 眼前就是那份没搜的：这时一次网也不上。 */
    val drafting: Boolean get() = draft != null && tab == ModelSearchPolicy.COMMUNITY

    /** 页面停稳了，光标该放进搜索框了。 */
    var aiming by mutableStateOf(false)

    /** 从没搜的那份点了搜索：搜出来的是新的一列，从头看起。 */
    internal var fromTop by mutableStateOf(false)

    /** 把 [words] 填进社区的搜索框，等人自己点搜索。连着点两次，要回去还是回到最早那里。 */
    fun draft(words: String) {
        draft = Draft(words, draft?.tab ?: tab, draft?.typed ?: queries[ModelSearchPolicy.COMMUNITY])
        queries = queries.with(ModelSearchPolicy.COMMUNITY, words)
        tab = ModelSearchPolicy.COMMUNITY
        told(words, true)
    }

    /** 刚取消回到社区：原来那份照摆着就行，框里没搜过的字也不替人搜。 */
    private var untouched = false

    /** 不搜了：回到原来那一段，框里还是原来的字。 */
    fun undraft() {
        val was = draft ?: return
        draft = null
        untouched = was.tab == ModelSearchPolicy.COMMUNITY
        queries = queries.with(ModelSearchPolicy.COMMUNITY, was.typed)
        tab = was.tab
        told(was.typed, false)
    }

    /** 人自己点了搜索，或者点了常用词。只有这样才真的去搜，而且只搜一次。[order] 是打字搜的那些条件。 */
    fun search(plaza: CommunityPlaza, words: String, order: SearchOrder? = null) {
        if (draft != null) fromTop = true
        draft = null
        untouched = false
        // 打字搜的，框里本来就是这几个字；点下去以后又接着打的，不给他改回去。
        if (order == null) queries = queries.with(ModelSearchPolicy.COMMUNITY, words)
        told(queries[ModelSearchPolicy.COMMUNITY], false)
        if (order != null) plaza.submit(order) else plaza.submit(words)
    }

    /** 打开这一页、换了一段。[catalog] 是去看官方目录有没有变。框里打了没搜的字，怎么切都不替人搜。 */
    fun open(plaza: CommunityPlaza, catalog: () -> Unit) {
        if (drafting) return
        val still = untouched && tab == ModelSearchPolicy.COMMUNITY && plaza.view.value.asked != null
        untouched = false
        if (still) return
        catalog()
        if (tab == ModelSearchPolicy.COMMUNITY) plaza.enter() else plaza.warmUp()
    }

    /** 从别的页或别的应用回来。 */
    fun back(plaza: CommunityPlaza) {
        if (tab == ModelSearchPolicy.COMMUNITY && !drafting) plaza.freshen()
    }

    /** 滚到了第几个、又往下多少像素。 */
    data class Spot(val index: Int = 0, val offset: Int = 0)

    private val spots = HashMap<Int, Spot>()

    fun spot(tab: Int): Spot = spots[tab] ?: Spot()

    fun leave(tab: Int, spot: Spot) {
        spots[tab] = spot
    }
}

/** 两段各滚各的，没搜的那份另外算，不动搜过的那一段停在哪；页面拆掉时把位置记回 [place]。只记数字，不把界面上的东西留在 ViewModel 里。 */
@Composable
internal fun rememberLibraryGrid(place: LibraryPlace): LazyGridState {
    val grids = remember(place) { ModelSearchPolicy.TABS.indices.map { tab -> place.spot(tab).let { LazyGridState(it.index, it.offset) } } }
    DisposableEffect(grids) {
        onDispose { grids.forEachIndexed { tab, grid -> place.leave(tab, LibraryPlace.Spot(grid.firstVisibleItemIndex, grid.firstVisibleItemScrollOffset)) } }
    }
    LaunchedEffect(place.fromTop) {
        if (!place.fromTop) return@LaunchedEffect
        grids[ModelSearchPolicy.COMMUNITY].scrollToItem(0)
        place.fromTop = false
    }
    val blank = remember(place) { LazyGridState() }
    return if (place.drafting) blank else grids[place.tab]
}
