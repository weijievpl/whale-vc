package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 WhaleVC Contributors.
 * 本文件为 WhaleVC M3 新写（查找顺序思想源自 MicMask 的 ModelStore：
 *  显式目录优先，其次应用私有共享目录；MicMask 原文为 ModelStore.kt，本包按 WhaleVC 的 filesDir 布局改写）。
 * 资产来源与 SHA 钉死由 NativeBaseModels 的用户主动下载流程管理；查找器只解析文件，不发起网络请求。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import java.io.File

/**
 * HuBERT / RMVPE / FCPE 等基础模型文件的查找器。
 *
 * 查找顺序（对每个文件名依次尝试，命中第一个存在且非空的文件）：
 *   1. 显式目录（构造参数 explicitDir，如用户在设置页指定的模型目录）；
 *   2. filesDir/shared/（与 M2 导入链路共用的共享区；M2 的角色包在 filesDir/roles/ 下，不冲突）；
 *   3. filesDir/native-models/（M3 基础模型默认目录）。
 *
 * 文件名口径：
 *   HuBERT/ContentVec：hubert.onnx 优先，其次 contentvec.onnx（两者特征维须与角色一致，见 §1.11）；
 *   RMVPE：rmvpe.onnx；FCPE：fcpe.onnx；AstraF0：astraf0.onnx；v1 feat9 头：hubert-feat9-v1.onnx。
 */
class NativeModelStore(
    /** 显式模型目录（可空；设置页“模型目录”用）。 */
    val explicitDir: File? = null,
) {
    private fun candidates(filesDir: File): List<File> = listOfNotNull(
        explicitDir,
        File(filesDir, "shared"),
        File(filesDir, "native-models"),
    )

    private fun find(filesDir: File, vararg names: String): File? {
        for (dir in candidates(filesDir)) {
            for (name in names) {
                val f = File(dir, name)
                if (f.isFile && f.length() > 0) return f
            }
        }
        return null
    }

    companion object {
        fun nativeModelsDir(filesDir: File): File = File(filesDir, "native-models")

        /**
         * Issue #195 / 真机反馈：缺基础模型时的指引必须指向真实存在的入口——
         * 设置页「引擎与资源」分组里的「一键下载必备资源」与「手动分别导入」。
         */
        fun missingBaseModelMessage(what: String): String =
            "缺少$what，请前往「设置 → 引擎与资源」点「${com.rvc.app.EngineSettingsCopy.DOWNLOAD_ALL}」，或在同一处手动导入"
    }

    /** HuBERT / ContentVec 特征模型（标准名优先，其次兼容历史别名）。 */
    fun resolveHubert(filesDir: File): File? = find(filesDir, "hubert.onnx", "hubert_dyn8.onnx", "contentvec.onnx")

    /** RMVPE 音高模型。 */
    fun resolveRmvpe(filesDir: File): File? = find(filesDir, "rmvpe.onnx", "rmvpe_q8.onnx")

    /** FCPE 音高模型。 */
    fun resolveFcpe(filesDir: File): File? = find(filesDir, "fcpe.onnx", "fcpe_q8.onnx")

    /** AstraF0 音高模型。只认官方那一份：同名但大小或 SHA-256 不对的，当作没有。 */
    fun resolveAstraF0(filesDir: File): File? =
        candidates(filesDir).map { File(it, NativeBaseModels.Kind.ASTRAF0.targetName) }.firstOrNull { NativeBaseModels.isGenuine(it, NativeBaseModels.Kind.ASTRAF0) }

    /** T-227：流式耳朵。发布以前只有手动导入的，装之前试算过；发布以后同样只认官方那一份。 */
    fun resolveStreamEar(filesDir: File): File? = NativeBaseModels.Kind.STREAM_EAR.let { kind ->
        if (!kind.published) find(filesDir, kind.targetName)
        else candidates(filesDir).map { File(it, kind.targetName) }.firstOrNull { NativeBaseModels.isGenuine(it, kind) }
    }

    /** 防串麦用的比对模型。同样只认官方那一份。 */
    fun resolveOwnerVoice(filesDir: File): File? = NativeBaseModels.Kind.OWNER_VOICE.let { kind ->
        candidates(filesDir).map { File(it, kind.targetName) }.firstOrNull { NativeBaseModels.isGenuine(it, kind) }
    }

    /** 只对大小、不算 SHA-256，给主线程上第一眼用；真要用之前还是得 [resolve]。 */
    fun glimpse(core: F0Core, filesDir: File): File? = if (core != F0Core.ASTRA) resolve(core, filesDir) else
        candidates(filesDir).map { File(it, core.kind.targetName) }.firstOrNull { it.isFile && it.length() == core.kind.size }

    fun resolve(core: F0Core, filesDir: File): File? = when (core) {
        F0Core.RMVPE -> resolveRmvpe(filesDir)
        F0Core.FCPE -> resolveFcpe(filesDir)
        F0Core.ASTRA -> resolveAstraF0(filesDir)
    }

    /** AI 降噪的模型放在 filesDir/models/，只在用户点「一键下载」或「下载」时取回。 */
    fun resolveGtcrn(filesDir: File): File? = File(File(filesDir, "models"), GtcrnAssets.FILE_NAME).takeIf { GtcrnAssets.isVerified(it) }

    /** Optional DPDFNet weights are stored under filesDir/models/ and fetched only on user action. */
    fun resolveDpdf(filesDir: File): File? = DpdfAssets.target(filesDir).takeIf { DpdfAssets.isVerified(it) }

    /** Optional Silero VAD 16k opset-15 model. */
    fun resolveSileroVad(filesDir: File): File? = find(filesDir, "silero_vad_16k_op15.onnx", "silero_vad.onnx")

    /** v1 角色用的 feat9 头文件（只读既有文件；派生逻辑不移植，见 §0.8 与 U-M3-08）。 */
    fun resolveHubertV1Head(filesDir: File): File? = find(filesDir, "hubert-feat9-v1.onnx")
}
