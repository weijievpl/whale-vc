/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.CommunityAsk
import com.rvc.app.CommunityCardText
import com.rvc.app.CommunityFit
import com.rvc.app.CommunityResults
import com.rvc.app.CommunitySource
import com.rvc.app.ImportOrder
import com.rvc.app.ImportTally
import com.rvc.app.ModelHubNetwork
import com.rvc.app.ModelScopeCatalog
import com.rvc.app.PlainWords
import com.rvc.app.RepoVoice
import com.rvc.app.RepoVoices
import com.rvc.app.mcp.McpSchema.flag
import com.rvc.app.mcp.McpSchema.given
import com.rvc.app.mcp.McpSchema.list
import com.rvc.app.mcp.McpSchema.plain
import com.rvc.app.mcp.McpSchema.table
import com.rvc.app.mcp.McpSchema.text
import com.rvc.app.mcp.McpSchema.whole
import com.rvc.app.mcp.McpSchema.word
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** 要装的东西：社区里核对过的一份，或者电脑传过来的一个包。 */
internal sealed interface PhoneImport {
    data class Community(val order: ImportOrder) : PhoneImport
    data class Upload(val file: File, val name: String) : PhoneImport
}

/** 社区广场的那几样问法。网址都由里面按白名单拼，外面只给得了关键词、仓库名和路径。 */
internal interface ModelPlaza {
    suspend fun search(ask: CommunityAsk, sort: ModelScopeCatalog.SortBy): ModelScopeCatalog.SearchResult
    suspend fun find(source: CommunitySource, owner: String, name: String): ModelScopeCatalog.ModelCard?
    suspend fun files(card: ModelScopeCatalog.ModelCard, folder: String): ModelHubNetwork.ModelScopeFilesResult

    /** 和音色页的社区广场问的是同一份代码。 */
    object Live : ModelPlaza {
        override suspend fun search(ask: CommunityAsk, sort: ModelScopeCatalog.SortBy) = ModelHubNetwork.searchCommunity(ask, sort)
        override suspend fun find(source: CommunitySource, owner: String, name: String) = ModelHubNetwork.findCommunityRepo(source, owner, name)
        override suspend fun files(card: ModelScopeCatalog.ModelCard, folder: String) = ModelHubNetwork.listCommunityFiles(card, folder)
    }
}

/** T-237：搜社区里的音色、装到手机上、看装到哪了。 */
internal object McpModels {
    private const val MOST_WORDS = 60
    private const val MOST_PATH = 400
    private const val ID_CHARS = 64
    private const val MOST_REPOS = 8
    private const val USUAL_REPOS = 5
    private const val MOST_OTHERS = 30
    private const val FILES_EACH = 15
    private const val FILES_ALONE = 60
    private const val LIST_MS = 9_000L
    private const val LOOK_MS = 20_000L

    /** 装不成的多半几秒内就知道，等一下直接说，不用再问一遍。 */
    const val QUICK_MS = 3_000L
    private const val MOST_WAIT = 20

    private val hubs = linkedMapOf("huggingface" to CommunitySource.HUGGINGFACE, "modelscope" to CommunitySource.MODELSCOPE)
    private const val ANY = "any"
    private val NAME = Regex("[\\p{L}\\p{N}_][\\p{L}\\p{N}._-]{0,95}")
    const val RIGHTS = "这些都是别人公开的模型。公开可见不等于可以转发或商用，请用户自己确认来源、许可和用途，包括训练用的声音"

    /** 「作者/仓库」拆开。网址、内网地址、带问号冒号的都不是仓库名。 */
    fun repo(said: String): Pair<String, String> {
        val parts = said.trim().split('/')
        if (parts.size != 2 || !parts.all { NAME.matches(it) && ".." !in it }) throw McpNo(McpNo.ARGUMENT, "repo 要写成「作者/仓库名」，不收网址")
        return parts[0] to parts[1]
    }

    /** 仓库里的路径；真在不在，还要和列出来的一字不差地对。 */
    private fun inside(args: McpArgs, name: String): String? = args.text(name, MOST_PATH)?.also { said ->
        if (said.isBlank() || said.startsWith("/") || '\\' in said || "://" in said || said.split('/').any { it == ".." || it == "." }) throw args.bad("$name 要写仓库里的路径，和 wv_model_search 给的一样")
    }

    private val fileFace = given(
        "path" to plain("string", "仓库里的路径，装的时候原样交回来"), "name" to plain("string", "音色的名字"), "kind" to word(listOf("pth", "zip"), "文件种类"), "bytes" to plain("integer", "多大"),
        "hasIndex" to flag("有没有配好的索引"), "index" to McpSchema.maybe("string", "会一起下的索引"), "installable" to flag("false 就是一定装不了，原因在 notes"),
        "notes" to list(plain("string", "一句话"), "要留意的"), need = listOf("path", "name", "kind", "bytes", "hasIndex", "installable", "notes"),
    )
    private val shelfFace = given(
        "hub" to word(hubs.keys, "哪一家"), "repo" to plain("string", "作者/仓库名"), "title" to plain("string", "标题"), "author" to McpSchema.maybe("string", "作者"),
        "license" to plain("string", "许可，装之前给用户看"), "downloads" to McpSchema.maybe("integer", "下载过多少次"), "likes" to McpSchema.maybe("integer", "多少人收藏"),
        "updatedAt" to McpSchema.maybe("integer", "最后更新，1970 年起的秒数"), "needsAccount" to flag("作者要求先登录，鲸变里装不了"), "files" to list(fileFace, "能装的文件"),
        "moreFiles" to plain("integer", "还有几个没列出来，用 fileContains 筛，或者写 repo 单独看"), "folders" to list(plain("string", "文件夹"), "列不全时，可以交给 folder 接着看的"),
        "problem" to McpSchema.maybe("string", "文件列不全、列不出来的原因"), need = listOf("hub", "repo", "license", "files", "moreFiles"),
    )

    private val search = McpTool(
        "wv_model_search", "搜社区里的音色",
        "写 query 在 HuggingFace 和魔搭上按关键词搜（中文会自动换成对方认得的写法，比如 全音域、御姐、少年），前几个仓库连能装的文件一起列出来；" +
            "写 hub 和 repo 只看一个仓库里有哪些文件。fileContains 按文件名再筛一遍。只查这两家，不收网址。要装的时候把 hub、repo、path 交给 wv_model_install",
        setOf(McpScope.MODELS), reads = true, outward = true,
        output = given(
            "repos" to list(shelfFace, "列了文件的仓库"),
            "others" to list(plain("object", "hub、repo、title、downloads"), "还搜到这些，没有列文件；要看就写 repo 再问"),
            "issues" to list(plain("string", "一句话"), "哪一家没答上来"), "rights" to plain("string", "装之前要告诉用户的"), need = listOf("repos", "others", "issues", "rights"),
        ),
        input = {
            table(
                "query" to text(MOST_WORDS, "关键词"), "hub" to word(listOf(ANY) + hubs.keys, "哪一家，不写就两家都问"), "repo" to text(200, "只看这一个仓库，写成 作者/仓库名，要连 hub 一起写"),
                "folder" to text(MOST_PATH, "仓库太大列不全时，只列这个文件夹"), "fileContains" to text(MOST_WORDS, "文件名里要有的字，几个词用空格分开，都要有"),
                "limit" to whole(1..MOST_REPOS, "列几个仓库的文件，平时 $USUAL_REPOS"),
            )
        },
    ) { call ->
        call.need(McpScope.MODELS)
        val args = call.args.only("query", "hub", "repo", "folder", "fileContains", "limit")
        val query = args.text("query", MOST_WORDS)?.trim()
        val hub = args.word("hub", listOf(ANY) + hubs.keys)?.let(hubs::get)
        val one = args.text("repo", 200)?.let(::repo)
        val folder = inside(args, "folder").orEmpty().trimEnd('/')
        val filter = args.text("fileContains", MOST_WORDS).orEmpty()
        val limit = args.whole("limit", 1..MOST_REPOS) ?: USUAL_REPOS
        if (query.isNullOrEmpty() == (one == null)) throw args.bad("query 和 repo 写一个")
        if (query != null && ("://" in query || query.startsWith("www.", ignoreCase = true))) throw args.bad("只搜关键词，不收网址")
        if (one != null && hub == null) throw args.bad("写了 repo 就要写 hub：${hubs.keys.joinToString("、")}")
        if (one == null && folder.isNotEmpty()) throw args.bad("folder 要和 repo 一起写")
        val plaza = call.desk.room.plaza
        runBlocking {
            if (one != null && hub != null) {
                val card = look { plaza.find(hub, one.first, one.second) } ?: throw McpNo(McpNo.MISSING, "没有这个仓库，或者没有公开")
                val face = shelf(plaza, card, folder, filter, FILES_ALONE)
                McpDone(linkedMapOf("repos" to listOf(face), "others" to emptyList<Any>(), "issues" to emptyList<Any>(), "rights" to RIGHTS), "看了仓库 ${card.repoId} 里的文件")
            } else {
                val words = query.orEmpty()
                val got = CommunityResults.of(words, hub?.let { listOf(it) } ?: hubs.values.toList())
                    .next(ModelScopeCatalog.SortBy.OVERALL, deadlineMs = CommunityResults.DEADLINE_MS) { plaza.search(it, ModelScopeCatalog.SortBy.OVERALL) }
                val cards = got.cards.filter { !it.dead && !it.outside }
                val faces = coroutineScope { cards.take(limit).map { card -> async { shelf(plaza, card, "", filter, FILES_EACH) } }.awaitAll() }
                // 说了要哪种文件，列得出来却一个都对不上的仓库，就不摆了。
                val shown = faces.filter { filter.isBlank() || (it["files"] as List<*>).isNotEmpty() || it["problem"] != null }
                val issues = got.issues.entries.groupBy { it.key.source }.map { (source, said) -> "${source.label}没答上来：${PlainWords.reason(said.first().value)}" }
                if (cards.isEmpty() && issues.isNotEmpty()) throw McpNo(McpNo.BROKE, issues.joinToString("；"))
                McpDone(
                    linkedMapOf(
                        "repos" to shown, "issues" to issues, "rights" to RIGHTS,
                        "others" to cards.drop(limit).take(MOST_OTHERS).map { linkedMapOf("hub" to hubOf(it.source), "repo" to it.repoId, "title" to (it.displayName ?: it.name), "downloads" to it.downloads) },
                    ),
                    "在社区里搜了「$words」",
                )
            }
        }
    }

    private fun hubOf(source: CommunitySource): String = hubs.entries.firstOrNull { it.value == source }?.key ?: source.name.lowercase()

    /** 问一次网上。太久没答、没连上，都说成一句人话。 */
    private suspend fun <T> look(ask: suspend () -> T): T = (withTimeoutOrNull(LOOK_MS) { Result.success(tried(ask)) } ?: throw McpNo(McpNo.BROKE, "对方太久没有回答，过一会儿再试")).getOrThrow()

    private suspend fun <T> tried(ask: suspend () -> T): T = try {
        ask()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (no: McpNo) {
        throw no
    } catch (e: Exception) {
        throw McpNo(McpNo.BROKE, PlainWords.why(e))
    }

    private fun voices(card: ModelScopeCatalog.ModelCard, got: ModelHubNetwork.ModelScopeFilesResult, folder: String) = RepoVoices.of(got.files, got.whole, card, got.holes, folder)

    /** 一个仓库，连里面能装的文件。列不出来就写在 problem 里，不耽误别的仓库。 */
    private suspend fun shelf(plaza: ModelPlaza, card: ModelScopeCatalog.ModelCard, folder: String, filter: String, most: Int): Map<String, Any?> {
        // 要先登录才给的，列出来也下载不了，不去问。
        val got = if (card.needsAccount) null else withTimeoutOrNull(LIST_MS) {
            try {
                Result.success(tried { plaza.files(card, folder) })
            } catch (no: McpNo) {
                Result.failure<ModelHubNetwork.ModelScopeFilesResult>(no)
            }
        }
        val listed = got?.getOrNull()
        val offered = listed?.let { voices(card, it, folder).shown(null, filter) }.orEmpty()
        val problem = when {
            card.needsAccount -> CommunityFit.NEEDS_ACCOUNT
            got == null -> "文件列表没等到，单独问一次这个仓库"
            listed == null -> (got.exceptionOrNull() as? McpNo)?.say ?: "文件列表没问到"
            else -> CommunityFit.listNote(listed)
        }
        return linkedMapOf(
            "hub" to hubOf(card.source), "repo" to card.repoId, "title" to (card.displayName ?: card.name), "author" to card.author, "license" to CommunityCardText.license(card),
            "downloads" to card.downloads, "likes" to card.likes, "updatedAt" to card.updatedAtSec, "needsAccount" to card.needsAccount,
            "files" to offered.take(most).map(::face), "moreFiles" to (offered.size - most).coerceAtLeast(0), "folders" to listed?.doors?.take(FILES_ALONE).orEmpty(), "problem" to problem,
        )
    }

    private fun face(voice: RepoVoice): Map<String, Any?> = linkedMapOf(
        "path" to voice.key, "name" to voice.title.text, "kind" to voice.main.metadata.kind.name.lowercase(), "bytes" to voice.main.metadata.sizeBytes,
        "hasIndex" to (voice.index != null), "index" to voice.index?.metadata?.path, "installable" to (!voice.blocked && !voice.main.sha256.isNullOrBlank()), "notes" to voice.doubts.map { it.note },
    )

    // ---- 装

    val stateFace = arrayOf(
        "opId" to plain("string", "这一次的编号"), "state" to word(OpState.entries.map { it.key }, "装完了没有"), "phase" to word(OpPhase.entries.map { it.key }, "在做哪一段"),
        "stage" to plain("string", "手机上写的那句话"), "progress" to plain("number", "做到哪了，0 到 1"), "name" to plain("string", "装的是哪一个"),
        "roles" to list(plain("object", "roleId、name"), "装好的音色，done 才有"), "notes" to list(plain("string", "一句话"), "装上了，但要留意的"), "problem" to McpSchema.maybe("string", "为什么没装上或者停了"),
        "blend" to BlendFace.face,
    )

    fun told(look: OpLook): Map<String, Any?> = linkedMapOf(
        "opId" to look.id, "state" to look.state.key, "phase" to look.phase.key, "stage" to look.stage, "progress" to look.percent / 100.0, "name" to look.name,
        "roles" to look.made?.roles.orEmpty().map { linkedMapOf("roleId" to it.id, "name" to it.name) }, "notes" to look.made?.notes.orEmpty(), "problem" to look.why,
        "blend" to look.made?.blend?.let(BlendFace::told),
    )

    val stateNeeds = stateFace.map { it.first } - "blend"
    private val sources = listOf("community", "upload")

    private val install = McpTool(
        "wv_model_install", "下载和导入音色",
        "把一个 .pth 或 .zip 装成手机上的音色，用的是鲸变自己的转换和校准。source 写 community 时装 wv_model_search 列出来的文件；写 upload 时装电脑传上来的包：" +
            "先 POST ${McpFiles.MODELS}?name=御姐.pth，正文就是文件，最多 ${McpInbox.MOST_BYTES / 1_048_576} MB，带同一个配对码，拿到 uploadId。" +
            "装之前先把许可告诉用户，用户同意了才把 licenseAccepted 写成 true。通常要一两分钟，马上返回 opId，用 wv_op_get 看进度。一次装一个，变声、试变声的时候不能装；装好不会自动换过去",
        setOf(McpScope.MODELS), reads = false, again = false, outward = true,
        output = given(*stateFace, need = stateNeeds),
        input = {
            table(
                "source" to word(sources, "从哪来"), "hub" to word(hubs.keys, "community 用"), "repo" to text(200, "作者/仓库名，community 用"), "path" to text(MOST_PATH, "文件在仓库里的路径，community 用"),
                "index" to text(MOST_PATH, "另外指定一个 .index；不写就用自动配好的"), "withIndex" to flag("写 false 就不要索引"), "uploadId" to text(ID_CHARS, "upload 用"),
                "licenseAccepted" to flag("用户看过许可，同意了"), need = listOf("source", "licenseAccepted"),
            )
        },
    ) { call ->
        call.need(McpScope.MODELS)
        val args = call.args.only("source", "hub", "repo", "path", "index", "withIndex", "uploadId", "licenseAccepted")
        val source = args.word("source", sources) ?: throw args.bad("要写 source：${sources.joinToString("、")}")
        val agreed = args.flag("licenseAccepted")
        val hub = args.word("hub", hubs.keys)?.let(hubs::get)
        val said = args.text("repo", 200)
        val path = inside(args, "path")
        val index = inside(args, "index")
        val withIndex = args.flag("withIndex")
        val uploadId = args.text("uploadId", ID_CHARS)
        if (source == "upload" && listOf(hub, said, path, index, withIndex).any { it != null }) throw args.bad("upload 只写 uploadId")
        if (source == "community" && uploadId != null) throw args.bad("community 不用写 uploadId")
        if (index != null && withIndex == false) throw args.bad("写了 index，withIndex 就不能是 false")
        if (agreed != true) throw args.bad("先把许可和来源告诉用户，用户同意了再把 licenseAccepted 写成 true。$RIGHTS")
        val room = call.desk.room
        room.ops.busy()?.let { throw it }
        call.desk.aside { it.busy() }?.let { throw it.refuse() }
        val op = if (source == "upload") {
            val pack = room.inbox.find(uploadId ?: throw args.bad("要写 uploadId"))
            call.still()
            room.ops.start(pack.name) { op ->
                val held = room.inbox.hold(pack.id)
                var used = false
                try {
                    put(call, op, PhoneImport.Upload(held.file, held.name)).also { used = true }
                } finally {
                    room.inbox.release(pack.id, used)
                }
            }
        } else {
            val (owner, name) = repo(said ?: throw args.bad("要写 repo"))
            val from = hub ?: throw args.bad("要写 hub：${hubs.keys.joinToString("、")}")
            val file = path ?: throw args.bad("要写 path")
            call.still()
            room.ops.start(file.substringAfterLast('/')) { op ->
                op.step(OpPhase.CHECKING, "正在核对仓库里的文件", 0)
                put(call, op, PhoneImport.Community(runBlocking { order(room.plaza, from, owner, name, file, index, withIndex != false) }))
            }
        }
        McpDone(told(op.await(minOf(QUICK_MS, room.patienceMs))), "开始导入「${op.look.name}」")
    }

    /** 轮到手机动手。核对文件的那几秒里用户可能已经用上声音、按了停、收回了权限：都不装。 */
    private fun put(call: McpCall, op: ModelOp, ask: PhoneImport): PhoneInstalled {
        if (op.cancel.get()) throw McpStudio.stopped()
        call.still()
        return call.desk.aside { phone ->
            phone.busy()?.let { throw it.refuse() }
            phone.install(ask, op.cancel, op::step)
        }
    }

    /** 手机说装完了，这一次算什么：一个都没装上就是没装成，装上了几个、别的怎么样写进提醒。[called] 是列表里显示的名字。 */
    fun installed(said: String, tally: ImportTally, called: (String) -> String?): PhoneInstalled {
        if (tally.made.isEmpty() && tally.patched == 0) throw McpNo(McpNo.CANNOT, said.removePrefix("导入失败："))
        val notes = tally.made.mapNotNull { it.note } + tally.misses.map { "「${it.name}」没装上：${it.why}" } + listOfNotNull(said.takeIf { tally.made.isEmpty() })
        return PhoneInstalled(tally.made.map { PhoneInstalled.Role(it.id, called(it.id) ?: it.id) }, notes)
    }

    /** 装之前重新列一遍仓库，路径一字不差地对上才算；大小、内容摘要、下载地址都用刚问来的。 */
    internal suspend fun order(plaza: ModelPlaza, hub: CommunitySource, owner: String, name: String, path: String, index: String?, withIndex: Boolean): ImportOrder {
        val card = look { plaza.find(hub, owner, name) } ?: throw McpNo(McpNo.MISSING, "没有这个仓库，或者没有公开")
        if (card.needsAccount) throw McpNo(McpNo.CANNOT, CommunityFit.NEEDS_ACCOUNT)
        val all = look { plaza.files(card, "") }
        // 整个仓库列不全的，再单独看 [at] 在的那个文件夹。
        suspend fun near(at: String) = if (all.whole || '/' !in at) null else look { plaza.files(card, at.substringBeforeLast('/')) }
        fun pick(got: ModelHubNetwork.ModelScopeFilesResult, folder: String) = voices(card, got, folder).all.firstOrNull { it.key == path }
        var voice = pick(all, "")
        var issue = all.issues.firstOrNull()
        // 模型露了面、配好的索引没露面也要再看：不然悄悄少装一个索引。
        if (voice == null || withIndex && index == null && voice.index == null) near(path)?.let { got ->
            voice = pick(got, path.substringBeforeLast('/')) ?: voice
            issue = got.issues.firstOrNull() ?: issue
        }
        val found = voice ?: throw McpNo(McpNo.MISSING, issue?.let(PlainWords::reason) ?: "仓库里没有这个文件，或者它不是能装的 .pth / .zip")
        fun named(got: ModelHubNetwork.ModelScopeFilesResult) = got.files.firstOrNull { it.metadata.path == index && it.metadata.kind == ModelScopeCatalog.FileKind.INDEX }
        val beside = when {
            !withIndex -> null
            index == null -> found.index
            else -> named(all) ?: near(index)?.let(::named) ?: throw McpNo(McpNo.MISSING, "仓库里没有这个 .index")
        }
        return ImportOrder(card, found.main, beside, found.doubts).also { order -> order.refusal?.let { throw McpNo(McpNo.CANNOT, it) } }
    }

    private val progress = McpTool(
        "wv_op_get", "看导入、调色到哪了",
        "带着 opId 看导入或者调音色的进度、装好的 roleId 或者没做成的原因；不写 opId 看最近一次。waitSeconds 让手机等一等再答，不用一直问。cancel 写 true 就是不装了，下好的部分会留着，再装一次接着下",
        setOf(McpScope.MODELS), reads = false,
        output = given(*stateFace, need = stateNeeds),
        input = { table("opId" to text(ID_CHARS, "wv_model_install、wv_voice_blend 给的编号"), "waitSeconds" to whole(0..MOST_WAIT, "最多等几秒，装完会提前回答"), "cancel" to flag("不装了")) },
    ) { call ->
        call.need(McpScope.MODELS)
        val args = call.args.only("opId", "waitSeconds", "cancel")
        val ops = call.desk.room.ops
        val id = args.text("opId", ID_CHARS)
        val wait = args.whole("waitSeconds", 0..MOST_WAIT) ?: 0
        val cancel = args.flag("cancel") == true
        // 断开以前发的、晚到了的，不能把后来新开始的那个取消掉。
        call.still()
        val op = (if (id == null) ops.latest() else ops.find(id)) ?: throw McpNo(McpNo.MISSING, "没有这一次，可能是太久以前的了")
        if (cancel) op.stop("AI 取消了")
        val look = op.await(if (cancel) QUICK_MS else wait * 1_000L)
        McpDone(
            told(look),
            when (look.state) {
                OpState.DONE -> "「${look.name}」${look.kind.done}"
                OpState.FAILED -> "「${look.name}」${look.kind.failed}"
                OpState.CANCELLED -> "「${look.name}」取消了"
                OpState.RUNNING -> "看了「${look.name}」的进度"
            },
        )
    }

    val all: List<McpTool> = listOf(search, install, progress)
}
