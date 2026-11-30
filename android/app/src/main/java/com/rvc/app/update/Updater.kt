package com.rvc.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.rvc.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 应用内更新（鲸变 WhaleVC）。
 *
 * 更新源优先级：
 *   1. 用户自定义 URL（设置里填，任意返回同一 JSON 的地址）
 *   2. Release 资产 update.json（跟随最新 tag）
 *   3. 仓库根 update.json（固定分支，便于不改 tag 也能推更新）
 *   4. 上面两个地址套国内 GitHub 镜像重试
 *
 * 仓库若为**私有**，1~4 都会 404 —— 此时提示用户改为公开，或填自定义更新源。
 *
 * update.json 格式（字段缺省时降级处理）：
 * {
 *   "tag": "v0.4.201",
 *   "version": "0.4.201",
 *   "notes": "更新说明（纯文本/Markdown 摘要）",
 *   "apk_url": "https://github.com/<owner>/<repo>/releases/download/<tag>/app-debug.apk",
 *   "size": 100715412,
 *   "sha256": "…",           // 可选；有则下载后强校验
 *   "min_version": "0.4.200", // 可选；低于它则强制更新
 *   "page_url": "https://github.com/<owner>/<repo>/releases"
 * }
 */
object Updater {
    const val OWNER = "weijievpl"
    const val REPO = "whale-vc"
    const val REPO_URL = "https://github.com/$OWNER/$REPO"
    const val RELEASES_URL = "$REPO_URL/releases"
    private const val BRANCH = "v221-wip"

    private const val RELEASE_CHANNEL = "$REPO_URL/releases/latest/download/update.json"
    private const val RAW_CHANNEL =
        "https://raw.githubusercontent.com/$OWNER/$REPO/$BRANCH/update.json"

    /** 国内镜像前缀（拼在完整 URL 前面） */
    val BUILTIN_MIRRORS = listOf(
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://ghfile.geekertao.top/",
    )

    data class Info(
        val tag: String,
        val version: String,
        val notes: String,
        val apkUrl: String,
        val size: Long,
        val sha256: String,
        val minVersion: String?,
        val pageUrl: String,
    ) {
        fun forces(current: String = BuildConfig.VERSION_NAME): Boolean =
            minVersion != null && isNewer(minVersion, current)
    }

    sealed class Result {
        /** 已是最新（或更新源没有更高版本） */
        data class Latest(val checkedFrom: String) : Result()
        data class Newer(val info: Info) : Result()
        data class Fail(val msg: String) : Result()
    }

    // ------------------------------------------------------------ 版本比较

    /** 远程版本是否比本地新。支持 0.4.200a / v0.4.201 / 1.2.3-beta2 等写法。 */
    fun isNewer(remote: String, local: String): Boolean {
        val a = verKey(remote)
        val b = verKey(local)
        for (i in a.indices) if (a[i] != b[i]) return a[i] > b[i]
        return false
    }

    private fun verKey(v: String): List<Int> {
        val s = v.trim().removePrefix("v").removePrefix("V").lowercase().substringBefore('+')
        val main = s.substringBefore('-')
        val pre = s.substringAfter('-', "")
        val nums = main.split('.').map { seg ->
            Regex("^\\d+").find(seg)?.value?.toIntOrNull() ?: 0
        }
        val padded = (nums + List(3) { 0 }).take(3)
        val stage = when {
            pre.startsWith("alpha") -> 0
            pre.startsWith("beta") -> 1
            pre.startsWith("rc") -> 2
            else -> 3
        }
        val n = Regex("\\d+").find(pre)?.value?.toIntOrNull() ?: 0
        return padded + stage + n
    }

    // ------------------------------------------------------------ 检查

    suspend fun check(ctx: Context, customUrl: String? = null): Result =
        withContext(Dispatchers.IO) {
            val urls = buildList {
                if (!customUrl.isNullOrBlank()) add(customUrl.trim())
                add(RELEASE_CHANNEL)
                add(RAW_CHANNEL)
                BUILTIN_MIRRORS.forEach { add(it + RELEASE_CHANNEL) }
                BUILTIN_MIRRORS.forEach { add(it + RAW_CHANNEL) }
            }
            var lastErr = "更新源不可达"
            for (u in urls) {
                try {
                    val info = parse(JSONObject(getText(u)), u)
                    if (info.version.isBlank()) {
                        lastErr = "更新源缺少 version 字段"
                        continue
                    }
                    return@withContext if (isNewer(info.version, BuildConfig.VERSION_NAME)) {
                        Result.Newer(info)
                    } else {
                        Result.Latest(u)
                    }
                } catch (t: Throwable) {
                    lastErr = describe(t, u)
                }
            }
            Result.Fail(lastErr)
        }

    private fun describe(t: Throwable, url: String): String = when {
        t.message?.contains("404") == true ->
            "更新源返回 404：仓库若为私有，请改为公开，或在设置里填自定义更新源"
        t.message?.contains("403") == true -> "更新源限流（403），稍后再试"
        else -> "检查失败：${t.message ?: t.javaClass.simpleName}"
    }

    private fun parse(j: JSONObject, from: String): Info {
        val tag = j.optString("tag").ifBlank { "v" + j.optString("version") }
        val version = j.optString("version").ifBlank { tag.removePrefix("v") }
        val apk = j.optString("apk_url").ifBlank {
            // 允许只给 asset 名，按 tag 拼标准下载地址
            val asset = j.optString("asset")
            if (asset.isNotBlank()) "$REPO_URL/releases/download/$tag/$asset" else ""
        }
        return Info(
            tag = tag,
            version = version,
            notes = j.optString("notes").ifBlank { "（无更新说明）" },
            apkUrl = apk,
            size = j.optLong("size", 0L),
            sha256 = j.optString("sha256"),
            minVersion = j.optString("min_version").takeIf { it.isNotBlank() },
            pageUrl = j.optString("page_url").ifBlank { RELEASES_URL },
        )
    }

    private fun getText(url: String): String {
        val c = open(url)
        try {
            val code = c.responseCode
            if (code != 200) throw IllegalStateException("HTTP $code")
            val ct = c.contentType.orEmpty()
            if (ct.startsWith("text/html")) throw IllegalStateException("返回网页而不是数据")
            return c.inputStream.bufferedReader().readText()
        } finally {
            c.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "WhaleVC-updater/${BuildConfig.VERSION_NAME}")
        }

    // ------------------------------------------------------------ 下载

    /**
     * 下载 APK 到 cache/updates/。多源顺序尝试（原址 → 镜像），
     * 有 sha256 时强校验，校验失败视为该源失败并换下一个。
     */
    suspend fun download(
        ctx: Context,
        info: Info,
        onProgress: (got: Long, total: Long, source: String) -> Unit = { _, _, _ -> },
    ): File = withContext(Dispatchers.IO) {
        require(info.apkUrl.isNotBlank()) { "update.json 缺少 apk_url" }
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val out = File(dir, "whalevc-${info.tag}.apk")
        val sources = buildList {
            add(info.apkUrl)
            BUILTIN_MIRRORS.forEach { add(it + info.apkUrl) }
        }
        val errs = ArrayList<Pair<String, Throwable>>()
        for (src in sources) {
            try {
                out.delete()
                fetch(src, out, info.size, onProgress)
                if (info.sha256.isNotBlank()) {
                    val got = sha256(out)
                    if (!got.equals(info.sha256, ignoreCase = true)) {
                        // 下载完整但内容与发布信息不符：这比"某个镜像挂了"严重得多，
                        // 必须优先报出来，不能被后面镜像的 5xx 覆盖。
                        throw IllegalStateException("SHA-256 校验失败（下载内容与发布信息不一致）")
                    }
                }
                return@withContext out
            } catch (t: Throwable) {
                errs += src to t
            }
        }
        out.delete()
        // 优先报"校验失败/长度不符"这类内容性错误，其次报第一个源的错误
        val critical = errs.firstOrNull {
            val m = it.second.message.orEmpty()
            m.contains("SHA-256") || m.contains("长度不符")
        }
        throw (critical ?: errs.firstOrNull())?.second ?: IllegalStateException("下载失败")
    }

    private fun fetch(
        src: String,
        out: File,
        expectSize: Long,
        onProgress: (Long, Long, String) -> Unit,
    ) {
        val c = open(src)
        try {
            val code = c.responseCode
            if (code != 200) throw IllegalStateException("HTTP $code")
            val total = c.contentLengthLong.takeIf { it > 0 } ?: expectSize
            var got = 0L
            var lastTick = 0L
            c.inputStream.use { input ->
                out.outputStream().use { os ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        os.write(buf, 0, n)
                        got += n
                        val now = System.currentTimeMillis()
                        if (now - lastTick > 250) {
                            lastTick = now
                            onProgress(got, total, src)
                        }
                    }
                }
            }
            onProgress(got, total, src)
            if (total > 0 && got != total) {
                throw IllegalStateException("长度不符（$got/$total）")
            }
        } finally {
            c.disconnect()
        }
    }

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ------------------------------------------------------------ 安装

    /** 拉起系统安装器；没有「安装未知应用」权限时先跳设置页。 */
    fun install(ctx: Context, apk: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !ctx.packageManager.canRequestPackageInstalls()
        ) {
            runCatching {
                ctx.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${ctx.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
        return runCatching {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.isSuccess
    }

    fun openReleases(ctx: Context) {
        runCatching {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_URL))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
