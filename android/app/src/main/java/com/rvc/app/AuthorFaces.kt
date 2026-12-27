/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject

/** 社区卡片左边的作者头像：哪些地址能取、取不到时圆标上写什么字、用什么颜色（纯 JVM）。 */
internal object AuthorFacePolicy {
    /** 魔搭放头像的两个域名。第二个少了个 r，是他们自己的拼法，两个都在用。 */
    private val HOSTS = setOf("resources.modelscope.cn", "resouces.modelscope.cn")

    /** HuggingFace 放真人头像的地方。没设头像的，给的是别处的一张 .svg。 */
    private const val HF_HOST = "cdn-avatars.huggingface.co"
    private const val HF_API = "https://${HuggingFaceCatalog.HOME}/api"

    /** 原图常有七八百 KB。让对方先缩到这么宽再发，一张只要几十 KB。 */
    private const val SIDE_PX = 144

    const val MAX_BYTES = 256 * 1024

    /** 能取的头像地址；不是白名单里的、或者只是网站给的默认头像，都返回 null，改画首字圆标。 */
    fun address(raw: String?): String? {
        val uri = runCatching { URI(raw.orEmpty().trim()) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT)
        val path = uri.rawPath.orEmpty()
        val plain = uri.scheme.equals("https", ignoreCase = true) && uri.userInfo == null && (uri.port == -1 || uri.port == 443) &&
            path.split('/').none { it == ".." || it == "." || '%' in it }
        return when {
            !plain -> null
            host in HOSTS && path.startsWith("/avatar/") && "default" !in path.substringAfterLast('/') ->
                "https://$host$path?x-oss-process=image/resize,w_$SIDE_PX"
            host == HF_HOST && path.startsWith("/v1/production/uploads/") && !path.endsWith(".svg", ignoreCase = true) -> "https://$host$path"
            else -> null
        }
    }

    /** HuggingFace 的列表里没有头像，只能拿着名字再问一次；这是问的地址。 */
    fun lookup(owner: String): String = "$HF_API/users/${ModelScopeCatalog.encode(owner)}/avatar"

    /** [lookup] 给的地址，和它不是个人、是团队时的那个；别的地址返回空。 */
    fun lookups(url: String): List<String> {
        val owner = url.removePrefix("$HF_API/users/").takeIf { it != url && it.endsWith("/avatar") } ?: return emptyList()
        return listOf(url, "$HF_API/organizations/$owner")
    }

    /** 问回来的那句话里的头像地址，规矩和 [address] 一样。 */
    fun answered(json: String): String? = address(runCatching { JSONObject(json).optString("avatarUrl") }.getOrNull())

    /** 名字里第一个能念的字；一个都没有时写「音」。 */
    fun letter(name: String): String {
        var i = 0
        while (i < name.length) {
            val point = name.codePointAt(i)
            if (Character.isLetterOrDigit(point)) return String(Character.toChars(point)).uppercase(Locale.ROOT)
            i += Character.charCount(point)
        }
        return "音"
    }

    /** 同一个作者到哪都是同一种颜色。 */
    fun hue(name: String): CommunityHue =
        CommunityHue.entries[Math.floorMod(name.trim().lowercase(Locale.ROOT).hashCode(), CommunityHue.entries.size)]

    /** PNG / JPEG / WebP / GIF 的开头。网关偶尔会用 200 回一张网页，那不是图片。 */
    fun looksLikeImage(bytes: ByteArray): Boolean {
        fun starts(vararg head: Int, at: Int = 0) = bytes.size >= at + head.size && head.indices.all { bytes[at + it].toInt() and 0xFF == head[it] }
        return starts(0x89, 0x50, 0x4E, 0x47) || starts(0xFF, 0xD8, 0xFF) || starts(0x47, 0x49, 0x46, 0x38) ||
            starts(0x52, 0x49, 0x46, 0x46) && starts(0x57, 0x45, 0x42, 0x50, at = 8)
    }
}

/**
 * 头像在手机里的那一份：取过的放在缓存目录，最近没用到的先删，最多 [maxBytes]。
 * 没取到的过 [RETRY_MS] 再试，来回滑动时不会反复去要同一张。阻塞读写，在后台线程上调用。
 */
internal class AuthorFaceStore(
    private val dir: File,
    private val maxBytes: Long = 4L * 1024 * 1024,
    private val now: () -> Long = System::currentTimeMillis,
    private val fetch: (url: String) -> ByteArray? = ::fetchFace,
) {
    private val missed = ConcurrentHashMap<String, Long>()
    private val locks = ConcurrentHashMap<String, Any>()

    fun file(url: String): File? {
        val file = File(dir, nameOf(url))
        return synchronized(locks.getOrPut(url) { Any() }) { kept(file) ?: fetched(url, file) }
    }

    private fun kept(file: File): File? = file.takeIf { it.length() > 0L }?.also { it.setLastModified(now()) }

    private fun fetched(url: String, file: File): File? {
        missed[url]?.let { if (now() - it < RETRY_MS) return null }
        val bytes = runCatching { fetch(url) }.getOrNull()?.takeIf { it.size <= AuthorFacePolicy.MAX_BYTES && AuthorFacePolicy.looksLikeImage(it) }
        val saved = bytes != null && runCatching {
            dir.mkdirs()
            val part = File(dir, file.name + ".part")
            part.writeBytes(bytes)
            part.renameTo(file)
        }.getOrDefault(false)
        if (!saved) {
            missed[url] = now()
            return null
        }
        missed.remove(url)
        file.setLastModified(now())
        trim(keep = file)
        return file
    }

    private fun trim(keep: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) }.orEmpty().sortedBy { it.lastModified() }
        var held = files.sumOf { it.length() }
        for (old in files) {
            if (held <= maxBytes) return
            if (old == keep) continue
            held -= old.length()
            old.delete()
        }
    }

    companion object {
        const val RETRY_MS = 10 * 60_000L
        private const val SUFFIX = ".face"

        /** 文件名只由地址算出来，不含地址里的任何字符。 */
        fun nameOf(url: String): String =
            MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8)).take(16).joinToString("") { "%02x".format(it) } + SUFFIX
    }
}

private const val FACE_TIMEOUT_MS = 6_000

private fun fetchFace(url: String): ByteArray? {
    val asks = AuthorFacePolicy.lookups(url)
    if (asks.isEmpty()) return fetchBytes(url)
    // 官网连不上、在用镜像时，头像也取不到，不去白等。
    if (HuggingFaceCatalog.hosts.current != HuggingFaceCatalog.HOME) return null
    val said = asks.firstNotNullOfOrNull(::fetchBytes) ?: return null
    return AuthorFacePolicy.answered(said.toString(Charsets.UTF_8))?.let(::fetchBytes)
}

/** 只取 [AuthorFacePolicy] 给出的地址，不跟着跳转走。 */
private fun fetchBytes(url: String): ByteArray? {
    val connection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = FACE_TIMEOUT_MS
        readTimeout = FACE_TIMEOUT_MS
        instanceFollowRedirects = false
        setRequestProperty("User-Agent", "WhaleVC-ModelHub/1.0")
    }
    try {
        if (connection.responseCode != HttpURLConnection.HTTP_OK || connection.contentLengthLong > AuthorFacePolicy.MAX_BYTES) return null
        return connection.inputStream.use(::readFace)
    } finally {
        connection.disconnect()
    }
}

/** 读到头；超过 [AuthorFacePolicy.MAX_BYTES] 就不要了。 */
private fun readFace(input: InputStream): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return out.toByteArray()
        out.write(buffer, 0, count)
        if (out.size() > AuthorFacePolicy.MAX_BYTES) return null
    }
}

/** 全站共用的一份头像缓存。最多两张同时取：快速滑动时还在排队的，卡片一离开屏幕就取消。 */
internal object AuthorFaces {
    @Volatile private var cache: CoverCache<ImageBitmap>? = null

    fun of(context: Context): CoverCache<ImageBitmap> = cache ?: synchronized(this) {
        cache ?: build(AuthorFaceStore(File(context.applicationContext.cacheDir, "author_faces"))).also { cache = it }
    }

    /** 退到后台时放掉内存里的；手机里存的那份还在。 */
    fun clear() {
        cache?.clear()
    }

    private fun build(store: AuthorFaceStore) = CoverCache<ImageBitmap>(
        maxBytes = 4L * 1024 * 1024,
        bytesOf = { it.width * it.height * 4L },
        worker = Dispatchers.IO.limitedParallelism(2),
        find = { url -> CoverOrigin(url) },
        decode = { origin, targetPx ->
            store.file(origin.path)?.let { RoleAvatar.decodeScaled(it, targetPx) }?.asImageBitmap()?.also { it.prepareToDraw() }
        },
    )
}
