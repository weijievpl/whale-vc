/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Pure-JVM ModelScope search/repository parser and bounded URL/path policy. */
object ModelScopeCatalog {
    const val MAX_MODELS = 100
    const val MAX_FILES = 5_000
    const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024
    const val DEFAULT_PAGE_SIZE = 20

    /** 一个 RVC 音色的 .pth 至少四五十 MB，整个仓库还没有这么大的，里面不会有。 */
    const val SMALLEST_REPO = 16L * 1024 * 1024
    private const val MAX_PAGE_SIZE = 100

    /** Official ModelScope site/API hosts; LFS CDN hosts are separately regex-gated below. */
    private val apiHosts = setOf("modelscope.cn", "www.modelscope.cn")
    private val lfsCdnHost = Regex("cdn-lfs-[a-z0-9-]+\\.modelscope\\.cn")

    enum class FileKind {
        PTH, INDEX, ZIP;

        companion object {
            /** 不是这三种的返回 null。 */
            fun of(path: String): FileKind? = entries.firstOrNull { path.endsWith("." + it.name, ignoreCase = true) }
        }
    }

    /** 魔搭和 HuggingFace 都支持的四档排序，[api] 和 [hf] 是它们各自认的写法；VoiceModels 不分。界面照这里的顺序排，第一个是默认。 */
    enum class SortBy(val api: String, val hf: String, val label: String) {
        DOWNLOADS("DownloadsCount", "downloads", "最多下载"),
        STARS("StarsCount", "likes", "最多收藏"),
        UPDATED("GmtModified", "lastModified", "最新更新"),
        OVERALL("Default", "trendingScore", "综合"),
    }

    /** 搜索框里写的是什么。 */
    sealed interface Input {
        /** 指名道姓的一个仓库。[link] 是链接指向的那一家；只写了「作者/仓库名」时为 null，也可能只是个带斜杠的搜索词。 */
        data class Repo(val namespace: String, val name: String, val link: CommunitySource?) : Input

        data class Words(val text: String) : Input

        /** 是链接，但不是这两家的模型页。 */
        data object BadLink : Input
    }

    data class ModelCard(
        val repoId: String,
        val name: String,
        val namespace: String,
        val author: String?,
        val downloads: Long?,
        val likes: Long?,
        val description: String?,
        val tags: List<String>,
        val license: String?,
        val modelUrl: String,
        val displayName: String? = null,
        /** 最后更新时间，从 1970 年起的秒数。 */
        val updatedAtSec: Long? = null,
        /** 作者公开头像的地址，已经过 [AuthorFacePolicy.address]；没设或不认识的为 null。 */
        val avatarUrl: String? = null,
        val source: CommunitySource = CommunitySource.MODELSCOPE,
        /** 作者要求先登录、同意条款才给下载。鲸变不碰账号，所以这里下载不了。 */
        val needsAccount: Boolean = false,
        /** 里面有哪几种能认的文件；对方没给文件名的（魔搭）为 null，不知道。 */
        val inside: Set<FileKind>? = null,
        /** 整个仓库多大；对方没说的为 null。 */
        val bytes: Long? = null,
        /** 只登记链接的那一家（VoiceModels）写的：文件真正放在哪。别家的文件就在自己的仓库里，为 null。 */
        val link: VoiceLink? = null,
        /** 登记的那一家自己说，原来的链接已经打不开了。 */
        val dead: Boolean = false,
        /** 整个仓库只有这一个能导入的音色时，它的路径；有好几个，或者对方没给文件名的，为 null。 */
        val sole: String? = null,
    ) {
        /** 几家可能有同名的仓库，认的时候要连着是哪一家。 */
        val key: String get() = "$source:$repoId"

        /**
         * 说的是同一样东西的几种认法，有一种对得上就是重复的：自己这一条、整个仓库、仓库里唯一的那个文件。
         * 一个仓库装着好几个音色的，单说其中一个文件的那一条不算和它重复。
         */
        val same: List<String>
            get() = listOfNotNull(
                key, link?.same,
                VoiceLink.sameHosted(repoId).takeIf { source == CommunitySource.HUGGINGFACE },
                sole?.let { VoiceLink.sameHosted(repoId, it) }.takeIf { source == CommunitySource.HUGGINGFACE },
            )

        /** 文件不在鲸变能下的地方，只能去浏览器里打开原页。 */
        val outside: Boolean get() = source == CommunitySource.VOICE_MODELS && link !is VoiceLink.Hosted

        /** 文件要去哪一家下。 */
        val filesOn: CommunitySource get() = if (link is VoiceLink.Hosted) CommunitySource.HUGGINGFACE else source

        /** 是谁传的。 */
        val by: String get() = author ?: if (source == CommunitySource.VOICE_MODELS) "没写是谁传的" else namespace

        /** 标题里写明是加密的：得用作者自己的软件打开，鲸变导入不了。写着「未加密」「不加密」的不算。 */
        val locked: Boolean get() = LOCKED.containsMatchIn(name) || displayName?.let(LOCKED::containsMatchIn) == true

        /** 看起来能导入。只有明摆着不行的才算不行：写着加密，链接失效了，列出来的文件里没有，或者小得装不下一个音色。 */
        val usable: Boolean
            get() = !locked && !dead && (inside == null || FileKind.PTH in inside || FileKind.ZIP in inside) && (bytes == null || bytes >= SMALLEST_REPO)
    }

    data class ModelFile(
        val path: String,
        val name: String,
        val sizeBytes: Long,
        val sha256: String?,
        val kind: FileKind,
        val downloadUrl: String,
        val source: CommunitySource = CommunitySource.MODELSCOPE,
    )

    /** [total] 是一共搜到多少个，[received] 是这一页对方给了几条（包括没读懂的）。 */
    data class SearchResult(
        val models: List<ModelCard>,
        val issues: List<String>,
        val total: Long? = null,
        val received: Int = 0,
        /** 下一页的记号；按页码翻的没有。 */
        val next: String? = null,
        /** 对方明说这是不是最后一页；没说时为 null，按条数算。 */
        val last: Boolean? = null,
    ) {
        /** 整页都没读懂。和「搜到了 0 个」不是一回事。 */
        val failed: Boolean get() = models.isEmpty() && issues.isNotEmpty()
    }

    data class FilesResult(val files: List<ModelFile>, val rejected: List<String>, val issues: List<String>)

    /** Exact HTTPS host allowlist; rejects user-info, nonstandard ports and malformed URLs. */
    fun validateUrl(raw: String): String? = httpsUrl(raw) { it in apiHosts || lfsCdnHost.matches(it) }

    /** 两家共用的地址检查：只收 HTTPS、标准端口、[allowed] 认得的域名（小写），不收账号、片段和往上跳的路径。 */
    internal fun httpsUrl(raw: String, allowed: (host: String) -> Boolean): String? = runCatching {
        require(raw.isNotBlank() && raw.none { it.isWhitespace() || it.code < 0x20 || it.code in 0x7f..0x9f })
        val parsed = URI(raw.trim())
        val uri = parsed.normalize()
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        require(uri.scheme.equals("https", ignoreCase = true))
        require(allowed(host))
        require(uri.userInfo == null)
        require(uri.port == -1 || uri.port == 443)
        require(uri.rawFragment == null)
        // Check decoded original path before normalize(), which would erase traversal evidence.
        require(!parsed.path.orEmpty().split('/').any { it == ".." || it == "." })
        uri.toASCIIString()
    }.getOrNull()

    data class SearchRequest(val url: String, val jsonBody: String)

    /** Current ModelScope public search API (PUT /api/v1/dolphin/models). */
    fun searchRequest(query: String, page: Int = 1, pageSize: Int = DEFAULT_PAGE_SIZE, sort: SortBy = SortBy.DOWNLOADS): SearchRequest {
        require(query.isNotBlank()) { "搜索词不能为空" }
        require(page in 1..10_000) { "页码超出范围" }
        require(pageSize in 1..MAX_PAGE_SIZE) { "每页数量超出范围" }
        val body = JSONObject()
            .put("PageSize", pageSize)
            .put("PageNumber", page)
            .put("SortBy", sort.api)
            .put("Target", "")
            .put("SingleCriterion", JSONArray())
            .put("Name", query.trim())
            .toString()
        return SearchRequest("https://modelscope.cn/api/v1/dolphin/models", body)
    }

    // 不用 \w：安卓上它连中文也认。
    private val modelPage = Regex(
        "(?<![A-Za-z0-9.@/_-])(?:https?://)?(?:www\\.|m\\.)?modelscope\\.cn/models/([A-Za-z0-9][A-Za-z0-9_.-]*)/([A-Za-z0-9_.-]+)",
        RegexOption.IGNORE_CASE,
    )
    private val hfPage = Regex(
        "(?<![A-Za-z0-9.@/_-])(?:https?://)?(?:www\\.)?(?:huggingface\\.co|hf\\.co|hf-mirror\\.com)/" +
            "(?!(?:datasets|spaces|models|docs|api|blog|papers|collections|tasks|organizations|settings|learn|posts|join|login)/)" +
            "([A-Za-z0-9][A-Za-z0-9_.-]*)/([A-Za-z0-9_.-]+)",
        RegexOption.IGNORE_CASE,
    )
    private val ownerAndRepo = Regex("([A-Za-z0-9][A-Za-z0-9_.-]*)/([A-Za-z0-9_.-]+)")
    private val anyLink = Regex("https?://|(?:^|\\s)(?:[a-z0-9-]+\\.)*(?:modelscope\\.[a-z]+|huggingface\\.co|hf\\.co|hf-mirror\\.com)(?:/|\\s|$)", RegexOption.IGNORE_CASE)

    /** 粘贴的模型页链接（夹在分享文字里也行）、「作者/仓库名」，或者普通的搜索词。 */
    fun readInput(raw: String): Input {
        val text = raw.trim()
        for ((page, source) in listOf(modelPage to CommunitySource.MODELSCOPE, hfPage to CommunitySource.HUGGINGFACE)) {
            val hit = page.find(text) ?: continue
            val name = hit.groupValues[2].trimEnd('.')
            if (isSafeSegment(name)) return Input.Repo(hit.groupValues[1], name, link = source)
        }
        if (anyLink.containsMatchIn(text)) return Input.BadLink
        ownerAndRepo.matchEntire(text)?.let { hit ->
            if (isSafeSegment(hit.groupValues[2])) return Input.Repo(hit.groupValues[1], hit.groupValues[2], link = null)
        }
        return Input.Words(text)
    }

    /** 单个仓库的介绍：名字、下载量、许可这些。 */
    fun repoInfoUrl(namespace: String, repository: String): String {
        require(isSafeSegment(namespace) && isSafeSegment(repository)) { "仓库路径包含非法片段" }
        return "https://modelscope.cn/api/v1/models/${encodePath(namespace)}/${encodePath(repository)}"
    }

    /** 读不懂时返回 null。 */
    fun parseRepoInfo(json: String): ModelCard? {
        val root = parseRoot(json) ?: return null
        return readCard(root.objectValue("data") ?: root).card
    }

    /** 仓库的网页。 */
    fun repoPage(namespace: String, repository: String): String = "https://modelscope.cn/models/${encodePath(namespace)}/${encodePath(repository)}"

    /** Public repo file listing endpoint. Namespace/repository/revision are single path segments. */
    /** [root] 是只看哪个文件夹，空串是整个仓库；[deep] 为 false 时只列这一层，不往里走。返回的路径都从仓库最外面写起。 */
    fun repoFilesUrl(namespace: String, repository: String, revision: String = "master", root: String = "", deep: Boolean = true): String {
        require(isSafeSegment(namespace) && isSafeSegment(repository) && isSafeRevision(revision)) {
            "仓库路径包含非法片段"
        }
        return "https://modelscope.cn/api/v1/models/${encodePath(namespace)}/${encodePath(repository)}/repo/files?Revision=${encode(revision)}&Recursive=$deep" +
            (if (root.isEmpty()) "" else "&Root=${encode(root)}")
    }

    fun parseSearchResponse(json: String): SearchResult {
        val root = parseRoot(json) ?: return SearchResult(emptyList(), listOf("ModelScope搜索结果JSON无效"))
        val array = findArray(root, setOf("models", "model_list", "results", "records", "items", "list", "data"))
            ?: return SearchResult(emptyList(), listOf("ModelScope搜索结果中没有模型列表"))
        if (array.length() > MAX_MODELS) return SearchResult(emptyList(), listOf("ModelScope结果超过${MAX_MODELS}条上限"))

        val models = mutableListOf<ModelCard>()
        val issues = mutableListOf<String>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index)
            if (item == null) {
                issues += "第${index + 1}条不是模型对象"
                continue
            }
            val read = readCard(item)
            read.card?.let { models += it }
            read.issue?.let { issues += "第${index + 1}条$it" }
        }
        return SearchResult(models, issues, total = findTotal(root), received = array.length())
    }

    private class ReadCard(val card: ModelCard?, val issue: String?)

    private fun readCard(item: JSONObject): ReadCard {
        val rawPath = item.string("path")
        val itemName = item.string("name", "modelName", "model_name", "repoName", "repo_name")
        val isPublicSearchShape = !rawPath.isNullOrBlank() && '/' !in rawPath && !itemName.isNullOrBlank()
        val declaredNamespace = if (isPublicSearchShape) rawPath else item.string("namespace", "owner", "path", "organization", "user")
            ?: item.objectValue("namespace", "owner")?.string("name", "username", "id")
        val name = itemName ?: item.string("id")
            ?: item.objectValue("model", "repository", "repo")?.string("name", "id")
        val repoId = item.string("repoId", "repo_id", "modelId", "model_id", "fullName", "full_name")
            ?: if (!declaredNamespace.isNullOrBlank() && !name.isNullOrBlank()) "$declaredNamespace/$name" else null
        val parts = repoId?.split('/')
        val actualNamespace = parts?.getOrNull(0)
        val repoName = parts?.getOrNull(1)
        val displayName = name?.takeIf { it.isNotBlank() } ?: repoName
        if (repoId.isNullOrBlank() || parts?.size != 2 || actualNamespace.isNullOrBlank() || repoName.isNullOrBlank() ||
            (declaredNamespace != null && declaredNamespace != actualNamespace) ||
            !isSafeSegment(actualNamespace) || !isSafeSegment(repoName)
        ) return ReadCard(null, "缺少安全的模型仓库标识")
        val modelUrl = validateUrl(item.string("url", "modelUrl", "model_url", "repoUrl", "repo_url")
            ?: repoPage(actualNamespace, repoName))
            ?: return ReadCard(null, "（$actualNamespace/$repoName）的模型地址不安全")
        val tags = item.arrayValue("tags", "labels", "tasks")?.let(::stringList).orEmpty()
        // 组织名下的仓库，作者就是这个组织；CreatedBy 只是替它上传的那个账号。
        val organization = item.objectValue("organization")
        val team = organization?.string("fullName") ?: organization?.string("name")
        val card = ModelCard(
            repoId = "$actualNamespace/$repoName",
            name = displayName ?: repoName,
            namespace = actualNamespace,
            author = team ?: item.string("author", "creator", "createdBy", "created_by", "username") ?: actualNamespace,
            downloads = item.long("downloads", "downloadCount", "download_count", "pullCount", "pull_count"),
            likes = item.long("likes", "starCount", "stars", "likeCount", "like_count", "star_count"),
            description = item.string("description", "summary", "readme", "introduction"),
            tags = tags.take(100),
            license = item.string("license", "licenseName", "license_name")?.takeIf { it.isNotBlank() },
            modelUrl = modelUrl,
            displayName = item.string("chineseName", "chinese_name")?.takeIf { it.isNotBlank() },
            updatedAtSec = item.long("lastUpdatedTime", "gmtModified")?.takeIf { it > 0L },
            avatarUrl = AuthorFacePolicy.address(if (team != null) organization?.string("avatar") else item.string("avatar")),
            // 0 是对方没统计，不是空的。
            bytes = item.long("storageSize")?.takeIf { it > 0L },
        )
        return ReadCard(card, null)
    }

    /** Parses common ModelScope repo-file response envelopes; malformed/unsafe files are rejected individually. */
    fun parseRepoFiles(
        json: String,
        namespace: String,
        repository: String,
        revision: String = "master",
    ): FilesResult {
        if (!isSafeSegment(namespace) || !isSafeSegment(repository) || !isSafeRevision(revision)) {
            return FilesResult(emptyList(), emptyList(), listOf("仓库标识或版本路径不安全"))
        }
        val root = parseRoot(json) ?: return FilesResult(emptyList(), emptyList(), listOf("ModelScope文件列表JSON无效"))
        val array = findArray(root, setOf("files", "filelist", "file_list", "items", "records", "results", "data"))
            ?: return FilesResult(emptyList(), emptyList(), listOf("ModelScope响应中没有文件列表"))
        if (array.length() > MAX_FILES) return FilesResult(emptyList(), emptyList(), listOf("文件列表超过${MAX_FILES}条上限"))

        val files = mutableListOf<ModelFile>()
        val rejected = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val rawPath = item.string("path", "filePath", "file_path", "name", "Key") ?: continue
            val path = normalizeSafePath(rawPath)
            if (path == null) {
                rejected += rawPath.take(160)
                continue
            }
            val kind = FileKind.of(path) ?: continue
            val size = item.long("size", "Size", "sizeBytes", "size_bytes", "fileSize", "file_size")
            if (size == null || size !in 1..MAX_FILE_BYTES) {
                rejected += "$path (size缺失、无效或超过2GiB)"
                continue
            }
            val url = validateUrl(item.string("downloadUrl", "download_url", "DownloadUrl", "url", "Url") ?: fileUrl(namespace, repository, path, revision))
            if (url == null) {
                rejected += "$path (下载URL不安全)"
                continue
            }
            val hash = item.string("sha256", "hash", "hashValue", "oid")
                ?.takeIf { it.matches(Regex("(?i)[0-9a-f]{64}")) }
                ?.lowercase(Locale.ROOT)
            files += ModelFile(path, path.substringAfterLast('/'), size, hash, kind, url)
        }
        return FilesResult(files, rejected, emptyList())
    }

    /** 对方没给地址时，照着路径写一个。 */
    internal fun fileUrl(namespace: String, repository: String, path: String, revision: String = "master"): String =
        "https://modelscope.cn/models/${encodePath(namespace)}/${encodePath(repository)}/resolve/${encodePath(revision)}/${path.split('/').joinToString("/") { encodePath(it) }}"

    /** Reject traversal, absolute, drive-prefixed, backslash and percent-encoded traversal paths. */
    fun normalizeSafePath(rawPath: String): String? = runCatching {
        val raw = rawPath.trim()
        require(raw.isNotEmpty() && raw.length <= 1024)
        require(!raw.startsWith('/') && !raw.startsWith('\\'))
        require(!Regex("^[A-Za-z]:").containsMatchIn(raw))
        require('\\' !in raw && '\u0000' !in raw)
        // Decode repeatedly so %2e%2e, %252e%252e, and encoded separators cannot bypass checks.
        var decoded = raw
        repeat(3) {
            val next = URLDecoder.decode(decoded.replace("+", "%2B"), StandardCharsets.UTF_8.name())
            require(next.isNotEmpty() && !next.startsWith('/') && '\\' !in next && '\u0000' !in next)
            require(!Regex("^[A-Za-z]:").containsMatchIn(next))
            require(next.split('/').all { it.isNotEmpty() && it != "." && it != ".." })
            decoded = next
        }
        decoded
    }.getOrNull()

    fun isAllowedUrl(rawUrl: String): Boolean = validateUrl(rawUrl) != null
    fun isAllowedApiUrl(rawUrl: String): Boolean = validateUrl(rawUrl)?.let { URI(it).host?.lowercase(Locale.ROOT) in apiHosts } == true

    /** 「加密」前面没有「不」「没」「解除」这一类字。 */
    private val LOCKED = Regex("(?<![未不无非没免去])(?<!没有|不是|不用|不需|不需要|无需|不再|未经|取消|解除)加密")

    internal fun isSafeSegment(value: String): Boolean = value.isNotBlank() && value.length <= 128 &&
        value != "." && value != ".." && value.none { it == '/' || it == '\\' || it == '\u0000' } &&
        !Regex("^[A-Za-z]:").containsMatchIn(value)

    private fun isSafeRevision(value: String): Boolean = value.isNotBlank() && value.length <= 128 &&
        '\\' !in value && '\u0000' !in value && value.split('/').none { it.isBlank() || it == "." || it == ".." }

    private fun parseRoot(json: String): JSONObject? = try {
        JSONObject(json.trimStart().removePrefix("\uFEFF"))
    } catch (_: Exception) { null }

    private fun findArray(root: JSONObject, names: Set<String>, depth: Int = 0): JSONArray? {
        if (depth > 4) return null
        root.arrayValue(*names.toTypedArray())?.let { return it }
        for (key in listOf("data", "Data", "result", "Result", "payload", "Payload", "model", "Model")) {
            val child = root.objectValue(key) ?: continue
            findArray(child, names, depth + 1)?.let { return it }
        }
        return null
    }

    /** 总数和模型列表放在同一层。 */
    private fun findTotal(root: JSONObject, depth: Int = 0): Long? {
        root.long("totalCount", "total")?.let { return it }
        if (depth > 4) return null
        return listOf("data", "result", "payload", "model").firstNotNullOfOrNull { key -> root.objectValue(key)?.let { findTotal(it, depth + 1) } }
    }

    private fun JSONObject.findKey(vararg names: String): String? = pickKey(keys(), names.asList())

    /**
     * [names] 按先后排优先级，和 JSON 里谁写在前面无关。魔搭每条文件记录里 Name（只有文件名）写在 Path（完整路径）前面，
     * 碰到哪个用哪个的话，子目录里的 model.pth 会全变成同一个名字，下载地址也跟着错。
     */
    internal fun pickKey(keys: Iterator<String>, names: List<String>): String? {
        val wanted = names.map { canonical(it) }
        var best: String? = null
        var bestRank = wanted.size
        for (key in keys) {
            val rank = wanted.indexOf(canonical(key))
            if (rank in 0 until bestRank) {
                best = key
                bestRank = rank
            }
        }
        return best
    }

    private fun canonical(value: String): String = value.filter { it.isLetterOrDigit() }.lowercase(Locale.ROOT)
    private fun JSONObject.string(vararg names: String): String? {
        val key = findKey(*names) ?: return null
        val value = opt(key)
        return when (value) {
            is String -> value.trim().takeIf { it.isNotEmpty() }
            is Number, is Boolean -> value.toString()
            null -> null
            else -> null
        }
    }
    private fun JSONObject.long(vararg names: String): Long? = string(*names)?.toLongOrNull()?.takeIf { it >= 0L }
    private fun JSONObject.objectValue(vararg names: String): JSONObject? = findKey(*names)?.let { optJSONObject(it) }
    private fun JSONObject.arrayValue(vararg names: String): JSONArray? = findKey(*names)?.let { optJSONArray(it) }
    private fun stringList(array: JSONArray): List<String> = (0 until array.length()).mapNotNull { i ->
        when (val value = array.opt(i)) {
            is String -> value.trim().takeIf { it.isNotEmpty() }
            is JSONObject -> value.string("name", "label", "tag")
            else -> null
        }
    }

    internal fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
    private fun encodePath(value: String): String = encode(value).replace("%2F", "%252F")
}
