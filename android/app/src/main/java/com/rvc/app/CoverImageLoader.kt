package com.rvc.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 内置模型封面：HTTPS 下载 + 内存 / 磁盘双级缓存（纯标准库，零图片加载依赖）。
 *
 * - 只接受 [CoverImagePolicy.validateUrl] 通过的公网 HTTPS；重定向手动跟随且逐跳复核，最多 3 跳。
 * - 下载体积上限 2 MiB（Content-Length 预检 + 读取时硬截断），文件头魔数必须是 PNG / JPEG / WebP。
 * - 磁盘缓存文件名是 URL 的 SHA-256（只含十六进制，杜绝路径穿越），超 24 MiB 按 LRU 淘汰。
 * - 解码前先读图头：源图边长 > 8192 拒绝，按 2 的幂降采样且最长边 ≤ 1024，防 OOM。
 * - 内存缓存按字节计（最多 1/16 堆、上限 24 MiB）。
 * 全部 IO 在 [Dispatchers.IO]；任何失败都返回 null，由调用方回退到渐变占位，不打扰用户。
 */
object CoverImageLoader {
    private const val DIR = "model-covers"

    private val memory = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 16).coerceAtMost(24L * 1024 * 1024).toInt().coerceAtLeast(4 * 1024 * 1024),
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** 同一 URL 的并发下载串行化，避免列表滚动时重复下载同一张封面。 */
    private val locks = ConcurrentHashMap<String, Any>()

    private fun cacheDir(context: Context): File = File(context.cacheDir, DIR)

    /** 主线程可调：只查内存缓存。 */
    fun peek(url: String?, targetPx: Int): Bitmap? {
        val safe = CoverImagePolicy.validateUrl(url) ?: return null
        return memory.get(memoryKey(safe, targetPx))
    }

    /** 退到后台时放掉内存里的一份；磁盘缓存还在，再看时不用重新下载。 */
    fun clearMemory() = memory.evictAll()

    /** 取封面位图：内存 → 磁盘 → 网络。失败返回 null。 */
    suspend fun load(context: Context, url: String?, targetPx: Int): Bitmap? = withContext(Dispatchers.IO) {
        val safe = CoverImagePolicy.validateUrl(url) ?: return@withContext null
        val key = memoryKey(safe, targetPx)
        memory.get(key)?.let { return@withContext it }
        val file = fetchToDisk(context.applicationContext, safe) ?: return@withContext null
        val bitmap = decode(file, targetPx) ?: return@withContext null
        memory.put(key, bitmap)
        bitmap
    }

    /**
     * 安装联动：把封面保存为本地角色目录里的 `cover.<ext>`（沿用 [RoleAvatar] 识别规则）。
     * 角色目录里已有任何头像 / 封面（用户自己放的）就不覆盖。失败只返回 false，绝不抛出、不阻断安装。
     */
    fun saveCoverInto(context: Context, url: String?, roleDir: File): Boolean = runCatching {
        val safe = CoverImagePolicy.validateUrl(url) ?: return false
        if (!roleDir.isDirectory || RoleAvatar.find(roleDir) != null) return false
        val cached = fetchToDisk(context.applicationContext, safe) ?: return false
        val ext = sniff(cached) ?: return false
        val target = File(roleDir, "cover.$ext")
        val tmp = File(roleDir, ".cover.$ext.tmp")
        cached.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
        if (!tmp.renameTo(target)) { tmp.delete(); return false }
        true
    }.getOrDefault(false)

    /** 磁盘命中直接返回（并刷新 LRU 时间）；否则下载、校验、落盘后返回。 */
    private fun fetchToDisk(context: Context, safeUrl: String): File? {
        val dir = cacheDir(context)
        val name = CoverImagePolicy.cacheFileName(safeUrl)
        val file = File(dir, name)
        val lock = locks.getOrPut(name) { Any() }
        synchronized(lock) {
            if (file.isFile && file.length() > 0) {
                file.setLastModified(System.currentTimeMillis())
                return file
            }
            if (!dir.isDirectory && !dir.mkdirs()) return null
            val tmp = File(dir, "$name.part")
            val ok = runCatching { download(safeUrl, tmp) }.getOrDefault(false)
            if (!ok || sniff(tmp) == null || !tmp.renameTo(file)) {
                tmp.delete()
                return null
            }
            evict(dir)
            return file
        }
    }

    private fun download(startUrl: String, dest: File): Boolean {
        var current = startUrl
        repeat(CoverImagePolicy.MAX_REDIRECTS + 1) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = CoverImagePolicy.CONNECT_TIMEOUT_MS
                readTimeout = CoverImagePolicy.READ_TIMEOUT_MS
                instanceFollowRedirects = false
                requestMethod = "GET"
                setRequestProperty("User-Agent", "WhaleVC-Cover/1.0")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: return false
                    current = CoverImagePolicy.validateUrl(URL(URL(current), location).toString()) ?: return false
                    return@repeat
                }
                if (code !in 200..299) return false
                val declared = conn.contentLengthLong
                if (declared > CoverImagePolicy.MAX_BYTES) return false
                var total = 0L
                conn.inputStream.use { input ->
                    dest.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > CoverImagePolicy.MAX_BYTES) return false
                            out.write(buf, 0, n)
                        }
                    }
                }
                return total > 0
            } finally {
                conn.disconnect()
            }
        }
        return false
    }

    private fun sniff(file: File): String? = runCatching {
        val header = ByteArray(12)
        val n = file.inputStream().use { it.read(header) }
        CoverImagePolicy.sniffExtension(header, n.coerceAtLeast(0))
    }.getOrNull()

    private fun decode(file: File, targetPx: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (!CoverImagePolicy.acceptableSource(bounds.outWidth, bounds.outHeight)) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = CoverImagePolicy.sampleSize(bounds.outWidth, bounds.outHeight, targetPx)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        // 解码完就在后台交给显卡：第一次画它的那一帧不用再等上传。
        BitmapFactory.decodeFile(file.absolutePath, opts)?.also { it.prepareToDraw() }
    }.getOrNull()

    private fun evict(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        val victims = CoverImagePolicy.evictions(files.map { CoverImagePolicy.CachedFile(it.name, it.length(), it.lastModified()) })
        for (name in victims) File(dir, name).delete()
    }

    private fun memoryKey(url: String, targetPx: Int) = "${CoverImagePolicy.cacheFileName(url)}@${targetPx.coerceIn(1, CoverImagePolicy.MAX_DECODE_PX)}"
}
