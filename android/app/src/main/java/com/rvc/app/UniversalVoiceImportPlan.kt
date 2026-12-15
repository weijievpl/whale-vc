package com.rvc.app

import com.rvc.app.pthimport.PthConvert
import com.rvc.app.pthimport.PthImport
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * 全芯片通用 .pth 音色直导适配的下载与校验计划（第 9 炮任务二）。
 *
 * 流水线（每一步的既有 API 出处见分报告对照表）：
 *  1. 探活选源：UniversalVoiceCatalog.rankedSources → SharedDownloader.probeAndPick；
 *  2. 下载校验：SharedDownloader.download（多源探活 + Range 下载 + SHA-256 校验，
 *     落盘前后各一次整份校验），先 .pth、后可选 .index；
 *  3. 落盘复验：本文件的 verifyDownloaded（size + SHA-256 本地重算，与下载器互相独立）；
 *  4. 模型准入：PthImport.openPth + PthImport.info + PthConvert.checkAdmissible
 *    （f0=1、v1/v2、32k/40k/48k 三项）；
 *  5. 量化入库：调用方持本计划的 QuantizeHandoff，走既有 M2 链
 *     PthConvert.runFiles → RoleManager.registerImportedRole → PthInstall.publish；
 *  6. 基频写入：RoleReferenceProfiler.writeCatalogReference(roleDir, refF0Hz)。
 *
 * 衔接方式（U-03/U-04 已关闭）：下载产物 File 经 PthConvert.runFiles 直调，
 * 不经 content Uri；声明了 .index 的角色其 indexFile 在同一 staged 暂存目录内
 * 转换并直通 PthImportResult.indexBin，index 转换失败 = 整单失败，绝不静默丢
 * index。localImportRequest 做落盘复核：角色本身无 index 时正常放行，声明了
 * index 但落盘文件缺失/不可读时直接拒绝（返回 null）。
 *
 * 除 downloadAll 的默认下载器与第 4/6 步外，其余函数均为纯 JVM 可跑
 * （build / sha256Hex / verifyDownloaded / quantizeHandoff / localImportRequest 不碰 Android API；
 *  build 内部的 RoleManager.rolesDir 只做 File 目录操作）。
 *
 * 基线：WhaleVC main a82a372（2026-12-11 核对，U-03/U-04 关闭改动）。
 */
object UniversalVoiceImportPlan {

    /** 下载函数签名：与 SharedDownloader.download 的调用形态对齐（不含 parts/concurrency 默认参数）。 */
    fun interface DownloadFn {
        fun download(
            source: SharedDownloader.Source,
            dest: File,
            expectedSize: Long,
            expectedSha256: String,
            onProgress: (Long, Long?) -> Unit,
        ): Boolean
    }

    /** 计划步骤种类（按执行顺序）。 */
    enum class ImportStepKind {
        PROBE_SOURCES,
        DOWNLOAD_PTH,
        DOWNLOAD_INDEX,
        VERIFY_FILES,
        INSPECT_PTH,
        QUANTIZE_AND_REGISTER,
        WRITE_REFERENCE,
    }

    /** 计划中的一步：种类 + 给 UI/日志看的说明。 */
    data class ImportStep(val kind: ImportStepKind, val detail: String)

    /** 一份可执行的直导计划：条目、落盘位置与有序步骤。 */
    data class Plan(
        val entry: UniversalVoiceCatalog.UniversalVoiceEntry,
        val roleId: String,
        val roleDir: File,
        val stagingDir: File,
        val pthDest: File,
        val indexDest: File?,
        val steps: List<ImportStep>,
        val totalBytes: Long,
    )

    /** 交给 M2 量化链的 handoff 数据（调用方据此调 PthConvert.runFiles / registerImportedRole）。 */
    data class QuantizeHandoff(
        val pthFile: File,
        val indexFile: File?,
        val displayName: String,
        val suggestedVid: String,
        val sampleRate: Int,
        val version: String,
    )

    /**
     * 为一条已解析音色建计划。
     * 不合格条目直接抛 IllegalArgumentException（原因来自 UniversalVoiceCatalog.checkEntry）。
     * stagingDir 为 filesDir 下的隐藏目录（.universal-voice-<roleId>），RoleManager
     * 扫描角色时跳过点号开头目录；下载与直导完成后由调用方删除该目录。
     */
    fun build(
        entry: UniversalVoiceCatalog.UniversalVoiceEntry,
        filesDir: File,
    ): Plan {
        val problems = UniversalVoiceCatalog.checkEntry(entry)
        require(problems.isEmpty()) { "音色条目不合格，无法建计划：${problems.joinToString("; ")}" }
        val roleId = ArchivePathSafety.validateModelId(entry.id)
        val roleDir = File(RoleManager.rolesDir(filesDir), roleId)
        val stagingDir = File(filesDir, ".universal-voice-$roleId")
        val pthDest = File(stagingDir, "$roleId.pth")
        val indexDest = entry.index?.let { File(stagingDir, "$roleId.index") }
        val steps = buildList {
            add(ImportStep(ImportStepKind.PROBE_SOURCES, "并行探活全部候选源，选最快可达源"))
            add(ImportStep(ImportStepKind.DOWNLOAD_PTH, "下载 .pth（${entry.pth.size} 字节，SHA-256 校验）"))
            if (indexDest != null) {
                add(ImportStep(ImportStepKind.DOWNLOAD_INDEX, "下载 .index（${entry.index?.size ?: 0} 字节，SHA-256 校验）"))
            }
            add(ImportStep(ImportStepKind.VERIFY_FILES, "本地重算 size + SHA-256，复验已下载文件"))
            add(ImportStep(ImportStepKind.INSPECT_PTH, "打开 .pth 核对 f0/version/sr 准入"))
            add(ImportStep(ImportStepKind.QUANTIZE_AND_REGISTER, "M2 量化直导并注册角色（PthConvert.runFiles，index 直通 indexBin）"))
            if (entry.refF0Hz != null) {
                add(ImportStep(ImportStepKind.WRITE_REFERENCE, "写入角色舒适基频 ${entry.refF0Hz} Hz"))
            }
        }
        return Plan(
            entry = entry,
            roleId = roleId,
            roleDir = roleDir,
            stagingDir = stagingDir,
            pthDest = pthDest,
            indexDest = indexDest,
            steps = steps,
            totalBytes = entry.pth.size + (entry.index?.size ?: 0L),
        )
    }

    /** 默认下载器：探活选源后走 SharedDownloader.download（多源探活 + Range + SHA-256）。 */
    fun defaultDownload(
        plan: Plan,
        sourceOverride: SharedDownloader.Source?,
        dest: File,
        expectedSize: Long,
        expectedSha256: String,
        onProgress: (Long, Long?) -> Unit,
    ): Boolean {
        val source = sourceOverride
            ?: UniversalVoiceCatalog.probeBestSource(plan.entry)
            ?: return false
        return SharedDownloader.download(source, dest, expectedSize, expectedSha256, onProgress)
    }

    /**
     * 执行计划的下载部分（探活 + .pth + 可选 .index），返回是否全部下载成功。
     * 下载函数可注入，单测用假下载器，不碰网络；默认走 defaultDownload。
     */
    fun downloadAll(
        plan: Plan,
        onProgress: (Long, Long?) -> Unit = { _, _ -> },
        downloadFn: DownloadFn = DownloadFn { source, dest, size, sha, progress ->
            defaultDownload(plan, source, dest, size, sha, progress)
        },
    ): Boolean {
        plan.stagingDir.mkdirs()
        val source = UniversalVoiceCatalog.probeBestSource(plan.entry) ?: return false
        val pthOk = downloadFn.download(source, plan.pthDest, plan.entry.pth.size, plan.entry.pth.sha256, onProgress)
        if (!pthOk) return false
        val index = plan.entry.index
        if (index != null && plan.indexDest != null) {
            val indexOk = downloadFn.download(source, plan.indexDest, index.size, index.sha256, onProgress)
            if (!indexOk) return false
        }
        return true
    }

    /** 计算文件的 SHA-256 小写十六进制（MessageDigest，纯 JVM）。 */
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 本地复验已下载文件：存在、长度等于声明 size、SHA-256 等于声明值。
     * 与 SharedDownloader.download 内置的校验互相独立（下载器已验过一次，这里是第二道）。
     */
    fun verifyDownloaded(file: File, expectedSha256: String, expectedSize: Long): Boolean {
        if (!file.isFile) return false
        if (file.length() != expectedSize) return false
        return sha256Hex(file).equals(expectedSha256.lowercase(), ignoreCase = true)
    }

    /** 复验计划的全部已下载文件（.pth 必验，.index 有则验）。 */
    fun verifyPlanFiles(plan: Plan): Boolean {
        if (!verifyDownloaded(plan.pthDest, plan.entry.pth.sha256, plan.entry.pth.size)) return false
        val index = plan.entry.index
        if (index != null && plan.indexDest != null) {
            if (!verifyDownloaded(plan.indexDest, index.sha256, index.size)) return false
        }
        return true
    }

    /**
     * 打开已下载 .pth 并做 M2 准入检查，返回不合格原因；null 表示准入通过。
     * 需要一份真实 .pth 文件（打不开/非 RVC 模型时返回具体原因）。
     * 未在纯 JVM 单测里执行（无真实 .pth 夹具，见分报告未验证边界）。
     */
    fun inspectAndCheck(pthFile: File): String? {
        return try {
            PthImport.openPth(pthFile).use { pth ->
                PthConvert.checkAdmissible(PthImport.info(pth))
            }
        } catch (e: Exception) {
            e.message ?: "打开 .pth 失败：${e.javaClass.simpleName}"
        }
    }

    /**
     * 产出交给 M2 量化链的 handoff 数据（不直接调 PthConvert.runFiles）。
     * 声明了 .index 时 indexFile 原样透传，绝不因落盘缺失静默置 null；
     * 缺失/不可读由 localImportRequest 拒绝、runFiles 前置校验整单失败。
     */
    fun quantizeHandoff(plan: Plan): QuantizeHandoff = QuantizeHandoff(
        pthFile = plan.pthDest,
        indexFile = plan.indexDest,
        displayName = plan.entry.name,
        suggestedVid = plan.roleId,
        sampleRate = plan.entry.sampleRate,
        version = plan.entry.version,
    )

    /** PthConvert.runFiles 的入参包（纯 JVM，不引入 Context）。 */
    data class LocalImportRequest(
        val pthFile: File,
        val indexFile: File?,
        val displayName: String,
    )

    /**
     * 落盘复核后产出 runFiles 入参包，调用方一行直调：
     * PthConvert.runFiles(ctx, req.pthFile, req.indexFile, req.displayName, progress, onFail)。
     * 语义与广场整单失败一致：角色本身无 index（indexDest == null 且条目未声明
     * index）正常放行、indexFile = null；声明了 index 但落盘文件缺失/不可读/
     * 为空/为符号链接则直接拒绝（返回 null），绝不静默丢 index。
     * .pth 落盘缺失/不可读/为空/为符号链接同样返回 null。
     */
    fun localImportRequest(plan: Plan): LocalImportRequest? {
        if (!isReadableRegularFile(plan.pthDest)) return null
        val indexDest = plan.indexDest
        if (indexDest == null) {
            if (plan.entry.index != null) return null
            return LocalImportRequest(pthFile = plan.pthDest, indexFile = null, displayName = plan.entry.name)
        }
        if (!isReadableRegularFile(indexDest)) return null
        return LocalImportRequest(pthFile = plan.pthDest, indexFile = indexDest, displayName = plan.entry.name)
    }

    private fun isReadableRegularFile(file: File): Boolean =
        !Files.isSymbolicLink(file.toPath()) && file.isFile && file.canRead() && file.length() > 0

    /**
     * 把广场 refF0Hz 写入已落地的角色目录（role_meta.json）。
     * refF0Hz 为 null 时不做任何事；目录不存在时由 writeCatalogReference 抛错，调用方处理。
     */
    fun applyCatalogReference(plan: Plan, roleDir: File) {
        val refF0Hz = plan.entry.refF0Hz ?: return
        RoleReferenceProfiler.writeCatalogReference(roleDir, refF0Hz)
    }
}
