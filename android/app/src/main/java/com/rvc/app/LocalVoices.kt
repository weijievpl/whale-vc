/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 应用里用的那一份离线精标（纯 JVM）。头一次用到时在后台读好，以后都是它；下载到新的，下一次搜索才换上，不动眼前的列表。
 * 读不出来就当没有，社区照常能搜。
 */
internal class LocalVoices(
    private val store: IndexStore,
    private val sync: IndexSync,
    /** 记进诊断报告的一行，不带搜索词。 */
    private val record: (String) -> Unit = {},
    private val reader: () -> SearchReader = { SearchReader.shared },
    private val work: CoroutineDispatcher = Dispatchers.Default,
    private val disk: CoroutineDispatcher = Dispatchers.IO,
) {
    private val turn = Mutex()
    private var tried = false
    private var held: IndexStore.Held? = null

    private suspend fun ready(): IndexStore.Held? = turn.withLock {
        if (!tried) {
            val from = System.nanoTime()
            held = withContext(disk) {
                try {
                    store.load()
                } catch (bad: BadIndex) {
                    null.also { record("离线精标读不出来：${PlainWords.why(bad)}") }
                } catch (bad: IOException) {
                    null.also { record("离线精标读不出来：${PlainWords.why(bad)}") }
                }
            }
            // 读到一半人又搜了别的，这一趟会被打断：那就不算读过，下次接着读。
            tried = true
            held?.let { record("离线精标第 ${it.index.sequence} 版，${it.index.date}，${it.index.size} 条，读好用了 ${since(from)} ms") }
        }
        held
    }

    /**
     * 点了搜索、点了常用词或者刚打开社区时，先在手机里找。[words] 是搜的词，[order] 是拆出来的条件（点常用词的没有）。
     * 什么都没搜时，给的是一共有哪些作品。
     */
    suspend fun find(words: String, order: SearchOrder?, sources: List<CommunitySource>): LocalHits {
        if (order?.asTyped == true) return LocalHits.NONE
        val index = ready()?.index ?: return LocalHits.NONE
        return withContext(work) {
            if (order == null && words.trim().equals(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY, ignoreCase = true)) return@withContext index.overview(sources)
            val from = System.nanoTime()
            val intent = order?.intent ?: reader().read(words)
            if (intent.real && order == null) return@withContext LocalHits.NONE
            index.find(intent, sources).also { record("离线精标查了 ${since(from)} ms，对得上 ${it.found} 张") }
        }
    }

    /** 看看有没有新的。没配下载源时什么都不做。 */
    suspend fun renew(quiet: () -> Boolean) {
        if (!sync.on) return
        val now = ready() ?: return
        val got = withContext(disk) { sync.check(now, quiet) }
        got.why?.let { record("离线精标没有更新：$it") }
        got.held?.let { next ->
            turn.withLock { held = next }
            record("离线精标更新到第 ${next.index.sequence} 版")
        }
    }

    private fun since(from: Long): String = String.format(Locale.ROOT, "%.1f", (System.nanoTime() - from) / 1e6)
}

/**
 * 摆出来的一张离线精标。[live] 是这次在网上也搜到的那个仓库、那一条，有它就写着「精标 + 实时」，下载量和许可照它的来。
 * [merged] 是两边说的就是同一样东西，网上那张不再另摆。
 */
internal data class LocalShown(val card: LocalCard, val live: ModelScopeCatalog.ModelCard? = null, val merged: Boolean = false) {
    val key: String get() = card.key
}

/**
 * 离线精标和网上搜到的，是同一样东西的并成一张（纯 JVM）。只认实打实的证据：VoiceModels 上同一个编号，
 * 或者网上那张指着的（登记的链接、整个仓库唯一的音色）正是离线这张唯一的那个文件。名字像、作者一样、下载量差不多都不算。
 *
 * 只是同一个仓库的不并：离线这张说的是里面的一个角色，网上那张说的是整个仓库，两边都摆着，离线这张补上仓库现在的情况。
 */
internal object LocalFusion {
    /** [taken] 是并进离线卡片里的那些，下面的列表就不再摆了。 */
    class Fused(val shown: List<LocalShown>, val taken: Set<String>)

    fun of(local: List<LocalCard>, online: List<ModelScopeCatalog.ModelCard>, onlyUsable: Boolean): Fused {
        if (local.isEmpty()) return Fused(emptyList(), emptySet())
        val homes = online.associateBy { home(it.source, it.repoId) }
        val exact = HashMap<String, ModelScopeCatalog.ModelCard>()
        // 原主那边的写着下载量和许可，和登记链接的都有时用它。
        for (card in online.sortedBy { it.source }) for (said in card.same) exact.putIfAbsent(said, card)
        val taken = HashSet<String>()
        val shown = local.mapNotNull { card ->
            val same = when (card.source) {
                CommunitySource.VOICE_MODELS -> homes[home(card.source, card.repoId)]
                CommunitySource.HUGGINGFACE -> card.file?.let { exact[VoiceLink.sameHosted(card.place, it)] }
                CommunitySource.MODELSCOPE -> null
            }
            val live = same ?: homes[home(card.source, card.repoId)]
            // 刚查到它加密了、链接失效了、要去外部网盘：开着「隐藏不能直接导入的」就不摆，数进藏起来的那几个里。
            if (live != null && onlyUsable && (!live.usable || live.outside)) return@mapNotNull null
            if (same != null) taken += same.key
            LocalShown(card, live, merged = same != null)
        }
        return Fused(shown, taken)
    }

    /** 只有 HuggingFace 的仓库名不分大小写。 */
    private fun home(source: CommunitySource, repoId: String): String = "$source:" + if (source == CommunitySource.HUGGINGFACE) repoId.lowercase(Locale.ROOT) else repoId
}

/**
 * 照离线精标记着的编号，在 VoiceModels 的搜索结果里把那一条找回来（纯 JVM）。那边没有单查一条的接口，
 * 只能照角色的英文名去搜，编号一样的才是。名字像、编号不一样的，不拿来顶替。
 */
internal object LocalLookup {
    /** 一种写法最多翻几页，最多换几种写法。 */
    const val PAGES = 3
    const val PHRASES = 5

    /** 拿哪几种写法去搜。日本名字在那边姓在前、名在前的都有。 */
    fun phrases(who: CharacterNames.Person): List<String> =
        (who.written + who.spellings + who.spellings.map { it.split(' ') }.filter { it.size == 2 }.map { (a, b) -> "$b $a" }).distinct().take(PHRASES)

    /** 都翻完了还没有为 null；没翻完就停下的，抛出来说一声，不能当成没有。 */
    suspend fun find(card: LocalCard, phrases: List<String>, ask: suspend (CommunityAsk) -> ModelScopeCatalog.SearchResult): ModelScopeCatalog.ModelCard? {
        var whole = true
        for (phrase in phrases) for (page in 1..PAGES) {
            val got = ask(CommunityAsk(CommunityLane(card.source, phrase), page))
            if (got.failed) throw IOException(got.issues.first())
            got.models.firstOrNull { it.repoId == card.repoId }?.let { return it }
            if (got.last != false) break
            if (page == PAGES) whole = false
        }
        return if (whole) null else throw IOException("它排得太靠后，这次没翻到")
    }
}

/** 离线精标那几张卡片上写的字（纯 JVM）。 */
internal object LocalText {
    const val NAME = "离线精标"
    const val LIVE = "精标 + 实时"

    /** 刚打开时底下那句：数据是哪来的，信得过几分。 */
    const val ABOUT = "整理自魔搭、HuggingFace 和 VoiceModels 的公开列表，逐条核对过是哪个角色。男女和声线按角色标，原创声线照仓库的说明标，没有逐个试听。不收真人。"

    /** 先摆这么多张，点「再看」才全摆出来，免得网上搜到的被顶得太远。 */
    const val FIRST = 6

    /** 头一次打开时摆几部作品。 */
    const val WORKS = 18

    fun overview(hits: LocalHits): String {
        val (own, works) = hits.works.partition { it.first == CharacterNames.ORIGINAL }
        val from = "出自 ${works.size} 部作品" + own.joinToString("") { "，另有 ${it.second} 个原创声线" }
        return "$NAME：${hits.all} 个音色文件，$from，数据截至 ${hits.date}。没有网也能查。"
    }

    /** 那几张上面的一行；没去找、没找到又没得劝的为 null。 */
    fun above(view: PlazaView): String? {
        val hits = view.local
        if (view.starsOpen || hits.date == null || hits.works.isNotEmpty()) return null
        if (view.offline.isNotEmpty()) return "$NAME · ${hits.found} 个 · 数据截至 ${hits.date}"
        return hits.loosen?.let { (wishes, count) -> "${NAME}里没有同时符合的，去掉${wishes.joinToString("") { "「${it.label}」" }}有 $count 个。" }
    }

    fun more(view: PlazaView): String? = (view.offline.size - FIRST).takeIf { it > 0 }?.let { if (view.localOpen) "收起离线精标" else "再看 $it 个离线精标" }

    /** 名字底下那行：出自哪里、在谁的仓库里。 */
    fun from(card: LocalCard): String = listOfNotNull(card.work, card.place.takeIf { card.source != CommunitySource.VOICE_MODELS }).joinToString(" · ")

    fun tags(card: LocalCard): List<CommunityTag> =
        (listOfNotNull(card.gender, card.voice) + card.styles.take(2)).map { CommunityTag(it, CommunityHue.OLIVE) } +
            card.languages.map { CommunityTag(it, CommunityHue.TEAL) } +
            (if (card.files > 1) listOf(CommunityTag("${card.files} 个文件", CommunityHue.SLATE)) else emptyList())

    /** 最底下那行：是手机里记的，还是这次也搜到了。 */
    fun status(shown: LocalShown, visiting: Boolean): String {
        val live = shown.live ?: return if (visiting) "正在查来源…" else "$NAME，点开现查来源"
        val stats = CommunityCardText.stats(live).takeIf { live.downloads != null || live.likes != null }
        return listOfNotNull(LIVE, stats, CommunityCardText.tags(live).last().text).joinToString(" · ")
    }
}
