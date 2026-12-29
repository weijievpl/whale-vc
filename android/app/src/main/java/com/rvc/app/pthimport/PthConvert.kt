package com.rvc.app.pthimport

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/PthConvert.kt，106 行），
 * 改动：返回 PthImportResult；单次 openPth 复用；干跑校验；onFail 全覆盖；
 * 仅产暂存目录，由 RoleManager.registerImportedRole 写 manifest 并整包发布。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import ai.onnxruntime.OrtEnvironment
import android.content.Context
import android.os.StatFs
import com.rvc.app.ArchivePathSafety
import com.rvc.app.PlainWords
import com.rvc.app.PthImportProgress
import com.rvc.app.RvcDiagnostics
import java.io.File
import java.io.InputStream
import java.nio.file.Files

/** T-133：一个待导入的音色，来自文件选择器，或者压缩包里的一项。 */
internal class VoiceSource(
    /** 在导入缓存里对号用，不显示。 */
    val request: String,
    /** 文件名，角色名由它而来。 */
    val displayName: String,
    /** 打开模型，只会调用一次；打不开时为 null。 */
    val open: () -> InputStream?,
    /** 把配对的索引转换进给定的文件夹，第二个参数是模型的特征维度；没有索引时为 null。 */
    val convertIndex: ((File, Int) -> File)? = null,
    /** 本来有索引、却没法配给它的原因。 */
    val indexNote: String? = null,
)

data class PthImportResult(
    val vid: String,
    val sr: Int,
    val version: String,
    val generatorStd: File?,
    val generatorB50: File?,
    val indexBin: File?,
    /** P0：生成器文件名 → 导入干跑实测的输出采样率（pthkit 模板为 48k），写入 manifest 的 output_sr。 */
    val outputSampleRates: Map<String, Int> = emptyMap(),
    /** T-107 F1：本次导入的内容身份；注册确认最终角色 ID 后用 [PthInstall.bindFinal] 绑定。 */
    val buildKey: BuildKey? = null,
    /** T-133：原模型的结构，注册时记进 manifest，见 [ModelPassport]。 */
    val info: PthImport.Info? = null,
    /** T-133：附带的索引没用上的原因，注册时一起记下来。 */
    val indexNote: String? = null,
) {
    /** 特征维度：v1 是 256，v2 是 768。 */
    val featureDim: Int get() = PthConvert.featureDim(version)

    init { require(generatorStd != null || generatorB50 != null) { "至少要有一个生成器档位" } }
    val primaryGenerator: File get() = generatorStd ?: generatorB50 ?: error("至少要有一个生成器档位")
}

object PthConvert {
    fun checkAdmissible(info: PthImport.Info): String? {
        if (info.vocoder !in PthTraits.convertible) return PthImportErrors.otherVocoder(info.vocoder)
        if (PthTraits.foreign(info.embedder)) return PthImportErrors.otherEmbedder(info.embedder.orEmpty())
        if (info.version !in setOf("v1", "v2")) return "这个模型是 RVC ${info.version} 的，鲸变只认 v1 / v2，用不了"
        if (info.sr !in setOf(32000, 40000, 48000)) return "这个模型是 ${info.sr} Hz 的，鲸变只认 32k / 40k / 48k，用不了"
        return TemplateFit.problem(info)
    }

    internal fun featureDim(version: String): Int = if (version == "v2") 768 else 256

    /**
     * 只转换模型；[VoiceSource.convertIndex] 由调用方在注册前执行。
     * T-196：[patchVoice] 不为空 = 手机里已经有同名的音色，这一趟只为给它做快速声码器。
     * 从 .pth 里读出来的不是同一个音色、或者做不了，当场就停，不让人白等一两分钟。
     */
    internal fun run(
        ctx: Context,
        source: VoiceSource,
        progress: (String, Int) -> Unit,
        onFail: (String) -> Unit,
        preferredTier: String = "std",
        buildBothTiers: Boolean = false,
        isCancelled: () -> Boolean = { false },
        patchVoice: String? = null,
    ): PthImportResult? {
        require(preferredTier == "std" || preferredTier == "b50") { "preferredTier 必须为 std 或 b50" }
        return runOnce(ctx, source.request, source.displayName, progress, onFail, preferredTier, buildBothTiers, indexFile = null, isCancelled = isCancelled, patchVoice = patchVoice) { output ->
            source.open()?.use { input ->
                copyCancellable(input, output, isCancelled)
                true
            } ?: false
        }
    }

    /** 64 KiB 分块拷贝，每块之前检查取消；取消时抛 [PthImportCancelled]。 */
    internal fun copyCancellable(input: java.io.InputStream, output: java.io.OutputStream, isCancelled: () -> Boolean): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            if (isCancelled()) throw PthImportCancelled()
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
            total += n
        }
        return total
    }

    /**
     * 本地 File 入口（广场下载落盘直导，关闭 U-03/U-04）：不经 content Uri，
     * .pth 拷贝到 cache work/in.pth 后与 Uri 入口共用同一份量化逻辑，源文件不被修改/删除。
     * indexFile 非 null 时在同一 staged 暂存目录内经 IndexConvert.runFile 转换并填入
     * PthImportResult.indexBin；index 转换失败 = 整单失败（onFail + 清理 staged），
     * 绝不静默丢 index（与 SAF 路径的 warning 语义不同，SAF 路径不变）。
     * T-133：索引本身没问题、只是对这个模型没用（空的、另一代的）时音色照装，原因写进 PthImportResult.indexNote。
     */
    fun runFiles(
        ctx: Context,
        pthFile: File,
        indexFile: File? = null,
        displayName: String,
        progress: (String, Int) -> Unit,
        onFail: (String) -> Unit,
        preferredTier: String = "std",
        buildBothTiers: Boolean = false,
        isCancelled: () -> Boolean = { false },
    ): PthImportResult? {
        require(preferredTier == "std" || preferredTier == "b50") { "preferredTier 必须为 std 或 b50" }
        validateLocalInputs(pthFile, indexFile)?.let { reason ->
            onFail(reason)
            return null
        }
        val request = "file:${pthFile.canonicalPath}"
        return runOnce(ctx, request, displayName, progress, onFail, preferredTier, buildBothTiers, indexFile = indexFile, isCancelled = isCancelled) { output ->
            pthFile.inputStream().use { input -> copyCancellable(input, output, isCancelled) }
            true
        }
    }

    /**
     * 本地输入前置校验（纯 JVM 可测）：返回拒绝原因，null 为通过。
     * .pth 与（非 null 的）.index 均须存在、为普通文件、可读、长度 > 0、非符号链接；
     * 符号链接拒绝防下载目录外逃逸。
     */
    internal fun validateLocalInputs(pthFile: File, indexFile: File?): String? {
        validateLocalFile(pthFile, ".pth")?.let { return it }
        if (indexFile != null) validateLocalFile(indexFile, ".index")?.let { return it }
        return null
    }

    private fun validateLocalFile(file: File, label: String): String? {
        if (Files.isSymbolicLink(file.toPath())) return "$label 文件是符号链接，拒绝导入：${file.name}"
        if (!file.exists()) return "$label 文件不存在：${file.name}"
        if (!file.isFile) return "$label 不是普通文件：${file.name}"
        if (!file.canRead()) return "$label 文件不可读：${file.name}"
        if (file.length() <= 0) return "$label 文件为空：${file.name}"
        return null
    }

    /**
     * T-107 F1：把输入一次性落盘并**同一遍**算出 SHA-256（源流只读一遍）；源打不开返回 null。
     */
    internal fun stageWithDigest(target: File, stageInput: (java.io.OutputStream) -> Boolean): String? {
        val sink = Sha256OutputStream(target.outputStream().buffered(64 * 1024))
        val ok = sink.use { stageInput(it) }
        return if (ok) sink.hex() else null
    }

    /** T-107 F1：导入身份——内容摘要 + 角色 ID + 所需档位的 QDQ 配方；同 URI 换权重 / 索引 / 档位即为新键。 */
    internal fun buildKeyFor(pthSha256: String, indexSha256: String?, displayName: String, preferredTier: String, buildBothTiers: Boolean): BuildKey =
        BuildKey.of(
            pthSha256 = pthSha256,
            indexSha256 = indexSha256,
            roleId = cleanVoiceId(displayName),
            recipes = PthTierPolicy.selected(preferredTier, buildBothTiers).map { tier ->
                RecipeKey.qdq(
                    if (tier == "std") com.rvc.app.nativeengine.GeneratorOutputRate.STD_FRAMES
                    else com.rvc.app.nativeengine.GeneratorOutputRate.B50_FRAMES,
                )
            },
        )

    private fun runOnce(
        ctx: Context,
        request: String,
        displayName: String,
        progress: (String, Int) -> Unit,
        onFail: (String) -> Unit,
        preferredTier: String,
        buildBothTiers: Boolean,
        indexFile: File?,
        isCancelled: () -> Boolean,
        patchVoice: String? = null,
        stageInput: (java.io.OutputStream) -> Boolean,
    ): PthImportResult? {
        val appCtx = ctx.applicationContext
        val work = Files.createTempDirectory(appCtx.cacheDir.toPath(), "pthimport-").toFile()
        var staged: File? = null
        var result: PthImportResult? = null
        // 取消以异常形式穿出 convertOnce：不写入去重缓存，下次可重新导入。
        try {
            if (isCancelled()) throw PthImportCancelled()
            progress("正在读取 .pth…", 5)
            // F1：先落盘并同步算摘要，再按内容身份去重（旧版按 URI + 显示名，同 URI 换了权重也会复用）。
            val inPth = File(work, "in.pth")
            val pthSha = stageWithDigest(inPth, stageInput)
            if (pthSha == null) {
                onFail("无法读取所选文件")
                return null
            }
            val key = buildKeyFor(pthSha, indexFile?.let(::sha256Of), displayName, preferredTier, buildBothTiers)
            // 请求标签与旧入口 invalidate(uri, name) 同口径，只用于清理，不参与判定。
            result = PthInstall.convertOnce(key, "$request|$displayName", reuse = patchVoice == null) {
                try {
                    convert(appCtx, displayName, work, progress, onFail, preferredTier, buildBothTiers, indexFile, isCancelled, inPth, patchVoice) { staged = it }
                        ?.copy(buildKey = key)
                } catch (_: ImportFailed) {
                    null
                }
            }
        } catch (cancelled: java.util.concurrent.CancellationException) {
            // 用户取消 ≠ 导入失败：不调用 onFail，finally 清理 staged/work 后原样抛出。
            result = null
            throw cancelled
        } catch (e: Exception) {
            onFail(PthImportErrors.userMessage(e))
            result = null
        } finally {
            if (result == null) runCatching { staged?.deleteRecursively() }
            runCatching { work.deleteRecursively() }
        }
        return result
    }

    private fun convert(
        ctx: Context,
        displayName: String,
        work: File,
        reportProgress: (String, Int) -> Unit,
        onFail: (String) -> Unit,
        preferredTier: String,
        buildBothTiers: Boolean,
        indexFile: File?,
        isCancelled: () -> Boolean,
        inPth: File,
        patchVoice: String?,
        onStaged: (File) -> Unit,
    ): PthImportResult? {
        fun fail(reason: String, found: String? = null): Nothing {
            if (found != null) PlainWords.keepOriginal(found)
            onFail(reason)
            throw ImportFailed()
        }
        fun checkpoint() {
            if (isCancelled()) throw PthImportCancelled()
        }
        // 每次进度上报（含逐权重量化回调）都是一个取消点。
        fun progress(stage: String, pct: Int) {
            checkpoint()
            reportProgress(stage, pct)
        }
        checkpoint()
        if (!hasDiskHeadroom(ctx, inPth.length(), 3)) {
            fail("手机存储空间不够，导入需要约 ${inPth.length() * 3 / 1024 / 1024} MB")
        }
        return PthImport.openPth(inPth).use { pth ->
            val info = PthImport.info(pth)
            checkAdmissible(info)?.let { fail(it) }
            val base = TemplateFit.base(info.version, info.sr)
            val emb = featureDim(info.version)
            progress("体检完成：${ModelPassport.of(info).brief()}", 10)
            val kit = PthTemplateKit.extractNeeded(ctx, base, File(work, "kit"))
                ?: fail(PthImportErrors.ERR_TEMPLATE_MISSING, "模板缺失：$base")
            if (info.vocoder == PthTraits.MRF_VOCODER) {
                val harmonics = PthTraits.harmonics(pth.shapes)
                PthTierPolicy.selected(preferredTier, buildBothTiers).forEach { MrfTemplate.rewrite(kit, it, harmonics) }
            }
            val peakTier = if (buildBothTiers) "std" else preferredTier
            PthImport.estimatePeak(inPth, kit.plan(peakTier).readText())?.let { estimate ->
                val budget = Runtime.getRuntime().maxMemory() * 3 / 4
                if (estimate > budget) {
                    fail(PthImportErrors.ERR_TOO_LARGE, "预估峰值 ${estimate / 1024 / 1024} MB，上限 ${budget / 1024 / 1024} MB")
                }
            }
            val cal = PthImport.readCal(kit.calBin, emb)
            val vid = ArchivePathSafety.validateModelId(cleanVoiceId(displayName))
            val rolesDir = File(ctx.filesDir, "roles").also {
                require(it.mkdirs() || it.isDirectory) { "无法访问音色目录" }
            }
            val staged = File(rolesDir, ".pth-stage-$vid-${System.currentTimeMillis()}")
            require(staged.canonicalFile.parentFile == rolesDir.canonicalFile) { "导入暂存目录超出音色目录" }
            require(staged.mkdirs()) { "无法创建导入暂存目录" }
            onStaged(staged)
            val env = OrtEnvironment.getEnvironment()
            val threads = (Runtime.getRuntime().availableProcessors() * 3 / 4).coerceIn(2, 6)
            val outputs = LinkedHashMap<String, File>()
            val outputRates = LinkedHashMap<String, Int>()
            val tiers = PthTierPolicy.selected(preferredTier, buildBothTiers).map { tier ->
                tier to PthInstall.suffixes[if (tier == "std") 0 else 1]
            }
            // T-189：快速声码器的权重两档共用，跟着第一档做一次。
            val decoder = DecoderImport.start(staged, info.vocoder, info.f0 != 0, DecoderShape.of(base))
            /** 只补快速声码器时，每收一张权重看一眼：做不成了、或者不是同一个音色，就到此为止。 */
            fun worthGoingOn() {
                if (patchVoice == null) return
                decoder.problem?.let { fail(PthImportErrors.patchFailed(it)) }
                if (decoder.voice.let { it != null && it != patchVoice }) fail(PthImportErrors.ERR_VOICE_EXISTS)
            }
            worthGoingOn()
            for ((tierIndex, tierAndSuffix) in tiers.withIndex()) {
                val (tier, suffix) = tierAndSuffix
                val tierName = if (tier == "std") "标准档" else "省电档 / 高音质档"
                val buildLabel = if (buildBothTiers) "正在转换音色（${tierIndex + 1}/2）…" else "正在转换音色…"
                progress(buildLabel, if (tierIndex == 0) 12 else 58)
                val plan = PthImport.parsePlan(kit.plan(tier).readText())
                val tmp = File(work, "tmp_f32.onnx")
                val out = File(staged, vid + suffix)
                PthImport.build(
                    env, plan,
                    { sink ->
                        val beside = if (tierIndex == 0) decoder.beside(sink) else sink
                        PthImport.weightsToSink(pth, plan) { name, data, dims -> beside.onWeight(name, data, dims); worthGoingOn() }
                    },
                    kit.tplF32(tier), kit.tplQdq(tier), cal, emb, tmp, out, threads, decoder::measured,
                ) { _, fraction ->
                    progress(buildLabel, if (buildBothTiers) PthImportProgress.tierPercent(tierIndex, fraction) else PthTierPolicy.singleTierPercent(fraction))
                }
                if (tierIndex == 0) {
                    val why = decoder.finish(kit.tplF32(tier))
                    RvcDiagnostics.record("快速声码器的权重：${why?.let { "没有做（$it）" } ?: "做好了，两档共用"}")
                }
                if (!out.isFile || out.length() <= 0) fail(PthImportErrors.ERR_CONVERT, "转换产物为空（$tierName）")
                val validationPct = if (!buildBothTiers) 97 else if (tier == "std") 55 else 95
                progress("正在检查转换结果…", validationPct)
                val dryRun = ModelCheck.dryRunQdqDetailed(env, out, emb)
                dryRun.problem?.let { problem ->
                    fail(PthImportErrors.ERR_BAD_RESULT, "转换产物校验失败（$tierName）：$problem")
                }
                // P0：按图帧数 L 与 audio 末维推定输出采样率（pthkit 模板图尾为 48k：[1,1,L×480]），
                // 不再把训练采样率当输出率。无法唯一判定即拒绝发布。
                val frames = if (tier == "std") com.rvc.app.nativeengine.GeneratorOutputRate.STD_FRAMES
                    else com.rvc.app.nativeengine.GeneratorOutputRate.B50_FRAMES
                val outputRate = com.rvc.app.nativeengine.GeneratorOutputRate.fromOutputLength(dryRun.audioLength, frames)
                    ?: fail(PthImportErrors.ERR_BAD_RESULT, "转换产物校验失败（$tierName）：输出长度 ${dryRun.audioLength} 无法对应 ${frames} 帧的 32k / 40k / 48k 输出")
                outputRates[out.name] = outputRate
                outputs[tier] = out
                if (tier == "std") System.gc()
            }
            var indexNote: String? = null
            val indexBin = if (indexFile == null) {
                null
            } else {
                progress("正在转换索引…", 97)
                try {
                    IndexConvert.runFile(ctx, indexFile, staged, emb).outputFile
                } catch (useless: IndexConvert.Unusable) {
                    indexNote = useless.message
                    null
                } catch (e: Exception) {
                    fail(PthImportErrors.userMessage(e))
                }
            }
            progress("正在装进音色库…", 97)
            PthImportResult(
                vid = vid,
                sr = info.sr,
                version = info.version,
                generatorStd = outputs["std"],
                generatorB50 = outputs["b50"],
                indexBin = indexBin,
                outputSampleRates = outputRates,
                info = info,
                indexNote = indexNote,
            )
        }
    }

    internal fun cleanVoiceId(displayName: String): String {
        var vid = displayName.substringBeforeLast('.')
            .replace(Regex("[^\\p{L}\\p{N}-]+"), "_")
            .trim('_')
            .ifEmpty { "pth" }
        if (vid.toByteArray(Charsets.UTF_8).size > ArchivePathSafety.MAX_MODEL_ID_UTF8_BYTES) {
            val sb = StringBuilder()
            var used = 0
            for (ch in vid) {
                val n = ch.toString().toByteArray(Charsets.UTF_8).size
                if (used + n > ArchivePathSafety.MAX_MODEL_ID_UTF8_BYTES) break
                sb.append(ch)
                used += n
            }
            vid = sb.toString().trim('_', '-').ifEmpty { "pth" }
        }
        return vid
    }

    internal fun hasDiskHeadroom(ctx: Context, bytes: Long, times: Int): Boolean {
        val need = bytes * times
        return StatFs(ctx.cacheDir.path).availableBytes > need &&
            StatFs(ctx.filesDir.path).availableBytes > need
    }
}

private class ImportFailed : Exception()
