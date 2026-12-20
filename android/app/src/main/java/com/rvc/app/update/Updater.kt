package com.rvc.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.rvc.app.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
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
 *   "apk_url": "https://github.com/<owner>/<repo>/releases/download/<tag>/app-release.apk",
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
    private const val BRANCH = "main"
    private const val MAX_APK_BYTES = 512L * 1024 * 1024
    private const val MAX_UPDATE_JSON_CHARS = 256 * 1024
    /**
     * 下载中的临时文件后缀：只有校验全部通过才会被重命名为最终 `.apk`。
     * 仍以 `.apk` 结尾，避免部分系统版本解析安装包信息时按扩展名拒绝。
     */
    internal const val TMP_SUFFIX = ".tmp.apk"

    /**
     * Release 资产名白名单。`app-release.apk` 是 0.5.1 起正式签名流水线产出的资产；
     * `app-debug.apk` 保留兼容历史 Release。**只有这两个名字**能通过校验。
     */
    internal val ALLOWED_APK_ASSETS = setOf("app-release.apk", "app-debug.apk")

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
        val versionCode: Long,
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
    internal fun signerHashesMatch(parsed: Set<String>, installed: Set<String>): Boolean =
        parsed.isNotEmpty() && parsed == installed

    private fun apkSignerHashes(info: android.content.pm.PackageInfo): Set<String> {
        val signers = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners?.toList().orEmpty()
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.toList().orEmpty()
        }
        return signers.map {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) }
        }.toSet()
    }

    internal fun apkMatchesInstalledIdentity(ctx: Context, apk: File, expectedVersionCode: Long): Boolean {
        if (!apk.isFile || apk.length() !in 1..MAX_APK_BYTES) return false
        return runCatching {
            val pm = ctx.packageManager
            val parsed = if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageArchiveInfo(apk.absolutePath, android.content.pm.PackageManager.PackageInfoFlags.of(
                    android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES.toLong()
                ))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apk.absolutePath, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
            } ?: return false
            val parsedSignerHashes = apkSignerHashes(parsed)
            val current = if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(
                    android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES.toLong()
                ))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
            }
            val currentSignerHashes = apkSignerHashes(current)
            if (parsed.packageName != BuildConfig.APPLICATION_ID ||
                !signerHashesMatch(parsedSignerHashes, currentSignerHashes)) return false
            val versionCode = if (Build.VERSION.SDK_INT >= 28) parsed.longVersionCode else {
                @Suppress("DEPRECATION")
                parsed.versionCode.toLong()
            }
            versionCode == expectedVersionCode && versionCode >= BuildConfig.VERSION_CODE
        }.getOrDefault(false)
    }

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
                // Trust metadata only from GitHub over direct HTTPS. A proxy serving both the
                // manifest and its checksum can replace an APK and its claimed SHA together.
                add(RELEASE_CHANNEL)
                add(RAW_CHANNEL)
                if (!customUrl.isNullOrBlank()) add(requireHttpsUrl(customUrl.trim()))
            }
            var lastErr = "更新源不可达"
            for (u in urls) {
                try {
                    val info = parse(JSONObject(getText(u)), u)
                    if (info.version.isBlank()) {
                        lastErr = "更新源缺少 version 字段"
                        continue
                    }
                    return@withContext if (info.versionCode > BuildConfig.VERSION_CODE || isNewer(info.version, BuildConfig.VERSION_NAME)) {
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

    internal fun parse(j: JSONObject, from: String): Info {
        val tag = j.optString("tag").ifBlank { "v" + j.optString("version") }
        val version = j.optString("version").ifBlank { tag.removePrefix("v") }
        val apk = j.optString("apk_url").ifBlank {
            val asset = j.optString("asset")
            if (asset.isNotBlank()) "$REPO_URL/releases/download/$tag/$asset" else ""
        }
        val safeUrl = requireGithubReleaseApkUrl(apk)
        val expectedVersionCode = j.optLong("version_code", -1L)
        require(expectedVersionCode >= BuildConfig.VERSION_CODE) { "update.json 版本号缺失或低于当前版本" }
        val digest = j.optString("sha256").lowercase()
        require(digest.matches(Regex("[0-9a-f]{64}"))) { "update.json 缺少有效 SHA-256" }
        require(j.optLong("size", 0L) in 1..MAX_APK_BYTES) { "update.json APK 大小无效" }
        return Info(
            tag = tag,
            version = version,
            notes = j.optString("notes").ifBlank { "（无更新说明）" },
            apkUrl = safeUrl,
            size = j.getLong("size"),
            sha256 = digest,
            versionCode = expectedVersionCode,
            minVersion = j.optString("min_version").takeIf { it.isNotBlank() },
            pageUrl = requireHttpsUrl(j.optString("page_url").ifBlank { RELEASES_URL }),
        )
    }

    /**
     * 更新地址（含自定义源、page_url 与重定向链的每一跳）：公网 HTTPS + 443，不带账号密码，
     * 禁本机 / 内网 / CGNAT / 保留段与异常数字主机（规则见 [com.rvc.app.PublicHttpsUrlPolicy]）。
     */
    internal fun requireHttpsUrl(raw: String): String {
        val uri = com.rvc.app.PublicHttpsUrlPolicy.parse(raw, com.rvc.app.PublicHttpsUrlPolicy.MAX_DOWNLOAD_URL_LENGTH)
        require(uri != null) { "更新地址必须是公网 HTTPS URL（443 端口，不能带账号密码，不能是本机或内网地址）" }
        return uri.toASCIIString()
    }

    internal fun requireGithubReleaseApkUrl(raw: String): String {
        val safe = requireHttpsUrl(raw)
        val uri = java.net.URI(safe)
        require(uri.host.equals("github.com", ignoreCase = true) && uri.port in listOf(-1, 443)) {
            "更新 APK 必须来自鲸变 GitHub Release"
        }
        val path = uri.path
        val requiredPrefix = "/$OWNER/$REPO/releases/download/"
        require(path.startsWith(requiredPrefix)) { "更新 APK 不是预期的 Release 资产" }
        // 严格两段：<tag>/<asset>。多级子路径、空段、`..`/`%2F..` 编码点段一律拒绝。
        val segments = path.removePrefix(requiredPrefix).split("/")
        require(segments.size == 2) { "更新 APK 不是预期的 Release 资产" }
        val tagPart = segments[0]
        val asset = segments[1]
        require(tagPart.matches(Regex("[A-Za-z0-9._-]{1,100}")) && !tagPart.contains("..")) {
            "更新 APK 的 Release tag 不合法"
        }
        require(asset in ALLOWED_APK_ASSETS) { "更新 APK 资产名不在白名单内" }
        return safe
    }

    private fun getText(url: String): String {
        val c = openFollowingHttpsRedirects(url)
        try {
            val code = c.responseCode
            if (code != 200) throw IllegalStateException("HTTP $code")
            val ct = c.contentType.orEmpty()
            if (ct.startsWith("text/html")) throw IllegalStateException("返回网页而不是数据")
            return c.inputStream.bufferedReader().use { reader ->
                val result = StringBuilder()
                val buffer = CharArray(8192)
                var count = 0
                while (true) {
                    val n = reader.read(buffer)
                    if (n < 0) break
                    count += n
                    require(count <= MAX_UPDATE_JSON_CHARS) { "update.json 超过大小限制" }
                    result.append(buffer, 0, n)
                }
                result.toString()
            }
        } finally {
            c.disconnect()
        }
    }

    private fun openFollowingHttpsRedirects(rawUrl: String): HttpURLConnection {
        var current = requireHttpsUrl(rawUrl)
        repeat(6) { hop ->
            val c = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 20_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "WhaleVC-updater/${BuildConfig.VERSION_NAME}")
            }
            val code = c.responseCode
            if (code !in 300..399) return c
            val location = c.getHeaderField("Location")
            c.disconnect()
            require(hop < 5 && !location.isNullOrBlank()) { "更新源重定向链无效" }
            current = requireHttpsUrl(URL(URL(current), location).toString())
        }
        error("更新源重定向过多")
    }

    private fun open(url: String): HttpURLConnection =
        (URL(requireHttpsUrl(url)).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", "WhaleVC-updater/${BuildConfig.VERSION_NAME}")
        }

    // ------------------------------------------------------------ 下载

    /**
     * 下载 APK 到 cache/updates/。多源顺序尝试（原址 → 镜像），sha256 强校验，校验失败视为该源失败并换下一个。
     *
     * 落盘顺序（审查 S3）：先写 `.tmp.apk` 临时文件 → SHA-256 与包名 / 签名 / versionCode 全部通过 → 原子重命名为 `.apk`。
     * 未通过校验的字节永远不会出现在最终文件名下；失败、换源与取消都会删掉临时文件。
     */
    suspend fun download(
        ctx: Context,
        info: Info,
        onProgress: (got: Long, total: Long, source: String) -> Unit = { _, _, _ -> },
    ): File = withContext(Dispatchers.IO) {
        require(info.apkUrl.isNotBlank()) { "update.json 缺少 apk_url" }
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        require(dir.isDirectory) { "无法创建更新缓存目录" }
        val out = File(dir, "whalevc-${info.versionCode}-${info.sha256.take(16)}.apk")
        val tmp = File(dir, out.name.removeSuffix(".apk") + TMP_SUFFIX)
        // 上次进程被杀留下的临时文件（任何版本）先清掉。
        dir.listFiles { f -> f.name.endsWith(TMP_SUFFIX) }?.forEach { it.delete() }
        val sources = buildList {
            add(info.apkUrl)
            BUILTIN_MIRRORS.forEach { add(it + info.apkUrl) }
        }
        val errs = ArrayList<Pair<String, Throwable>>()
        try {
            for (src in sources) {
                ensureActive()
                try {
                    tmp.delete()
                    fetch(src, tmp, info.size, onProgress, cancelled = { !isActive })
                    if (!sha256(tmp).equals(info.sha256, ignoreCase = true)) {
                        throw IllegalStateException("SHA-256 校验失败（下载内容与发布信息不一致）")
                    }
                    if (!apkMatchesInstalledIdentity(ctx, tmp, info.versionCode)) {
                        throw IllegalStateException("APK 包名、签名或 versionCode 与当前应用不匹配")
                    }
                    out.delete()
                    if (!tmp.renameTo(out)) throw IllegalStateException("更新包落盘失败（无法重命名临时文件）")
                    return@withContext out
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    tmp.delete()
                    errs += src to t
                }
            }
        } finally {
            tmp.delete()
        }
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
        cancelled: () -> Boolean = { false },
    ) {
        val c = openFollowingHttpsRedirects(src)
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
                        if (cancelled()) throw CancellationException("更新下载已取消")
                        val n = input.read(buf)
                        if (n <= 0) break
                        got += n
                        if (got > expectSize || got > MAX_APK_BYTES) {
                            throw IllegalStateException("下载内容超过 update.json 声明大小")
                        }
                        os.write(buf, 0, n)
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
