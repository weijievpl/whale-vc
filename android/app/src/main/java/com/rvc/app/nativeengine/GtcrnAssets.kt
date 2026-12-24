package com.rvc.app.nativeengine

import com.rvc.app.SharedDownloader
import com.rvc.app.pthimport.ModelCheck
import java.io.File

/** AI 降噪的模型。不随 APK 打包，跟着「一键下载全部必备资源」或机架卡片上的「下载」取回，不会自己偷偷联网。 */
object GtcrnAssets {
    const val FILE_NAME = "gtcrn_simple.onnx"
    const val SIZE = 535638L
    const val SHA256 = "e77603ac0c23dac3227dd2d7135b3a585cbee2679048aecfa886657d3ae1b534"
    const val URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/gtcrn_simple.onnx"
    /** 魔搭上的同一个文件（公布的 SHA-256 与 [SHA256] 一致），连不上 GitHub 时用它。 */
    const val MIRROR_URL = "https://modelscope.cn/models/zyaztec/sherpa-onnx-gtcrn-simple/resolve/master/gtcrn_simple.onnx"

    fun target(filesDir: File): File = File(File(filesDir, "models"), FILE_NAME)

    fun isVerified(file: File): Boolean = file.isFile && file.length() == SIZE &&
        runCatching { sha256(file) == SHA256 && ModelCheck.onnxProblem(file) == null }.getOrDefault(false)

    fun download(filesDir: File, onProgress: (Long, Long?) -> Unit = { _, _ -> }): File? {
        val dest = target(filesDir)
        if (isVerified(dest)) return dest
        val dir = dest.parentFile ?: return null
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val sources = listOf("GitHub" to URL, "魔搭" to MIRROR_URL).mapNotNull { (name, url) -> SharedDownloader.validateHttpsSource(name, url) }
        for (source in inOrder(sources, SharedDownloader.probeAndPick(sources))) {
            if (SharedDownloader.download(source, dest, SIZE, SHA256, onProgress)) return dest.takeIf(::isVerified)
        }
        return null
    }

    /** 先试测速最快的，下不动再换另一个。大小和 SHA-256 都钉死，换源换不了内容；测速全都不通时也照顺序试一遍。 */
    internal fun inOrder(sources: List<SharedDownloader.Source>, fastest: SharedDownloader.Source?): List<SharedDownloader.Source> =
        listOfNotNull(sources.firstOrNull { it.url == fastest?.url }) + sources.filter { it.url != fastest?.url }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(64 * 1024).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val n=input.read(buffer); if(n<0) break; digest.update(buffer,0,n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
