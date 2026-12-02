package com.rvc.app

import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 共享件(shared.zip)下载器。
 *
 * 策略:并行探测抱脸/魔塔两个源的连通性与延迟,选可达且延迟低的下载;
 * 都不可达/未配置时返回 null,由 UI 引导 SAF 手动导入。
 *
 * 注意:具体下载哪个包不再写死——由 Catalog 按本机 SoC 匹配出 shared 条目,
 * 把该条目的 mirrors 传给 probeAndPick 选源(见 MainActivity.downloadSharedFromCatalog)。
 */
object SharedDownloader {
    private const val TAG = "SharedDownloader"
    private const val CONNECT_TIMEOUT_MS = 5000
    private const val READ_TIMEOUT_MS = 30000

    // 已废弃:多 SoC 后按 catalog 匹配,不再内置任何直链。
    private val SHARED_URLS = emptyList<Triple<String, String, Boolean>>()

    data class Source(val name: String, val url: String)

    fun availableSources(): List<Source> =
        SHARED_URLS.filter { it.third && !it.second.contains("<") }
            .map { Source(it.first, it.second) }

    /** 探测默认两个源,返回可达且延迟最低的;都不可达返回 null。 */
    fun probeAndPick(): Source? = probeAndPick(availableSources())

    /**
     * 真正并行探测任意源列表，返回最快可达源；都不可达返回 null。
     *
     * 旧实现是串行 for 循环：若列表首项（如 HuggingFace）在国内超时 5s，
     * 会白等 5s 才测 ModelScope。改为并发探测 + 首达短窗口竞速（180ms 内取最低延迟），
     * 国内网络下拉取模型广场目录可从 ~5s 降到 ~250ms。
     */
    fun probeAndPick(sources: List<Source>): Source? {
        if (sources.isEmpty()) return null
        if (sources.size == 1) {
            val s = sources.first()
            return if (probeOne(s) != null) s else null
        }
        val lock = Any()
        var best: Source? = null
        var bestMs = Long.MAX_VALUE
        val firstHit = java.util.concurrent.CountDownLatch(1)
        val allDone = java.util.concurrent.CountDownLatch(sources.size)

        for (s in sources) {
            Thread({
                try {
                    val ms = probeOne(s)
                    if (ms != null) {
                        synchronized(lock) {
                            if (ms < bestMs) {
                                bestMs = ms
                                best = s
                            }
                        }
                        firstHit.countDown()
                    }
                } finally {
                    allDone.countDown()
                }
            }, "whalevc-probe-${s.name}").apply { isDaemon = true }.start()
        }

        // 等首个可达源（最长 CONNECT_TIMEOUT_MS + 300ms）；拿到首达后再给兄弟镜像 180ms 竞速
        if (firstHit.await(CONNECT_TIMEOUT_MS + 300L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            allDone.await(180L, java.util.concurrent.TimeUnit.MILLISECONDS)
        } else {
            allDone.await(200L, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        return synchronized(lock) { best }
    }

    private fun probeOne(s: Source): Long? {
        var conn: HttpURLConnection? = null
        return try {
            val t0 = System.nanoTime()
            conn = URL(s.url).openConnection() as HttpURLConnection
            conn.requestMethod = "HEAD"
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = CONNECT_TIMEOUT_MS
            conn.instanceFollowRedirects = true
            val code = conn.responseCode
            val ms = (System.nanoTime() - t0) / 1_000_000
            Log.i(TAG, "probe ${s.name} code=$code ms=$ms")
            if (code in 200..399) ms else null
        } catch (e: Exception) {
            Log.w(TAG, "probe ${s.name} failed: $e")
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * 断点续传下载到 dest(临时文件 dest.part)。成功后 rename 为 dest。
     * onProgress 回调(已下载字节,总字节;总字节未知时 null)。
     */
    fun download(source: Source, dest: File, onProgress: (Long, Long?) -> Unit): Boolean {
        val part = File(dest.parentFile, dest.name + ".part")
        val resume = part.length()
        var downloaded = resume
        var conn: HttpURLConnection? = null
        try {
            conn = URL(source.url).openConnection() as HttpURLConnection
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            if (resume > 0) conn.setRequestProperty("Range", "bytes=$resume-")
            val code = conn.responseCode
            if (code == 200) {
                // 服务器不支持断点:重头下
                part.delete()
                downloaded = 0
            } else if (code != 206) {
                Log.e(TAG, "download failed code=$code")
                return false
            }
            val total = conn.contentLength.takeIf { it > 0 }?.plus(if (code == 206) downloaded else 0L)
            val fos = FileOutputStream(part, downloaded > 0 && code == 206)
            conn.inputStream.use { ins ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    fos.write(buf, 0, n)
                    downloaded += n
                    onProgress(downloaded, total)
                }
            }
            fos.close()
            dest.delete()
            if (part.exists() && !part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "download failed: $e")
            return false
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }
}
