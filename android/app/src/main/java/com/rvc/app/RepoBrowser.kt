/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 一个仓库的文件列表，[at] 是哪一刻问来的。 */
internal data class RepoHeld(val result: ModelHubNetwork.ModelScopeFilesResult, val at: Long) {
    /** 十分钟内的直接用；不然先摆出来，再悄悄问一遍新的。列不全、里面有哪些文件夹又没问到的，也再问一遍。 */
    fun fresh(now: Long): Boolean = now - at in 0 until PlazaHeld.FRESH_MS && !(result.truncated && result.doors == null)
}

/**
 * 看过的仓库文件列表，存在缓存里（阻塞读写，在后台线程上调用），系统清缓存时没了也不要紧。
 * 没连上的、空的不存；一份最多 [ShelfFile.MAX_BYTES]，装不下就不存。读出来的路径、大小、原版记号和地址都重新检查，有一条不对就整份删掉重新问。
 */
internal class RepoFileShelf(private val folder: () -> File, private val now: () -> Long = System::currentTimeMillis) {

    /** [root] 是仓库里的哪个文件夹，空串是整个仓库；大仓库一个文件夹存一份。 */
    fun read(card: ModelScopeCatalog.ModelCard, root: String = ""): RepoHeld? {
        val file = fileOf(card, root)
        if (!file.exists()) return null
        val held = runCatching { ShelfFile.read(file)?.let { parse(it, card, root) } }.getOrNull()
        if (held == null) file.delete()
        return held
    }

    fun keep(card: ModelScopeCatalog.ModelCard, held: RepoHeld, root: String = "") {
        val file = fileOf(card, root)
        // 新的存不下，旧的也不能留着：下次拿出来就是过时的。
        if (worth(held.result) && ShelfFile.write(file, json(card, held, root))) ShelfFile.trim(folder(), MAX_LISTS) else file.delete()
    }

    /** 这个仓库的全不要了，连里面一个个文件夹的。 */
    fun drop(card: ModelScopeCatalog.ModelCard) {
        fileOf(card, "").delete()
        folder().listFiles { file -> file.name.startsWith("${nameOf(card)}-") }.orEmpty().forEach { it.delete() }
    }

    private fun nameOf(card: ModelScopeCatalog.ModelCard) = ShelfFile.nameOf(card.key).removeSuffix(".json")
    private fun fileOf(card: ModelScopeCatalog.ModelCard, root: String) = File(folder(), if (root.isEmpty()) ShelfFile.nameOf(card.key) else "${nameOf(card)}-${ShelfFile.nameOf(root)}")
    private fun worth(result: ModelHubNetwork.ModelScopeFilesResult) = result.issues.isEmpty() && (result.files.isNotEmpty() || !result.doors.isNullOrEmpty())

    private fun json(card: ModelScopeCatalog.ModelCard, held: RepoHeld, root: String): ByteArray {
        val files = held.result.files.map { file ->
            val meta = file.metadata
            JSONArray().put(meta.path).put(meta.sizeBytes).put(file.sha256.orEmpty())
                // 地址照着路径就能写出来的，不占地方。
                .apply { if (meta.downloadUrl != ModelHubNetwork.fileUrl(card, meta.path)) put(meta.downloadUrl) }
        }
        return JSONObject().put("repo", card.key).put("root", root).put("at", held.at).put("files", JSONArray(files))
            .put("rejected", JSONArray(held.result.rejected)).put("others", JSONArray(held.result.others.toList()))
            .put("truncated", held.result.truncated).put("hidden", held.result.hidden).put("limit", held.result.listLimit)
            .apply { held.result.doors?.let { put("doors", JSONArray(it)) } }.apply { held.result.cut?.let { put("cut", JSONArray(it.toList())) } }
            .toString().toByteArray(Charsets.UTF_8)
    }

    /** 有一处不对就抛出，由 [read] 整份删掉。 */
    private fun parse(saved: JSONObject, card: ModelScopeCatalog.ModelCard, root: String): RepoHeld? {
        val at = saved.getLong("at")
        if (saved.getString("repo") != card.key || saved.optString("root") != root || now() - at !in 0 until PlazaShelf.EXPIRE_MS) return null
        val files = saved.getJSONArray("files").let { list -> (0 until list.length()).map { file(list.getJSONArray(it), card) } }
        val doors = saved.optJSONArray("doors")?.let(::texts)
        check(files.distinctBy { it.metadata.path }.size == files.size && (files.isNotEmpty() || !doors.isNullOrEmpty()))
        check(doors.orEmpty().all { ModelScopeCatalog.normalizeSafePath(it) == it })
        val result = ModelHubNetwork.ModelScopeFilesResult(
            files, texts(saved.getJSONArray("rejected")), emptyList(), texts(saved.getJSONArray("others")).toSet(),
            truncated = saved.getBoolean("truncated"), listLimit = saved.getInt("limit"), hidden = saved.getBoolean("hidden"),
            doors = doors, cut = saved.optJSONArray("cut")?.let(::texts)?.toSet(),
        )
        return RepoHeld(result, at)
    }

    private fun file(item: JSONArray, card: ModelScopeCatalog.ModelCard): ModelHubNetwork.ModelScopeFile {
        val path = item.getString(0)
        val size = item.getLong(1)
        val sha = item.getString(2).ifEmpty { null }
        val url = if (item.length() > 3) item.getString(3) else checkNotNull(ModelHubNetwork.fileUrl(card, path))
        check(ModelScopeCatalog.normalizeSafePath(path) == path && size in 1..ModelScopeCatalog.MAX_FILE_BYTES)
        check(sha == null || SHA.matches(sha))
        check(ModelHubNetwork.fileAddress(card.filesOn, url) != null)
        val kind = checkNotNull(ModelScopeCatalog.FileKind.of(path))
        return ModelHubNetwork.ModelScopeFile(ModelScopeCatalog.ModelFile(path, path.substringAfterLast('/'), size, sha, kind, url, card.filesOn), sha)
    }

    private fun texts(list: JSONArray): List<String> = (0 until list.length()).map(list::getString)

    companion object {
        /** 大仓库一个文件夹算一份。 */
        const val MAX_LISTS = 24
        private val SHA = Regex("[0-9a-f]{64}")
    }
}

/** 和音色一起下哪个索引，这个主意是谁拿的。 */
internal sealed interface IndexWish {
    /** 人没碰过：自动配的是哪个就用哪个，换上新列表时跟着重新配。 */
    data object Auto : IndexWish

    /** 人点了「不用索引」。新列表配得出来也不替他加上。 */
    data object None : IndexWish

    /** 人自己挑的这一个。 */
    data class Manual(val path: String) : IndexWish
}

/** 正在看的那个仓库。 */
internal data class RepoView(
    val card: ModelScopeCatalog.ModelCard,
    /** 在仓库的哪个文件夹里，空串是最外面。只有一次列不全的大仓库才要一层层进去。 */
    val at: String = "",
    /** 这里面还能点进去的文件夹，写完整路径。 */
    val doors: List<String> = emptyList(),
    val voices: RepoVoices = RepoVoices.EMPTY,
    val loading: Boolean = true,
    /** 列表上面那句话：为什么是空的、少了什么；一切正常时为 null。 */
    val note: String? = null,
    val typed: String = "",
    /** 点亮的文件夹胶囊，null 是「全部」。 */
    val folder: RepoFolder? = null,
    val picked: RepoVoice? = null,
    val wish: IndexWish = IndexWish.Auto,
    /** 三行胶囊各点亮了哪一颗；仓库够大够平（[RepoVoices.sift]）才有。 */
    val lit: RepoSift.Pick = RepoSift.Pick(),
    /** 照着胶囊和搜的词算好的一份。又改了主意、新的还没算完时，先留着上一份。 */
    val sifted: RepoSift.Shown? = null,
    /** 上次看到哪一条、露出来多少，列表摆好就滚回去。 */
    val spot: Pair<Int, Int>? = null,
) {
    /** 和 [picked] 一起下的索引，由 [wish] 定。 */
    val index: ModelHubNetwork.ModelScopeFile? = when (wish) {
        IndexWish.Auto -> picked?.index
        IndexWish.None -> null
        is IndexWish.Manual -> voices.indexes.firstOrNull { it.metadata.path == wish.path }
    }

    /** 自己挑的那个索引，作者已经从仓库里拿掉了。 */
    val indexGone: Boolean get() = wish is IndexWish.Manual && index == null

    /** 选中的这个为什么不能下，写在按钮旁边；能下、还没选的为 null。人指定要的索引没了，也不能一声不响地少装一样。 */
    val refusal: String? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (picked == null) null else if (indexGone) RepoBrowser.INDEX_GONE else CommunityFit.refusal(card, picked.main, index)
    }

    /** 现在点「下载并导入」要下的那一份；不能下的为 null，按钮也是灰的。 */
    val order: ImportOrder? get() = picked?.takeIf { !loading && refusal == null }?.let { ImportOrder(card, it.main, index, it.doubts) }

    /** 换上新问来的列表。人已经选好的不动，没碰过的索引按新列表重新配；选的音色不在了，才取消。 */
    fun renewed(next: RepoVoices, note: String?): RepoView {
        val still = picked?.let { mine -> next.all.firstOrNull { it.key == mine.key } }
        // 仓库里就一个音色，不用再点一下。
        val only = next.all.singleOrNull()?.takeIf { picked == null && !it.blocked }
        return copy(
            voices = next, loading = false, note = note, picked = still ?: only,
            wish = if (still != null) wish else IndexWish.Auto,
            folder = folder?.let { lit -> next.folders.firstOrNull { it.folder == lit.folder } },
            // 换了一份列表，分类也变了，胶囊从头点。
            lit = RepoSift.Pick(), sifted = next.sift?.first,
        )
    }

    /** 筛完了。选着的那个已经看不见了，就不能还算选着它，连它的索引一起放下。 */
    fun sifted(got: RepoSift.Shown): RepoView {
        val still = picked == null || got.voices.any { it.key == picked.key }
        return copy(sifted = got, picked = if (still) picked else null, wish = if (still) wish else IndexWish.Auto)
    }
}

/**
 * 打开一个仓库、挑一个音色（纯 JVM）。跟着 ViewModel 走，屏幕转一下选好的还在。
 *
 * 看过的先摆上次的列表，十分钟以上的再悄悄问一遍新的换上去；没连上就还是那份。
 * 一次列不全的大仓库，点了哪个文件夹才去问哪个，问来的和仓库一样各存各的。
 * 只在 [scope] 那一个线程上改状态；读写手机里的文件在 [disk] 上，几千个文件名的整理在 [sorting] 上。
 */
internal class RepoBrowser(
    private val scope: CoroutineScope,
    private val shelf: RepoFileShelf,
    private val fetch: suspend (card: ModelScopeCatalog.ModelCard, root: String) -> ModelHubNetwork.ModelScopeFilesResult,
    private val now: () -> Long = System::currentTimeMillis,
    private val disk: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val sorting: CoroutineDispatcher = Dispatchers.Default,
) {
    private class Sorted(val held: RepoHeld, val voices: RepoVoices) {
        /** 上次离开时筛成什么样、看到哪里。跟着这一份列表走：列表换了，就从头看。 */
        var left: RepoView? = null
        var spot: Pair<Int, Int>? = null
    }

    private val _view = MutableStateFlow<RepoView?>(null)
    val view: StateFlow<RepoView?> = _view.asStateFlow()

    /** 正在读的那一个。打开别的、关掉，都先取消它：迟到的列表不会摆到别的仓库里。 */
    private var job: Job? = null

    /** 正在筛的那一遍。 */
    private var sifting: Job? = null

    /** 按仓库和里面的文件夹记。 */
    private val recent: MutableMap<Pair<String, String>, Sorted> = object : LinkedHashMap<Pair<String, String>, Sorted>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, Sorted>): Boolean = size > KEEP
    }

    /** 刚打开时先替他找的词。只用在头一份摆出来的列表上。 */
    private var first = ""

    /** [words] 是打开以后先在里面找什么；仓库里没有、或者一眼看得完，就全摆着。 */
    fun open(card: ModelScopeCatalog.ModelCard, words: String = "") = go(card, "", words)

    /** 进到仓库里的一个文件夹；空串是回最外面。 */
    fun enter(folder: String) {
        val here = _view.value ?: return
        if (folder != here.at) go(here.card, folder)
    }

    fun up() = enter(_view.value?.at.orEmpty().substringBeforeLast('/', ""))

    private fun go(card: ModelScopeCatalog.ModelCard, at: String, words: String = "") {
        leave()
        first = words
        _view.value = RepoView(card, at)
        job = scope.launch {
            val kept = recent[card.key to at] ?: withContext(disk) { shelf.read(card, at) }?.let { sort(card, at, it) }
            if (kept != null) show(card, at, kept)
            if (kept?.held?.fresh(now()) == true) return@launch
            val got = ask(card, at)
            when {
                kept == null -> show(card, at, sort(card, at, got))
                got.result.issues.isNotEmpty() -> _view.update { it?.copy(note = if (PlainWords.theirFault(got.result.issues.first())) THEIR_FAULT else "这次没连上，先看上次的列表。") }
                got.result == kept.held.result -> recent[card.key to at] = Sorted(got, kept.voices).also { it.left = kept.left; it.spot = kept.spot }
                else -> show(card, at, sort(card, at, got))
            }
            if (got.result.issues.isEmpty()) withContext(disk) { shelf.keep(card, got, at) }
        }
    }

    fun close() {
        leave()
        _view.value = null
    }

    /** 不看这一份了：正在问的、正在筛的都停下，筛成什么样先记着。 */
    private fun leave() {
        job?.cancel()
        sifting?.cancel()
        _view.value?.let { here -> recent[here.card.key to here.at]?.takeIf { it.voices === here.voices && here.voices.sift != null }?.left = here }
    }

    /** 列表收起来的时候停在第几条、露出多少。这时可能已经打开了别的仓库，所以写明是谁的。 */
    fun scrolled(card: ModelScopeCatalog.ModelCard, at: String, spot: Pair<Int, Int>) {
        recent[card.key to at]?.takeIf { it.voices.sift != null }?.spot = spot
    }

    /** 已经滚回上次的地方。 */
    fun arrived() = change { copy(spot = null) }

    fun type(text: String) {
        change { copy(typed = text) }
        sift()
    }

    /** 点三行胶囊里的一颗，[value] 为 null 是「全部」。 */
    fun tap(row: RepoSift.Row, value: String?) {
        change { copy(lit = lit.tap(row, value)) }
        sift()
    }

    /** 搜的词和胶囊一次全放开。 */
    fun clear() {
        change { copy(typed = "", lit = RepoSift.Pick()) }
        sift()
    }

    /** 几千条在后台过一遍。又打了一个字，上一遍就不算了；迟到的结果对不上现在的词，也不会摆上来。 */
    private fun sift() {
        sifting?.cancel()
        val here = _view.value ?: return
        val sift = here.voices.sift ?: return
        sifting = scope.launch {
            val got = withContext(sorting) { sift.sift(here.lit, here.typed) { ensureActive() } }
            change { if (voices === here.voices && lit == got.pick && typed == got.typed) sifted(got) else this }
        }
    }

    fun light(folder: RepoFolder?) = change { copy(folder = folder) }

    /** 选中，连它配好的索引一起；再点一下是取消。 */
    fun pick(voice: RepoVoice) = change {
        val next = voice.takeIf { picked?.key != it.key }
        copy(picked = next, wish = IndexWish.Auto)
    }

    /** 手动换一个索引，null 是不用。压缩包里的索引装的时候自己配，外面的不掺和。 */
    fun useIndex(file: ModelHubNetwork.ModelScopeFile?) = change {
        if (picked?.main?.metadata?.kind != ModelScopeCatalog.FileKind.PTH) this
        else copy(wish = file?.let { IndexWish.Manual(it.metadata.path) } ?: IndexWish.None)
    }

    /** 现在点「下载并导入」要下的那一份，见 [RepoView.order]。 */
    fun order(): ImportOrder? = _view.value?.order

    /** 确认窗开着的时候，列表可能换过新的：现在要下的，还是不是刚才给人看的那一份。 */
    fun stands(order: ImportOrder): Boolean = order() == order

    /** 没导成的，可能是作者换过文件：记着的列表不要了，下次重新问。 */
    fun forget(card: ModelScopeCatalog.ModelCard) {
        scope.launch {
            recent.keys.removeAll { it.first == card.key }
            withContext(disk) { shelf.drop(card) }
        }
    }

    private fun change(edit: RepoView.() -> RepoView) = _view.update { it?.edit() }

    private suspend fun ask(card: ModelScopeCatalog.ModelCard, at: String): RepoHeld {
        val result = try {
            fetch(card, at)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            ModelHubNetwork.ModelScopeFilesResult(emptyList(), emptyList(), listOf(e.message ?: e.javaClass.simpleName))
        }
        currentCoroutineContext().ensureActive()
        return RepoHeld(result, now())
    }

    private suspend fun sort(card: ModelScopeCatalog.ModelCard, at: String, held: RepoHeld): Sorted =
        withContext(sorting) { Sorted(held, RepoVoices.of(held.result.files, held.result.whole, card, held.result.holes, at.ifEmpty { (card.link as? VoiceLink.Hosted)?.directory.orEmpty() })) }

    private fun show(card: ModelScopeCatalog.ModelCard, at: String, sorted: Sorted) {
        val result = sorted.held.result
        if (result.issues.isEmpty()) recent[card.key to at] = sorted
        val doors = if (result.truncated) result.doors.orEmpty() else emptyList()
        // 刚打开、还什么都没动，又是上次那一份列表：照上次筛的样子摆回来。
        val back = sorted.left?.takeIf { _view.value?.let { now -> now.voices === RepoVoices.EMPTY && now.typed.isEmpty() } == true }
        _view.update { view ->
            val next = view?.renewed(sorted.voices, CommunityFit.listNote(result, sorted.voices.runtimes, card.link))?.copy(doors = doors)
            if (back == null) next else next?.copy(typed = back.typed, lit = back.lit, sifted = back.sifted, spot = sorted.spot)
        }
        if (first.isNotEmpty() && sorted.voices.all.size >= RepoVoices.MANY && (back != null || _view.value?.typed?.isEmpty() == true)) {
            // 里面没有这个词的全摆着，上次筛别人留下的样子也不要了。
            val words = if (sorted.voices.shown(null, first).isEmpty()) "" else first
            _view.update { it?.copy(typed = words, lit = RepoSift.Pick(), spot = null) }
        }
        first = ""
        // 还在打字的时候换了新列表，照新的再筛一遍；上次离开时没筛完的也补上。
        if (_view.value?.let { it.sifted != null && (it.sifted.typed != it.typed || it.sifted.pick != it.lit) } == true) sift()
    }

    companion object {
        const val THEIR_FAULT = "对方平台这次没给出目录，先看上次的列表。"
        const val INDEX_GONE = "你选的索引已经不在仓库里了，换一个，或者点「不用索引」"

        /** 内存里留几份列表。 */
        const val KEEP = 6
    }
}
