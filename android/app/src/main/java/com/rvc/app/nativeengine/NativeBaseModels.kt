package com.rvc.app.nativeengine

import com.rvc.app.SharedDownloader
import com.rvc.app.pthimport.ModelCheck
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * 基础模型：只在用户主动点下载时才联网，不随 APK 分发。
 *
 * 权重都来自 MIT 或 Apache-2.0 的上游，允许再分发，条件是带上版权声明和许可全文，Apache-2.0 还要写明改过什么；
 * 这里的改动只有「导出 ONNX + int8 量化」，由 MicMask 完成。逐项来源见 THIRD_PARTY_NOTICES.md，
 * 自己托管用的文件清单见 docs/BASE_MODELS_V1.md。
 */
object NativeBaseModels {
    private const val OWN_RELEASE = "https://github.com/weijievpl/whale-vc-models/releases/download/base-v1/"
    /** 国内加速：把 GitHub 地址原样接在后面，和应用内更新用的是同两家。 */
    private val ACCELERATORS = listOf("https://gh-proxy.com/", "https://ghfast.top/")
    private const val MICMASK = "https://www.modelscope.ai/models/Taocrypt/MicMask/resolve/master/base/"

    /**
     * [assetName] 是自己发布页上的文件名，和原始地址里的同名同内容；[origin] 是最初的下载地址，只兜底。
     */
    enum class Kind(
        val targetName: String,
        val size: Long,
        val sha256: String,
        val assetName: String,
        private val origin: String,
        val licenseLabel: String,
        val title: String,
        val required: Boolean,
    ) {
        HUBERT(
            "hubert.onnx", 123_262_434L,
            "a2e68d92b6f172c5bbffcae0c957c21e2edfd638f91bd1833ecdd6c176f65cd0",
            "hubert_dyn8.onnx", MICMASK + "hubert_dyn8.onnx",
            "MIT（ContentVec；RVC 官方权重仓同样标 MIT）", "HuBERT", true,
        ),
        RMVPE(
            "rmvpe.onnx", 98_579_742L,
            "ef3d4ffedb4da891b5535c055211d39918fd45839159191e7588c847bbb84129",
            "rmvpe_q8.onnx", MICMASK + "rmvpe_q8.onnx",
            "Apache-2.0（Dream-High/RMVPE）", "RMVPE", true,
        ),
        FCPE(
            "fcpe.onnx", 14_787_314L,
            "46c0e81a0d115e068f49df8d957fb29cc19d7e101b23013ce933e190de84f7e6",
            "fcpe_q8.onnx", MICMASK + "fcpe_q8.onnx",
            "MIT（CNChTu/FCPE）", "FCPE", false,
        ),
        SILERO_VAD(
            "silero_vad_16k_op15.onnx", 1_250_932L,
            "59892301a48e373121ff29ef512598b4e5ff7ebba1a461e05d490fb3c21b354b",
            "silero_vad_16k_op15.onnx",
            "https://github.com/snakers4/silero-vad/raw/refs/heads/master/src/silero_vad/data/silero_vad_16k_op15.onnx",
            "MIT（snakers4/silero-vad）", "Silero VAD", false,
        );

        /** 自己的发布页、它的国内加速，最后才是原始地址。 */
        val mirrors: BaseModelMirrors.Plan by lazy {
            val own = OWN_RELEASE + assetName
            BaseModelMirrors.Plan(
                own = listOf(source("鲸变发布页", own)) + ACCELERATORS.mapIndexed { i, prefix -> source("鲸变发布页加速 ${i + 1}", prefix + own) },
                lastResort = source("原始地址", origin),
            )
        }

        private fun source(name: String, url: String) =
            requireNotNull(SharedDownloader.validateHttpsSource(name, url)) { "基础模型地址不合规：$url" }
    }

    fun installFromStream(
        filesDir: File,
        kind: Kind,
        input: InputStream,
        maxBytes: Long = 512L * 1024 * 1024,
    ): File {
        require(maxBytes >= 0) { "基础模型导入上限无效" }
        val dir = NativeModelStore.nativeModelsDir(filesDir)
        if (!dir.isDirectory && !dir.mkdirs()) {
            input.close()
            throw IllegalArgumentException("无法创建原生引擎基础模型目录")
        }
        val target = File(dir, kind.targetName)
        val part = File(dir, kind.targetName + ".part")
        val backup = File(dir, kind.targetName + ".backup")
        part.delete()
        try {
            input.use { source ->
                part.outputStream().buffered(64 * 1024).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        if (n == 0) continue
                        total = Math.addExact(total, n.toLong())
                        require(total <= maxBytes) { "基础模型文件超过 ${maxBytes} 字节导入上限" }
                        output.write(buffer, 0, n)
                    }
                }
            }
            // 选错文件：几个基础模型大小各不相同，正好等于另一个的，就不装进这个位置（否则要到开始变声才报错）。
            val other = Kind.entries.firstOrNull { it != kind && it.size == part.length() }
            require(other == null) { "选的是 ${other?.targetName}，请在它自己那一行导入" }
            val problem = ModelCheck.onnxProblem(part)
            require(problem == null) { "ONNX 模型校验失败：$problem" }
            if (kind == Kind.SILERO_VAD) require(sha256(part).equals(kind.sha256, ignoreCase = true)) { "Silero VAD SHA-256 校验失败" }
            try {
                Files.move(part.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: IOException) {
                replaceWithRollback(part, target, backup)
            } catch (_: UnsupportedOperationException) {
                replaceWithRollback(part, target, backup)
            }
            return target
        } catch (t: Throwable) {
            part.delete()
            if (backup.exists() && !target.exists()) backup.renameTo(target)
            throw t
        } finally {
            backup.delete()
        }
    }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input -> val b=ByteArray(64*1024); while(true){val n=input.read(b);if(n<0)break;digest.update(b,0,n)} }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun replaceWithRollback(part: File, target: File, backup: File) {
        backup.delete()
        val hadTarget = target.exists()
        if (hadTarget && !target.renameTo(backup)) throw IllegalStateException("无法安全替换已有基础模型")
        if (!part.renameTo(target)) {
            if (hadTarget && !backup.renameTo(target)) throw IllegalStateException("模型替换失败且无法恢复原文件")
            throw IllegalStateException("无法将导入模型安装到目标目录")
        }
        backup.delete()
    }

    fun download(filesDir: File, kind: Kind, onProgress: (Long, Long?) -> Unit): Boolean {
        val dir = NativeModelStore.nativeModelsDir(filesDir)
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val dest = File(dir, kind.targetName)
        val plan = kind.mirrors
        val order = BaseModelMirrors.order(plan, SharedDownloader.probeAndPick(plan.own), resumable(kind, dest))
        BaseModelMirrors.run(plan, order, { System.nanoTime() / 1_000_000 }, onProgress) { source, progress ->
            SharedDownloader.download(source, dest, kind.size, kind.sha256, progress)
        } ?: return false
        val problem = ModelCheck.onnxProblem(dest)
        if (problem != null) {
            dest.delete()
            return false
        }
        return true
    }

    /** 上次断在哪个地址上：下载器把地址、大小和 SHA-256 记在 `.part-source` 里，对得上才接着下。 */
    internal fun resumable(kind: Kind, dest: File): SharedDownloader.Source? {
        val saved = SharedDownloader.readResumeMetaBounded(File(dest.parentFile, dest.name + ".part-source")) ?: return null
        return kind.mirrors.all.firstOrNull { SharedDownloader.resumeBindingKey(it.url, kind.size, kind.sha256) == saved }
    }
}
