/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.io.Reader
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * 社区广场存在手机里的两样（阻塞读写，在同一个后台线程上调用）：收藏放在应用数据里，搜过的列表放在缓存里，系统清缓存时没了也不要紧。
 * 读出来的地址和仓库名都重新检查一遍，读不懂的那一条丢掉，不连累别的。
 *
 * 每个文件最多 [MAX_BYTES]，写之前就量好，写得出就一定读得回。收藏太多装不下时，从最早收藏的开始少记简介和标签，哪家的哪个仓库始终记着。
 * 收藏的文件坏了或者太大，能捡回几个捡几个；没读全之前，不把原来那份备好就不往上写。
 */
internal class PlazaShelf(
    private val starsFile: () -> File,
    private val lists: () -> File,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var asRead: Boolean? = null

    /** 收藏的文件是不是一个不落地读出来了。本来就没有文件的也算。 */
    val starsWhole: Boolean get() = asRead ?: stars().let { asRead == true }

    fun stars(): List<ModelScopeCatalog.ModelCard> {
        val file = starsFile()
        val saved = read(file)?.optJSONArray("cards")
        val found = when {
            saved != null -> saved.objects().mapNotNull(::card)
            file.length() > 0L -> runCatching {
                file.bufferedReader().use { JsonPieces.of(it).mapNotNull(::card).distinctBy { card -> card.key }.take(MAX_STARS).toList() }
            }.getOrDefault(emptyList())
            else -> emptyList()
        }
        val cards = found.distinctBy { it.key }
        asRead = if (saved != null) found.size == saved.length() && cards.size <= MAX_STARS else file.length() == 0L
        return cards.take(MAX_STARS)
    }

    /** 没存成返回 false，原来那份还在。 */
    fun keepStars(cards: List<ModelScopeCatalog.ModelCard>): Boolean {
        val file = starsFile()
        val fitted = fitted(cards) ?: return false
        if (!starsWhole && !setAside(file)) return false
        return write(file, fitted).also { if (it) asRead = true }
    }

    /** 收藏写成文件的样子，不超过 [MAX_BYTES]：装得下就全写；装不下，从最早收藏的开始一样样减。减到头还装不下，返回 null。 */
    private fun fitted(cards: List<ModelScopeCatalog.ModelCard>): ByteArray? {
        val items = cards.mapTo(ArrayList()) { json(it).bytes() }
        var size = items.sumOf { it.size.toLong() } + OPEN.size + CLOSE.size + (items.size - 1).coerceAtLeast(0)
        for (less in LESS) for (i in items.indices.reversed()) {
            if (size <= MAX_BYTES) break
            val short = less(this, cards[i]).bytes()
            size += short.size - items[i].size
            items[i] = short
        }
        if (size > MAX_BYTES) return null
        val out = java.io.ByteArrayOutputStream(size.toInt())
        out.write(OPEN)
        items.forEachIndexed { i, item ->
            if (i > 0) out.write(','.code)
            out.write(item)
        }
        out.write(CLOSE)
        return out.toByteArray()
    }

    /** 没读全的那份原样抄一份放在旁边，留最近两份。没抄成返回 false。 */
    private fun setAside(file: File): Boolean {
        val copy = File(file.parentFile, "${file.name}.${file.lastModified()}$ASIDE")
        if (copy.length() != file.length() && !place(copy) { file.copyTo(it, overwrite = true) }) return false
        file.parentFile?.listFiles { other -> other != copy && other.name.startsWith("${file.name}.") && other.name.endsWith(ASIDE) }.orEmpty()
            .sortedByDescending { it.name }.drop(1).forEach { it.delete() }
        return true
    }

    /** 存过的那一份；没有、太久了、或者读不懂，返回 null。 */
    fun list(query: PlazaQuery): PlazaHeld? {
        val file = File(lists(), nameOf(query))
        val root = read(file) ?: return null
        val at = root.optLong("at")
        if (now() - at !in 0 until EXPIRE_MS) {
            file.delete()
            return null
        }
        val cards = root.optJSONArray("cards").objects().mapNotNull(::card).distinctBy { it.key }
        if (cards.isEmpty() || root.optString("words") != query.words) return null
        val byKey = cards.associateBy { it.key }
        val lanes = LinkedHashMap<CommunityLane, CommunityPage>()
        val issues = LinkedHashMap<CommunityLane, String>()
        for (item in root.optJSONArray("lanes").objects()) {
            val lane = CommunityLane(source(item) ?: continue, item.text("phrase") ?: continue)
            item.text("issue")?.let { issues[lane] = it }
            lanes[lane] = CommunityPage(
                cards = item.optJSONArray("keys").texts().distinct().mapNotNull(byKey::get),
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

    /** 翻得太多、超过 [MAX_BYTES] 的不存；之前少翻几页时存的那份还在，还能接着翻。 */
    fun keep(query: PlazaQuery, held: PlazaHeld) {
        val lanes = held.results.lanes.map { (lane, page) ->
            JSONObject().put("src", lane.source.name).put("phrase", lane.phrase).put("page", page.page).put("more", page.more)
                .put("keys", JSONArray(page.cards.map { it.key })).put("asked", JSONArray(page.asked.toList()))
                .with("total", page.total).with("cursor", page.cursor).with("issue", held.results.issues[lane])
        }
        val root = JSONObject().put("at", held.at).put("words", query.words)
            .put("cards", JSONArray(held.results.cards.map(::json))).put("lanes", JSONArray(lanes))
        if (write(File(lists(), nameOf(query)), root.bytes())) trim()
    }

    /** 只留最近存的那几份。 */
    private fun trim() {
        lists().listFiles { file -> file.isFile }.orEmpty().sortedByDescending { it.lastModified() }.drop(MAX_LISTS).forEach { it.delete() }
    }

    private fun read(file: File): JSONObject? = runCatching {
        if (file.isFile && file.length() <= MAX_BYTES) JSONObject(file.readText()) else null
    }.getOrNull()

    /** 读不回来的不写。 */
    private fun write(file: File, bytes: ByteArray): Boolean = bytes.size <= MAX_BYTES && place(file) { it.writeBytes(bytes) }

    /** 先写到旁边再换过去：写到一半被杀掉，原来那份还是好的。 */
    private fun place(file: File, fill: (File) -> Unit): Boolean = runCatching {
        val folder = checkNotNull(file.parentFile)
        folder.mkdirs()
        val part = File(folder, file.name + ".part")
        try {
            fill(part)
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

    /** 只剩下还能认出是谁的。 */
    private fun bare(card: ModelScopeCatalog.ModelCard): JSONObject =
        JSONObject().put("src", card.source.name).put("id", card.repoId).put("account", card.needsAccount)

    private fun card(item: JSONObject): ModelScopeCatalog.ModelCard? {
        val source = source(item) ?: return null
        val id = item.text("id") ?: return null
        val parts = id.split('/')
        if (parts.size != 2 || !parts.all(ModelScopeCatalog::isSafeSegment)) return null
        // 地址没记、或者不对的，按仓库名写一个。
        val url = when (source) {
            CommunitySource.HUGGINGFACE -> item.text("url")?.let(HuggingFaceCatalog::apiUrl) ?: HuggingFaceCatalog.repoPage(parts[0], parts[1])
            CommunitySource.MODELSCOPE -> item.text("url")?.let(ModelScopeCatalog::validateUrl) ?: ModelScopeCatalog.repoPage(parts[0], parts[1])
        }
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

    private fun JSONObject.bytes(): ByteArray = toString().toByteArray(Charsets.UTF_8)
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
        const val MAX_BYTES = 2L * 1024 * 1024
        private const val MAX_TAGS = 20
        private const val MAX_INTRO = 600
        private const val ASIDE = ".bak"
        private val OPEN = "{\"cards\":[".toByteArray()
        private val CLOSE = "]}".toByteArray()

        /** 装不下时一步比一步记得少。 */
        private val LESS: List<PlazaShelf.(ModelScopeCatalog.ModelCard) -> JSONObject> = listOf(
            { json(it.copy(description = null)) },
            { json(it.copy(description = null, tags = emptyList())) },
            { bare(it) },
        )

        private fun nameOf(query: PlazaQuery): String =
            MessageDigest.getInstance("SHA-256").digest("${query.source}\n${query.sort}\n${query.words}".toByteArray(Charsets.UTF_8))
                .take(16).joinToString("") { "%02x".format(it) } + ".json"
    }
}

/**
 * 从一份整个读不懂的 JSON 里，把还完整的小对象一个个捡出来。边读边找，不把整个文件装进内存。
 * 只认里面不再套对象的那种（收藏的每一条就是）；断在半截、或者长得过分的，认得出 `src` 和 `id` 也算。
 */
internal object JsonPieces {
    private const val MAX_CHARS = 32 * 1024 * 1024
    private const val MAX_PIECE = 256 * 1024
    private const val MAX_KEY = 32
    private val NAMES = listOf("src", "id").map { Regex("\"$it\"\\s*:\\s*\"(?:[^\"\\\\]|\\\\.){0,600}\"") }

    fun of(input: Reader): Sequence<JSONObject> = sequence {
        val piece = StringBuilder()
        val head = StringBuilder()
        var inside = false
        var quoted = false
        var escaped = false
        for (i in 0 until MAX_CHARS) {
            val next = input.read()
            if (next < 0) break
            val c = next.toChar()
            if (!opens(head, c)) head.setLength(0)
            if (opens(head, c)) head.append(c)
            // 又是一条的开头：不管前面断在哪、引号配没配上，都从这里重新算起。
            if (c == ':' && head.isNotEmpty()) {
                if (inside) read(piece)?.let { yield(it) }
                piece.setLength(0)
                piece.append(head)
                head.setLength(0)
                inside = true
                quoted = false
                escaped = false
                continue
            }
            if (!inside) continue
            if (piece.length < MAX_PIECE) piece.append(c)
            when {
                escaped -> escaped = false
                quoted && c == '\\' -> escaped = true
                c == '"' -> quoted = !quoted
                c == '}' && !quoted -> {
                    inside = false
                    read(piece)?.let { yield(it) }
                }
            }
        }
        if (inside) read(piece)?.let { yield(it) }
    }

    /** [head] 再接上 [c]，还像不像一条的开头 `{"src":`。写在内容里的引号前面都有反斜杠，不会被认成开头。 */
    private fun opens(head: CharSequence, c: Char): Boolean = when {
        head.isEmpty() -> c == '{'
        head.length == 1 -> c == '"'
        head.length == 2 -> c in 'a'..'z'
        head.last() == '"' -> c == ':'
        else -> c == '"' || (c in 'a'..'z' && head.length < MAX_KEY)
    }

    private fun read(piece: CharSequence): JSONObject? = runCatching { JSONObject(piece.toString()) }
        .recoverCatching { JSONObject(NAMES.joinToString(",", "{", "}") { name -> checkNotNull(name.find(piece)).value }) }.getOrNull()
}
