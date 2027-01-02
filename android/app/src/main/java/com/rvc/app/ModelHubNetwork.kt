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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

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
    private const val SHORT_CONNECT_TIMEOUT_MS = 4_000
    private const val READ_TIMEOUT_MS = 10_000

    /** 点了「试听」是在等着听，连不上早点说。 */
    private const val SAMPLE_CONNECT_TIMEOUT_MS = 5_000
    private const val SAMPLE_READ_TIMEOUT_MS = 10_000
    private const val MAX_REDIRECTS = 5
    private const val SHA256 = "^[0-9a-fA-F]{64}$"

    /** 社区仓库里的一个文件。名字是只有魔搭时起的，现在几家共用，是哪家的看 [ModelScopeCatalog.ModelFile.source]。 */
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
        /** 仓库太大，列表不全，只有前 [listLimit] 个。 */
        val truncated: Boolean = false,
        val listLimit: Int = SERVER_LIST_LIMIT,
        /** 有能导入的文件因为大小、路径或地址不对，没有放进 [files]。 */
        val hidden: Boolean = false,
        /** 列不全时，可以一个个点进去看全的文件夹，写完整路径。null 是该有、但这次没问到。 */
        val doors: List<String>? = emptyList(),
        /** 列到一半断在哪个文件夹里；null 是照 [files] 的最后一个算。 */
        val cut: Set<String>? = null,
    ) {
        /** [files] 就是这个仓库里全部能导入的文件。只说看得见的齐不齐；哪个文件夹里的索引不能凭「就这一对」配上，以 [holes] 为准。 */
        val whole: Boolean get() = !truncated && !hidden && issues.isEmpty()

        /** 哪些文件夹说不准：有文件被挡下的（看得见、只是没法校验的也算），和列到一半断掉的那一个。[whole] 为真时也可能有。 */
        val holes: Set<String> get() = buildSet {
            rejected.forEach { add(it.substringBeforeLast('/', "")) }
            if (truncated) addAll(cut ?: setOfNotNull(cutAt))
        }

        private val cutAt: String? get() = files.lastOrNull()?.metadata?.path?.substringBeforeLast('/', "")

        /**
         * 一次列不全的文件夹 [root]，再接上它自己这一层的清单 [level]：这一层的文件一个不少，里面的文件夹都写在 [doors] 里，
         * 等人点了再去看。这一层都列全了的，就不算断在这里。
         */
        fun opened(root: String, level: ModelScopeFilesResult): ModelScopeFilesResult = if (level.issues.isNotEmpty()) this else copy(
            files = (level.files + files).distinctBy { it.metadata.path },
            rejected = (rejected + level.rejected).distinct(),
            others = others + level.others,
            hidden = hidden || level.hidden,
            doors = level.doors,
            cut = setOfNotNull(cutAt?.takeIf { it != root || level.truncated }),
        )
    }

    /** 对方说没有这个地址。 */
    private class NotFound : java.io.IOException("请求失败（HTTP 404）")

    /** 对方给的内容太长，没有读完。 */
    private class TooLong(limit: Int) : java.io.IOException("JSON超过${limit / 1024 / 1024} MiB上限")

    data class Progress(
        val stage: String,
        val percent: Int? = null,
        val downloadedBytes: Long? = null,
        val totalBytes: Long? = null,
        /** 还在从网上取；false 是已经在手机上转换了。 */
        val fetching: Boolean = false,
    )

    data class ImportedRole(
        val roleId: String,
        val sampleRate: Int,
        val version: String,
        val hasIndex: Boolean,
    )

    data class ImportResult(val imported: ImportedRole?, val error: String?)

    /** [link] 是响应头里的翻页地址，只有 HuggingFace 会给。 */
    private data class HttpText(val body: String, val link: String?)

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

    /** 搜一页公开模型，每页 [SEARCH_PAGE_SIZE] 个。排序交给对方，这里不改顺序也不加推荐。 */
    internal suspend fun searchCommunity(ask: CommunityAsk, sort: ModelScopeCatalog.SortBy): ModelScopeCatalog.SearchResult = withContext(Dispatchers.IO) {
        when (ask.lane.source) {
            CommunitySource.MODELSCOPE -> {
                val request = ModelScopeCatalog.searchRequest(ask.lane.phrase, ask.page, SEARCH_PAGE_SIZE, sort)
                ModelScopeCatalog.parseSearchResponse(requestBoundedText(request.url, method = "PUT", jsonBody = request.jsonBody).body)
            }
            CommunitySource.HUGGINGFACE -> onHuggingFace { host ->
                fun url(withFiles: Boolean) = HuggingFaceCatalog.searchUrl(host, ask.lane.phrase, sort, ask.cursor, withFiles)
                val response = try {
                    requestBoundedText(url(withFiles = true), CommunitySource.HUGGINGFACE, maxBytes = HuggingFaceCatalog.SEARCH_BYTES)
                } catch (_: TooLong) {
                    requestBoundedText(url(withFiles = false), CommunitySource.HUGGINGFACE)
                }
                // 没读懂的（比如网关塞了一张网页）也算这个地址没答上来，换镜像再问。
                HuggingFaceCatalog.parseSearch(response.body, response.link).also { check(!it.failed) { it.issues.first() } }
            }
            // 那边不分怎么排，换排序时问过的几页直接拿出来用。
            CommunitySource.VOICE_MODELS -> voiceModels.search(ask.lane.phrase, ask.page)
        }
    }

    private val voiceModels = VoiceModelsDesk(visit = { id ->
        try {
            requestBoundedText(requireAddress(VoiceModelsCatalog.page(id)), CommunitySource.VOICE_MODELS, maxBytes = VoiceModelsCatalog.PAGE_BYTES, accept = "text/html").body
        } catch (_: NotFound) {
            ""
        } catch (_: TooLong) {
            ""
        }
    }) { form ->
        requestBoundedText(VoiceModelsCatalog.SEARCH, CommunitySource.VOICE_MODELS, method = "POST", form = form, maxBytes = VoiceModelsCatalog.SEARCH_BYTES).body
    }

    /** VoiceModels 上一个音色的网页，里面写着有哪几段样音，见 [VoiceSamples]。 */
    internal suspend fun samplePage(id: String): String = withContext(Dispatchers.IO) { voiceModels.page(id) }

    /** 去要一段样音。不跟着跳转、不留缓存，也不说是从哪一页来的；地址要先过 [VoiceSamples.address]。 */
    internal fun openSample(url: String, range: String?, cord: PartCord): SampleReply {
        val connection = (URL(requireAddress(VoiceSamples.address(url))).openConnection() as HttpURLConnection).apply {
            connectTimeout = SAMPLE_CONNECT_TIMEOUT_MS
            readTimeout = SAMPLE_READ_TIMEOUT_MS
            instanceFollowRedirects = false
            useCaches = false
            requestMethod = "GET"
            setRequestProperty("Accept", "audio/mpeg")
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("User-Agent", "WhaleVC-ModelHub/1.0")
            range?.let { setRequestProperty("Range", it) }
        }
        cord.hold(connection::disconnect)
        try {
            return SampleReply(
                connection.responseCode, connection.contentType, connection.contentEncoding, connection.getHeaderField("Content-Range"), connection.contentLengthLong,
                { connection.inputStream }, connection::disconnect,
            )
        } catch (t: Throwable) {
            connection.disconnect()
            throw t
        }
    }

    /** 直接找一个仓库；没有或没公开时返回 null。 */
    suspend fun findCommunityRepo(source: CommunitySource, namespace: String, name: String): ModelScopeCatalog.ModelCard? = withContext(Dispatchers.IO) {
        try {
            when (source) {
                CommunitySource.MODELSCOPE ->
                    ModelScopeCatalog.parseRepoInfo(fetchModelScopeJson(ModelScopeCatalog.repoInfoUrl(namespace, name)).body)
                        ?: error("ModelScope仓库信息JSON无效")
                CommunitySource.HUGGINGFACE -> onHuggingFace { host ->
                    HuggingFaceCatalog.parseRepo(requestBoundedText(HuggingFaceCatalog.repoUrl(host, namespace, name), source).body)
                        ?: error("HuggingFace仓库信息JSON无效")
                }
                // 那边没有「作者/仓库名」这回事。
                CommunitySource.VOICE_MODELS -> null
            }
        } catch (_: NotFound) {
            null
        }
    }

    /** 离线精标记着的那一个现在还在不在，不在为 null。 */
    internal suspend fun findLocalCard(card: LocalCard): ModelScopeCatalog.ModelCard? {
        if (card.source != CommunitySource.VOICE_MODELS) return findCommunityRepo(card.source, card.place.substringBefore('/'), card.place.substringAfter('/'))
        val phrases = CharacterNames.fiction[card.work to card.character]?.let(LocalLookup::phrases).orEmpty()
        return LocalLookup.find(card, phrases) { searchCommunity(it, ModelScopeCatalog.SortBy.OVERALL) }
    }

    /** 官网问不通就问镜像。对方明确说没有的，换个地址也一样。 */
    private suspend inline fun <T> onHuggingFace(request: (host: String) -> T): T = HuggingFaceCatalog.hosts.ask({ it !is NotFound }, request)

    /** [folder] 是只看哪个文件夹，空串是整个仓库；[deep] 为 false 时只列这一层。 */
    private suspend fun listHuggingFaceFiles(owner: String, name: String, folder: String = "", deep: Boolean = true): ModelScopeFilesResult = onHuggingFace { host ->
        val tree = HuggingFaceCatalog.walkTree { cursor ->
            val page = requestBoundedText(HuggingFaceCatalog.treeUrl(host, owner, name, cursor, folder, deep), CommunitySource.HUGGINGFACE)
            JSONArray(page.body) to HuggingFaceCatalog.nextCursor(page.link)
        }
        HuggingFaceCatalog.readTree(tree.entries, owner, name, complete = tree.complete)
    }

    /**
     * Lists recursive PTH/index metadata for one real search result. Only exact modelscope.cn hosts
     * are allowed at every metadata-request redirect. Results without SHA-256 remain visible but
     * carry sha256=null and are rejected by importModelScopeFiles.
     */
    suspend fun listModelScopeFiles(
        card: ModelScopeCatalog.ModelCard,
        revision: String,
        root: String = "",
    ): ModelScopeFilesResult = withContext(Dispatchers.IO) {
        require(ModelScopeCatalog.isAllowedUrl(card.modelUrl)) { "ModelScope模型地址不安全" }
        listFolder(root) { deep ->
            val response = fetchModelScopeJson(ModelScopeCatalog.repoFilesUrl(card.namespace, card.name, revision, root, deep))
            parseModelScopeFilesBounded(response.body, card.namespace, card.name, revision, deep)
        }
    }

    /** 先连里面的一起问；多到列不全，再问一遍这一层，好让人挑一个文件夹进去看。第二遍没问到，也还有前面那一部分。 */
    internal suspend fun listFolder(root: String, ask: suspend (deep: Boolean) -> ModelScopeFilesResult): ModelScopeFilesResult {
        val all = ask(true)
        if (!all.truncated) return all
        val level = try {
            ask(false)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return all
        }
        return all.opened(root, level)
    }

    /** 一张卡片背后的文件列表。[root] 是只看哪个文件夹，空串是整个仓库；HuggingFace 能翻页，页面上用不着一个个文件夹看，AI 点名要看的照样只看那个。 */
    suspend fun listCommunityFiles(model: ModelScopeCatalog.ModelCard, root: String = ""): ModelScopeFilesResult = when (model.source) {
        CommunitySource.MODELSCOPE -> listModelScopeFiles(model, revision = "master", root = root)
        CommunitySource.HUGGINGFACE -> withContext(Dispatchers.IO) { listHuggingFaceFiles(model.namespace, model.name, root) }
        CommunitySource.VOICE_MODELS -> when (val link = model.link) {
            // 指着一个文件的，只看它在的那一层：索引多半就放在旁边。
            is VoiceLink.Hosted -> withContext(Dispatchers.IO) { listHuggingFaceFiles(link.owner, link.repo, link.directory, deep = link.folder) }
            else -> ModelScopeFilesResult(emptyList(), emptyList(), listOf(CommunityFit.ELSEWHERE))
        }
    }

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
    internal suspend fun importModelScopeFiles(
        context: Context,
        order: ImportOrder,
        licenseConfirmed: Boolean,
        preferredTier: String = "std",
        buildBothTiers: Boolean = false,
        onProgress: (Progress) -> Unit = {},
        /** 马上要登记成音色了。抛出就不登记。 */
        onRegistering: () -> Unit = {},
    ): ImportResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val (card, pth, index) = order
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
            order.refusal?.let { return@withContext ImportResult(null, it) }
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
            fun progress(stage: String, done: Long? = null, total: Long? = null, fetching: Boolean = false) {
                cancellationCheck()
                val percent = if (done != null && total != null && total > 0L) {
                    ((done * 100L) / total).toInt().coerceIn(0, 100)
                } else null
                onProgress(Progress(stage, percent, done, total, fetching))
            }

            fun download(file: ModelScopeFile, dest: File, words: String, inspect: (ByteArray) -> Unit = {}) {
                val total = file.metadata.sizeBytes
                // 有特别的话要说（改慢了、对方让等着），就先说那句，进度不动。
                var note: String? = null
                var sofar = 0L
                progress(words, sofar, total, fetching = true)
                downloadCommunityFile(
                    file = file.metadata,
                    dest = dest,
                    parts = partsDir(appContext.cacheDir),
                    expectedSha256 = requireNotNull(file.sha256) { "这个文件无法确认是不是原版，为了安全没有下载" },
                    checkActive = ::cancellationCheck,
                    inspect = inspect,
                    say = { said ->
                        note = said
                        progress(said ?: words, sofar, total, fetching = true)
                    },
                    onProgress = { done, _ ->
                        sofar = done
                        progress(note ?: words, sofar, total, fetching = true)
                    },
                )
                cancellationCheck()
            }

            // 不是 RVC 的模型，看开头就知道，不用等几十 MB 下完。
            download(pth, pthFile, "正在下载音色…") { head -> PthHead.refuse(head)?.let { error(it) } }
            if (index != null && indexFile != null) download(index, indexFile, "正在下载索引…")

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
            onRegistering()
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

    /** 没下完的模型放在哪：断了、取消了都留着，下次接着下，见 [PartDownload]。 */
    fun partsDir(cacheDir: File): File = File(cacheDir, "modelparts/v2")

    /**
     * 把一个 .zip 下载到 [dir]（先清空），大小和内容都对才返回；怎么拆、怎么配对交给本地压缩包那条路。
     * 在 IO 线程上调用。[checkActive] 抛出就停，[dir] 由调用方删除；没下完的那部分在 [parts] 里。
     */
    internal fun downloadModelScopeArchive(
        order: ImportOrder,
        dir: File,
        parts: File,
        checkActive: () -> Unit,
        /** 见 [PartDownload]。 */
        say: (String?) -> Unit,
        onProgress: (Long, Long?) -> Unit,
    ): File {
        val file = order.main
        require(file.metadata.kind == ModelScopeCatalog.FileKind.ZIP) { "请选择 .zip 文件" }
        // 和确认窗上是同一份规矩，真要发请求之前再过一遍。
        order.refusal?.let { error(it) }
        validateDownloadFile(file)?.let { error(it) }
        dir.deleteRecursively()
        check(dir.isDirectory || dir.mkdirs()) { "没能创建临时文件夹" }
        val zip = File(dir, "voice.zip")
        downloadCommunityFile(
            file = file.metadata,
            dest = zip,
            parts = parts,
            expectedSha256 = requireNotNull(file.sha256),
            checkActive = checkActive,
            say = say,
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
        if (fileAddress(file.metadata.source, file.metadata.downloadUrl) == null) {
            return "${file.metadata.name} 的下载地址有问题，不能下载"
        }
        return null
    }

    private suspend fun fetchModelScopeJson(rawUrl: String): HttpText {
        val safeStart = ModelScopeCatalog.validateUrl(rawUrl) ?: error("仅允许modelscope.cn的HTTPS地址")
        return requestBoundedText(safeStart)
    }

    /** 接口地址只能在各家自己的主机上，文件还可以跳去它们放大文件的子域名。不认识的返回 null。 */
    private fun apiAddress(source: CommunitySource, raw: String): String? = when (source) {
        CommunitySource.MODELSCOPE -> raw.takeIf(ModelScopeCatalog::isAllowedApiUrl)?.let(ModelScopeCatalog::validateUrl)
        CommunitySource.HUGGINGFACE -> HuggingFaceCatalog.apiUrl(raw)
        CommunitySource.VOICE_MODELS -> VoiceModelsCatalog.apiUrl(raw)
    }

    internal fun fileAddress(source: CommunitySource, raw: String): String? = when (source) {
        CommunitySource.MODELSCOPE -> ModelScopeCatalog.validateUrl(raw)
        CommunitySource.HUGGINGFACE -> HuggingFaceCatalog.fileUrl(raw)
        // 它自己不放文件。
        CommunitySource.VOICE_MODELS -> null
    }

    /** 照着仓库和路径就能写出来的下载地址；写不出合格的返回 null。 */
    internal fun fileUrl(card: ModelScopeCatalog.ModelCard, path: String): String? = when (card.source) {
        CommunitySource.MODELSCOPE -> ModelScopeCatalog.validateUrl(ModelScopeCatalog.fileUrl(card.namespace, card.name, path))
        CommunitySource.HUGGINGFACE -> HuggingFaceCatalog.fileAt(card.namespace, card.name, path)
        CommunitySource.VOICE_MODELS -> (card.link as? VoiceLink.Hosted)?.let { HuggingFaceCatalog.fileAt(it.owner, it.repo, path) }
    }

    private fun requireAddress(checked: String?): String = checked ?: error("检测到不允许的URL/重定向目标")

    /** HTTP reader with explicit redirects; every hop must remain on the exact host allowlist of [source]. */
    private suspend fun requestBoundedText(
        startUrl: String,
        source: CommunitySource = CommunitySource.MODELSCOPE,
        method: String = "GET",
        jsonBody: String? = null,
        maxBytes: Int = MAX_JSON_BYTES,
        /** 像网页表单那样寄出去的内容，和 [jsonBody] 只用一样。 */
        form: String? = null,
        accept: String = "application/json",
    ): HttpText = coroutineScope {
        val open = AtomicReference<HttpURLConnection?>()
        // 换了词、离开了页面，就立刻断开，不等对方把话说完。
        val hangUp = launch {
            try {
                awaitCancellation()
            } finally {
                open.getAndSet(null)?.disconnect()
            }
        }
        try {
            readBoundedText(startUrl, source, method, jsonBody ?: form, if (form == null) "application/json" else "application/x-www-form-urlencoded", maxBytes, accept, open)
        } catch (e: java.io.IOException) {
            // 是我们自己断开的，不算对方没答上来。
            currentCoroutineContext().ensureActive()
            throw e
        } finally {
            open.set(null)
            hangUp.cancel()
        }
    }

    private suspend fun readBoundedText(
        startUrl: String,
        source: CommunitySource,
        method: String,
        body: String?,
        bodyType: String,
        maxBytes: Int,
        accept: String,
        open: AtomicReference<HttpURLConnection?>,
    ): HttpText {
        var current = requireAddress(apiAddress(source, startUrl))
        repeat(MAX_REDIRECTS + 1) { hop ->
            currentCoroutineContext().ensureActive()
            val connection = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs(source)
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                requestMethod = method
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "WhaleVC-ModelHub/1.0")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "$bodyType; charset=UTF-8")
                }
            }
            open.set(connection)
            try {
                if (body != null) {
                    connection.outputStream.use { output ->
                        output.write(body.toByteArray(Charsets.UTF_8))
                    }
                }
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location") ?: error("${source.label}重定向缺少Location")
                    require(hop < MAX_REDIRECTS) { "${source.label}重定向次数超限" }
                    val next = URL(URL(current), location).toString()
                    current = requireAddress(apiAddress(source, next))
                } else {
                    // HuggingFace 上没有的仓库，没登录时回的是 401。
                    val missing = code == HttpURLConnection.HTTP_NOT_FOUND || source == CommunitySource.HUGGINGFACE && code == HttpURLConnection.HTTP_UNAUTHORIZED
                    if (missing) throw NotFound()
                    if (code !in 200..299) throw HttpRefused(code, waitMs(connection.getHeaderField("Retry-After")), "${source.label}请求失败（HTTP $code）")
                    return HttpText(readBounded(connection, maxBytes).toString(Charsets.UTF_8), connection.getHeaderField("Link"))
                }
            } finally {
                connection.disconnect()
            }
        }
        error("${source.label}重定向次数超限")
    }

    /** 对方说过多少秒再来。写成日期的不认，按自己的规矩等。 */
    private fun waitMs(header: String?): Long? = header?.trim()?.toLongOrNull()?.takeIf { it in 0L..86_400L }?.let { it * 1_000L }

    /** 官网连不上还有镜像，小网站连不上还有另外两家，都不用等满。 */
    private fun connectTimeoutMs(source: CommunitySource): Int = if (source == CommunitySource.MODELSCOPE) CONNECT_TIMEOUT_MS else SHORT_CONNECT_TIMEOUT_MS

    private suspend fun readBounded(connection: HttpURLConnection, maxBytes: Int): ByteArray {
        val declared = connection.contentLengthLong
        if (declared > maxBytes) throw TooLong(maxBytes)
        val output = ByteArrayOutputStream(minOf(maxBytes, maxOf(1024, declared.coerceAtLeast(0L).toInt())))
        val buffer = ByteArray(8 * 1024)
        var total = 0
        connection.inputStream.use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > maxBytes) throw TooLong(maxBytes)
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray()
    }

    /** 下载一个文件，大小和内容都对才算数。HuggingFace 官网不通或者半路断了就换镜像，从断的地方接着下。 */
    private fun downloadCommunityFile(
        file: ModelScopeCatalog.ModelFile,
        dest: File,
        /** 没下完的放在哪，见 [PartDownload]。 */
        parts: File,
        expectedSha256: String,
        checkActive: () -> Unit,
        inspect: (ByteArray) -> Unit = {},
        say: (String?) -> Unit,
        onProgress: (Long, Long?) -> Unit,
    ) {
        require(file.sizeBytes in 1..ModelScopeCatalog.MAX_FILE_BYTES) { "模型文件大小超出 2 GiB 上限" }
        require(Regex(SHA256).matches(expectedSha256)) { "模型文件 SHA-256 无效" }
        val download = PartDownload(parts, file.sizeBytes, expectedSha256, checkActive, inspect, say, onProgress = onProgress)
        fun from(url: String) = download.fetch(dest) { ask -> openFile(file.source, url, ask, checkActive) }
        if (file.source != CommunitySource.HUGGINGFACE) return from(file.downloadUrl)
        HuggingFaceCatalog.hosts.ask({ !download.settled }) { host -> from(HuggingFaceCatalog.onHost(file.downloadUrl, host)) }
    }

    /** 去要文件的一段。跳转最多几次，每一跳的地址都要在名单里。 */
    private fun openFile(source: CommunitySource, rawUrl: String, ask: PartAsk, checkActive: () -> Unit): PartReply {
        var current = requireAddress(fileAddress(source, rawUrl))
        repeat(MAX_REDIRECTS + 1) { hop ->
            checkActive()
            val connection = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs(source)
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                requestMethod = "GET"
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("User-Agent", "WhaleVC-ModelHub/1.0")
                ask.range?.let { setRequestProperty("Range", it) }
                ask.ifRange?.let { setRequestProperty("If-Range", it) }
            }
            ask.cord.hold(connection::disconnect)
            var handed = false
            try {
                val code = connection.responseCode
                if (code !in 300..399) {
                    handed = true
                    return PartReply(
                        code, connection.getHeaderField("Content-Range"), connection.contentLengthLong, { connection.inputStream }, connection::disconnect,
                        etag = connection.getHeaderField("ETag"),
                        encoding = connection.getHeaderField("Content-Encoding"),
                        retryAfter = connection.getHeaderField("Retry-After"),
                        place = PartLedger.placeOf(connection.url.path),
                    )
                }
                val location = connection.getHeaderField("Location") ?: error("模型下载重定向缺少Location")
                require(hop < MAX_REDIRECTS) { "模型下载重定向次数超限" }
                current = requireAddress(fileAddress(source, URL(current).toURI().resolve(location).toString()))
            } finally {
                if (!handed) connection.disconnect()
            }
        }
        error("模型下载重定向次数超限")
    }

    internal fun parseModelScopeFilesBounded(
        json: String,
        namespace: String,
        repository: String,
        revision: String,
        /** 这份清单有没有连里面的文件夹一起列。只列一层的，文件夹记在 [ModelScopeFilesResult.doors] 里。 */
        deep: Boolean = true,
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
        var hidden = false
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
            hidden = hidden || parsed.rejected.isNotEmpty()
            issues += parsed.issues
            for (modelFile in parsed.files) {
                if (!seen.add(modelFile.path)) continue
                val hash = hashes[modelFile.path]
                accepted += ModelScopeFile(modelFile.copy(sha256 = hash), hash)
                if (hash == null) rejected += "${modelFile.path}（缺少可验证SHA-256，保留显示但禁用下载）"
            }
            offset = end
        }
        val truncated = array.length() >= SERVER_LIST_LIMIT
        val doors = if (!deep) foldersIn(array) else if (truncated) null else emptyList()
        return ModelScopeFilesResult(accepted, rejected, issues, otherTypes(array), truncated = truncated, hidden = hidden, doors = doors)
    }

    /** 清单里的文件夹。点开头的是代码仓库自己用的，不列。 */
    private fun foldersIn(array: JSONArray): List<String> = (0 until array.length()).mapNotNull { array.optJSONObject(it) }
        .filter { it.firstString("type").equals("tree", ignoreCase = true) }
        .mapNotNull { pathOf(it)?.let(ModelScopeCatalog::normalizeSafePath) }
        .filterNot { it.substringAfterLast('/').startsWith('.') }.distinct()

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
