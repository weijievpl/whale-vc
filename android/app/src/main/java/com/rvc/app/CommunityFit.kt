/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.FileRefusal
import com.rvc.app.pthimport.VoiceNames
import java.util.Locale

/**
 * 社区仓库里的文件，下载之前能看出来的毛病（纯 JVM，几家共用）。
 *
 * 拦下的只有一种情况：文件自己的名字已经说明用不了，见 [FileRefusal]。文件夹、仓库、旁边的文件和说明写了什么，都只提醒：
 * 名字起得怪的好模型也有。没有毛病也只说明可以往下走，真能不能用，下载后还会按内容查一遍。
 */
internal object CommunityFit {
    /**
     * 一处毛病。[blocks] 的不让下。[quiet] 是说不到这一个文件头上的（整个仓库、旁边的文件、只是没写清楚）：
     * 不在每一行都写一遍，选中了才说。名字会写进诊断，别改。
     */
    enum class Doubt(val note: String, val blocks: Boolean = false, val quiet: Boolean = false) {
        CHECKPOINT(FileRefusal.CHECKPOINT.note, blocks = true),
        OTHER_ENGINE(FileRefusal.OTHER_ENGINE.note, blocks = true),
        LOCKED(FileRefusal.LOCKED.note, blocks = true),
        WRONG_KIND(FileRefusal.WRONG_KIND.note, blocks = true),
        ZIP_PASSWORD("作者说这个压缩包有解压密码，鲸变打不开，请另选", blocks = true),
        SPEECH("看名字是 GPT-SoVITS 的模型，用来把文字念出来的，多半用不了"),
        NEAR_ENGINE("文件夹的名字写着 So-VITS 之类的其他引擎，先确认这个是 RVC 的"),
        NEAR_CHECKPOINT("放在训练存档的文件夹里，先确认这个是导出来的成品"),
        BIG("成品一般几十 MB，这个太大，多半是训练存档"),
        BIG_ALONE("成品一般几十 MB，这个太大，也没有索引，多半是训练存档"),
        BIG_UNSEEN("成品一般几十 MB，这个太大，列出来的文件里也未看到索引"),
        REPO_ENGINE("仓库的名字写着 So-VITS 之类的其他引擎，先确认这个是 RVC 的", quiet = true),
        BESIDE_CHECKPOINT("旁边放着训练存档或其他引擎的模型，先确认没有选错", quiet = true),
        CONDITIONS("作者的说明里提到加群、付费或口令，先到「原页」看清楚", quiet = true),
        NO_GENERATION("名字里只写了训练到第几轮，没写是 RVC 第几代，下载后再检查", quiet = true),
        ;

        companion object {
            fun of(refusal: FileRefusal): Doubt = when (refusal) {
                FileRefusal.CHECKPOINT -> CHECKPOINT
                FileRefusal.OTHER_ENGINE -> OTHER_ENGINE
                FileRefusal.LOCKED -> LOCKED
                FileRefusal.WRONG_KIND -> WRONG_KIND
            }
        }
    }

    /** 这么大的单个 .pth，不像训练完导出来的。 */
    const val EXPORT_LIMIT = 300_000_000L

    /** GPT-SoVITS 训练出来的名字结尾：轮数、步数，再加一个 l32 之类。RVC 没有最后这一段。 */
    private val gptTail = Regex("_e\\d+_s\\d+_l\\d+\\.pth$", RegexOption.IGNORE_CASE)

    /** 训练存档的文件夹：`G_123`。`G_Dragon` 是人。 */
    private val draftFolder = Regex("[gd]_(?:\\d+|latest)", RegexOption.IGNORE_CASE)

    /** 写着练了多少轮：`e200_s3000`、`e200`、`100 epochs`。 */
    private val rounds = Regex("(?<![a-z0-9])(?:e\\d+|\\d+e)(?![a-z0-9])|epoch", RegexOption.IGNORE_CASE)
    private val generation = Regex("rvc[ _.-]*v?[12](?![0-9])|(?<![a-z0-9])v[12](?![a-z0-9])", RegexOption.IGNORE_CASE)
    private val conditions = Regex("加群|进群|口令|(?<![不未无非免])(?<!无需|不用|不需要)付费")
    private val zipPassword = Regex("(?<![无免没])(?<!没有|不用|无需|不需要)(?:解压(?:密码|口令|码)|压缩包密码)|(?<!no )(?:zip|archive|unzip|extract\\w*|rar)\\s+password", RegexOption.IGNORE_CASE)

    /** 一份文件列表里，别的文件和仓库本身说明了什么。整份列表只算一次。[whole] 为 false 是没列全。 */
    class Around(private val card: ModelScopeCatalog.ModelCard, files: List<ModelScopeCatalog.ModelFile>, val whole: Boolean) {
        val indexed: Boolean = files.any { it.kind == ModelScopeCatalog.FileKind.INDEX }
        private val mixed: Set<String> = files.filter { file ->
            file.kind != ModelScopeCatalog.FileKind.INDEX && FileRefusal.of(file.path).let { it == FileRefusal.CHECKPOINT || it == FileRefusal.OTHER_ENGINE }
        }.mapTo(HashSet()) { folderOf(it.path) }

        /** 仓库名、标签里写着第几代的，里面的文件不用再写一遍。 */
        val told: Boolean = (listOf(card.name, card.displayName.orEmpty()) + card.tags).any(generation::containsMatchIn)
        val engine: Boolean = listOf(card.name, card.displayName.orEmpty()).any(::otherEngine)
        val conditional: Boolean = card.description?.let(conditions::containsMatchIn) == true
        fun besideOthers(path: String): Boolean = folderOf(path) in mixed
    }

    /** 这个文件的几处毛病，要紧的在前；没有就是空的。 */
    fun doubts(file: ModelScopeCatalog.ModelFile, card: ModelScopeCatalog.ModelCard, around: Around): List<Doubt> {
        if (file.kind == ModelScopeCatalog.FileKind.INDEX) return emptyList()
        block(file, card)?.let { return listOf(it) }
        val pth = file.kind == ModelScopeCatalog.FileKind.PTH
        val name = file.path.substringAfterLast('/')
        val above = file.path.split('/').dropLast(1)
        return buildList {
            when {
                pth && gptTail.containsMatchIn(name) || file.path.split('/').any { "gptsovits" in letters(it) } -> add(Doubt.SPEECH)
                above.any(::otherEngine) || otherEngine(name) -> add(Doubt.NEAR_ENGINE)
                around.engine -> add(Doubt.REPO_ENGINE)
            }
            if (above.any(draftFolder::matches)) add(Doubt.NEAR_CHECKPOINT) else if (around.besideOthers(file.path)) add(Doubt.BESIDE_CHECKPOINT)
            if (pth && file.sizeBytes > EXPORT_LIMIT) add(if (around.indexed) Doubt.BIG else if (around.whole) Doubt.BIG_ALONE else Doubt.BIG_UNSEEN)
            if (around.conditional) add(Doubt.CONDITIONS)
            if (pth && rounds.containsMatchIn(name) && !around.told && !generation.containsMatchIn(file.path)) add(Doubt.NO_GENERATION)
        }.sortedBy { it.quiet }
    }

    /** 一定不让下的那一种；只看这个文件自己，和作者明说的解压密码。 */
    private fun block(file: ModelScopeCatalog.ModelFile, card: ModelScopeCatalog.ModelCard): Doubt? =
        FileRefusal.of(file.path)?.let(Doubt::of)
            ?: Doubt.ZIP_PASSWORD.takeIf { file.kind == ModelScopeCatalog.FileKind.ZIP && card.description?.let(zipPassword::containsMatchIn) == true }

    /** 文件夹、仓库名里的写法更随便，`sovits5`、`GPT-SOVITS-5` 也算；反正只是提醒。 */
    private fun otherEngine(name: String): Boolean = "sovits" in letters(name) || FileRefusal.mentionsEngine(name)

    private fun letters(text: String): String = text.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun folderOf(path: String): String = path.substringBeforeLast('/', "")

    /** 出现在哪里都说明是运行环境的词。`Barracuda` 是一整个词，不算里面有 cuda。 */
    private val tools = Regex("cuda\\d*|cu1[12]\\d|\\w*nvidia|ollama|pytorch\\d*|libtorch|onnxruntime|directml|ffmpeg|miniconda\\d*|venv|webui|contentvec")

    /** 打头是这些、后面又只有版本和平台的，才算：`Human Torch`、`Monty Python`、名叫 Hubert 的都是人。 */
    private val engines = Regex("torch|python\\d*|conda|runtime|hubert|rmvpe|uvr5?")
    private val platform = Regex(
        "\\d+|v\\d+|cp\\d+|x64|x86|amd64|arm64|win|windows|win32|win64|linux|mac|macos|cpu|gpu|embed|embedd?ed|portable|env|libs?|site|packages?|install|installer|setup|" +
            "base|large|soft|pt|onnx|models?|weights?|pack|tools?|full|latest",
    )

    /** 单写这一个词就够清楚的。 */
    private val bare = setOf("python", "conda", "runtime", "rmvpe", "uvr5")
    private val OUTSIDE = Regex("[^\\p{L}\\p{N}]+")

    /**
     * 是不是运行环境、底模这些压缩包：有的仓库把整套软件一起传了上来，一个一两个 GB，下回来也不是音色。
     * 只看压缩包自己的名字，拿不准的照样列出来。
     */
    fun runtime(path: String): Boolean {
        if (ModelScopeCatalog.FileKind.of(path) != ModelScopeCatalog.FileKind.ZIP) return false
        val words = VoiceNames.base(path).lowercase(Locale.ROOT).split(OUTSIDE).filter { it.isNotEmpty() }
        val first = words.firstOrNull() ?: return false
        val rest = words.drop(1)
        return when {
            words.any(tools::matches) || first == "assets" || first == "pretrained" -> true
            first == "ai" || first == "rvc" -> rest.any { it == "runtime" || it.startsWith("lightw") }
            engines.matches(first) -> if (rest.isEmpty()) first in bare else rest.all(platform::matches)
            else -> false
        }
    }

    /**
     * 能不能下；能下返回 null。选中的时候、打开确认的时候、真要去下之前，问的都是这一句。
     */
    fun refusal(card: ModelScopeCatalog.ModelCard, picked: ModelHubNetwork.ModelScopeFile?, index: ModelHubNetwork.ModelScopeFile?): String? = when {
        card.needsAccount -> NEEDS_ACCOUNT
        // 审查 C04：没选权重时点「下载并导入」要说清楚，不能毫无反应。
        picked == null -> "请先选一个 .pth 或 .zip 文件"
        picked.sha256.isNullOrBlank() -> "这个文件无法确认是不是原版，不能下载"
        picked.metadata.kind == ModelScopeCatalog.FileKind.INDEX -> Doubt.WRONG_KIND.note
        else -> block(picked.metadata, card)?.note
            ?: "这个 .index 无法确认是不是原版，不能下载".takeIf { index != null && index.sha256.isNullOrBlank() }
    }

    const val NEEDS_ACCOUNT = "作者要求先登录 HuggingFace 并同意条款，在鲸变里下载不了"

    /** 对方的服务器给不出目录，不是手机没连上网。 */
    const val BROKEN = "对方平台目录异常或为空，可点右上角「原页」查看"

    /** VoiceModels 登记的链接，点过去东西不在了。 */
    const val GONE = "VoiceModels 上登记的这个文件已经找不到了，可能被作者删了，或者设成了不公开"

    const val ELSEWHERE = "文件在外部网盘上，鲸变下不了，点右上角「原页」到浏览器里打开"

    /** [link] 指着的那一个文件要说什么；没有指着文件的、文件好好的，为 null。 */
    private fun linkNote(result: ModelHubNetwork.ModelScopeFilesResult, link: VoiceLink.Hosted): String? {
        if (result.issues.isNotEmpty()) return GONE.takeIf { "404" in result.issues.first() }
        val file = link.file ?: return null
        return when {
            result.files.any { it.metadata.path == file } -> null
            file.endsWith(".rar", ignoreCase = true) || file.endsWith(".7z", ignoreCase = true) -> ARCHIVE
            ModelScopeCatalog.FileKind.of(file) == null -> "链接指着的不是 .pth 或 .zip，鲸变导入不了"
            result.rejected.any { it.startsWith(file) } -> rejectedNote(1)
            else -> GONE
        }
    }

    /** 文件列表上面那一句话；一切正常时为 null。[runtimes] 是没列出来的运行环境压缩包有几个，[link] 是从 VoiceModels 点过来的链接。 */
    fun listNote(result: ModelHubNetwork.ModelScopeFilesResult, runtimes: Int = 0, link: VoiceLink? = null): String? {
        if (link is VoiceLink.Hosted) {
            linkNote(result, link)?.let { return it }
            if (link.file != null && result.issues.isEmpty()) return null
        }
        val kinds = result.files.filterNot { runtime(it.metadata.path) }.map { it.metadata.kind }.toSet()
        return when {
            result.issues.isNotEmpty() -> if (PlainWords.theirFault(result.issues.first())) BROKEN else PlainWords.reason(result.issues.first())
            result.truncated && !result.doors.isNullOrEmpty() -> "这个仓库太大，一次列不全。点上面的文件夹进去，里面的就能看全"
            result.files.isEmpty() && result.rejected.isEmpty() && result.others.isEmpty() -> BROKEN
            runtimes > 0 && ModelScopeCatalog.FileKind.PTH !in kinds && ModelScopeCatalog.FileKind.ZIP !in kinds -> "这里面的压缩包是电脑上用的运行环境，不是音色"
            kinds.isEmpty() && result.rejected.isNotEmpty() -> rejectedNote(result.rejected.size)
            kinds.isEmpty() && result.others.any { it == "rar" || it == "7z" } -> ARCHIVE
            kinds.isEmpty() -> "这里面没有能导入的 .pth 或 .zip"
            kinds == setOf(ModelScopeCatalog.FileKind.INDEX) -> "这里面只有索引（.index），没有模型（.pth）"
            result.truncated -> "这个仓库太大，只列得出前 ${result.listLimit} 个文件，后面的这里看不到"
            result.rejected.isNotEmpty() -> rejectedNote(result.rejected.size)
            runtimes > 0 -> "有 $runtimes 个压缩包是电脑上用的运行环境，不是音色，没列出来"
            else -> null
        }
    }

    private const val ARCHIVE = "里面是 RAR / 7z，鲸变打不开。请在电脑上解开，再导入里面的 .pth"

    private fun rejectedNote(count: Int) = "有 $count 个文件不能下载：太大，或无法确认是不是原版"
}

/** 用户点头的那一份：哪个仓库、哪个文件、配哪个索引。连大小、内容摘要、下载地址都算，换了一样就要重新确认。 */
internal data class ImportOrder(
    val card: ModelScopeCatalog.ModelCard,
    val main: ModelHubNetwork.ModelScopeFile,
    val index: ModelHubNetwork.ModelScopeFile?,
    /** 答应之前给人看过的提醒。 */
    val doubts: List<CommunityFit.Doubt> = emptyList(),
) {
    val refusal: String? get() = CommunityFit.refusal(card, main, index)

    /** 确认窗里的字：下的是哪个文件、多大、什么许可、要留意什么。 */
    fun words(): String = buildString {
        append("文件：").append(main.metadata.name).append("（").append(RepoVoice.size(main, index)).append("）\n")
        append(CommunityCardText.license(card)).append("\n\n")
        doubts.forEach { append("留意：").append(it.note).append("。\n\n") }
        append("这是别人公开的模型。请确认它的来源、许可和你的用途都合规，包括训练用的声音。公开可见不等于可以转发或商用。")
    }
}

/** 下载并安装一个压缩包时，任务条走到哪了：下载占前一段，拆包和转换占后一段，只往前走。 */
internal object ArchiveProgress {
    private const val DOWNLOAD_SHARE = 60

    fun downloading(done: Long, total: Long?): Int =
        if (total == null || total <= 0L) 0 else (done.coerceIn(0L, total) * DOWNLOAD_SHARE / total).toInt()

    fun installing(percent: Int): Int = DOWNLOAD_SHARE + percent.coerceIn(0, 100) * (100 - DOWNLOAD_SHARE) / 100
}
