/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

/** 报告往哪里传。以后换品牌域名只改这一行；密钥只在服务器上，安装包里没有。 */
internal object ReportInbox {
    const val ADDRESS = "https://whale.xxapi.eu.cc/api/report"
    /** 服务器最多收这么多字节。 */
    const val MAX_BYTES = 64 * 1024
}

/**
 * T-196：诊断报告出手机之前先过这一道（纯 JVM）。保存、复制、分享、上传用的是同一份擦过的，所见即所传。
 * 服务器那边还会再擦一遍，但不指望它。宁可多擦几个数字，也不漏一个能认出人的。
 */
internal object ReportScrub {
    private const val HIDDEN = "[已隐去]"
    private const val HEX = "[0-9a-fA-F]"
    private const val OCTET = "(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)"
    private const val ROOT = "/(?:storage|sdcard|mnt|data|home|Users)/"

    /**
     * 先后有讲究：带名字的整段先擦，再擦里面单个的样子。
     * 不用 `\b`：手机上的正则把汉字也算单词，「密钥ghp_…」「…声音.pth失败」这样紧挨着的就漏过去了。
     */
    private val RULES: List<Pair<Regex, String>> = listOf(
        // 密钥和口令
        Regex("""(?i)(?<![A-Za-z0-9_])bearer\s+[A-Za-z0-9._~+/=-]{6,}""") to HIDDEN,
        Regex("""(?i)(?<![A-Za-z0-9])(authorization|access[_-]?token|token|password|passwd|secret|api[_-]?key|cookie)(["']?\s*[=:]\s*)[^\s,;，；]+""") to "$1$2$HIDDEN",
        Regex("""(?<![A-Za-z0-9_])(?:gh[pousr]_|github_pat_|hf_|sk-|wvk_)[A-Za-z0-9_-]{12,}""") to HIDDEN,
        // 手机的编号
        Regex("""(?i)(?<![A-Za-z0-9])(android[_-]?id|imei|meid|imsi|serial(?:no)?|device[_-]?id|ssaid)(["']?\s*[=:]\s*)[^\s,;，；]+""") to "$1$2$HIDDEN",
        // 录音和播放设备写成「类型/名字/地址」，蓝牙耳机的名字里常有人名
        Regex("""(?m)(?<![A-Za-z0-9_])(rec|out)=(\d+)/(?=\D)[^\n]*?(?=\s(?:rec|out)=|$)""") to "$1=$2/$HIDDEN",
        // 文件：名字里带空格的，认到扩展名为止
        Regex("""(?:content|file)://[^\s"'）)，；]+""") to "[文件]",
        Regex("(?i)$ROOT[^\\n\"'<>|]*?\\.(?:pth|onnx|index|zip|bin|wav|mp3|m4a|flac|ogg|json|txt|md|png|jpe?g|webp|apk|so|aux)(?![A-Za-z0-9])") to "[文件]",
        Regex("$ROOT[^\\s\"'）)，；]*") to "[文件]",
        Regex("""(?i)(?<![A-Za-z0-9])[A-Z]:\\[^\s"'）)，；]+""") to "[文件]",
        // 地址和联系方式
        Regex("(?<![0-9a-zA-Z:-])(?:[0-9a-fA-FxX]{2}[-:]){5}[0-9a-fA-FxX]{2}(?![0-9a-zA-Z:-])") to "[蓝牙地址]",
        Regex("(?<![0-9a-zA-Z:.])(?:$HEX{1,4}:){4,7}$HEX{1,4}(?![0-9a-zA-Z:])") to "[网络地址]",
        Regex("(?<![0-9a-zA-Z:.])(?:$HEX{1,4}:){1,6}(?::$HEX{1,4}){1,6}(?![0-9a-zA-Z:])") to "[网络地址]",
        Regex("(?<![\\d.])(?:$OCTET\\.){3}$OCTET(?![\\d.])") to "[网络地址]",
        Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}""") to "[邮箱]",
        Regex("""(?<![\d.+])(?:\+?86[- ]?)?1[3-9]\d[- ]?\d{4}[- ]?\d{4}(?![\d.])""") to "[电话]",
        Regex("""(?<![\d.])\+\d{1,3}[- ]?\d{7,14}(?![\d.])""") to "[电话]",
    )

    fun clean(text: String): String = RULES.fold(text) { said, (find, put) -> find.replace(said, put) }
}

internal object ReportText {
    fun size(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    /**
     * 太长时留开头和结尾，去掉中间的几行：开头是机型、版本和各项读数，结尾是最近发生的事。
     * 按整行去掉，不会切断一个字。
     */
    fun fit(text: String, maxBytes: Int = ReportInbox.MAX_BYTES): String {
        if (size(text) <= maxBytes) return text
        val lines = text.lines().map { if (size(it) <= maxBytes / 8) it else it.take(maxBytes / 32) + "…" }
        val room = maxBytes - NOTE_ROOM
        var used = 0
        fun fits(line: String, limit: Int): Boolean {
            val next = used + size(line) + 1
            return (next <= limit).also { if (it) used = next }
        }
        val head = lines.takeWhile { fits(it, room * 3 / 5) }
        val tail = lines.drop(head.size).asReversed().takeWhile { fits(it, room) }.asReversed()
        val cut = lines.size - head.size - tail.size
        return (head + "（太长，这里省略了 $cut 行）" + tail).joinToString("\n")
    }

    fun fileName(now: Date): String = "whalevc_diagnostics_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)}.md"

    private const val NOTE_ROOM = 128
}

/** 上传的结果。[Failed.message] 直接给用户看。 */
internal sealed interface ReportResult {
    data class Sent(val code: String) : ReportResult
    data class Failed(val message: String) : ReportResult

    companion object {
        private const val INSTEAD = "可以先点「${ReportCopy.SAVE}」或「${ReportCopy.COPY}」，发给开发者"
        const val OFFLINE = "没连上，这次没传出去。$INSTEAD"
        const val BUSY = "传得太频繁了，过一分钟再试。$INSTEAD"
        const val TWICE = "对方说这份报告刚才收过了，但没给编号。$INSTEAD"
        const val DOWN = "对方暂时收不了报告。$INSTEAD"

        private val CODE = Regex("WVC-[A-Za-z0-9-]{1,24}")

        /** 只认「成了，编号是 WVC-…」这一种回答。连着需要登录的无线网时，回来的是一张网页，不能当成传到了。 */
        fun of(status: Int, body: String): ReportResult {
            if (status == HttpURLConnection.HTTP_CONFLICT) return Failed(TWICE)
            if (status == TOO_MANY) return Failed(BUSY)
            if (status !in 200..299) return Failed(DOWN)
            val said = runCatching { JSONObject(body) }.getOrNull() ?: return Failed(DOWN)
            val code = said.optString("code")
            return if (said.optBoolean("ok") && CODE.matches(code)) Sent(code) else Failed(DOWN)
        }

        private const val TOO_MANY = 429
    }
}

internal object ReportSender {
    /** 服务器记得一份报告这么久，这段时间里再传一次不会重复。 */
    const val SAME_REPORT_MS = 10 * 60_000L
    private const val CONNECT_MS = 8_000
    private const val READ_MS = 15_000
    private const val REPLY_LIMIT = 4_096

    /** 只在后台线程叫。[requestId] 一份报告一个：没收到回话再传一次，服务器认得出是同一份，不会记两遍。 */
    fun send(address: String, report: String, requestId: String): ReportResult = try {
        val body = ReportText.fit(report).toByteArray(Charsets.UTF_8)
        val line = URL(address).openConnection() as HttpURLConnection
        try {
            line.requestMethod = "POST"
            line.connectTimeout = CONNECT_MS
            line.readTimeout = READ_MS
            line.instanceFollowRedirects = false
            line.useCaches = false
            line.doOutput = true
            line.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            line.setRequestProperty("X-Request-Id", requestId)
            // 不设的话系统会把手机型号写进去。
            line.setRequestProperty("User-Agent", "WhaleVC")
            line.setFixedLengthStreamingMode(body.size)
            line.outputStream.use { it.write(body) }
            val status = line.responseCode
            val answer = if (status < 400) line.inputStream else line.errorStream
            ReportResult.of(status, answer?.use { BoundedStreams.readUpTo(it, REPLY_LIMIT).toString(Charsets.UTF_8) }.orEmpty())
        } finally {
            line.disconnect()
        }
    } catch (_: java.io.IOException) {
        ReportResult.Failed(ReportResult.OFFLINE)
    }
}

internal object ReportCopy {
    const val SAVE = "保存到下载目录"
    const val COPY = "一键复制全文"
    const val UPLOAD = "上传报告给开发者"
    const val COPY_CODE = "复制编号"
    const val ASK_TITLE = "上传报告给开发者？"
    const val ASK = "仅上传脱敏后的纯文本性能与日志，绝不上传任何音频与隐私文件。传完会给你一个编号，告诉开发者就能找到这份报告。"
    const val CONFIRM = "确认上传"
    const val SENDING = "正在上传…"
    const val COPIED = "诊断报告已复制"
    const val NOT_SAVED = "没能保存到下载目录。可以先点「$COPY」，发给开发者"
    const val NOT_MADE = "没能生成诊断报告，可以再试一次"

    fun saved(path: String): String = "已保存到 $path"
    fun sent(code: String): String = "报告编号 $code"
    fun codeCopied(code: String): String = "编号 $code 已复制"
}
