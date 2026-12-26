/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context
import com.rvc.app.pthimport.PthConvert
import com.rvc.app.pthimport.PthHead
import com.rvc.app.pthimport.PthImportErrors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID

/**
 * Network and import entry points for the v1.0 model hub.
 *
 * This is deliberately independent from Compose and RvcViewModel. Existing production VM catalog
 * flows still use the legacy Catalog.RoleEntry API; callers that adopt this controller must map
 * these results into their own UI state and explicitly refresh local roles after import.
 */
object ModelHubNetwork {
    const val DEFAULT_GITHUB_CATALOG_URL = "https://raw.githubusercontent.com/weijievpl/whale-vc-models/main/catalog.json"
    const val DEFAULT_MODEL_SCOPE_QUERY = "RVC"
    const val SEARCH_PAGE_SIZE = 20
    const val MAX_JSON_BYTES = 2 * 1024 * 1024
    /** ModelScopeCatalog currently caps one parsed page at 2,000 entries; this controller allows at most 10k. */
    const val MAX_RECURSIVE_FILE_ENTRIES = 10_000
    /** 实测：再大的仓库，魔搭的文件列表也只给这么多条，也没有下一页。 */
    const val SERVER_LIST_LIMIT = 3_000
    private const val CONNECT_TIMEOUT_MS = 7_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val MAX_REDIRECTS = 5
    private const val SHA256 = "^[0-9a-fA-F]{64}$"

    data class ModelScopeFile(
        val metadata: ModelScopeCatalog.ModelFile,
        /** Null when the public API omitted a verifiable SHA-256. Such a file cannot be downloaded. */
        val sha256: String?,
    )

    data class ModelScopeFilesResult(
        val files: List<ModelScopeFile>,
        val rejected: List<String>,
        val issues: List<String>,
        /** 列表里另外那些文件的扩展名（小写）。没有能导入的文件时，靠它说清楚这里面装的是什么。 */
        val others: Set<String> = emptySet(),
        /** 仓库太大，列表不全。 */
        val truncated: Boolean = false,
    )

    /** 对方说没有这个地址。 */
    private class NotFound : java.io.IOException("ModelScope请求失败（HTTP 404）")

    data class Progress(
        val stage: String,
        val percent: Int? = null,
        val downloadedBytes: Long? = null,
        val totalBytes: Long? = null,
    )

    data class ImportedRole(
        val roleId: String,
        val sampleRate: Int,
        val version: String,
        val hasIndex: Boolean,
    )

    data class ImportResult(val imported: ImportedRole?, val error: String?)

    private data class HttpText(val body: String, val finalUrl: String, val status: Int)

    /** Fetches a parsed GitHub universal catalog from the caller's URL or the configured default. */
    suspend fun fetchGitHubCatalog(
        rawCatalogUrl: String = DEFAULT_GITHUB_CATALOG_URL,
    ): GitHubVoiceCatalogClient.Result = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        GitHubVoiceCatalogClient.fetch(rawCatalogUrl)
    }

    /** v0.9.6 PR 4：用户订阅的自定义公网 HTTPS catalog.json（同一套解析与校验）。 */
    suspend fun fetchCustomCatalog(url: String): GitHubVoiceCatalogClient.Result = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        GitHubVoiceCatalogClient.fetchCustom(url)
    }

    /** 搜一页公开模型，每页 [SEARCH_PAGE_SIZE] 个。排序交给魔搭，这里不改顺序也不加推荐。 */
    suspend fun searchModelScope(
        query: String,
        sort: ModelScopeCatalog.SortBy = ModelScopeCatalog.SortBy.DOWNLOADS,
        page: Int = 1,
    ): ModelScopeCatalog.SearchResult = withContext(Dispatchers.IO) {
        val request = ModelScopeCatalog.searchRequest(query, page, SEARCH_PAGE_SIZE, sort)
        val response = requestBoundedText(
            startUrl = request.url,
            method = "PUT",
            jsonBody = request.jsonBody,
        )
        ModelScopeCatalog.parseSearchResponse(response.body)
    }

    /** 直接找一个仓库；没有或没公开时返回 null。 */
    suspend fun findModelScopeRepo(namespace: String, name: String): ModelScopeCatalog.ModelCard? = withContext(Dispatchers.IO) {
        try {
            val body = fetchModelScopeJson(ModelScopeCatalog.repoInfoUrl(namespace, name)).body
            ModelScopeCatalog.parseRepoInfo(body) ?: error("ModelScope仓库信息JSON无效")
        } catch (_: NotFound) {
            null
        }
    }

    /**
     * Lists recursive PTH/index metadata for one real search result. Only exact modelscope.cn hosts
     * are allowed at every metadata-request redirect. Results without SHA-256 remain visible but
     * carry sha256=null and are rejected by importModelScopeFiles.
     */
    suspend fun listModelScopeFiles(
        card: ModelScopeCatalog.ModelCard,
        revision: String,
    ): ModelScopeFilesResult = withContext(Dispatchers.IO) {
        require(ModelScopeCatalog.isAllowedUrl(card.modelUrl)) { "ModelScope模型地址不安全" }
        val url = ModelScopeCatalog.repoFilesUrl(card.namespace, card.name, revision)
        val response = fetchModelScopeJson(url)
        parseModelScopeFilesBounded(response.body, card.namespace, card.name, revision)
    }

    /** Stable UI adapter overload retaining the search-result model card. */
    suspend fun listModelScopeFiles(model: ModelScopeCatalog.ModelCard): ModelScopeFilesResult =
        listModelScopeFiles(model, revision = "master")

    /** Repository-oriented API for callers that only retain namespace and repository name. */
    suspend fun listModelScopeFiles(namespace: String, repository: String): ModelScopeCatalog.FilesResult =
        withContext(Dispatchers.IO) {
            val response = fetchModelScopeJson(ModelScopeCatalog.repoFilesUrl(namespace, repository))
            val files = parseModelScopeFilesBounded(response.body, namespace, repository, "master")
            ModelScopeCatalog.FilesResult(
                files = files.files.map { it.metadata.copy(sha256 = it.sha256) },
                rejected = files.rejected,
                issues = files.issues,
            )
        }

    /**
     * Downloads a user-selected PTH and optional INDEX with SharedDownloader's size/SHA checks,
     * converts them on device, and registers the resulting role. No file is auto-downloaded.
     * The caller must require explicit license acknowledgement before calling this function.
     */
    suspend fun importModelScopeFiles(
        context: Context,
        card: ModelScopeCatalog.ModelCard,
        pth: ModelScopeFile,
        index: ModelScopeFile? = null,
        licenseConfirmed: Boolean,
        preferredTier: String = "std",
        buildBothTiers: Boolean = false,
        onProgress: (Progress) -> Unit = {},
    ): ImportResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val job = currentCoroutineContext()[Job]
        var downloadStage: File? = null
        var conversionStage: File? = null
        try {
            currentCoroutineContext().ensureActive()
            if (!licenseConfirmed) return@withContext ImportResult(null, "请先确认这个模型的使用许可")
            if (pth.metadata.kind != ModelScopeCatalog.FileKind.PTH) {
                return@withContext ImportResult(null, "请选择 .pth 模型文件")
            }
            if (index != null && index.metadata.kind != ModelScopeCatalog.FileKind.INDEX) {
                return@withContext ImportResult(null, "索引要选 .index 文件")
            }
            if (preferredTier !in setOf("std", "b50")) {
                return@withContext ImportResult(null, "转换档位无效")
            }
            // 一个仓库常常装着几十个人的声音：名字跟着文件走，重名的也在下载前就说。
            val voiceName = ModelScopeSelectionPolicy.voiceName(pth.metadata.path, card)
            if (RoleManager.resolveRoleDir(appContext.filesDir, PthConvert.cleanVoiceId("$voiceName.pth")) != null) {
                return@withContext ImportResult(null, PthImportErrors.ERR_VOICE_EXISTS)
            }
            validateDownloadFile(pth)?.let { return@withContext ImportResult(null, it) }
            index?.let { validateDownloadFile(it)?.let { reason -> return@withContext ImportResult(null, reason) } }

            downloadStage = File(appContext.cacheDir, "modelhub-${UUID.randomUUID()}")
            check(downloadStage.mkdirs() || downloadStage.isDirectory) { "无法创建模型下载暂存目录" }
            val pthFile = File(downloadStage, "voice.pth")
            val indexFile = index?.let { File(downloadStage, "voice.index") }

            fun cancellationCheck() { job?.ensureActive() }
            fun progress(stage: String, done: Long? = null, total: Long? = null) {
                cancellationCheck()
                val percent = if (done != null && total != null && total > 0L) {
                    ((done * 100L) / total).toInt().coerceIn(0, 100)
                } else null
                onProgress(Progress(stage, percent, done, total))
            }

            progress("正在下载音色…", 0L, pth.metadata.sizeBytes)
            downloadModelScopeFile(
                rawUrl = pth.metadata.downloadUrl,
                dest = pthFile,
                expectedSize = pth.metadata.sizeBytes,
                expectedSha256 = requireNotNull(pth.sha256) { "这个文件无法确认是不是原版，为了安全没有下载" },
                checkActive = ::cancellationCheck,
                // 不是 RVC 的模型，看开头就知道，不用等几十 MB 下完。
                inspect = { head -> PthHead.refuse(head)?.let { error(it) } },
                onProgress = { done, total -> progress("正在下载音色…", done, total) },
            )

            if (index != null && indexFile != null) {
                progress("正在下载索引…", 0L, index.metadata.sizeBytes)
                downloadModelScopeFile(
                    rawUrl = index.metadata.downloadUrl,
                    dest = indexFile,
                    expectedSize = index.metadata.sizeBytes,
                    expectedSha256 = requireNotNull(index.sha256) { "这个文件无法确认是不是原版，为了安全没有下载" },
                    checkActive = ::cancellationCheck,
                    onProgress = { done, total -> progress("正在下载索引…", done, total) },
                )
                cancellationCheck()
            }

            progress("正在转换成手机能用的格式…")
            var conversionError: String? = null
            val converted = PthConvert.runFiles(
                ctx = appContext,
                pthFile = pthFile,
                indexFile = indexFile,
                displayName = "$voiceName.pth",
                progress = { stage, pct -> progress(stage, pct.toLong(), 100L) },
                onFail = { message -> conversionError = message; onProgress(Progress(message)) },
                preferredTier = preferredTier,
                buildBothTiers = buildBothTiers,
                isCancelled = { job?.isActive == false },
            )
            if (converted != null) {
                conversionStage = listOfNotNull(converted.generatorStd, converted.generatorB50).firstOrNull()?.parentFile
            }
            cancellationCheck()
            if (converted == null) return@withContext ImportResult(null, conversionError ?: "模型转换失败")

            val stage = conversionStage ?: return@withContext ImportResult(null, "转换中途出错，请再试一次")
            val safeStage = stage.canonicalFile
            val rolesDir = RoleManager.rolesDir(appContext.filesDir).canonicalFile
            require(safeStage.parentFile == rolesDir && safeStage.name.startsWith(".pth-stage-")) {
                "转换暂存目录不符合安全边界"
            }
            if (RoleManager.resolveRoleDir(appContext.filesDir, converted.vid) != null) {
                return@withContext ImportResult(null, "已经有同名的音色，请先改名或删掉旧的")
            }
            progress("正在装进音色库…")
            val finalId = RoleManager.registerImportedRole(
                filesDir = appContext.filesDir,
                vid = converted.vid,
                generatorStd = converted.generatorStd,
                generatorB50 = converted.generatorB50,
                indexBin = converted.indexBin,
                sr = converted.sr,
                version = converted.version,
                allowSingleTier = true,
                outputSampleRates = converted.outputSampleRates,
                info = converted.info,
                indexNote = converted.indexNote,
            )
            conversionStage = null // Registration transaction promoted the stage into roles/<vid>.
            // T-107 F1：缓存只认注册事务确认的最终角色 ID。
            converted.buildKey?.let { com.rvc.app.pthimport.PthInstall.bindFinal(it, finalId) }
            progress("音色已导入", 1L, 1L)
            ImportResult(
                ImportedRole(finalId, converted.sr, converted.version, converted.indexBin != null),
                null,
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            ImportResult(null, PlainWords.why(e))
        } finally {
            conversionStage?.let { safeDeleteStage(it, appContext.filesDir) }
            downloadStage?.let { runCatching { it.deleteRecursively() } }
        }
    }

    /**
     * 把一个 .zip 下载到 [dir]（先清空），大小和内容都对才返回；怎么拆、怎么配对交给本地压缩包那条路。
     * 在 IO 线程上调用。[checkActive] 抛出就停，[dir] 由调用方删除。
     */
    fun downloadModelScopeArchive(file: ModelScopeFile, dir: File, checkActive: () -> Unit, onProgress: (Long, Long?) -> Unit): File {
        require(file.metadata.kind == ModelScopeCatalog.FileKind.ZIP) { "请选择 .zip 文件" }
        validateDownloadFile(file)?.let { error(it) }
        dir.deleteRecursively()
        check(dir.isDirectory || dir.mkdirs()) { "没能创建临时文件夹" }
        require(dir.usableSpace == 0L || dir.usableSpace > file.metadata.sizeBytes) { PthImportErrors.ERR_NO_DISK }
        val zip = File(dir, "voice.zip")
        downloadModelScopeFile(
            rawUrl = file.metadata.downloadUrl,
            dest = zip,
            expectedSize = file.metadata.sizeBytes,
            expectedSha256 = requireNotNull(file.sha256),
            checkActive = checkActive,
            onProgress = onProgress,
        )
        return zip
    }

    private fun validateDownloadFile(file: ModelScopeFile): String? {
        if (file.sha256.isNullOrBlank() || !Regex(SHA256).matches(file.sha256)) {
            return "${file.metadata.name} 无法确认是不是原版，为了安全不能下载"
        }
        if (file.metadata.sizeBytes !in 1..ModelScopeCatalog.MAX_FILE_BYTES) {
            return "${file.metadata.name} 太大或大小不对，不能下载"
        }
        if (ModelScopeCatalog.validateUrl(file.metadata.downloadUrl) == null) {
            return "${file.metadata.name} 的下载地址有问题，不能下载"
        }
        return null
    }

    private suspend fun fetchModelScopeJson(rawUrl: String): HttpText {
        val safeStart = ModelScopeCatalog.validateUrl(rawUrl) ?: error("仅允许modelscope.cn的HTTPS地址")
        return requestBoundedText(safeStart)
    }

    /** HTTP reader with explicit redirects; every hop must remain on the exact ModelScope host allowlist. */
    private suspend fun requestBoundedText(
        startUrl: String,
        method: String = "GET",
        jsonBody: String? = null,
    ): HttpText {
        var current = requireAllowedModelScopeApiUrl(startUrl)
        repeat(MAX_REDIRECTS + 1) { hop ->
            currentCoroutineContext().ensureActive()
            val connection = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                requestMethod = method
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "WhaleVC-ModelHub/1.0")
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
            }
            try {
                if (jsonBody != null) {
                    connection.outputStream.use { output ->
                        output.write(jsonBody.toByteArray(Charsets.UTF_8))
                    }
                }
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location") ?: error("ModelScope重定向缺少Location")
                    require(hop < MAX_REDIRECTS) { "ModelScope重定向次数超限" }
                    val next = URL(URL(current), location).toString()
                    current = requireAllowedModelScopeApiUrl(next)
                } else {
                    if (code == HttpURLConnection.HTTP_NOT_FOUND) throw NotFound()
                    require(code in 200..299) { "ModelScope请求失败（HTTP $code）" }
                    val body = readBounded(connection, MAX_JSON_BYTES)
                    return HttpText(body.toString(Charsets.UTF_8), current, code)
                }
            } finally {
                connection.disconnect()
            }
        }
        error("ModelScope重定向次数超限")
    }

    private suspend fun readBounded(connection: HttpURLConnection, maxBytes: Int): ByteArray {
        val declared = connection.contentLengthLong
        require(declared < 0L || declared <= maxBytes) { "ModelScope JSON超过2 MiB上限" }
        val output = ByteArrayOutputStream(minOf(maxBytes, maxOf(1024, declared.coerceAtLeast(0L).toInt())))
        val buffer = ByteArray(8 * 1024)
        var total = 0
        connection.inputStream.use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= maxBytes) { "ModelScope JSON超过2 MiB上限" }
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray()
    }

    /** Bounded one-file transfer: every redirect stays on ModelScope HTTPS and bytes/hash are checked. */
    private fun downloadModelScopeFile(
        rawUrl: String,
        dest: File,
        expectedSize: Long,
        expectedSha256: String,
        checkActive: () -> Unit,
        /** 收到开头 [PthHead.BYTES] 个字节时看一眼，抛出就不再往下收。 */
        inspect: (ByteArray) -> Unit = {},
        onProgress: (Long, Long?) -> Unit,
    ) {
        require(expectedSize in 1..ModelScopeCatalog.MAX_FILE_BYTES) { "模型文件大小超出 2 GiB 上限" }
        require(Regex(SHA256).matches(expectedSha256)) { "模型文件 SHA-256 无效" }
        var current = requireAllowedModelScopeUrl(rawUrl)
        var connection: HttpURLConnection? = null
        val part = File(dest.parentFile, dest.name + ".download.part")
        part.delete()
        try {
            repeat(MAX_REDIRECTS + 1) { hop ->
                checkActive()
                val response = (URL(current).openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("User-Agent", "WhaleVC-ModelHub/1.0")
                }
                connection = response
                val code = response.responseCode
                if (code in 300..399) {
                    val location = response.getHeaderField("Location") ?: error("模型下载重定向缺少Location")
                    require(hop < MAX_REDIRECTS) { "模型下载重定向次数超限" }
                    current = requireAllowedModelScopeUrl(URL(current).toURI().resolve(location).toString())
                    response.disconnect()
                    connection = null
                } else {
                    require(code in 200..299) { "模型下载失败（HTTP $code）" }
                    val declared = response.contentLengthLong
                    require(declared < 0L || declared <= expectedSize) { "模型响应大于目录声明体积" }
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    var total = 0L
                    val head = ByteArray(PthHead.BYTES)
                    var seen = 0
                    response.inputStream.use { input ->
                        java.io.FileOutputStream(part).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                checkActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                require(total <= expectedSize) { "模型下载超过目录声明体积" }
                                if (seen < head.size) {
                                    val take = minOf(count, head.size - seen)
                                    buffer.copyInto(head, seen, 0, take)
                                    seen += take
                                    if (seen == head.size) inspect(head)
                                }
                                digest.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                                onProgress(total, expectedSize)
                            }
                            output.fd.sync()
                        }
                    }
                    require(total == expectedSize) { "模型下载体积不符：$total / $expectedSize" }
                    val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
                    require(actualHash.equals(expectedSha256, ignoreCase = true)) { "模型下载 SHA-256 校验失败" }
                    checkActive()
                    dest.parentFile?.mkdirs()
                    if (dest.exists() && !dest.delete()) error("无法替换模型目标文件")
                    require(part.renameTo(dest)) { "无法提交下载文件" }
                    return
                }
            }
            error("模型下载重定向次数超限")
        } finally {
            connection?.disconnect()
            part.delete()
        }
    }

    private fun requireAllowedModelScopeUrl(raw: String): String {
        val safe = ModelScopeCatalog.validateUrl(raw) ?: error("检测到不允许的ModelScope URL/重定向目标")
        require(ModelScopeCatalog.isAllowedDownloadUrl(safe)) { "ModelScope下载URL主机不在白名单内" }
        return safe
    }

    private fun requireAllowedModelScopeApiUrl(raw: String): String {
        val safe = requireAllowedModelScopeUrl(raw)
        require(ModelScopeCatalog.isAllowedApiUrl(safe)) {
            "ModelScope API重定向目标必须留在官网主机"
        }
        return safe
    }

    internal fun parseModelScopeFilesBounded(
        json: String,
        namespace: String,
        repository: String,
        revision: String,
    ): ModelScopeFilesResult {
        if (json.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) {
            return ModelScopeFilesResult(emptyList(), emptyList(), listOf("ModelScope文件列表JSON超过2 MiB上限"))
        }
        val root = runCatching { JSONObject(json.trimStart().removePrefix("\uFEFF")) }.getOrNull()
            ?: return ModelScopeFilesResult(emptyList(), emptyList(), listOf("ModelScope文件列表JSON无效"))
        val array = findFileArray(root) ?: return ModelScopeFilesResult(
            emptyList(), emptyList(), listOf("ModelScope响应中没有递归文件列表"),
        )
        if (array.length() > MAX_RECURSIVE_FILE_ENTRIES) return ModelScopeFilesResult(
            emptyList(), emptyList(), listOf("递归文件列表超过${MAX_RECURSIVE_FILE_ENTRIES}条上限"),
        )

        val hashes = fileHashes(array)
        val accepted = mutableListOf<ModelScopeFile>()
        val rejected = mutableListOf<String>()
        val issues = mutableListOf<String>()
        // 同一个路径只留一条：列表拿路径当 key，重了界面会直接崩。
        val seen = HashSet<String>()
        var offset = 0
        while (offset < array.length()) {
            val end = minOf(offset + ModelScopeCatalog.MAX_FILES, array.length())
            val chunk = JSONArray()
            for (i in offset until end) chunk.put(array.opt(i))
            val parsed = ModelScopeCatalog.parseRepoFiles(
                JSONObject().put("files", chunk).toString(), namespace, repository, revision,
            )
            rejected += parsed.rejected
            issues += parsed.issues
            for (modelFile in parsed.files) {
                if (!seen.add(modelFile.path)) continue
                val hash = hashes[modelFile.path]
                accepted += ModelScopeFile(modelFile, hash)
                if (hash == null) rejected += "${modelFile.path}（缺少可验证SHA-256，保留显示但禁用下载）"
            }
            offset = end
        }
        return ModelScopeFilesResult(accepted, rejected, issues, otherTypes(array), truncated = array.length() >= SERVER_LIST_LIMIT)
    }

    private fun findFileArray(root: JSONObject, depth: Int = 0): JSONArray? {
        if (depth > 5) return null
        val acceptedNames = setOf("files", "filelist", "items", "records", "results")
        val keys = root.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val normalized = key.filter(Char::isLetterOrDigit).lowercase(Locale.ROOT)
            val value = root.opt(key)
            if (normalized in acceptedNames && value is JSONArray) return value
            if (value is JSONObject) findFileArray(value, depth + 1)?.let { return it }
            if (value is JSONArray) {
                for (i in 0 until value.length()) {
                    val child = value.optJSONObject(i) ?: continue
                    findFileArray(child, depth + 1)?.let { return it }
                }
            }
        }
        return null
    }

    /** 每个文件的 SHA-256，只过一遍列表：几千个文件的仓库，一个个去找要卡很久。 */
    private fun fileHashes(array: JSONArray): Map<String, String> = buildMap {
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val path = pathOf(item)?.let(ModelScopeCatalog::normalizeSafePath) ?: continue
            if (path !in this) findHashInObject(item, 0)?.let { put(path, it.lowercase(Locale.ROOT)) }
        }
    }

    /** 除了能导入的，还有哪些类型的文件。文件夹不算。 */
    private fun otherTypes(array: JSONArray): Set<String> = buildSet {
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.firstString("type").equals("tree", ignoreCase = true)) continue
            val type = pathOf(item)?.substringAfterLast('/')?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
            if (type.isNotEmpty() && type !in setOf("pth", "index", "zip")) add(type)
        }
    }

    private fun pathOf(item: JSONObject): String? = item.firstString("path", "filePath", "file_path", "name", "Key")

    private fun findHashInObject(value: JSONObject, depth: Int): String? {
        if (depth > 3) return null
        val keys = value.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val item = value.opt(key)
            val normalized = key.filter(Char::isLetterOrDigit).lowercase(Locale.ROOT)
            if (normalized in setOf("sha256", "sha2", "checksumsha256", "lfssha256")) {
                val hash = when (item) {
                    is String -> item.trim()
                    is JSONObject -> item.firstString("sha256", "sha", "oid", "hash").orEmpty()
                    else -> ""
                }
                if (Regex(SHA256).matches(hash)) return hash
            }
            if (item is JSONObject) findHashInObject(item, depth + 1)?.let { return it }
        }
        return null
    }

    private fun JSONObject.firstString(vararg names: String): String? {
        for (name in names) {
            val keys = keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key.equals(name, ignoreCase = true)) {
                    val value = opt(key)
                    if (value is String && value.isNotBlank()) return value.trim()
                }
            }
        }
        return null
    }

    /** Delete only converter-created `.pth-stage-*` directories directly under this app's roles dir. */
    private fun safeDeleteStage(stage: File, filesDir: File) {
        runCatching {
            val rolesDir = RoleManager.rolesDir(filesDir).canonicalFile
            val canonical = stage.canonicalFile
            if (canonical.parentFile == rolesDir && canonical.name.startsWith(".pth-stage-")) {
                canonical.deleteRecursively()
            }
        }
    }
}
