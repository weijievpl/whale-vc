/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * 社区广场存在手机里的两样（阻塞读写，在后台线程上调用）：收藏放在应用数据里，搜过的列表放在缓存里，系统清缓存时没了也不要紧。
 * 读出来的地址和仓库名都重新检查一遍，读不懂的那一条丢掉，不连累别的。
 */
internal class PlazaShelf(
    private val starsFile: () -> File,
    private val lists: () -> File,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun stars(): List<ModelScopeCatalog.ModelCard> =
        read(starsFile())?.optJSONArray("cards").objects().mapNotNull(::card).distinctBy { it.key }.take(MAX_STARS)

    /** 没存成返回 false。 */
    fun keepStars(cards: List<ModelScopeCatalog.ModelCard>): Boolean = write(starsFile(), JSONObject().put("cards", JSONArray(cards.map(::json))))

    /** 存过的那一份；没有、太久了、或者读不懂，返回 null。 */
    fun list(query: PlazaQuery): PlazaHeld? {
        val file = File(lists(), nameOf(query))
        val root = read(file) ?: return null
        val at = root.optLong("at")
        if (now() - at !in 0 until EXPIRE_MS) {
            file.delete()
            return null
        }
        val cards = root.optJSONArray("cards").objects().mapNotNull(::card)
        if (cards.isEmpty() || root.optString("words") != query.words) return null
        val byKey = cards.associateBy { it.key }
        val lanes = LinkedHashMap<CommunityLane, CommunityPage>()
        val issues = LinkedHashMap<CommunityLane, String>()
        for (item in root.optJSONArray("lanes").objects()) {
            val lane = CommunityLane(source(item) ?: continue, item.text("phrase") ?: continue)
            item.text("issue")?.let { issues[lane] = it }
            lanes[lane] = CommunityPage(
                cards = item.optJSONArray("keys").texts().mapNotNull(byKey::get),
                page = item.optInt("page").coerceIn(0, CommunityPage.LAST_PAGE),
                total = item.number("total"),
                more = item.optBoolean("more"),
                cursor = item.text("cursor"),
                asked = item.optJSONArray("asked").texts().toSet(),
            )
        }
        if (lanes.isEmpty()) return null
        return PlazaHeld(CommunityResults(cards, lanes, issues), at)
    }

    fun keep(query: PlazaQuery, held: PlazaHeld) {
        val lanes = held.results.lanes.map { (lane, page) ->
            JSONObject().put("src", lane.source.name).put("phrase", lane.phrase).put("page", page.page).put("more", page.more)
                .put("keys", JSONArray(page.cards.map { it.key })).put("asked", JSONArray(page.asked.toList()))
                .with("total", page.total).with("cursor", page.cursor).with("issue", held.results.issues[lane])
        }
        val root = JSONObject().put("at", held.at).put("words", query.words)
            .put("cards", JSONArray(held.results.cards.map(::json))).put("lanes", JSONArray(lanes))
        if (write(File(lists(), nameOf(query)), root)) trim()
    }

    /** 只留最近存的那几份。 */
    private fun trim() {
        lists().listFiles { file -> file.isFile }.orEmpty().sortedByDescending { it.lastModified() }.drop(MAX_LISTS).forEach { it.delete() }
    }

    private fun read(file: File): JSONObject? = runCatching {
        if (file.isFile && file.length() <= MAX_BYTES) JSONObject(file.readText()) else null
    }.getOrNull()

    /** 先写到旁边再换过去：写到一半被杀掉，原来那份还是好的。 */
    private fun write(file: File, root: JSONObject): Boolean = runCatching {
        val folder = checkNotNull(file.parentFile)
        folder.mkdirs()
        val part = File(folder, file.name + ".part")
        try {
            part.writeText(root.toString())
            part.renameTo(file)
        } finally {
            part.delete()
        }
    }.getOrDefault(false)

    private fun json(card: ModelScopeCatalog.ModelCard): JSONObject = JSONObject()
        .put("src", card.source.name).put("id", card.repoId).put("name", card.name).put("url", card.modelUrl).put("account", card.needsAccount)
        .put("tags", JSONArray(card.tags.take(MAX_TAGS))).with("author", card.author).with("downloads", card.downloads).with("likes", card.likes)
        .with("intro", card.description?.take(MAX_INTRO)).with("license", card.license).with("title", card.displayName).with("updated", card.updatedAtSec)
        .with("face", card.avatarUrl).with("bytes", card.bytes).with("inside", card.inside?.let { kinds -> JSONArray(kinds.map { it.name }) })

    private fun card(item: JSONObject): ModelScopeCatalog.ModelCard? {
        val source = source(item) ?: return null
        val id = item.text("id") ?: return null
        val parts = id.split('/')
        if (parts.size != 2 || !parts.all(ModelScopeCatalog::isSafeSegment)) return null
        val url = item.text("url")?.let { if (source == CommunitySource.HUGGINGFACE) HuggingFaceCatalog.apiUrl(it) else ModelScopeCatalog.validateUrl(it) } ?: return null
        return ModelScopeCatalog.ModelCard(
            repoId = id,
            name = item.text("name") ?: parts[1],
            namespace = parts[0],
            author = item.text("author"),
            downloads = item.number("downloads"),
            likes = item.number("likes"),
            description = item.text("intro"),
            tags = item.optJSONArray("tags").texts(),
            license = item.text("license"),
            modelUrl = url,
            displayName = item.text("title"),
            updatedAtSec = item.number("updated"),
            avatarUrl = item.text("face")?.takeIf(AuthorFacePolicy::mayFetch),
            source = source,
            needsAccount = item.optBoolean("account"),
            inside = item.optJSONArray("inside")?.texts()?.mapNotNull { name -> ModelScopeCatalog.FileKind.entries.firstOrNull { it.name == name } }?.toSet(),
            bytes = item.number("bytes"),
        )
    }

    private fun source(item: JSONObject): CommunitySource? = item.text("src").let { name -> CommunitySource.entries.firstOrNull { it.name == name } }

    private fun JSONObject.with(key: String, value: Any?): JSONObject = if (value == null) this else put(key, value)
    private fun JSONObject.text(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotEmpty() }
    private fun JSONObject.number(key: String): Long? = (opt(key) as? Number)?.toLong()?.takeIf { it >= 0L }
    private fun JSONArray?.objects(): List<JSONObject> = this?.let { list -> (0 until list.length()).mapNotNull { list.optJSONObject(it) } }.orEmpty()
    private fun JSONArray?.texts(): List<String> = this?.let { list -> (0 until list.length()).mapNotNull { list.opt(it) as? String } }.orEmpty()

    companion object {
        const val MAX_STARS = 200
        const val MAX_LISTS = 24

        /** 一个星期前的列表，下载量和有没有都不作数了。 */
        const val EXPIRE_MS = 7 * 24 * 3_600_000L
        private const val MAX_BYTES = 2L * 1024 * 1024
        private const val MAX_TAGS = 20
        private const val MAX_INTRO = 600

        private fun nameOf(query: PlazaQuery): String =
            MessageDigest.getInstance("SHA-256").digest("${query.source}\n${query.sort}\n${query.words}".toByteArray(Charsets.UTF_8))
                .take(16).joinToString("") { "%02x".format(it) } + ".json"
    }
}
