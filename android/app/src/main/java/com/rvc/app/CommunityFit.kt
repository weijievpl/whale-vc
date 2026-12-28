/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.VoiceNames
import java.util.Locale

/**
 * 社区仓库里的文件，下载之前能看出来的毛病（纯 JVM，几家共用）。
 *
 * 只看名字和大小，所以除了训练存档，都只提醒、不拦着：名字起得怪的好模型也有。真能不能用，下载后还会按内容查一遍。
 */
internal object CommunityFit {
    /** [blocks] 为真时不用下载了。 */
    data class Doubt(val note: String, val blocks: Boolean = false)

    private const val EXPORT_LIMIT = 300L * 1024 * 1024

    /** GPT-SoVITS 训练出来的名字结尾：轮数、步数，再加一个 l32 之类。RVC 没有最后这一段。 */
    private val gptTail = Regex("_e\\d+_s\\d+_l\\d+\\.pth$", RegexOption.IGNORE_CASE)

    fun doubt(file: ModelScopeCatalog.ModelFile, card: ModelScopeCatalog.ModelCard): Doubt? {
        if (file.kind == ModelScopeCatalog.FileKind.INDEX) return null
        val pth = file.kind == ModelScopeCatalog.FileKind.PTH
        if (pth && VoiceNames.checkpoint(file.path)) return Doubt("这是训练存档或 So-VITS 的模型，用不了", blocks = true)
        if (pth && gptTail.containsMatchIn(file.path)) return Doubt(GPT)
        return byName(file.path)
            ?: byName("${card.name} ${card.displayName.orEmpty()}").takeIf { !mentionsRvc(card) }
            ?: if (pth && file.sizeBytes > EXPORT_LIMIT) Doubt("成品一般几十 MB，这个太大，多半是训练存档") else null
    }

    private fun byName(text: String): Doubt? {
        val plain = text.lowercase().filter { it.isLetterOrDigit() }
        return when {
            "gptsovits" in plain -> Doubt(GPT)
            "sovits" in plain -> Doubt(SO_VITS)
            else -> null
        }
    }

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

    private fun mentionsRvc(card: ModelScopeCatalog.ModelCard): Boolean =
        (listOf(card.name, card.displayName.orEmpty()) + card.tags).any { it.contains("rvc", ignoreCase = true) }

    /** 点「下载并导入」时先看能不能下。能下返回 null。 */
    fun refusal(card: ModelScopeCatalog.ModelCard, picked: ModelHubNetwork.ModelScopeFile?, index: ModelHubNetwork.ModelScopeFile?): String? = when {
        card.needsAccount -> NEEDS_ACCOUNT
        // 审查 C04：没选权重时点「下载并导入」要说清楚，不能毫无反应。
        picked == null -> "请先选一个 .pth 或 .zip 文件"
        picked.sha256.isNullOrBlank() -> "这个文件无法确认是不是原版，不能下载"
        else -> doubt(picked.metadata, card)?.takeIf { it.blocks }?.note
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

    private const val GPT = "看名字是 GPT-SoVITS 的模型，用来把文字念出来的，多半用不了"
    private const val SO_VITS = "看名字是 So-VITS 的模型，多半用不了"
}

/** 下载并安装一个压缩包时，任务条走到哪了：下载占前一段，拆包和转换占后一段，只往前走。 */
internal object ArchiveProgress {
    private const val DOWNLOAD_SHARE = 60

    fun downloading(done: Long, total: Long?): Int =
        if (total == null || total <= 0L) 0 else (done.coerceIn(0L, total) * DOWNLOAD_SHARE / total).toInt()

    fun installing(percent: Int): Int = DOWNLOAD_SHARE + percent.coerceIn(0, 100) * (100 - DOWNLOAD_SHARE) / 100
}
