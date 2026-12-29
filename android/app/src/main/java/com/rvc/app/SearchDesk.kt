/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 社区搜索框现在的样子。 */
internal data class SearchView(
    val text: String = "",
    /** 中文输入法还在拼，字没选定。 */
    val composing: Boolean = false,
    /** 正在打字、挑联想：搜到的那份先收起来，东西还在。 */
    val open: Boolean = false,
    /** 筛选那几排摊开着。 */
    val panel: Boolean = false,
    /** [text] 拆出来的条件。[SearchIntent.text] 和 [text] 不一样时，是还没拆完。 */
    val intent: SearchIntent = SearchIntent(),
    val edits: WishEdits = WishEdits(),
    val rows: List<Suggestion> = emptyList(),
    val past: SearchHistory.Kept = SearchHistory.Kept(),
    /** 框里这几个字是点常用词填进来的，不是打的。 */
    val chip: Boolean = false,
) {
    /** 条件和联想说的就是框里这几个字。对不上的时候点了不算。 */
    val settled: Boolean get() = !composing && intent.text == text

    /** 框里空着时摆出来的搜过的词。 */
    val before: List<SearchHistory.Entry> get() = if (open && text.isBlank()) past.entries else emptyList()

    /** 有东西要摆在搜索框下面，底下那份列表让一让。 */
    val busy: Boolean get() = open && (text.isNotBlank() || panel || before.isNotEmpty())
}

/**
 * 社区搜索框的状态（纯 JVM）。打字、删条件、挑联想、看历史，全在手机里算，这里碰不到网络；
 * 只有 [search]、[choose] 才把当时的字和条件定成一份 [SearchOrder] 交给 [send]。
 *
 * 只在 [scope] 那一个线程上改状态；拆句子、查联想在 [work] 上算，读写历史在 [disk] 上排队做。
 * 每次改字都取消上一次还没算完的，迟到的结果写不进来。
 */
internal class SearchDesk(
    private val scope: CoroutineScope,
    private val history: SearchHistory,
    /** [order] 为 null 的是链接、常用词或者空着点的搜索，照 [text] 去办。 */
    private val send: (text: String, order: SearchOrder?) -> Unit,
    /** 联想、清空这些替人改了字，写回框里。 */
    private val put: (String) -> Unit = {},
    private val notice: (String) -> Unit = {},
    private val reader: () -> SearchReader = { SearchReader.shared },
    private val names: () -> SearchNames = { SearchNames.shared },
    private val work: CoroutineDispatcher = Dispatchers.Default,
    private val disk: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
) {
    private val _view = MutableStateFlow(SearchView())
    val view: StateFlow<SearchView> = _view.asStateFlow()

    private var thinking: Job? = null

    /** 点了搜索，正在把那一刻的字拆开；后面接着打字不耽误它。 */
    private var sending: Job? = null
    private var sent: Pair<String, WishEdits>? = null

    /** 导入卡把词填进来之前，框里原来的样子。 */
    private var aside: SearchView? = null
    private var warming: Job? = null

    /** 词表和历史先备好，打第一个字时不用等。 */
    fun warmUp(): Job = warming ?: scope.launch {
        val past = withContext(disk) { history.read() }
        _view.update { it.copy(past = past) }
        withContext(work) { names() }
        if (thinking?.isActive != true) think(0L)
    }.also { warming = it }

    /** 框里的字变了。输入法还在拼的时候只跟着记，不拆、不猜、不纠错。 */
    fun typed(text: String, composing: Boolean) {
        val was = _view.value
        if (text == was.text && composing == was.composing) return
        _view.update { it.copy(text = text, composing = composing, edits = it.edits.fitting(text), open = true, chip = it.chip && text == it.text) }
        if (composing) thinking?.cancel() else think(REST_MS)
    }

    /** 光标进了搜索框。 */
    fun focused() {
        warmUp()
        if (_view.value.open) return
        _view.update { it.copy(open = true) }
        think(0L)
    }

    /** 收起联想。字、条件和搜到的那份都还在。 */
    fun close() = _view.update { it.copy(open = false, panel = false) }

    /** 别处把字换掉了：导入卡填进来的（[drafting]），或者取消填词还回去的，原来的条件也一起还回去。 */
    fun follow(text: String, drafting: Boolean = false) {
        val now = _view.value
        val back = aside?.takeIf { !drafting && it.text == text }
        aside = if (!drafting) null else aside ?: now
        if (text == now.text) return
        _view.value = (back ?: SearchView(text)).copy(past = now.past, open = false, panel = false)
        think(0L)
    }

    /** 点了常用词：还是问那几句挑好的，不拆成条件。 */
    fun chip(word: String) {
        aside = null
        _view.update { SearchView(word, past = it.past, chip = true) }
        think(0L)
    }

    /** 点了离线精标里的一部作品：就搜这部作品。「索尼克」这种和角色同名的，说的是作品，不是那个角色。 */
    fun ask(title: String) {
        aside = null
        val was = _view.value.text
        scope.launch {
            val heard = withContext(work) { reader().read(title).heard }
            // 这一眨眼的工夫，人已经在打别的了：听他的。
            if (_view.value.text != was) return@launch
            val edits = WishEdits(dropped = heard.mapTo(LinkedHashSet()) { it.drop }, picked = listOf(Wish(WishField.WORK, title, proof = Proof.PICKED)))
            _view.update { SearchView(title, edits = edits, past = it.past) }
            put(title)
            search()
        }
    }

    /** 点了框里的叉：字和条件都清掉。 */
    fun clear() {
        _view.update { SearchView(past = it.past, open = true) }
        put("")
        think(0L)
    }

    fun togglePanel() = _view.update { it.copy(panel = !it.panel) }

    fun drop(wish: Wish) = edit { it.edits.without(wish) }

    fun settle(field: WishField, value: String) = edit { it.edits.settling(field, value, it.intent.heard) }

    fun toggle(field: WishField, value: String) {
        val now = _view.value
        val styles = now.intent.wanted(WishField.STYLE)
        if (field == WishField.STYLE && value !in styles && styles.size >= SearchReader.MOST_STYLES) return notice("风格最多挑 ${SearchReader.MOST_STYLES} 个，先去掉一个")
        edit { it.edits.toggled(field, value, it.intent) }
    }

    /** 恢复自动认出来的：删过的、自己挑的都不算了。 */
    fun restore() = edit { WishEdits(from = it.edits.from) }

    /** 条件动了，只在手机里重算，点了搜索才更新列表。字还没拆完时不接。 */
    private fun edit(change: (SearchView) -> WishEdits) {
        if (!_view.value.settled) return
        _view.update { it.copy(edits = change(it), chip = false) }
        think(0L)
    }

    /** 联想右边的箭头：只填进框里，接着打。 */
    fun fill(row: Suggestion) {
        if (!_view.value.settled) return
        take(row)
        think(0L)
    }

    /** 点了联想那一行：就搜它。 */
    fun choose(row: Suggestion) {
        if (!_view.value.settled) return
        if (row.kind != Suggestion.Kind.RAW) take(row)
        search(raw = row.kind == Suggestion.Kind.RAW)
    }

    private fun take(row: Suggestion) {
        val work = row.target?.takeIf { it.field == WishField.CHARACTER }?.work
        _view.update {
            val edits = if (row.kind == Suggestion.Kind.HISTORY) WishEdits() else if (work == null) it.edits else it.edits.copy(from = it.edits.from + (row.target.value to work))
            it.copy(text = row.words, composing = false, edits = edits.fitting(row.words), open = true, chip = false)
        }
        put(row.words)
    }

    /**
     * 点了搜索，或者键盘上的搜索键。这一刻的字和条件定下来，再怎么改都不影响它。
     * [raw] 是「按原词搜索」：条件都不算。[nameless] 是说到了真人，去掉名字、只按别的条件搜。
     */
    fun search(raw: Boolean = false, nameless: Boolean = false) {
        val now = _view.value
        val text = now.text.trim()
        val words = ModelScopeCatalog.readInput(text) is ModelScopeCatalog.Input.Words
        if ((now.chip && now.edits.none) || !words || (text.isEmpty() && now.edits.none)) {
            close()
            return send(now.text, null)
        }
        // 连着按了两下，还是同一次。
        if (sending?.isActive == true && sent == now.text to now.edits) return
        sending?.cancel()
        sent = now.text to now.edits
        sending = scope.launch {
            val read = withContext(work) { understand(now) }
            show(now, read)
            val intent = if (nameless) read.intent.copy(real = false, left = emptyList()) else read.intent
            val stop = SearchText.stop(intent, raw)
            if (stop != null || (nameless && intent.plain)) {
                _view.update { it.copy(open = true) }
                return@launch notice(stop ?: "去掉名字就没有别的条件了，加一个声线或风格再搜")
            }
            if (_view.value.text == now.text) close()
            send(now.text, SearchOrder(intent, raw))
            // 历史里只有字：点「索尼克」这部作品搜的，下次照字念出来成了那个角色，就不记。
            val works = intent.wanted(WishField.WORK)
            if (!raw && (works.isEmpty() || withContext(work) { reader().read(intent.words).wanted(WishField.WORK) } == works)) keep { history.remember(it, intent) }
        }
    }

    /** 键盘上的搜索键。还在拼字的时候按下的，是在选字，不是要搜。 */
    fun enter() {
        if (!_view.value.composing) search()
    }

    fun forget(entry: SearchHistory.Entry) = later { history.forget(it, entry.words) }
    fun forgetAll() = later { history.clear(it) }
    fun record(on: Boolean) = later { history.turn(it, on) }

    private fun later(change: (SearchHistory.Kept) -> SearchHistory.Kept) {
        scope.launch { keep(change) }
    }

    /** 存着的那份先读出来再改，不会把以前的冲掉。 */
    private suspend fun keep(change: (SearchHistory.Kept) -> SearchHistory.Kept) {
        warmUp().join()
        val next = withContext(disk) { change(history.read()) }
        _view.update { it.copy(past = next) }
    }

    private class Read(val intent: SearchIntent, val rows: List<Suggestion>)

    private fun think(restMs: Long) {
        thinking?.cancel()
        thinking = scope.launch {
            delay(restMs)
            val now = _view.value
            show(now, withContext(work) { understand(now) })
        }
    }

    private fun understand(now: SearchView): Read {
        if (now.text.isBlank() && now.edits.picked.isEmpty()) return Read(SearchIntent(now.text), emptyList())
        // 链接和「作者/仓库名」照原样去找，不当成一句话来拆。
        if (ModelScopeCatalog.readInput(now.text) !is ModelScopeCatalog.Input.Words) return Read(SearchIntent(now.text), emptyList())
        val intent = reader().read(now.text, now.edits)
        return Read(intent, SearchSuggest.rows(intent, names(), now.past.entries))
    }

    private fun show(asked: SearchView, read: Read) = _view.update {
        if (it.text == asked.text && it.edits == asked.edits) it.copy(composing = false, intent = read.intent, rows = read.rows, edits = it.edits.kept(read.intent.heard)) else it
    }

    companion object {
        /** 停下来这么久才去算，连着打的那几个字只算一次。 */
        const val REST_MS = 60L
    }
}

/** 搜索框底下写的那些话（纯 JVM）。 */
internal object SearchText {
    const val REAL = "这里不按真人的名字找音色。请改用音域、声线或风格搜索。"

    /** 筛选里摆的几排。风格挑常说的，别的打字也认得。 */
    val ROWS: List<Pair<WishField, List<String>>> = listOf(
        WishField.SCENE to listOf(SearchWords.TALK, SearchWords.SING, SearchWords.DIVA),
        WishField.RANGE to listOf(SearchWords.FULL_RANGE),
        WishField.GENDER to listOf(SearchWords.FEMALE, SearchWords.MALE, "中性"),
        WishField.VOICE to listOf("萝莉", "少女", "御姐", "少御", "少年", "青年", "大叔", "播音"),
        WishField.STYLE to listOf("温柔", "甜美", "可爱", "元气", "高冷", "慵懒", "空灵", "清亮", "低沉", "磁性", "烟嗓", "搞怪", "古风"),
    )

    /** 现在搜不了的原因；能搜为 null。[raw] 是照原话搜，条件对不对得上都不管。 */
    fun stop(intent: SearchIntent, raw: Boolean): String? = when {
        intent.tooLong -> "一次最多写 ${SearchReader.LONGEST} 个字，删短一点再搜"
        intent.real -> REAL
        raw -> null
        intent.clash.isNotEmpty() -> "${intent.clash.values.first().joinToString("和") { "「$it」" }}对不上，先点一个"
        intent.emptied -> "条件都去掉了，打几个字，或者在筛选里点一个"
        else -> null
    }

    /** 条件和上次搜的不一样了。[order] 是上次搜的那份。 */
    fun changed(order: SearchOrder?, view: SearchView): Boolean =
        view.settled && if (order == null) !view.edits.none else !order.raw && SearchOrder(view.intent.copy(real = false)).key != order.key

    /** 没在打字时，搜索框下面还有没有东西要摆。 */
    fun shows(view: SearchView): Boolean = !view.chip && (view.intent.wishes.isNotEmpty() || view.intent.clash.isNotEmpty() || !view.edits.none)

    /** 摆着的是以前搜到的，说一声；不是为 null。 */
    fun above(view: PlazaView): String? = "这是之前搜到的，再搜一次就换新的。".takeIf { view.aged && !view.starsOpen }

    /** 按「不要」拿掉的有几个。 */
    fun refused(view: PlazaView): String? = if (view.refused > 0) "按「不要」拿掉了 ${view.refused} 个。" else null

    /** 胶囊前面那几个字。 */
    fun lead(sent: Boolean): String = if (sent) "已为你按" else "搜索时按"

    /** 没用上的那几个字；都用上了为 null。英文的会原样带上，不算没用上。 */
    fun unused(intent: SearchIntent): String? =
        if (intent.plain) null else intent.left.filter { !it.latin }.joinToString("、") { "「${it.text}」" }.ifEmpty { null }?.let { "没认出$it，这次不会用上。" }

    /** 为什么是这几个条件：原话怎么说的，和多半是男声还是女声。 */
    fun because(intent: SearchIntent): String? {
        val heard = intent.wishes.filter { it.from >= 0 && it.said != it.value.lowercase() }.map { "「${it.said}」算作${it.value}" }
        val guess = intent.guessedGender?.let { "多半是${it}，${it}往前排" }
        return (heard + listOfNotNull(guess)).joinToString("，").ifEmpty { null }?.plus("。")
    }

    /** 哪一家这次没去问。 */
    fun skipped(plan: SearchPlan?): String? =
        plan?.skipped.orEmpty().joinToString("、") { it.label }.ifEmpty { null }?.let { "$it 上没有对应的说法，这次没去问。" }

    fun found(rows: Int): String = "找到 $rows 条本地建议"
}
