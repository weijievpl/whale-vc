/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 搜索框右边那颗胶囊里选的：搜哪家（null 是几家一起）、怎么排、要不要藏起导入不了的。 */
internal data class PlazaPick(
    val source: CommunitySource? = null,
    val sort: ModelScopeCatalog.SortBy = ModelScopeCatalog.SortBy.DOWNLOADS,
    val onlyUsable: Boolean = true,
) {
    val sources: List<CommunitySource> get() = source?.let(::listOf) ?: CommunitySource.entries

    /** 胶囊上的字。 */
    val label: String get() = "${source?.short ?: ALL} · ${sort.label}"

    companion object {
        const val ALL = "全部"
        const val HIDE = "隐藏不能直接导入的"
        const val HIDE_NOTE = "写着加密的、链接失效的、里面没有音色文件的，还有要去外部网盘下载的"
    }
}

/** 一份搜索结果是按什么搜来的。几样都一样，才算同一份。[smart] 是拆成条件搜的，[words] 就是那些条件（[SearchOrder.key]），少一个条件就是另一份。 */
internal data class PlazaQuery(val words: String, val source: CommunitySource?, val sort: ModelScopeCatalog.SortBy, val smart: Boolean = false) {
    companion object {
        /** 什么都没打、什么都没选时看到的那一份。 */
        val FIRST = PlazaPick().let { PlazaQuery(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY, it.source, it.sort) }
    }
}

/** 留着的一份结果，[at] 是哪一刻问来的。 */
internal data class PlazaHeld(val results: CommunityResults, val at: Long) {
    /** 十分钟内、几家都答上来了的，拿出来直接用；不然先摆出来，人点了搜索才去问新的。 */
    fun fresh(now: Long): Boolean = results.issues.isEmpty() && now - at in 0 until FRESH_MS

    companion object {
        const val FRESH_MS = 10 * 60_000L
    }
}

/** 社区广场现在的样子。 */
internal data class PlazaView(
    val pick: PlazaPick = PlazaPick(),
    /** 上一次真正拿去搜的字；输入框里没搜的半截字不算。null 是还没搜过。 */
    val asked: String? = null,
    val results: CommunityResults = CommunityResults(),
    val searching: Boolean = false,
    val loadingMore: Boolean = false,
    /** 一张都没有时，为什么。 */
    val error: String? = null,
    /** 想换成新的，没连上：摆着的还是以前搜到的那份。 */
    val old: Boolean = false,
    /** 摆着的是十分钟以前搜到的。不替人去换，只说一声。 */
    val aged: Boolean = false,
    /** 眼前这份是按哪几个条件搜的；点常用词、贴链接来的为 null。 */
    val order: SearchOrder? = null,
    /** 收藏的仓库，后收藏的在前。 */
    val stars: List<ModelScopeCatalog.ModelCard> = emptyList(),
    /** 正在看收藏，不是在看搜索结果。 */
    val starsOpen: Boolean = false,
    /** 贴链接直接找到的那一个，等页面打开它。 */
    val direct: ModelScopeCatalog.ModelCard? = null,
    /** [direct] 打开以后，先替他在里面找这个词。 */
    val directWords: String = "",
    /** 点开了哪几位作者折起来的那些，见 [CommunityRanking.crowd]。 */
    val unfolded: Set<String> = emptySet(),
    /** 手机里那份离线精标找到的，不用等网。 */
    val local: LocalHits = LocalHits.NONE,
    /** 离线精标全摆开了，不只头几张。 */
    val localOpen: Boolean = false,
    /** 正在查哪一张离线精标的来源，是它的 [LocalCard.key]。 */
    val visiting: String? = null,
    /** 头一次来，还没替人上过网。 */
    val resting: Boolean = false,
) {
    /** 说了「不要」的先拿掉。 */
    private val wanted: List<ModelScopeCatalog.ModelCard> = if (results.aim.without.isEmpty()) results.cards else results.cards.filterNot(results.aim::refuses)

    private val fused: LocalFusion.Fused = LocalFusion.of(if (starsOpen) emptyList() else local.cards, wanted, pick.onlyUsable)

    /** 离线精标那几张，网上也搜到了的带着网上那张。 */
    val offline: List<LocalShown> get() = fused.shown

    /** 并进 [offline] 里的有几张，下面不再摆。 */
    val merged: Int get() = fused.taken.size

    /** 按「不要」拿掉了几个。 */
    val refused: Int get() = if (starsOpen) 0 else results.cards.size - wanted.size

    /** 能摆的卡片，折起来的也算。指名道姓找来的和自己收藏的，不替人藏。 */
    val listed: List<ModelScopeCatalog.ModelCard> =
        if (starsOpen) stars else wanted.filter { it.key !in fused.taken && (!pick.onlyUsable || results.lanes.isEmpty() || (it.usable && !it.outside)) }

    /** 向每家问的是哪句；不是按条件搜的为 null。 */
    val plan: SearchPlan? = order?.plan(pick.sources)

    /** 还没问过的更宽的说法，点「扩大搜索」才问。 */
    val wider: List<CommunityLane> get() = if (starsOpen) emptyList() else plan?.wider.orEmpty().filter { it !in results.lanes }

    private val crowd = if (starsOpen || results.lanes.isEmpty()) null else CommunityRanking.crowd(listed, asked, unfolded, done = !results.more && results.waiting.isEmpty())

    /** 列表里一张张摆的卡片；折起来的在 [folds] 里。 */
    val cards: List<ModelScopeCatalog.ModelCard> get() = crowd?.cards ?: listed

    /** 哪张卡里还折着同一位作者的别的音色。 */
    val folds: Map<String, CommunityRanking.Fold> get() = crowd?.folds.orEmpty()

    /** 藏起来几个。 */
    val hidden: Int get() = if (starsOpen) 0 else wanted.size - merged - listed.size

    /**
     * 按下载或收藏排的时候，前三名各是第几名。按卡片上的数算，不按摆的位置：晚到的那一家接在后面，也可能排得更前。
     * 只有几张卡、数是 0 或者没给、贴链接找来的，都不排名；底模、软件这些沉底的不占名次。
     */
    val ranks: Map<String, Int> =
        if (starsOpen || results.lanes.isEmpty() || listed.size <= RANKED) emptyMap()
        else listed.filter { number(it) > 0L && CommunityRanking.aside(it) == null }.sortedByDescending(::number).take(RANKED).withIndex().associate { (i, card) -> card.key to i + 1 }

    private fun number(card: ModelScopeCatalog.ModelCard): Long = when (pick.sort) {
        ModelScopeCatalog.SortBy.DOWNLOADS -> card.downloads
        ModelScopeCatalog.SortBy.STARS -> card.likes
        else -> null
    } ?: 0L

    private val starred: Set<String> = stars.mapTo(HashSet()) { it.key }

    fun isStarred(card: ModelScopeCatalog.ModelCard): Boolean = card.key in starred

    private companion object {
        const val RANKED = 3
    }
}

/**
 * 社区广场的搜索、翻页、收藏和留存（纯 JVM）。跟着 ViewModel 走，离开这一页、屏幕转一下都不会没掉。
 *
 * 搜过的先从内存、再从手机里拿出来摆上。只有人点了搜索、点了常用词、换了来源或排序才上网：打字、切走再回来、放久了，都不替人去问。
 * 只在 [scope] 那一个线程上改状态；读写手机里的文件在 [disk] 上排队做。
 */
internal class CommunityPlaza(
    private val scope: CoroutineScope,
    private val shelf: PlazaShelf,
    private val search: suspend (CommunityAsk, ModelScopeCatalog.SortBy) -> ModelScopeCatalog.SearchResult,
    private val look: suspend (source: CommunitySource, owner: String, name: String) -> ModelScopeCatalog.ModelCard?,
    /** 在手机里的离线精标里找，见 [LocalVoices.find]。 */
    private val local: suspend (words: String, order: SearchOrder?, sources: List<CommunitySource>) -> LocalHits = { _, _, _ -> LocalHits.NONE },
    /** 照离线精标记着的地方，去网上找到那一个；没有了为 null。 */
    private val seek: suspend (LocalCard) -> ModelScopeCatalog.ModelCard? = { null },
    private val notice: (String) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val disk: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
) {
    private val _view = MutableStateFlow(PlazaView())
    val view: StateFlow<PlazaView> = _view.asStateFlow()

    /** 正在路上的那一次。换了词、来源或排序就取消它，不让旧请求占着网络，也不让它的结果盖住新的。 */
    private var job: Job? = null

    /** 眼前这份是按什么搜的；贴链接找来的没有。 */
    private var shown: PlazaQuery? = null

    /** 换来源、换排序时接着搜的词，和拆出来的条件（点常用词、贴链接的没有）。 */
    private var words = ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY
    private var order: SearchOrder? = null
    private var warming: Job? = null

    /** 在手机里找离线精标的那一次，和正在查的那个来源。和 [job] 各走各的，谁也不等谁。 */
    private var finding: Job? = null
    private var visit: Job? = null

    /** 眼前是页面自己打开的，还没替人上过网。这时换来源、换排序也不上。 */
    private var untouched = false

    /** 正在找的那个链接，找到后要不要直接打开。中途去看别的了就不打开，免得突然弹出来。 */
    private var opening = false

    /** 收藏一个一个地存：前一个存成了还是撤回了，有了结果再轮到下一个。 */
    private val starring = Mutex()

    private val held: MutableMap<PlazaQuery, PlazaHeld> = object : LinkedHashMap<PlazaQuery, PlazaHeld>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PlazaQuery, PlazaHeld>): Boolean = size > KEEP
    }

    /** 收藏和默认那份列表先从手机里读出来，等真的打开时就不用等。 */
    fun warmUp(): Job = warming ?: scope.launch {
        val (stars, first) = withContext(disk) { shelf.stars() to shelf.list(PlazaQuery.FIRST) }
        _view.update { it.copy(stars = stars) }
        if (first != null && PlazaQuery.FIRST !in held) held[PlazaQuery.FIRST] = first
        if (!shelf.starsWhole) {
            notice(if (stars.isEmpty()) "以前的收藏读不出来，原来的文件给你留着" else "收藏的文件坏过，找回了 ${stars.size} 个，原来的文件也留着")
            // 找回来的重新存好，下次就不用再找；存不成也没关系，原来那份还在。
            if (stars.isNotEmpty()) withContext(disk) { shelf.keepStars(stars) }
        }
    }.also { warming = it }

    /** 切到社区广场。头一次来，摆离线精标和手机里存着的默认那份，不替人上网；不然还是刚才那份。框里打了没搜的字，也不替他搜。 */
    fun enter() {
        warmUp()
        if (_view.value.asked != null) return freshen()
        _view.update { it.copy(asked = ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY) }
        list(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY, null, byHand = false)
    }

    /** 又看到这一页了：东西照旧，放久了的说一声。 */
    fun freshen() {
        val ready = held[shown ?: return] ?: return
        val aged = now() - ready.at !in 0 until PlazaHeld.FRESH_MS
        if (job?.isActive != true) _view.update { it.copy(aged = aged) }
    }

    /** 点了常用词、贴了链接，或者空着就点了搜索。眼前这份再搜一次，就是要新的。 */
    fun submit(typed: String) {
        val text = ModelSearchPolicy.communityQuery(typed)
        // 从收藏那边切回来的，只是想接着看，不算「再搜一次」。
        val again = text == _view.value.asked && order == null && !_view.value.starsOpen
        when (val input = ModelScopeCatalog.readInput(text)) {
            is ModelScopeCatalog.Input.Repo -> {
                _view.update { it.copy(asked = text, starsOpen = false) }
                open(input)
            }
            is ModelScopeCatalog.Input.Words -> begin(text, input.text, null, again)
            ModelScopeCatalog.Input.BadLink -> {
                begin(null)
                _view.update { it.copy(asked = text, starsOpen = false, error = "这个链接不是模型页。要的是 modelscope.cn/models/作者/仓库名，或 huggingface.co/作者/仓库名 这样的。") }
            }
        }
    }

    /** 打字搜的：按 [order] 里的条件，每家先问一句。 */
    fun submit(order: SearchOrder) = begin(order.text.trim().ifEmpty { order.intent.words }, order.key, order, again = order.key == this.order?.key && !_view.value.starsOpen)

    private fun begin(typed: String, text: String, order: SearchOrder?, again: Boolean) {
        // 键盘上连按了两下，还是同一次。
        if (again && _view.value.searching) return
        _view.update { it.copy(asked = typed, starsOpen = false) }
        list(text, order, again)
    }

    fun pick(next: PlazaPick) {
        val was = _view.value.pick
        if (next == was) return
        _view.update { it.copy(pick = next, starsOpen = false, asked = it.asked ?: words) }
        if (next.source != was.source || next.sort != was.sort) list(words, order, byHand = !untouched)
    }

    /** 每家往后翻一页，上次没答上来的也再问一次。 */
    fun more() {
        if (_view.value.results.more) load(_view.value.results)
    }

    /** 只把没答上来的那几家再问一次，别家的不动。 */
    fun retry() {
        val issues = _view.value.results.issues.keys
        if (issues.isNotEmpty()) load(_view.value.results, issues)
    }

    /** 人又去打字了：正在翻的那一页、正在查的来源不要了，已经摆出来的都留着。 */
    fun rest() {
        leave()
        if (!_view.value.loadingMore) return
        job?.cancel()
        _view.update { it.copy(loadingMore = false, results = it.results.copy(waiting = emptySet())) }
    }

    /** 扩大搜索：魔搭和 HuggingFace 各再补一句更宽的，接在后面。 */
    fun widen() {
        val from = _view.value
        val wider = from.wider.toSet()
        if (wider.isNotEmpty()) load(from.results.copy(lanes = from.results.lanes + wider.associateWith { CommunityPage() }), wider)
    }

    private fun load(start: CommunityResults, only: Set<CommunityLane>? = null) {
        val from = _view.value
        if (from.searching || from.loadingMore) return
        val query = shown ?: return
        job?.cancel()
        _view.update { it.copy(loadingMore = true) }
        job = scope.launch {
            // 没拿到的那一路停在原处，按钮还在，可以再点。
            var got = ask(start, query, only)
            // 这一页几乎全是同一位作者折起来的、或者全是藏起来的，列表里没多出几张：替他接着翻，不用一下下点。按条件搜的每点一次只翻一页。
            if (only == null && !query.smart) repeat(EXTRA_PAGES) {
                val now = _view.value.copy(results = got)
                val fresh = now.cards.size - from.cards.size
                if (fresh < ENOUGH && got.cards.size - from.results.cards.size > fresh && got.more && got.issues.isEmpty()) got = ask(got, query)
            }
            _view.update { it.copy(results = got, loadingMore = false, error = if (got.cards.isEmpty()) why(got) else null) }
            keep(query, PlazaHeld(got, held[query]?.at ?: now()))
        }
    }

    /** 点开、收起一位作者折起来的那些。 */
    fun unfold(fold: CommunityRanking.Fold) = _view.update { it.copy(unfolded = if (fold.author in it.unfolded) it.unfolded - fold.author else it.unfolded + fold.author) }

    fun openStars(open: Boolean) {
        if (open) leave()
        _view.update { it.copy(starsOpen = open) }
    }

    /** 不看搜索结果了：贴的链接、点的来源就算后来找到了，也不再替他打开。 */
    fun leave() {
        opening = false
        visit?.cancel()
        _view.update { it.copy(direct = null, directWords = "", visiting = null) }
    }

    fun showLocal(all: Boolean) = _view.update { it.copy(localOpen = all) }

    /** 点了一张离线精标的「查看来源」：现去问那个仓库还在不在，在就打开。正在搜的不受影响。 */
    fun visit(card: LocalCard) {
        if (_view.value.visiting == card.key) return
        visit?.cancel()
        _view.update { it.copy(visiting = card.key) }
        visit = scope.launch {
            val found = try {
                withTimeoutOrNull(CommunityResults.DEADLINE_MS) { Result.success(seek(card)) } ?: Result.failure(IOException("timeout"))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                Result.failure(e)
            }
            currentCoroutineContext().ensureActive()
            _view.update { it.copy(visiting = null, direct = found.getOrNull(), directWords = card.character) }
            val failed = found.exceptionOrNull()
            if (failed != null) notice("${card.source.label}没答上来：${PlainWords.why(failed)}")
            else if (found.getOrNull() == null) notice("${card.source.label}上找不到它了，可能已经删除，${if (card.source == CommunitySource.VOICE_MODELS) "或改了名字" else "或没有公开"}")
        }
    }

    /** 收藏或取消。已经存的那份还没读出来时，等读完再改，不会把以前收藏的冲掉。没存成就退回原样。 */
    fun star(card: ModelScopeCatalog.ModelCard) {
        val ready = warmUp()
        scope.launch {
            ready.join()
            starring.withLock {
                val before = _view.value.stars
                val next = if (before.any { it.key == card.key }) before.filterNot { it.key == card.key } else (listOf(card) + before)
                if (next.size > PlazaShelf.MAX_STARS) return@launch notice("最多收藏 ${PlazaShelf.MAX_STARS} 个，先取消几个不用的")
                _view.update { it.copy(stars = next) }
                if (!withContext(disk) { shelf.keepStars(next) }) {
                    _view.update { it.copy(stars = before) }
                    notice("收藏没能存下来，手机空间可能不够")
                }
            }
        }
    }

    /** 页面来拿该直接打开的那一个，只给一次；这中间不想看了的，拿到的是 null。 */
    fun takeDirect(): ModelScopeCatalog.ModelCard? = _view.value.direct.also { leave() }

    /** 上一次的不要了，从头开始。 */
    private fun begin(next: SearchOrder?) {
        job?.cancel()
        finding?.cancel()
        visit?.cancel()
        shown = null
        untouched = false
        opening = false
        order = next
        _view.update { it.copy(results = CommunityResults(), searching = false, loadingMore = false, error = null, old = false, aged = false, direct = null, directWords = "", unfolded = emptySet(), order = next, local = LocalHits.NONE, localOpen = false, visiting = null, resting = false) }
    }

    /** 按词搜。[force] 是眼前就是这一份、还要再搜一次；[byHand] 为 false 是页面自己打开的，以前搜到的再旧也不去换，没有也不上网。 */
    private fun list(text: String, order: SearchOrder?, force: Boolean = false, byHand: Boolean = true) {
        begin(order)
        untouched = !byHand
        words = text
        val pick = _view.value.pick
        val query = PlazaQuery(text, pick.source, pick.sort, smart = order != null)
        shown = query
        finding = scope.launch {
            val got = local(text, order, pick.sources)
            _view.update { it.copy(local = got) }
        }
        val ready = held[query]
        if (ready != null) show(ready) else _view.update { it.copy(searching = true) }
        if (ready != null && !force && ready.fresh(now())) return
        if (ready != null && !byHand) return _view.update { it.copy(aged = true) }
        job = scope.launch {
            if (ready != null) return@launch renew(query, asked = force)
            val kept = withContext(disk) { shelf.list(query, aim(query)) }
            if (kept == null && !byHand) return@launch _view.update { it.copy(searching = false, resting = true) }
            if (kept == null) return@launch first(query)
            held[query] = kept
            show(kept)
            if (!kept.fresh(now())) if (byHand) renew(query) else _view.update { it.copy(aged = true) }
        }
    }

    private fun show(ready: PlazaHeld) {
        untouched = false
        _view.update { it.copy(results = ready.results, searching = false, error = why(ready.results)) }
    }

    private suspend fun first(query: PlazaQuery) {
        val got = ask(lanes(query), query)
        _view.update { it.copy(results = got, searching = false, error = why(got)) }
        keep(query, PlazaHeld(got, now()))
    }

    /** 再问一遍。眼前的先不动，问到了再换；[asked] 是眼前这份又点了一次搜索，没问到要说一声。 */
    private suspend fun renew(query: PlazaQuery, asked: Boolean = false) {
        val fresh = lanes(query).next(query.sort, deadlineMs = deadline(query)) { search(it, query.sort) }
        currentCoroutineContext().ensureActive()
        if (fresh.cards.isEmpty()) {
            _view.update { it.copy(old = true) }
            if (asked) notice(CommunityCardText.trouble(fresh)?.lineSequence()?.first() ?: "这次没搜到新的，先看之前的")
            return
        }
        val next = _view.value.results.renewed(fresh)
        _view.update { it.copy(results = next, error = null, old = false, aged = false) }
        keep(query, PlazaHeld(next, now()))
    }

    /** 接着 [from] 往后拿一批，到一点摆一点。 */
    private suspend fun ask(from: CommunityResults, query: PlazaQuery, only: Set<CommunityLane>? = null): CommunityResults {
        val mine = currentCoroutineContext()
        val got = from.next(query.sort, deadlineMs = deadline(query), only = only, early = { part -> mine.ensureActive(); _view.update { it.copy(results = part) } }) { search(it, query.sort) }
        mine.ensureActive()
        return got
    }

    private fun sources(query: PlazaQuery) = query.source?.let(::listOf) ?: CommunitySource.entries

    /** 要问的那几路，都还没问。 */
    private fun lanes(query: PlazaQuery): CommunityResults =
        order?.takeIf { query.smart }?.let { CommunityResults.of(it.plan(sources(query)).first, it.aim) } ?: CommunityResults.of(query.words, sources(query))

    private fun aim(query: PlazaQuery): CommunityAim = order?.takeIf { query.smart }?.aim ?: CommunityWords.aim(query.words)

    private fun deadline(query: PlazaQuery): Long = if (query.smart) CommunityResults.DEADLINE_MS else Long.MAX_VALUE

    private suspend fun keep(query: PlazaQuery, ready: PlazaHeld) {
        if (ready.results.cards.isEmpty()) return
        held[query] = ready
        withContext(disk) { shelf.keep(query, ready) }
    }

    /** 一条都没有时才占一张卡说为什么；有结果、只是其中一家没答上来的，写在「加载更多」下面。 */
    private fun why(results: CommunityResults): String? =
        if (results.cards.isNotEmpty()) null else CommunityCardText.trouble(results)
            ?: when {
                _view.value.pick.source == CommunitySource.VOICE_MODELS && CommunityTopic.chinese(words) -> "VoiceModels 上的名字几乎都是英文，换成英文名再搜。"
                _view.value.plan?.wider.orEmpty().any { it !in results.lanes } -> "点「扩大搜索」换个更宽的说法，或者去掉一个条件。"
                else -> "换个词试试。"
            }

    /** 粘贴了链接，或写的是「作者/仓库名」：不用搜，直接找它。链接是哪家的就问哪家，没写明的按选中的来源问。 */
    private fun open(repo: ModelScopeCatalog.Input.Repo) {
        begin(null)
        val repoId = "${repo.namespace}/${repo.name}"
        // 接着去换排序、换来源的话，按这个名字搜。
        words = repo.name
        opening = true
        _view.update { it.copy(searching = true) }
        job = scope.launch {
            // VoiceModels 上没有仓库，只有一个个音色。
            val found = CommunityResults.find(repo.link?.let(::listOf) ?: (_view.value.pick.sources - CommunitySource.VOICE_MODELS), repoId) { source -> look(source, repo.namespace, repo.name) }
            currentCoroutineContext().ensureActive()
            // 哪家都没有这个仓库：不是链接的话，可能本来就是个带斜杠的搜索词。
            if (found.cards.isEmpty() && found.issues.isEmpty() && repo.link == null) return@launch searchInstead(repoId)
            _view.update {
                it.copy(
                    results = found, searching = false, direct = found.cards.singleOrNull()?.takeIf { opening },
                    error = if (found.cards.isNotEmpty()) null else CommunityCardText.trouble(found) ?: "没有这个仓库，可能已经删除，或没有公开。",
                )
            }
        }
    }

    private suspend fun searchInstead(text: String) {
        words = text
        val pick = _view.value.pick
        val query = PlazaQuery(text, pick.source, pick.sort)
        shown = query
        first(query)
    }

    companion object {
        /** 内存里留几份。 */
        const val KEEP = 12

        /** 点一次「加载更多」，至少想多看到几张；不够时最多替他再翻几页。 */
        private const val ENOUGH = 8
        private const val EXTRA_PAGES = 3
    }
}
