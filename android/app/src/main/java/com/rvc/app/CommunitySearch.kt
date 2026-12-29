/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** 社区卡片用的低饱和色，取值在 [GlassPalette.communityInk]。 */
enum class CommunityHue { SLATE, TEAL, AMBER, VIOLET, ROSE, OLIVE }

/** 音色是从哪家搜来的，写在卡片右上角。[short] 写在地方小的胶囊里。 */
enum class CommunitySource(val label: String, val short: String, val hue: CommunityHue) {
    MODELSCOPE("魔搭", "魔搭", CommunityHue.VIOLET),
    HUGGINGFACE("HuggingFace", "HF", CommunityHue.TEAL),

    /** 只登记名字和链接的一家小网站，文件大多在 HuggingFace 上，见 [VoiceModelsCatalog]。 */
    VOICE_MODELS("VoiceModels", "VM", CommunityHue.OLIVE),
}

/**
 * 搜索框下面那排常用词。都是中性的类别，不指名任何作者、角色或仓库。
 *
 * 只拿「女声」去搜，出来的几乎全是把文字念出来的模型，所以真正去问的是 [asked] 里那几句，都带着 RVC。
 * 魔搭上起名有中有英，几句的结果合在一起；HuggingFace 上的名字几乎都是英文，中文去问一个也没有。
 * 作者很少把「游戏」两个字写进名字里，写的是哪个游戏：光问 rvc game 只有两三个，所以连几个常见的作品名一起问（2026-12-27 实测过各有多少）。
 * VoiceModels 只收 RVC 这一类，又只认标题里连着写的一串字：不带 RVC，一次最多问两句，免得一家小网站忙不过来。
 */
enum class CommunityTopic(
    val label: String,
    val word: String,
    private val onModelScope: List<String>,
    private val onHuggingFace: List<String>,
    private val onVoiceModels: List<String>,
) {
    ALL(
        "全部 RVC", ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY,
        listOf(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY), listOf(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY), listOf(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY),
    ),

    // 三种用途。平时聊天用的音色，作者不会特意写明，所以把 RVC 都问来，写着只管唱歌的往后放，见 [CommunityAim]。
    TALK(
        "通用对话", "通用对话",
        listOf(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY), listOf(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY), listOf(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY),
    ),
    SINGING("唱歌翻唱", "唱歌", listOf("RVC 唱歌", "RVC 演唱", "RVC 歌手", "rvc sing"), listOf("rvc sing", "rvc song", "rvc vocal", "rvc utau", "rvc music"), listOf("singer", "vocal")),
    DIVA("虚拟歌姬", CommunityWords.DIVA, listOf("RVC 歌姬", "RVC 唱歌", "rvc vocaloid", "rvc utau", "rvc sing"), listOf("rvc vocaloid", "rvc utau", "rvc sing"), listOf("vocaloid", "utau")),
    FEMALE("女声", "女声", listOf("RVC 女声", "rvc female", "rvc girl"), listOf("rvc female", "rvc girl"), listOf("female", "girl")),
    MALE("男声", "男声", listOf("RVC 男声", "RVC 男", "rvc male", "rvc boy"), listOf("rvc male", "rvc boy", "rvc guy"), listOf("male", "boy")),
    ANIME(
        "动漫", "动漫",
        listOf("RVC 动漫", "RVC 角色", "rvc anime", "rvc vtuber", "rvc hololive"),
        listOf("rvc anime", "rvc character", "rvc cartoon", "rvc vtuber", "rvc hololive"),
        listOf("anime", "vtuber"),
    ),
    GAME(
        "游戏", "游戏",
        listOf("RVC 游戏", "RVC 角色", "RVC 鸣潮", "rvc genshin", "rvc minecraft", "rvc sonic"),
        listOf("rvc game", "rvc character", "rvc genshin", "rvc sonic", "rvc arknights", "rvc valorant"),
        listOf("game", "genshin"),
    ),
    ;

    /** 向这一家真正去问的几句。 */
    fun asked(source: CommunitySource): List<String> = when (source) {
        CommunitySource.MODELSCOPE -> onModelScope
        CommunitySource.HUGGINGFACE -> onHuggingFace
        CommunitySource.VOICE_MODELS -> onVoiceModels
    }

    companion object {
        fun of(words: String?): CommunityTopic? = entries.firstOrNull { it.word.equals(words?.trim(), ignoreCase = true) }

        /**
         * 搜这几个字要向哪几家问哪几句。自己打的「女声」和点胶囊是一回事；[CommunityWords] 认得的换成中英两种写法；别的原样去搜。
         * VoiceModels 上没有中文名字，换不成英文的就不去问它；只选了它一家时照样问，好让人知道是真的没有。
         */
        fun lanes(words: String, sources: List<CommunitySource>): List<CommunityLane> = sources.flatMap { source ->
            val asked = of(words)?.asked(source) ?: CommunityWords.phrases(words, source) ?: when {
                source != CommunitySource.VOICE_MODELS -> listOf(words)
                sources.size > 1 && chinese(words) -> emptyList()
                else -> listOf(CommunityWords.withoutRvc(words))
            }
            asked.map { CommunityLane(source, it) }
        }

        fun chinese(words: String): Boolean = words.any { it in '\u4e00'..'\u9fff' }
    }
}

/** 一路搜索：向哪一家问哪句话。 */
data class CommunityLane(val source: CommunitySource, val phrase: String)

/** 问一次：哪一路、第几页。[cursor] 是对方上一页给的记号，按页码翻的没有。 */
data class CommunityAsk(val lane: CommunityLane, val page: Int, val cursor: String? = null)

/** 几路搜索合成的一份结果（纯 JVM）。哪一路没答上来只算它自己的，不耽误别的。 */
data class CommunityResults(
    val cards: List<ModelScopeCatalog.ModelCard> = emptyList(),
    val lanes: Map<CommunityLane, CommunityPage> = emptyMap(),
    /** 最近一次没答上来的那几路，和对方的原话。 */
    val issues: Map<CommunityLane, String> = emptyMap(),
    /** 还在等哪几家。只有先交出来的那一半结果里有。 */
    val waiting: Set<CommunitySource> = emptySet(),
    /** 搜的人要的是哪一类，新来的每一批照它调先后。 */
    val aim: CommunityAim = CommunityAim.NONE,
) {
    /** 接下来该问哪几路的第几页：还没问过的、后面还有的、上次没答上来的。 */
    val due: List<CommunityAsk>
        get() = lanes.filter { (lane, got) -> got.page == 0 || got.more || lane in issues }.map { (lane, got) -> CommunityAsk(lane, got.page + 1, got.cursor) }

    val more: Boolean get() = due.isNotEmpty()

    /** 往后翻过页。只有一页的不用特意说到底了。 */
    val turned: Boolean get() = lanes.values.any { it.page > 1 }

    /** 一共多少个；几路合着搜、后面还有时说不准，为 null。 */
    val total: Long? get() = lanes.values.singleOrNull()?.total ?: if (more) null else cards.size.toLong()

    /**
     * 该问的几路同时去问，按 [sort] 合成一批接上。[search] 抛出的算那一路没答上来。
     *
     * 等了 [patienceMs] 还有没答的，就不让它拖着大家：已经有的先从 [early] 交出去，剩下的到了再接在后面。
     * 过了 [deadlineMs] 还没答的，算它没答上来。[only] 不为空时只问那几路。
     */
    suspend fun next(
        sort: ModelScopeCatalog.SortBy,
        patienceMs: Long = PATIENCE_MS,
        deadlineMs: Long = Long.MAX_VALUE,
        only: Set<CommunityLane>? = null,
        early: (CommunityResults) -> Unit = {},
        search: suspend (CommunityAsk) -> ModelScopeCatalog.SearchResult,
    ): CommunityResults = coroutineScope {
        val answers = due.filter { only == null || it.lane in only }.associate { ask ->
            ask.lane to async { attempt { withTimeoutOrNull(deadlineMs) { search(ask) } ?: error("timeout") }.getOrElse { ModelScopeCatalog.SearchResult(emptyList(), listOf(it.message ?: it.javaClass.simpleName)) } }
        }
        withTimeoutOrNull(patienceMs) { answers.values.awaitAll() }
        var got = this@CommunityResults
        var left = answers
        while (left.isNotEmpty()) {
            val (done, open) = left.entries.partition { it.value.isCompleted }
            if (done.isNotEmpty()) got = got.plus(done.associate { it.key to it.value.await() }, sort)
            left = open.associate { it.key to it.value }
            if (left.isEmpty()) break
            // 一张新卡片都没有时不必交：页面上还是「正在搜索」。
            if (got.cards != cards) early(got.copy(waiting = left.keys.map { it.source }.toSet()))
            select<Unit> { left.values.forEach { answer -> answer.onJoin { } } }
        }
        got
    }

    /**
     * 同样的词又问了一遍，[fresh] 是问来的头一页，换掉眼前这一份。
     * 已经往后翻过页的，或者这回有一家没答上来、反而变少了的，就不换掉整份：位置不动，只把每张卡上的数字更新一下。
     */
    fun renewed(fresh: CommunityResults): CommunityResults {
        if (!turned && (fresh.issues.isEmpty() || fresh.cards.size >= cards.size)) return fresh
        val latest = fresh.cards.associateBy { it.key }
        return copy(cards = revived(cards.map { latest[it.key] ?: it }, fresh.cards), waiting = emptySet())
    }

    /**
     * 新的一批接在后面，已经摆出来的不挪位置。几路搜到同一个仓库，只留先来的。
     * 同一个文件 HuggingFace 和 VoiceModels 都有、又是一起到的，留 HuggingFace 那张：上面写着下载量和许可。
     * 先来的那张写着链接失效、HuggingFace 上却还有的，换成 HuggingFace 那张，见 [revived]。
     */
    fun plus(batch: Map<CommunityLane, ModelScopeCatalog.SearchResult>, sort: ModelScopeCatalog.SortBy): CommunityResults {
        val (failed, answered) = batch.entries.partition { it.value.failed }
        val found = answered.map { it.value.models }.map { if (sort == ModelScopeCatalog.SortBy.OVERALL) it.sortedByDescending(CommunityRanking::score) else it }
        return CommunityResults(
            cards = once(cards, CommunityRanking.sink(CommunityRanking.aimed(merge(found, sort), aim, sort))),
            lanes = lanes + answered.associate { (lane, result) -> lane to (lanes[lane] ?: CommunityPage()).plus(result) },
            issues = issues - batch.keys + failed.associate { (lane, result) -> lane to result.issues.first() },
            aim = aim,
        )
    }

    companion object {
        /** 一家等这么久还没答，就先把别家的摆出来。 */
        const val PATIENCE_MS = 2_500L

        /** 打字搜的那一次，一家最多等这么久。 */
        const val DEADLINE_MS = 8_000L

        fun of(lanes: List<CommunityLane>, aim: CommunityAim = CommunityAim.NONE) = CommunityResults(lanes = lanes.associateWith { CommunityPage() }, aim = aim)

        /** 搜 [words] 要向这几家问的几路，都还没问。 */
        fun of(words: String, sources: List<CommunitySource>) = of(CommunityTopic.lanes(words, sources), CommunityWords.aim(words))

        /**
         * 指名道姓找一个仓库，几家同时问，没有下一页。[look] 返回 null 是这一家没有，抛出的是没答上来：两回事，分开记。
         * 两家都有同名仓库时都列出来，让用户自己认。
         */
        suspend fun find(
            sources: List<CommunitySource>,
            repoId: String,
            look: suspend (CommunitySource) -> ModelScopeCatalog.ModelCard?,
        ): CommunityResults = coroutineScope {
            val answers = sources.map { source -> async { source to attempt { look(source) } } }.awaitAll()
            CommunityResults(
                cards = answers.mapNotNull { (_, found) -> found.getOrNull() },
                issues = answers.mapNotNull { (source, found) ->
                    found.exceptionOrNull()?.let { CommunityLane(source, repoId) to (it.message ?: it.javaClass.simpleName) }
                }.toMap(),
            )
        }

        /**
         * [shown] 里有 VoiceModels 说链接失效了的，[found] 里原主那边却还好好的同一个：在原来的位置换成原主那张，别的都不动。
         * 不换的话，点不开又被藏起来的那张一直占着，能下的这张永远摆不出来。
         */
        private fun revived(shown: List<ModelScopeCatalog.ModelCard>, found: List<ModelScopeCatalog.ModelCard>): List<ModelScopeCatalog.ModelCard> {
            val (gone, standing) = shown.partition { it.dead }
            if (gone.isEmpty()) return shown
            val seen = standing.flatMapTo(HashSet<String>()) { it.same }
            // 同一个文件登记了两遍、两张都失效的，头一张换掉，后一张拿走。
            val instead = HashMap<String, ModelScopeCatalog.ModelCard?>()
            for (card in found) {
                if (card.source == CommunitySource.VOICE_MODELS || !card.usable || card.same.any(seen::contains)) continue
                val over = gone.filter { old -> old.key !in instead && old.same.any(card.same::contains) }
                over.forEachIndexed { i, old -> instead[old.key] = card.takeIf { i == 0 } }
                if (over.isNotEmpty()) seen.addAll(card.same)
            }
            return shown.mapNotNull { if (it.key in instead) instead[it.key] else it }
        }

        private fun once(before: List<ModelScopeCatalog.ModelCard>, batch: List<ModelScopeCatalog.ModelCard>): List<ModelScopeCatalog.ModelCard> {
            val shown = revived(before, batch)
            val (listed, original) = batch.partition { it.source == CommunitySource.VOICE_MODELS }
            val seen = shown.flatMapTo(HashSet<String>()) { it.same }
            // 先认完原主那边的，再看登记的；摆的先后还照原来的。
            val fresh = (original + listed).filterTo(HashSet<ModelScopeCatalog.ModelCard>()) { card -> card.same.none(seen::contains).also { if (it) seen += card.same } }
            return shown + batch.filter { fresh.remove(it) }
        }

        private suspend fun <T> attempt(ask: suspend () -> T): Result<T> = try {
            Result.success(ask())
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            Result.failure(e)
        }

        /**
         * 每一路自己都排好了：每次从几路的头上挑最靠前的一个，合成一列，不打乱任何一路自己的先后。
         * 综合排序在几路之间没有能比的数，就一路一个轮着来；每一路自己先按 [CommunityRanking.score] 排好。
         */
        internal fun merge(lists: List<List<ModelScopeCatalog.ModelCard>>, sort: ModelScopeCatalog.SortBy): List<ModelScopeCatalog.ModelCard> {
            val at = IntArray(lists.size)
            var turn = 0
            return buildList {
                while (true) {
                    val open = lists.indices.filter { at[it] < lists[it].size }
                    if (open.isEmpty()) break
                    val pick = if (sort == ModelScopeCatalog.SortBy.OVERALL) open.firstOrNull { it >= turn } ?: open.first()
                    else open.maxBy { rank(lists[it][at[it]], sort) }
                    turn = pick + 1
                    add(lists[pick][at[pick]++])
                }
            }
        }

        /** 对方没给这个数的排最后。 */
        private fun rank(card: ModelScopeCatalog.ModelCard, sort: ModelScopeCatalog.SortBy): Long = when (sort) {
            ModelScopeCatalog.SortBy.STARS -> card.likes
            ModelScopeCatalog.SortBy.UPDATED -> card.updatedAtSec
            else -> card.downloads
        } ?: -1L
    }
}

/** 一路搜索已经拿到的结果，一页一页往后接（纯 JVM）。 */
data class CommunityPage(
    val cards: List<ModelScopeCatalog.ModelCard> = emptyList(),
    /** 已经拿到第几页，0 是还没搜。 */
    val page: Int = 0,
    /** 一共搜到多少个；对方没说时为 null。 */
    val total: Long? = null,
    val more: Boolean = false,
    /** 下一页的记号；按页码翻的没有。 */
    val cursor: String? = null,
    /** 拿着去问过的记号。 */
    val asked: Set<String> = emptySet(),
) {
    /**
     * 接上下一页。翻页期间榜单会变，同一个仓库可能又出现一次，只留先来的。
     * 这一页没读懂（[ModelScopeCatalog.SearchResult.failed]）时不该调用：那不是到底了，可以再试。
     */
    fun plus(result: ModelScopeCatalog.SearchResult, pageSize: Int = ModelHubNetwork.SEARCH_PAGE_SIZE): CommunityPage {
        val now = page + 1
        val all = result.total ?: total
        val together = (cards + result.models).distinctBy { it.key }
        val used = if (cursor == null) asked else asked + cursor
        // 一张新的都没有，给的下一页记号又是问过的：再点也是原地打转，这一路就算到底了。
        val stuck = result.next in used && together.size == cards.size
        return CommunityPage(
            cards = together,
            page = now,
            total = all,
            more = !stuck && result.received > 0 && now < LAST_PAGE && when {
                result.last != null -> !result.last
                all != null -> now.toLong() * pageSize < all
                else -> result.received >= pageSize
            },
            cursor = result.next,
            asked = used,
        )
    }

    companion object {
        /** [ModelScopeCatalog.searchRequest] 收的最大页码。 */
        const val LAST_PAGE = 10_000
    }
}

/** 卡片上的一个小标签。 */
internal data class CommunityTag(val text: String, val hue: CommunityHue)

/** 社区卡片上的字（纯 JVM）。对方没给的就不写，不拿 0 充数。 */
internal object CommunityCardText {
    /** 作者自己打的标签里，说明这是什么的那几个。别的（训练框架、数据集）对挑音色没用。 */
    private val KINDS = mapOf(
        "voice-conversion" to "变声", "voice-changer" to "变声", "singing-voice-conversion" to "唱歌", "singing" to "唱歌",
    )
    private val RVC = Regex("rvc", RegexOption.IGNORE_CASE)
    private val V2 = Regex("rvc[ _.-]*v?2(?![0-9])|(?<![a-z0-9])v2(?![a-z0-9])", RegexOption.IGNORE_CASE)
    private const val INTRO_LIMIT = 160

    /** 点了不是在鲸变里下，是去浏览器。 */
    const val OUTSIDE = "外部网盘·打开原页"
    private const val LICENSE_LIMIT = 24
    private const val MAX_KINDS = 3

    /** 标题下面那行：共多少个，还是只列出了一部分。[shown] 是摆出来的个数，藏起来的不算在里面。 */
    fun found(results: CommunityResults, searching: Boolean, shown: Int = results.cards.size): String {
        val total = results.total
        return when {
            searching && results.cards.isEmpty() -> "正在搜索…"
            results.cards.isEmpty() -> if (results.issues.isEmpty()) "没有搜到" else "这次没搜成"
            results.waiting.isNotEmpty() -> "先列出 $shown 个，还在等${names(results.waiting)}"
            total != null -> "共 ${total - (results.cards.size - shown)} 个搜索结果"
            else -> "先列出 $shown 个，往下还有"
        }
    }

    /** 社区广场页头那行。 */
    fun header(view: PlazaView): String =
        if (view.starsOpen) "收藏了 ${view.stars.size} 个仓库" else if (view.resting) "还没有搜索" else found(view.results, view.searching, view.listed.size + view.merged)

    /** 哪一家没答上来、为什么；都答了为 null。 */
    fun trouble(results: CommunityResults): String? = results.issues.entries.groupBy { it.key.source }.toSortedMap()
        .map { (source, said) -> "${names(setOf(source))}没搜成：${PlainWords.reason(said.first().value)}" }
        .joinToString("\n").ifEmpty { null }

    /**
     * 按用途找的时候，列表上面那行：什么在前，什么在后。[shown] 是真摆出来的那些，藏起来的不算。
     * 里面没有写着这一类的，就不说优先摆了它；几样一起打、唱歌的并没有往后放的（「全音域 唱歌」），也不说。
     */
    fun scene(results: CommunityResults, shown: List<ModelScopeCatalog.ModelCard> = results.cards): String? {
        val scene = results.aim.scene?.takeIf { shown.isNotEmpty() } ?: return null
        val hits = shown.any { scene.label in CommunityWords.labels(it) }
        val singingLast = listOf(CommunityAim.Scene.SINGING, CommunityAim.Scene.DIVA).all { (results.aim.weights[it.label] ?: 0) < 0 }
        return when (scene) {
            CommunityAim.Scene.FULL_RANGE -> "${if (hits) "写着全音域的排在最前" else "已优先展示通用对话音色"}，纯歌唱、虚拟歌姬音色已后置。".takeIf { singingLast }
            CommunityAim.Scene.TALK -> "已优先展示通用对话音色，纯歌唱、虚拟歌姬音色已后置。"
            CommunityAim.Scene.SINGING -> "已优先展示唱歌翻唱音色。".takeIf { hits }
            CommunityAim.Scene.DIVA -> "已优先展示虚拟歌姬音色。".takeIf { hits }
        }
    }

    /** 折起来的那一位作者，卡片底下那颗胶囊上写的。 */
    fun fold(fold: CommunityRanking.Fold): String = if (fold.open) "收起这位作者的另外 ${fold.count} 个" else "这位作者还有 ${fold.count} 个"

    /** 框里先摆了一批，底下还有 [left] 个没摆。 */
    fun foldMore(left: Int): String = if (left > CommunityRanking.BOX) "再看 ${CommunityRanking.BOX} 个，还剩 $left 个" else "再看剩下的 $left 个"

    /** 框里一个音色只写一行：能不能用、出自哪、多少人下过。名字上面有，许可点开再看；什么都没有的为 null。 */
    fun brief(card: ModelScopeCatalog.ModelCard, dated: Boolean = false): String? =
        tags(card, dated).dropLast(1).map { it.text }.filterNot { it.startsWith("RVC") }.joinToString(" · ").ifEmpty { null }

    /** 藏起来的有几个、为什么；没有这样的为 null。 */
    fun hidden(view: PlazaView): String? =
        if (view.hidden > 0) "${if (view.cards.isEmpty()) "搜到的" else "另有"} ${view.hidden} 个没列出来：写着加密、原来的链接失效了、里面没有能导入的文件，或者要去外部网盘下载。想看就在筛选里关掉「${PlazaPick.HIDE}」。" else null

    /** 简介是外文的：几乎没有中文，又不是只有一两个词。只有这样的才在下面补一行中文，见 [IntroHints]。 */
    fun foreign(card: ModelScopeCatalog.ModelCard): Boolean {
        // 那一家的这一行是鲸变自己写的。
        val said = intro(card)?.takeIf { card.source != CommunitySource.VOICE_MODELS } ?: return false
        val chinese = said.count { it in '\u4e00'..'\u9fff' }
        val letters = said.count { it.isLetter() } - chinese
        return letters >= 12 && chinese * 4 < letters
    }

    private fun names(sources: Set<CommunitySource>): String {
        val all = sources.sorted().map { "「${it.label}」" }
        return if (all.size < 2) all.joinToString("") else all.dropLast(1).joinToString("、") + "和" + all.last()
    }

    /** 简介压成一段平常的字：去掉网页标签、Markdown 记号和换行。没写，或者只是把名字抄了一遍，返回 null。 */
    fun intro(card: ModelScopeCatalog.ModelCard): String? {
        val plain = card.description.orEmpty()
            .replace(Regex("<[^>]{1,300}>"), " ")
            .replace(Regex("!?\\[([^\\[\\]]*)\\]\\([^()]*\\)"), "$1")
            .replace(Regex("[#*`|]+|(?:^|\\s)(?:>|-{2,}|={2,})(?=\\s|$)"), " ")
            .replace(Regex("\\s+"), " ").trim()
        return plain.take(INTRO_LIMIT).takeIf { it.isNotEmpty() && it != card.name && it != card.displayName }
    }

    /** 是哪一代 RVC，名字和标签里都没提的为 null。 */
    private fun generation(card: ModelScopeCatalog.ModelCard): String? {
        val said = "${card.name} ${card.displayName.orEmpty()} ${card.tags.joinToString(" ")}"
        return if (!RVC.containsMatchIn(said)) null else if (V2.containsMatchIn(said)) "RVC v2" else "RVC"
    }

    /** 小标签：能不能用、是什么、多少人下过和收藏过、什么许可；按更新时间排的时候（[dated]）再写上哪天更新的。 */
    fun tags(card: ModelScopeCatalog.ModelCard, dated: Boolean = false, zone: ZoneId = ZoneId.systemDefault()): List<CommunityTag> = buildList {
        if (card.needsAccount) add(CommunityTag("要登录才能下", CommunityHue.AMBER))
        if (card.dead) add(CommunityTag("原来的链接失效了", CommunityHue.AMBER))
        if (card.locked) add(CommunityTag("加密，导入不了", CommunityHue.AMBER))
        else if (!card.usable && !card.dead) add(CommunityTag("没有能导入的文件", CommunityHue.AMBER))
        if (card.outside) add(CommunityTag(OUTSIDE, CommunityHue.AMBER))
        CommunityRanking.aside(card)?.label?.let { add(CommunityTag(it, CommunityHue.AMBER)) }
        val made = generation(card)
        made?.let { add(CommunityTag(it, CommunityHue.OLIVE)) }
        CommunityRanking.badges(card).forEach { add(CommunityTag(it, CommunityHue.VIOLET)) }
        // 认得出是哪个角色的，写上全名的出处，就不用再写一遍「原神」这样的短名了。
        val works = VoiceTitles(card).ofRepo().tags
        addAll(works)
        (CommunityWords.labels(card) + card.tags.mapNotNull { KINDS[it.lowercase(Locale.ROOT)] })
            .distinct().filterNot { kind -> kind == made || works.any { kind in it.text || (kind == CommunityWords.DIVA && it.text == "虚拟歌手") } }
            .take(if (made == null) MAX_KINDS else MAX_KINDS - 1).forEach { add(CommunityTag(it, CommunityHue.OLIVE)) }
        if (card.inside?.contains(ModelScopeCatalog.FileKind.ZIP) == true) add(CommunityTag("含 .zip", CommunityHue.VIOLET))
        if (card.downloads != null || card.likes != null) add(CommunityTag(stats(card), CommunityHue.SLATE))
        if (dated && card.updatedAtSec != null) add(CommunityTag(updated(card, zone), CommunityHue.ROSE))
        val said = card.license?.trim().orEmpty()
        add(
            when {
                said.isEmpty() -> CommunityTag("没写许可", CommunityHue.AMBER)
                said.equals("other", ignoreCase = true) -> CommunityTag("许可见仓库", CommunityHue.AMBER)
                else -> CommunityTag(if (said.length > LICENSE_LIMIT) said.take(LICENSE_LIMIT) + "…" else said, CommunityHue.TEAL)
            },
        )
    }

    fun count(n: Long): String = when {
        n < 10_000L -> n.toString()
        else -> String.format(Locale.ROOT, "%.1f", n / 1_000 / 10.0).removeSuffix(".0") + " 万"
    }

    /** 魔搭给的是一共下载了多少次，HuggingFace 给的是最近 30 天的，写清楚，免得拿来直接比。 */
    private fun downloads(card: ModelScopeCatalog.ModelCard): String? = card.downloads?.let {
        (if (card.source == CommunitySource.HUGGINGFACE) "近 30 天下载 " else "下载 ") + count(it)
    }

    fun stats(card: ModelScopeCatalog.ModelCard): String =
        listOfNotNull(downloads(card), card.likes?.let { "收藏 ${count(it)}" }).joinToString(" · ").ifEmpty { "没有下载数据" }

    fun updated(card: ModelScopeCatalog.ModelCard, zone: ZoneId = ZoneId.systemDefault()): String =
        card.updatedAtSec?.let { "${Instant.ofEpochSecond(it).atZone(zone).toLocalDate()} 更新" } ?: "更新时间没写明"

    fun license(card: ModelScopeCatalog.ModelCard): String {
        val said = card.license?.trim().orEmpty()
        return "许可：" + when {
            said.isEmpty() -> "没写明，请自己确认"
            said.equals("other", ignoreCase = true) -> "其他，见仓库说明"
            else -> said
        }
    }

    /** 仓库页标题下面那一行：来源 · 作者 · 许可。 */
    fun origin(card: ModelScopeCatalog.ModelCard): String {
        val said = card.license?.trim().orEmpty()
        return listOf(card.source.label, card.by, if (said.isEmpty()) "许可未注明" else if (said.equals("other", ignoreCase = true)) "许可见原页" else said).joinToString(" · ")
    }
}
