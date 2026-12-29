/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** 对方没给东西，只回了一个数字。[waitMs] 是它要我们等多久，没说为 null。 */
internal class HttpRefused(val code: Int, val waitMs: Long?, message: String) : IOException(message)

/**
 * VoiceModels（voice-models.com）的读法（纯 JVM）。
 *
 * 那边没有正式接口：网页自己用的那个地址回一段 JSON，里面装着半张网页的表格，一行一个音色，写着名字、谁传的、多大、下载链接。
 * 它只登记链接，不放文件；所以这里只认字，不执行、不显示它的网页，链接也由 [VoiceLink.read] 重新认一遍。
 * 哪一行读不懂就丢掉哪一行，不连累别的。
 */
internal object VoiceModelsCatalog {
    const val HOME = "voice-models.com"
    const val SEARCH = "https://$HOME/fetch_data.php"

    /** 一页 25 行，每行都塞着好几幅图标，实测最多一百来 KB。 */
    const val SEARCH_BYTES = 1024 * 1024

    /** 一个音色的网页实测不到 100 KB。 */
    const val PAGE_BYTES = 2 * 1024 * 1024
    private const val MAX_ROWS = 100
    private const val MAX_TITLE = 200
    private const val OWNER = "voice-models"

    /** 没留名字的，它都写成这个。 */
    private const val NOBODY = "Community"

    /** 只有搜索的地址，和音色自己的网页。 */
    fun apiUrl(raw: String): String? = raw.takeIf { it == SEARCH || it == page(it.substringAfterLast('/')) }

    private val number = Regex("[A-Za-z0-9_-]{1,64}")

    /** 编号是 [id] 的那一条，在卡片上叫什么。 */
    fun repoId(id: String): String = "$OWNER/$id"

    /** 那一家给每个音色的网页；编号不对的为 null。 */
    fun page(id: String): String? = if (number.matches(id)) "https://$HOME/model/$id" else null

    /** 名字里几乎都写着 RVC，搜这个词等于没写：直接要最新登记的。 */
    fun form(phrase: String, page: Int): String {
        require(page in 1..CommunityPage.LAST_PAGE) { "页码超出范围" }
        val term = phrase.trim().takeUnless { it.equals(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY, ignoreCase = true) }.orEmpty()
        return "page=$page&search=${ModelScopeCatalog.encode(term)}"
    }

    private val rowStart = Regex("<tr(?=[\\s>])", RegexOption.IGNORE_CASE)
    private val titled = Regex("<a\\s[^>]*?href\\s*=\\s*['\"]/model/([A-Za-z0-9_-]{1,64})['\"][^>]*>(.*?)</a>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val creator = Regex("<a\\s[^>]*?href\\s*=\\s*['\"]/creator/[^'\"]*['\"][^>]*>(.*?)</a>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val copied = Regex("data-clipboard-text\\s*=\\s*(?:'([^']*)'|\"([^\"]*)\")", RegexOption.IGNORE_CASE)
    private val linked = Regex("href\\s*=\\s*(?:'(https?://[^']*)'|\"(https?://[^\"]*)\")", RegexOption.IGNORE_CASE)
    private val size = Regex(">\\s*([0-9]{1,6}(?:\\.[0-9]{1,3})?)\\s*(KB|MB|GB)\\s*<", RegexOption.IGNORE_CASE)
    private val votes = Regex("class\\s*=\\s*['\"]vote-count['\"][^>]*>\\s*([0-9]{1,9})\\s*<", RegexOption.IGNORE_CASE)
    private val turns = Regex("fetchData\\(\\s*([0-9]{1,6})")
    private val gone = Regex("original link returned 404", RegexOption.IGNORE_CASE)
    private val nothing = Regex("no models found", RegexOption.IGNORE_CASE)

    /** [phrase]、[page] 是问的哪一页。问过了头，对方会把最后一页再给一遍，所以到没到底只看它写着一共几页。 */
    fun parse(body: String, phrase: String, page: Int): ModelScopeCatalog.SearchResult {
        val root = runCatching { JSONObject(body.trimStart().removePrefix("\uFEFF")) }.getOrNull()
            ?: return ModelScopeCatalog.SearchResult(emptyList(), listOf("VoiceModels搜索结果JSON无效"))
        val table = (root.opt("table") as? String)?.let(::withoutPictures).orEmpty()
        val rows = rowStart.split(table).drop(1).take(MAX_ROWS)
        val cards = ArrayList<ModelScopeCatalog.ModelCard>()
        var said = 0
        for (row in rows) {
            if (!titled.containsMatchIn(row)) continue
            said++
            runCatching { read(row) }.getOrNull()?.let { cards += it }
        }
        if (cards.isEmpty() && !(said == 0 && nothing.containsMatchIn(table))) {
            return ModelScopeCatalog.SearchResult(emptyList(), listOf("VoiceModels搜索结果JSON里没有认得出的音色"))
        }
        val pages = turns.findAll((root.opt("pagination") as? String).orEmpty()).maxOfOrNull { it.groupValues[1].toInt() } ?: 1
        val term = phrase.trim().takeUnless { it.equals(ModelSearchPolicy.DEFAULT_COMMUNITY_QUERY, ignoreCase = true) }.orEmpty()
        return ModelScopeCatalog.SearchResult(cards.distinctBy { it.key }.filter { starts(it.name, term) }, emptyList(), received = said, last = page >= pages)
    }

    private fun read(row: String): ModelScopeCatalog.ModelCard? {
        val (id, written) = titled.find(row)?.destructured ?: return null
        val title = words(written).take(MAX_TITLE).ifEmpty { return null }
        val raw = copied.find(row)?.let { it.groupValues[1] + it.groupValues[2] }?.takeIf { it.isNotBlank() }
            ?: linked.findAll(row).map { it.groupValues[1] + it.groupValues[2] }.firstOrNull { "easyaivoice" !in it } ?: return null
        val link = VoiceLink.read(unescape(raw)) ?: return null
        val bytes = size.find(row)?.let { (it.groupValues[1].toDouble() * UNITS.getValue(it.groupValues[2].uppercase(Locale.ROOT))).toLong() }?.takeIf { it > 0L }
        val file = (link as? VoiceLink.Hosted)?.file
        return ModelScopeCatalog.ModelCard(
            repoId = repoId(id),
            name = title,
            namespace = OWNER,
            author = creator.find(row)?.let { words(it.groupValues[1]) }?.take(MAX_TITLE)?.takeUnless { it.isEmpty() || it.equals(NOBODY, ignoreCase = true) },
            downloads = null,
            likes = votes.find(row)?.groupValues?.get(1)?.toLongOrNull(),
            description = about(link, bytes),
            tags = emptyList(),
            license = null,
            modelUrl = page(id) ?: return null,
            source = CommunitySource.VOICE_MODELS,
            inside = file?.let { setOfNotNull(ModelScopeCatalog.FileKind.of(it)) },
            bytes = bytes,
            link = link,
            dead = gone.containsMatchIn(row),
        )
    }

    /** 卡片上那一行：文件在哪、多大。 */
    private fun about(link: VoiceLink, bytes: Long?): String = listOfNotNull(
        bytes?.let { String.format(Locale.ROOT, "%.1f MB", it / 1_048_576.0) },
        when (link) {
            is VoiceLink.Hosted -> "文件在 HuggingFace 的 ${link.owner}/${link.repo}"
            is VoiceLink.Outside -> "文件在 ${link.host}，要到浏览器里去下"
        },
    ).joinToString(" · ")

    /** 只要从一个词的开头对得上的：搜 male，不要 female。连着写的 `HuTao` 里，大写的 Tao 算一个词。 */
    private fun starts(title: String, term: String): Boolean {
        if (term.isEmpty()) return true
        var at = title.indexOf(term, ignoreCase = true)
        // 对方按别的写法找来的，这里看不出为什么，照样留着。
        if (at < 0) return true
        while (at >= 0) {
            if (at == 0 || !title[at - 1].isLetter() || (title[at].isUpperCase() && title[at - 1].isLowerCase())) return true
            at = title.indexOf(term, at + 1, ignoreCase = true)
        }
        return false
    }

    /** 图标占了整张表的一大半，先去掉再一行行看。 */
    private fun withoutPictures(html: String): String = buildString(html.length / 2) {
        var at = 0
        while (true) {
            val from = html.indexOf("<svg", at, ignoreCase = true)
            if (from < 0) break
            append(html, at, from)
            val end = html.indexOf("</svg>", from, ignoreCase = true)
            // 没有收尾的，后面都不能要了。
            if (end < 0) return@buildString
            at = end + "</svg>".length
        }
        append(html, at, html.length)
    }

    private val tag = Regex("<[^>]*>?")
    private val blank = Regex("[\\s\\p{Cc}\\p{Cf}\\p{Z}]+")

    /** 去掉标签（对方拿它把搜的字涂上颜色，常常涂在一个词中间）、还原 `&amp;` 这类写法，压成一行。看不见的控制字符（能把整行字倒过来的那种）也去掉。 */
    private fun words(html: String): String = unescape(html.replace(tag, "")).replace(blank, " ").trim()

    private val entity = Regex("&(?:#([0-9]{1,7})|#[xX]([0-9A-Fa-f]{1,6})|([A-Za-z]{2,8}));?")
    private val named = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ")

    /** 只还原一遍；不认得的原样留着。 */
    private fun unescape(text: String): String = entity.replace(text) { hit ->
        val (dec, hex, name) = hit.destructured
        val code = dec.toIntOrNull() ?: hex.toIntOrNull(16)
        val said = if (code == null) named[name] else if (Character.isValidCodePoint(code) && code !in 0xD800..0xDFFF && code != 0) String(Character.toChars(code)) else null
        said ?: hit.value
    }

    private val UNITS = mapOf("KB" to 1_024.0, "MB" to 1_048_576.0, "GB" to 1_073_741_824.0)
}

/**
 * 去 VoiceModels 问话的规矩（纯 JVM）。那是一家小网站，没有给应用用的接口，所以比对别家客气：
 * 一次只问一句，两句之间隔一会儿；问过的十分钟内不再问；它说太勤了，就越等越久，还不行就先歇着，这段时间一句也不发。
 */
internal class VoiceModelsDesk(
    private val now: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /** 要一个音色的网页，没有这一页给空的。 */
    private val visit: suspend (id: String) -> String = { "" },
    private val request: suspend (form: String) -> String,
) {
    private class Kept(val result: ModelScopeCatalog.SearchResult, val at: Long)
    private class Rest(val from: Long, val until: Long, val why: String)

    private val turn = Mutex()
    private var asked: Long? = null
    private var rest: Rest? = null

    /** 连着几回歇下来了。答上来一次就从头算。 */
    private var refusals = 0

    private val kept: MutableMap<Pair<String, Int>, Kept> = object : LinkedHashMap<Pair<String, Int>, Kept>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, Int>, Kept>): Boolean = size > KEEP
    }

    suspend fun search(phrase: String, page: Int): ModelScopeCatalog.SearchResult = turn.withLock {
        val key = phrase.trim().lowercase(Locale.ROOT) to page
        val before = kept[key]?.takeIf { now() - it.at in 0 until PlazaHeld.FRESH_MS }
        if (before != null) return@withLock before.result
        val form = VoiceModelsCatalog.form(phrase, page)
        VoiceModelsCatalog.parse(ask(RETRIES) { request(form) }, phrase, page).also { if (!it.failed) kept[key] = Kept(it, now()) }
    }

    /** 一个音色的网页。用户点了才来要，要一次就是一次；它嫌太勤，就和搜索一起歇着。 */
    suspend fun page(id: String): String = turn.withLock { ask(0) { visit(id) } }

    private suspend fun ask(retries: Int, say: suspend () -> String): String {
        rest?.takeIf { now() in it.from until it.until }?.let { throw IOException(it.why) }
        rest = null
        var tries = 0
        while (true) {
            val soon = asked?.let { it + GAP_MS - now() } ?: 0L
            if (soon in 1..GAP_MS) pause(soon)
            try {
                val body = try {
                    say()
                } finally {
                    asked = now()
                }
                refusals = 0
                return body
            } catch (e: HttpRefused) {
                if (e.code !in BUSY) throw e
                val wait = maxOf(FIRST_WAIT_MS shl tries, e.waitMs ?: 0L)
                if (tries == retries || wait > LONGEST_WAIT_MS) {
                    val quiet = maxOf(FIRST_REST_MS shl minOf(refusals++, 8), e.waitMs ?: 0L).coerceAtMost(LONGEST_REST_MS)
                    rest = Rest(now(), now() + quiet, TOO_OFTEN)
                    throw IOException(TOO_OFTEN, e)
                }
                tries++
                pause(wait)
            } catch (e: IOException) {
                // 没连上的，同一次搜索里别的几句不用再挨个等一遍；过一小会儿就能再试。
                rest = Rest(now(), now() + OFFLINE_REST_MS, e.message ?: e.javaClass.simpleName)
                throw e
            }
        }
    }

    companion object {
        const val GAP_MS = 600L
        const val RETRIES = 2
        const val FIRST_WAIT_MS = 1_500L
        const val LONGEST_WAIT_MS = 8_000L
        const val FIRST_REST_MS = 30_000L
        const val LONGEST_REST_MS = 10 * 60_000L
        const val OFFLINE_REST_MS = 10_000L
        const val TOO_OFTEN = "对方说问得太勤，先歇一会儿，过几分钟再试"

        /** 记着几页。 */
        const val KEEP = 24

        /** 说「太勤了」「不给」「忙不过来」的。 */
        private val BUSY = setOf(403, 429, 503)
    }
}
