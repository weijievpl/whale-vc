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

/** 社区卡片用的低饱和色，取值在 [GlassPalette.communityInk]。 */
enum class CommunityHue { SLATE, TEAL, AMBER, VIOLET, ROSE, OLIVE }

/** 音色是从哪家搜来的，写在卡片右上角。 */
enum class CommunitySource(val label: String, val hue: CommunityHue) {
    MODELSCOPE("魔搭", CommunityHue.VIOLET),
}

/**
 * 搜索框下面那排常用词。都是中性的类别，不指名任何作者、角色或仓库。
 *
 * 只拿「女声」去搜，出来的几乎全是把文字念出来的模型，所以真正去问的是 [asked] 里那几句，都带着 RVC；
 * 上传的人起名有中有英，几句的结果合在一起。
 */
enum class CommunityTopic(val label: String, val word: String, val asked: List<String>) {
    ALL("全部 RVC", ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY, listOf(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY)),
    FEMALE("女声", "女声", listOf("RVC 女声", "rvc female", "rvc girl")),
    MALE("男声", "男声", listOf("RVC 男声", "rvc male", "rvc boy")),
    ANIME("动漫", "动漫", listOf("RVC 动漫", "rvc anime", "RVC 角色")),
    GAME("游戏", "游戏", listOf("RVC 游戏", "rvc game", "RVC 角色")),
    SINGING("唱歌", "唱歌", listOf("RVC 唱歌", "rvc sing", "RVC 演唱")),
    ;

    companion object {
        fun of(words: String?): CommunityTopic? = entries.firstOrNull { it.word.equals(words?.trim(), ignoreCase = true) }

        /** 搜这几个字要问哪几句。自己打的「女声」和点胶囊是一回事；别的词原样去搜。 */
        fun phrases(words: String): List<String> = of(words)?.asked ?: listOf(words)
    }
}

/** 一路搜索：拿哪句话去问。 */
data class CommunityLane(val phrase: String)

/** 几路搜索合成的一份结果（纯 JVM）。哪一路没答上来只算它自己的，不耽误别的。 */
data class CommunityResults(
    val cards: List<ModelScopeCatalog.ModelCard> = emptyList(),
    val lanes: Map<CommunityLane, CommunityPage> = emptyMap(),
    /** 最近一次没答上来的那几路，和对方的原话。 */
    val issues: Map<CommunityLane, String> = emptyMap(),
) {
    /** 接下来该问哪几路的第几页：还没问过的、后面还有的、上次没答上来的。 */
    val due: List<Pair<CommunityLane, Int>>
        get() = lanes.filter { (lane, got) -> got.page == 0 || got.more || lane in issues }.map { (lane, got) -> lane to got.page + 1 }

    val more: Boolean get() = due.isNotEmpty()

    /** 往后翻过页。只有一页的不用特意说到底了。 */
    val turned: Boolean get() = lanes.values.any { it.page > 1 }

    /** 一共多少个；几路合着搜、后面还有时说不准，为 null。 */
    val total: Long? get() = lanes.values.singleOrNull()?.total ?: if (more) null else cards.size.toLong()

    /** 该问的几路同时去问，都有了结果再一起接上。[search] 抛出的算那一路没答上来。 */
    suspend fun next(
        sort: ModelScopeCatalog.SortBy,
        search: suspend (CommunityLane, Int) -> ModelScopeCatalog.SearchResult,
    ): CommunityResults = coroutineScope {
        val answers = due.map { (lane, page) ->
            async {
                lane to try {
                    search(lane, page)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Exception) {
                    ModelScopeCatalog.SearchResult(emptyList(), listOf(e.message ?: e.javaClass.simpleName))
                }
            }
        }
        plus(answers.awaitAll().toMap(), sort)
    }

    /** 新的一批接在后面，已经摆出来的不挪位置。几路搜到同一个仓库，只留先来的。 */
    fun plus(batch: Map<CommunityLane, ModelScopeCatalog.SearchResult>, sort: ModelScopeCatalog.SortBy): CommunityResults {
        val (failed, answered) = batch.entries.partition { it.value.failed }
        return CommunityResults(
            cards = (cards + merge(answered.map { it.value.models }, sort)).distinctBy { it.source to it.repoId },
            lanes = lanes + answered.associate { (lane, result) -> lane to (lanes[lane] ?: CommunityPage()).plus(result) },
            issues = issues - batch.keys + failed.associate { (lane, result) -> lane to result.issues.first() },
        )
    }

    companion object {
        fun of(phrases: List<String>) = CommunityResults(lanes = phrases.associate { CommunityLane(it) to CommunityPage() })

        /** 指名道姓找到的一个仓库，没有下一页。 */
        fun single(card: ModelScopeCatalog.ModelCard?) = CommunityResults(cards = listOfNotNull(card))

        /**
         * 每一路自己都排好了：每次从几路的头上挑最靠前的一个，合成一列，不打乱任何一路自己的先后。
         * 综合排序没有能比的数，就一路一个轮着来。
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
) {
    /**
     * 接上下一页。翻页期间榜单会变，同一个仓库可能又出现一次，只留先来的。
     * 这一页没读懂（[ModelScopeCatalog.SearchResult.failed]）时不该调用：那不是到底了，可以再试。
     */
    fun plus(result: ModelScopeCatalog.SearchResult, pageSize: Int = ModelHubNetwork.SEARCH_PAGE_SIZE): CommunityPage {
        val now = page + 1
        val all = result.total ?: total
        return CommunityPage(
            cards = (cards + result.models).distinctBy { it.repoId },
            page = now,
            total = all,
            more = result.received > 0 && now < LAST_PAGE && if (all != null) now.toLong() * pageSize < all else result.received >= pageSize,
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
        "rvc" to "RVC", "voice-conversion" to "变声", "voice-changer" to "变声", "singing-voice-conversion" to "唱歌", "singing" to "唱歌",
    )
    private const val INTRO_LIMIT = 160
    private const val LICENSE_LIMIT = 24

    /** 标题下面那行：共多少个，还是只列出了一部分。 */
    fun found(results: CommunityResults, searching: Boolean): String {
        val total = results.total
        return when {
            searching && results.cards.isEmpty() -> "正在搜索…"
            results.cards.isEmpty() -> if (results.issues.isEmpty()) "没有搜到" else "这次没搜成"
            total != null -> "共 $total 个搜索结果"
            else -> "先列出 ${results.cards.size} 个，往下还有"
        }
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

    /** 小标签：是什么、多少人下过、多少人收藏、什么时候更新、什么许可。 */
    fun tags(card: ModelScopeCatalog.ModelCard, zone: ZoneId = ZoneId.systemDefault()): List<CommunityTag> = buildList {
        card.tags.mapNotNull { KINDS[it.lowercase(Locale.ROOT)] }.distinct().take(2).forEach { add(CommunityTag(it, CommunityHue.OLIVE)) }
        card.downloads?.let { add(CommunityTag("下载 ${count(it)}", CommunityHue.SLATE)) }
        card.likes?.let { add(CommunityTag("收藏 ${count(it)}", CommunityHue.ROSE)) }
        if (card.updatedAtSec != null) add(CommunityTag(updated(card, zone), CommunityHue.SLATE))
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

    fun stats(card: ModelScopeCatalog.ModelCard): String =
        listOfNotNull(card.downloads?.let { "下载 ${count(it)}" }, card.likes?.let { "收藏 ${count(it)}" }).joinToString(" · ").ifEmpty { "没有下载数据" }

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
}
