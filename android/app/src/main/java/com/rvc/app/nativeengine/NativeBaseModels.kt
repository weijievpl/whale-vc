package com.rvc.app.nativeengine

import com.rvc.app.SharedDownloader
import com.rvc.app.ownvoice.CamPlusOrt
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
 * 权重的许可都允许再分发，条件是带上版权声明和许可全文，改过的要写明改了什么；流式耳朵是拿 CC BY-SA 4.0 的语料练的，
 * 署名以外还要按同样的许可共享。逐项来源和改动见 THIRD_PARTY_NOTICES.md，自己托管用的文件清单见 docs/BASE_MODELS_V1.md。
 */
object NativeBaseModels {
    private const val OWN_RELEASES = "https://github.com/weijievpl/whale-vc-models/releases/download/"
    /** 国内加速：把 GitHub 地址原样接在后面，和应用内更新用的是同两家。 */
    private val ACCELERATORS = listOf("https://gh-proxy.com/", "https://ghfast.top/")
    private const val MICMASK = "https://www.modelscope.ai/models/Taocrypt/MicMask/resolve/master/base/"

    /**
     * [assetName] 是自己发布页（标签 [release]）上的文件名，和原始地址里的同名同内容；
     * [origin] 是最初的下载地址，只兜底，本来就是我们自己发布的没有这一项。
     * 下载来的永远要大小、SHA-256 都对。[exact]：手动导入也一样，只认这一份。[tried]：装上之前还要在这部手机上真的算一遍，过了才替换旧的。
     * [ownWelcome]：官方的只有这一份，但手动导入可以换成自己练的，不比 SHA-256，只看试算过不过。
     */
    enum class Kind(
        val targetName: String,
        val size: Long,
        val sha256: String,
        val assetName: String,
        private val origin: String?,
        val licenseLabel: String,
        val title: String,
        private val release: String = "base-v1",
        val exact: Boolean = false,
        val tried: Boolean = false,
        val ownWelcome: Boolean = false,
    ) {
        HUBERT(
            "hubert.onnx", 123_262_434L,
            "a2e68d92b6f172c5bbffcae0c957c21e2edfd638f91bd1833ecdd6c176f65cd0",
            "hubert_dyn8.onnx", MICMASK + "hubert_dyn8.onnx",
            "MIT（ContentVec；RVC 官方权重仓同样标 MIT）", "HuBERT",
        ),
        RMVPE(
            "rmvpe.onnx", 98_579_742L,
            "ef3d4ffedb4da891b5535c055211d39918fd45839159191e7588c847bbb84129",
            "rmvpe_q8.onnx", MICMASK + "rmvpe_q8.onnx",
            "Apache-2.0（Dream-High/RMVPE）", "RMVPE",
        ),
        FCPE(
            "fcpe.onnx", 14_787_314L,
            "46c0e81a0d115e068f49df8d957fb29cc19d7e101b23013ce933e190de84f7e6",
            "fcpe_q8.onnx", MICMASK + "fcpe_q8.onnx",
            "MIT（CNChTu/FCPE）", "FCPE",
        ),
        SILERO_VAD(
            "silero_vad_16k_op15.onnx", 1_250_932L,
            "59892301a48e373121ff29ef512598b4e5ff7ebba1a461e05d490fb3c21b354b",
            "silero_vad_16k_op15.onnx",
            "https://github.com/snakers4/silero-vad/raw/refs/heads/master/src/silero_vad/data/silero_vad_16k_op15.onnx",
            "MIT（snakers4/silero-vad）", "Silero VAD", exact = true,
        ),
        ASTRAF0(
            "astraf0.onnx", 4_388_234L,
            "914c3765b8bea770a9b4ea6ea5536b9f30f6e01a4d10ce45334211263b7566db",
            "astraf0.onnx", null,
            "MIT（KdaiP/AstraF0）", "AstraF0", release = "base-v2", exact = true, tried = true,
        ),
        OWNER_VOICE(
            "speaker_gate_campplus.onnx", 12_286_064L,
            "e2a2ec3670972e25a589dc1852c078b770414b9d7bd982dab21bab3ab7cac65d",
            "speaker_gate_campplus_weightonly_int8.onnx", null,
            "Apache-2.0（3D-Speaker CAM++）", "CAM++", release = "base-v2", exact = true, tried = true,
        ),
        /** T-228：鲸变自己练的。接口是公开的，照着练一份自己的也能导入，要求见 docs/BASE_MODELS_V1.md。 */
        STREAM_EAR(
            "contentvec_stream_15f.onnx", 122_281_711L,
            "29f3aa2663f33e3aff49721eee998cf440ed872fd532200da040d6a4e88a8d06",
            "contentvec_stream_15f.onnx", null,
            "CC BY-SA 4.0（鲸变 Stage B v6；上游 ContentVec 为 MIT）", "流式新耳朵", release = "base-v2", exact = true, tried = true, ownWelcome = true,
        );

        /** 自己的发布页、它的国内加速，最后才是原始地址。 */
        val mirrors: BaseModelMirrors.Plan by lazy {
            val own = "$OWN_RELEASES$release/$assetName"
            BaseModelMirrors.Plan(
                own = listOf(source("鲸变发布页", own)) + ACCELERATORS.mapIndexed { i, prefix -> source("鲸变发布页加速 ${i + 1}", prefix + own) },
                lastResort = origin?.let { source("原始地址", it) },
            )
        }

        private fun source(name: String, url: String) =
            requireNotNull(SharedDownloader.validateHttpsSource(name, url)) { "基础模型地址不合规：$url" }
    }

    /** 从手机里选的文件装进来。[trial] 是装前试算，返回 null 表示能用。 */
    fun installFromStream(
        filesDir: File,
        kind: Kind,
        input: InputStream,
        maxBytes: Long = 512L * 1024 * 1024,
        trial: (File) -> String? = { trialProblem(kind, it) },
    ): File = synchronized(kind) {
        require(maxBytes >= 0) { "基础模型导入上限无效" }
        val dir = NativeModelStore.nativeModelsDir(filesDir)
        if (!dir.isDirectory && !dir.mkdirs()) {
            input.close()
            throw IllegalArgumentException("无法创建原生引擎基础模型目录")
        }
        val target = File(dir, kind.targetName)
        val part = File(dir, kind.targetName + ".part")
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
            // 自己练的那份和官方的结构一样时，连字节数都会一样，所以大小也不能拿来当依据。
            val wrong = if (kind.exact && !kind.ownWelcome) contentProblem(part, kind.title, kind.size, kind.sha256) else modelProblem(part)
            wrong?.let { throw IllegalArgumentException(it) }
            trial(part)?.let { throw IllegalArgumentException("${kind.title} 在这部手机上算不了：$it") }
            publish(part, target)
            target
        } finally {
            part.delete()
        }
    }

    private fun modelProblem(file: File): String? = ModelCheck.onnxProblem(file)?.let { "ONNX 模型校验失败：$it" }

    /** 是不是大小 [size]、SHA-256 为 [digest] 的那一份。null = 是。 */
    private fun contentProblem(file: File, title: String, size: Long, digest: String): String? = when {
        file.length() != size -> "$title 大小不对，应为 $size 字节"
        !sha256(file).equals(digest, ignoreCase = true) -> "$title SHA-256 校验失败"
        else -> modelProblem(file)
    }

    /** 只有要求试算的才真的建会话，别的不花这个时间。 */
    private fun trialProblem(kind: Kind, file: File): String? =
        if (!kind.tried) null
        else runCatching {
            when (kind) {
                Kind.OWNER_VOICE -> CamPlusOrt.fileProblem(file)
                Kind.STREAM_EAR -> StreamListener.fileProblem(file)
                else -> AstraOrt.fileProblem(file)
            }
        }.getOrElse { it.message ?: "打不开" }

    /** 过了检查的 [ready] 顶替 [target]；顶替不成，旧的那份原样留着。 */
    private fun publish(ready: File, target: File) {
        val backup = File(target.parentFile, target.name + ".backup")
        try {
            Files.move(ready.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: IOException) {
            replaceWithRollback(ready, target, backup)
        } catch (_: UnsupportedOperationException) {
            replaceWithRollback(ready, target, backup)
        } finally {
            if (backup.exists() && !target.exists()) backup.renameTo(target)
            backup.delete()
        }
    }

    /** 算过的先记着，文件动过才重算，见 [DigestMemo]。 */
    private val digests = DigestMemo(hash = ::sha256)

    /** 手机里这份的 SHA-256。读不出来就抛。 */
    internal fun digestOf(file: File): String = digests.digest(file)

    /** 手机里的这份是不是 [kind] 的官方原件。 */
    internal fun isGenuine(file: File, kind: Kind): Boolean = file.isFile && file.length() == kind.size &&
        runCatching { digestOf(file).equals(kind.sha256, ignoreCase = true) }.getOrDefault(false)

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

    /** [UNUSABLE]：文件是对的，但在这部手机上算不了，没有装上。 */
    enum class Fetched { READY, FAILED, UNUSABLE }

    /**
     * 下载 [kind]。下载器自己写 `.part`、核对大小和 SHA-256。要试算的先落在候选文件上，过了才顶替正式的那份，
     * 所以坏包、断网、算不了都碰不到手机里原来能用的。[pick] 选最快的地址，[get] 去取；算不了的原因交给 [stuck]。
     */
    internal fun fetch(
        filesDir: File, kind: Kind, onProgress: (Long, Long?) -> Unit,
        pick: (List<SharedDownloader.Source>) -> SharedDownloader.Source? = SharedDownloader::probeAndPick,
        get: (SharedDownloader.Source, File, (Long, Long?) -> Unit) -> Boolean = { source, into, progress ->
            SharedDownloader.download(source, into, kind.size, kind.sha256, progress)
        },
        trial: (File) -> String? = { trialProblem(kind, it) },
        stuck: (String) -> Unit = {},
    ): Fetched {
        val dir = NativeModelStore.nativeModelsDir(filesDir)
        if (!dir.isDirectory && !dir.mkdirs()) return Fetched.FAILED
        val target = File(dir, kind.targetName)
        val dest = if (kind.tried) File(dir, kind.targetName + ".candidate") else target
        val plan = kind.mirrors
        val order = BaseModelMirrors.order(plan, pick(plan.own), resumable(kind, dest))
        BaseModelMirrors.run(plan, order, { System.nanoTime() / 1_000_000 }, onProgress) { source, progress -> get(source, dest, progress) } ?: return Fetched.FAILED
        if (kind.tried) return synchronized(kind) { settle(dest, target, kind.title, kind.size, kind.sha256, trial, stuck) }
        if (ModelCheck.onnxProblem(dest) == null) return Fetched.READY
        dest.delete()
        return Fetched.FAILED
    }

    /**
     * 下载好的候选 [dest] 怎么才算装上：先把落在盘上的这一份再核对一遍（下载器说成了不算），再在这部手机上试算 [trial]，
     * 都过了才一步顶替 [target]。哪一步不过，[target] 都原样留着；候选无论如何不留下。试算没过的原因交给 [stuck]。
     */
    internal fun settle(
        dest: File, target: File, title: String, size: Long, digest: String, trial: (File) -> String?, stuck: (String) -> Unit = {},
    ): Fetched = try {
        val wrong = contentProblem(dest, title, size, digest)
        val unable = if (wrong == null) trial(dest) else null
        (wrong ?: unable)?.let { android.util.Log.w("WhaleBaseModel", "$title 没有装上：$it") }
        when {
            wrong != null -> Fetched.FAILED
            unable != null -> Fetched.UNUSABLE.also { stuck(unable) }
            else -> {
                publish(dest, target)
                Fetched.READY
            }
        }
    } catch (e: Exception) {
        android.util.Log.w("WhaleBaseModel", "$title 没有装上", e)
        Fetched.FAILED
    } finally {
        dest.delete()
    }

    /** 上次断在哪个地址上：下载器把地址、大小和 SHA-256 记在 `.part-source` 里，对得上才接着下。 */
    internal fun resumable(kind: Kind, dest: File): SharedDownloader.Source? {
        val saved = SharedDownloader.readResumeMetaBounded(File(dest.parentFile, dest.name + ".part-source")) ?: return null
        return kind.mirrors.all.firstOrNull { SharedDownloader.resumeBindingKey(it.url, kind.size, kind.sha256) == saved }
    }
}
