package com.rvc.app.nativeengine

import com.rvc.app.SharedDownloader
import com.rvc.app.pthimport.ModelCheck
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Base ONNX assets are only fetched after an explicit user action. */
object NativeBaseModels {
    enum class Kind(
        val targetName: String,
        val size: Long,
        val sha256: String,
        val url: String,
        val licenseLabel: String,
        val title: String,
        val required: Boolean,
    ) {
        HUBERT(
            "hubert.onnx", 123_262_434L,
            "a2e68d92b6f172c5bbffcae0c957c21e2edfd638f91bd1833ecdd6c176f65cd0",
            "https://www.modelscope.ai/models/Taocrypt/MicMask/resolve/master/base/hubert_dyn8.onnx",
            "第三方按需下载，使用前请确认授权", "HuBERT", true,
        ),
        RMVPE(
            "rmvpe.onnx", 98_579_742L,
            "ef3d4ffedb4da891b5535c055211d39918fd45839159191e7588c847bbb84129",
            "https://www.modelscope.ai/models/Taocrypt/MicMask/resolve/master/base/rmvpe_q8.onnx",
            "MIT", "RMVPE", true,
        ),
        FCPE(
            "fcpe.onnx", 14_787_314L,
            "46c0e81a0d115e068f49df8d957fb29cc19d7e101b23013ce933e190de84f7e6",
            "https://www.modelscope.ai/models/Taocrypt/MicMask/resolve/master/base/fcpe_q8.onnx",
            "MIT", "FCPE", false,
        ),
        SILERO_VAD(
            "silero_vad_16k_op15.onnx", 1_250_932L,
            "59892301a48e373121ff29ef512598b4e5ff7ebba1a461e05d490fb3c21b354b",
            "https://github.com/snakers4/silero-vad/raw/refs/heads/master/src/silero_vad/data/silero_vad_16k_op15.onnx",
            "MIT", "Silero VAD 6.3 (可选)", false,
        ),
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
        val source = SharedDownloader.validateHttpsSource(kind.title, kind.url) ?: return false
        if (!SharedDownloader.download(source, dest, kind.size, kind.sha256, onProgress)) return false
        val problem = ModelCheck.onnxProblem(dest)
        if (problem != null) {
            dest.delete()
            return false
        }
        return true
    }
}
