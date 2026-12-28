/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.VoiceNames
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** 内容相同的几个地址：先问上次答上来的那个，问不通再换下一个（纯 JVM）。 */
internal class MirrorHosts(val all: List<String>) {
    /** 上次答上来的。刚打开时是官网。 */
    @Volatile var current: String = all.first()
        private set

    fun answered(host: String) {
        current = host
    }

    /** [again] 返回 false 的不再换地址：对方明确说没有，或者文件本身就不对。全都不行时，说第一个地址的原因。 */
    inline fun <T> ask(again: (Exception) -> Boolean, request: (host: String) -> T): T {
        var trouble: Exception? = null
        for (host in listOf(current) + (all - current)) {
            try {
                return request(host).also { answered(host) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                if (!again(e)) throw e
                if (trouble == null) trouble = e
            }
        }
        throw checkNotNull(trouble)
    }
}

/**
 * HuggingFace 公开接口的地址规矩和读法（纯 JVM）。读出来的是和魔搭一样的卡片与文件记录，后面共用同一条下载、转换、安装的路。
 *
 * 列表里没有简介，但带着每个仓库的文件名：简介那一行就如实写里面有什么；一个能导入的都没有的也记在卡片上，要不要藏起来由页面定。
 */
internal object HuggingFaceCatalog {
    const val HOME = "huggingface.co"
    const val MIRROR = "hf-mirror.com"

    /** 每个仓库都带着全部文件名，文件多的一家就有几百 KB。 */
    const val SEARCH_BYTES = 4 * 1024 * 1024
    private const val PAGE_SIZE = 20
    private const val TREE_PAGE_SIZE = 1000

    /** 按 [TREE_PAGE_SIZE] 算十页就够装下上限；对方每页给得少时，多翻几页也行。 */
    const val MAX_TREE_PAGES = 40

    val hosts = MirrorHosts(listOf(HOME, MIRROR))

    /** 官网和镜像放大文件的地方，都是它们自己的子域名。 */
    private val storage = Regex("(?:[a-z0-9-]+\\.)+(?:huggingface\\.co|hf\\.co|hf-mirror\\.com)")
    private val nextPage = Regex("<([^<>]+)>\\s*;\\s*rel=\"?next\"?", RegexOption.IGNORE_CASE)
    private val cursor = Regex("[?&]cursor=([A-Za-z0-9%._~=+-]{1,4096})(?:&|$)")
    private val sha256 = Regex("[0-9a-f]{64}")

    fun apiUrl(raw: String): String? = ModelScopeCatalog.httpsUrl(raw) { it in hosts.all }

    /** 仓库的网页，写的是官网地址。 */
    fun repoPage(owner: String, name: String): String = "https://$HOME/${repoPath(owner, name)}"

    fun fileUrl(raw: String): String? = ModelScopeCatalog.httpsUrl(raw) { it in hosts.all || storage.matches(it) }

    /** 仓库里一个文件的地址，写的是官网。 */
    fun fileAt(owner: String, name: String, path: String): String = "${repoPage(owner, name)}/resolve/main/${encoded(path)}"

    /** 仓库里一个文件夹的网页，写的是官网。 */
    fun folderPage(owner: String, name: String, path: String): String = "${repoPage(owner, name)}/tree/main/${encoded(path)}"

    private fun encoded(path: String) = path.split('/').joinToString("/") { ModelScopeCatalog.encode(it) }

    /** 换成 [host] 上的同一个地址。 */
    fun onHost(url: String, host: String): String = "https://$host/" + url.removePrefix("https://$HOME/")

    /** [withFiles] 为 false 时不要文件名清单：清单太长读不下时再问一次用。 */
    fun searchUrl(host: String, query: String, sort: ModelScopeCatalog.SortBy, after: String?, withFiles: Boolean = true): String {
        require(query.isNotBlank()) { "搜索词不能为空" }
        val fields = if (withFiles) "&full=true"
        else listOf("author", "lastModified", "likes", "downloads", "tags", "gated").joinToString("") { "&expand%5B%5D=$it" }
        return "https://$host/api/models?search=${ModelScopeCatalog.encode(query.trim())}&sort=${sort.hf}&direction=-1&limit=$PAGE_SIZE$fields" +
            after?.let { "&cursor=$it" }.orEmpty()
    }

    fun repoUrl(host: String, owner: String, name: String): String = "https://$host/api/models/${repoPath(owner, name)}"

    /** [folder] 是只看哪个文件夹，空串是整个仓库；[deep] 为 false 时只列这一层。 */
    fun treeUrl(host: String, owner: String, name: String, after: String?, folder: String = "", deep: Boolean = true): String =
        repoUrl(host, owner, name) + "/tree/main" + (if (folder.isEmpty()) "" else "/${encoded(folder)}") + "?recursive=$deep&limit=$TREE_PAGE_SIZE" +
            after?.let { "&cursor=$it" }.orEmpty()

    /** 下一页的记号。对方把整条地址写在响应头里，只取记号，地址还是自己拼。没有下一页时为 null。 */
    fun nextCursor(link: String?): String? = nextPage.find(link.orEmpty())?.let { cursor.find(it.groupValues[1]) }?.groupValues?.get(1)

    fun parseSearch(json: String, link: String?): ModelScopeCatalog.SearchResult {
        val array = runCatching { JSONArray(json.trimStart().removePrefix("\uFEFF")) }.getOrNull()
            ?: return ModelScopeCatalog.SearchResult(emptyList(), listOf("HuggingFace搜索结果JSON无效"))
        if (array.length() > ModelScopeCatalog.MAX_MODELS) {
            return ModelScopeCatalog.SearchResult(emptyList(), listOf("HuggingFace结果超过${ModelScopeCatalog.MAX_MODELS}条上限"))
        }
        val cards = mutableListOf<ModelScopeCatalog.ModelCard>()
        val issues = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val card = readCard(array.optJSONObject(i) ?: JSONObject())
            if (card == null) issues += "第${i + 1}条缺少安全的模型仓库标识" else cards += card
        }
        val next = nextCursor(link)
        return ModelScopeCatalog.SearchResult(cards, issues, received = array.length(), next = next, last = next == null)
    }

    /** 读不懂时返回 null。 */
    fun parseRepo(json: String): ModelScopeCatalog.ModelCard? = runCatching { JSONObject(json) }.getOrNull()?.let(::readCard)

    private fun readCard(item: JSONObject): ModelScopeCatalog.ModelCard? {
        val parts = (item.text("id") ?: item.text("modelId")).orEmpty().split('/')
        if (parts.size != 2 || !parts.all(ModelScopeCatalog::isSafeSegment)) return null
        val (owner, name) = parts
        val inside = Inside.of(item)
        val tags = item.optJSONArray("tags")?.let { list -> (0 until list.length()).mapNotNull { list.opt(it) as? String } }.orEmpty()
        return ModelScopeCatalog.ModelCard(
            repoId = "$owner/$name",
            name = name,
            namespace = owner,
            author = item.text("author") ?: owner,
            downloads = item.number("downloads"),
            likes = item.number("likes"),
            description = inside?.words(),
            // 带冒号的是「语言、数据集、许可」这类登记项，不是作者写的标签。
            tags = tags.filterNot { ':' in it }.take(100),
            license = tags.firstOrNull { it.startsWith("license:") }?.removePrefix("license:")?.trim()?.takeIf { it.isNotEmpty() },
            modelUrl = repoPage(owner, name),
            updatedAtSec = item.text("lastModified")?.let { runCatching { Instant.parse(it).epochSecond }.getOrNull() }?.takeIf { it > 0L },
            avatarUrl = AuthorFacePolicy.lookup(owner),
            source = CommunitySource.HUGGINGFACE,
            needsAccount = item.opt("gated").let { it == true || it is String },
            inside = inside?.kinds,
            sole = inside?.voices?.singleOrNull(),
        )
    }

    /** 仓库里有几个能用的文件，只看名字；对方没给清单时没有这一项。 */
    private class Inside(val voices: List<String>, val index: Int) {
        private val zip = voices.count { ModelScopeCatalog.FileKind.of(it) == ModelScopeCatalog.FileKind.ZIP }
        private val pth = voices.size - zip

        val kinds: Set<ModelScopeCatalog.FileKind>
            get() = setOfNotNull(
                ModelScopeCatalog.FileKind.PTH.takeIf { pth > 0 }, ModelScopeCatalog.FileKind.ZIP.takeIf { zip > 0 }, ModelScopeCatalog.FileKind.INDEX.takeIf { index > 0 },
            )

        fun words(): String = "里面有 " + listOfNotNull(
            "$pth 个 .pth".takeIf { pth > 0 }, "$zip 个 .zip".takeIf { zip > 0 }, "$index 个索引".takeIf { index > 0 },
        ).ifEmpty { listOf("0 个能导入的文件") }.joinToString("、")

        companion object {
            fun of(item: JSONObject): Inside? {
                val siblings = item.optJSONArray("siblings") ?: return null
                val names = (0 until siblings.length()).mapNotNull { siblings.optJSONObject(it)?.text("rfilename") }
                val (indexes, voices) = names.filter { ModelScopeCatalog.FileKind.of(it) != null && !VoiceNames.checkpoint(it) && !CommunityFit.runtime(it) }
                    .partition { ModelScopeCatalog.FileKind.of(it) == ModelScopeCatalog.FileKind.INDEX }
                return Inside(voices, indexes.size)
            }
        }
    }

    /** 一页一页取回来的文件清单。[complete] 为 false 是没有取完。 */
    class Tree(val entries: List<JSONObject>, val complete: Boolean)

    /**
     * 把文件清单一页一页取完。[page] 拿着记号去问，返回这一页和下一页的记号。
     * 记号又绕回来、或者翻了 [MAX_TREE_PAGES] 页还没完，就到此为止，算没有取完。
     */
    suspend fun walkTree(page: suspend (cursor: String?) -> Pair<JSONArray, String?>): Tree {
        val entries = ArrayList<JSONObject>()
        val asked = HashSet<String>()
        var after: String? = null
        for (turn in 1..MAX_TREE_PAGES) {
            val (array, next) = page(after)
            for (i in 0 until array.length()) array.optJSONObject(i)?.let { entries += it }
            if (next == null) return Tree(entries.take(ModelHubNetwork.MAX_RECURSIVE_FILE_ENTRIES), entries.size <= ModelHubNetwork.MAX_RECURSIVE_FILE_ENTRIES)
            if (entries.size >= ModelHubNetwork.MAX_RECURSIVE_FILE_ENTRIES || !asked.add(next)) break
            after = next
        }
        return Tree(entries.take(ModelHubNetwork.MAX_RECURSIVE_FILE_ENTRIES), complete = false)
    }

    /** 整个仓库的文件列表。[complete] 为 false 表示太多了，没有取完。大文件都登记着 SHA-256，没有的只显示、不能下载。 */
    fun readTree(entries: List<JSONObject>, owner: String, name: String, complete: Boolean = true): ModelHubNetwork.ModelScopeFilesResult {
        val files = mutableListOf<ModelHubNetwork.ModelScopeFile>()
        val rejected = mutableListOf<String>()
        val others = mutableSetOf<String>()
        val seen = HashSet<String>()
        var hidden = false
        for (item in entries) {
            if (item.text("type") != "file") continue
            val raw = item.text("path") ?: continue
            val path = ModelScopeCatalog.normalizeSafePath(raw)
            if (path == null) {
                rejected += raw.take(160)
                hidden = true
                continue
            }
            val kind = ModelScopeCatalog.FileKind.of(path)
            if (kind == null) {
                path.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }?.let { others += it }
                continue
            }
            if (!seen.add(path)) continue
            val stored = item.optJSONObject("lfs")
            val size = (stored ?: item).number("size")
            if (size == null || size !in 1..ModelScopeCatalog.MAX_FILE_BYTES) {
                rejected += "$path (size缺失、无效或超过2GiB)"
                hidden = true
                continue
            }
            val hash = stored?.text("oid")?.lowercase(Locale.ROOT)?.takeIf(sha256::matches)
            if (hash == null) rejected += "$path（缺少可验证SHA-256，保留显示但禁用下载）"
            val file = ModelScopeCatalog.ModelFile(path, path.substringAfterLast('/'), size, hash, kind, fileAt(owner, name, raw), CommunitySource.HUGGINGFACE)
            files += ModelHubNetwork.ModelScopeFile(file, hash)
        }
        return ModelHubNetwork.ModelScopeFilesResult(
            files, rejected, emptyList(), others, truncated = !complete, listLimit = ModelHubNetwork.MAX_RECURSIVE_FILE_ENTRIES, hidden = hidden,
        )
    }

    private fun repoPath(owner: String, name: String): String {
        require(ModelScopeCatalog.isSafeSegment(owner) && ModelScopeCatalog.isSafeSegment(name)) { "仓库路径包含非法片段" }
        return "${ModelScopeCatalog.encode(owner)}/${ModelScopeCatalog.encode(name)}"
    }

    private fun JSONObject.text(key: String): String? = (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
    private fun JSONObject.number(key: String): Long? = (opt(key) as? Number)?.toLong()?.takeIf { it >= 0L }
}
