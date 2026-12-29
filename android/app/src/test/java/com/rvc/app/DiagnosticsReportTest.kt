/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Date
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-196：诊断报告出手机之前擦干净、装得下，传出去以后认得清成没成。上传那几条走真的网络连接，对面是本机起的小服务器。 */
class DiagnosticsReportTest {
    @Test fun nothingThatPointsToAPersonLeavesThePhone() {
        // 假的密钥现拼，免得被仓库的密钥扫描当真。
        val key = "gh" + "p_" + "a1B2".repeat(9)
        val table = listOf(
            "读 /storage/emulated/0/Download/小明的 声音.pth 失败" to "读 [文件] 失败",
            "写 /sdcard/RVC_UI_Audit/f0ab/ 完成" to "写 [文件] 完成",
            "lib=/data/app/~~Zq==/com.whalevc.app-9x==/lib/arm64 ok" to "lib=[文件] ok",
            "从 content://com.tencent.mm.external.fileprovider/a%20b.zip 导入" to "从 [文件] 导入",
            "C:\\Users\\Ming\\a.txt 打不开" to "[文件] 打不开",
            " rec=15/Xiaomi 15 Pro/bottom out=8/小明的 AirPods/AA:BB:CC:11:22:33" to " rec=15/[已隐去] out=8/[已隐去]",
            "耳机 aa-bb-cc-dd-ee-0f 和 XX:XX:XX:XX:12:34" to "耳机 [蓝牙地址] 和 [蓝牙地址]",
            "联系 wo.shi+1@mail.qq.com" to "联系 [邮箱]",
            "电话 138 1234 5678，+86-13812345678，+1 4155552671" to "电话 [电话]，[电话]，[电话]",
            "ip 192.168.31.7:8080 fe80:0:0:0:1a2b:3c4d:5e6f:1" to "ip [网络地址]:8080 [网络地址]",
            "Authorization: Bearer abc.def-123456" to "Authorization: [已隐去]",
            "access_token=abc123, next" to "access_token=[已隐去], next",
            "{\"api_key\": \"k-1\"}" to "{\"api_key\": [已隐去]",
            "用 $key 登录" to "用 [已隐去] 登录",
            "密钥$key，令牌token=abc。" to "密钥[已隐去]，令牌token=[已隐去]",
            "打开/sdcard/我的 歌.wav失败" to "打开[文件]失败",
            "连 fe80::1a2b:3c4d 不通" to "连 [网络地址] 不通",
            "android_id=9774d56d682e549c imei: 860000000000001" to "android_id=[已隐去] imei: [已隐去]",
        )
        for ((raw, expected) in table) {
            assertEquals(expected, ReportScrub.clean(raw))
            assertEquals("擦两遍和擦一遍一样", expected, ReportScrub.clean(ReportScrub.clean(raw)))
        }
    }

    /** 查问题要靠的数字不能一起擦掉。 */
    @Test fun theReadingsStayReadable() {
        val kept = """
            |- 版本: 0.9.9 (1a2b3c4d) Android 17 / API 37
            |2026-12-29 12:34:56.789 Activity.onResume
            |- 用时 p50=312ms p95=401ms outRing=50ms in=5/12 out=480/960
            |cpu0:1958M/A55/算力380 | 大核=[6, 7] 小核=[0, 1, 2, 3, 4, 5]
            |第 8 段「换 0.5 秒省电档」（160%，刚丢 0 段，没做成） 移调 +12 半音
            |RvcEngine@1a2b3c onnxruntime 1.22.0 12:34:56 → 12:35:10
            |role=温柔女声 injectMode=SHIZUKU earback=false（想要=true 出声=外放）
        """.trimMargin()
        assertEquals(kept, ReportScrub.clean(kept))
    }

    @Test fun aLongReportKeepsItsBeginningAndItsEnd() {
        val short = "短的\n原样"
        assertEquals(short, ReportText.fit(short))
        val lines = List(20_000) { "第 $it 行 变声用时 312 ms" }
        val fitted = ReportText.fit(lines.joinToString("\n"))
        assertTrue("${ReportText.size(fitted)}", ReportText.size(fitted) in ReportInbox.MAX_BYTES / 2..ReportInbox.MAX_BYTES)
        val kept = fitted.lines()
        assertEquals(lines.first(), kept.first())
        assertEquals(lines.last(), kept.last())
        val note = kept.single { "省略了" in it }
        val cut = Regex("\\d+").find(note)!!.value.toInt()
        assertEquals("少了几行就说几行", lines.size, kept.size - 1 + cut)
        assertTrue("留下的每一行都是完整的", (kept - note).all { it in lines.toSet() })

        val oneLine = "字".repeat(100_000)
        assertTrue("一整行就超了也装得下", ReportText.size(ReportText.fit(oneLine)) in 1..ReportInbox.MAX_BYTES)
        val edge = "a".repeat(ReportInbox.MAX_BYTES)
        assertEquals("正好装满不动", edge, ReportText.fit(edge))
    }

    @Test fun onlyAClearYesWithANumberCountsAsSent() {
        assertEquals(ReportResult.Sent("WVC-42"), ReportResult.of(200, """{"ok":true,"issue_number":42,"code":"WVC-42"}"""))
        val refused = listOf(
            200 to "<html>请先登录无线网</html>", 200 to "", 200 to """{"ok":false,"error":"x"}""", 200 to """{"ok":true}""",
            200 to """{"ok":true,"code":"<b>WVC-1</b>"}""", 302 to "", 403 to """{"ok":false}""", 502 to """{"ok":false,"error":"upstream_failed"}""",
        )
        for ((status, body) in refused) assertEquals("$status $body", ReportResult.Failed(ReportResult.DOWN), ReportResult.of(status, body))
        assertEquals(ReportResult.Failed(ReportResult.BUSY), ReportResult.of(429, ""))
        assertEquals(ReportResult.Failed(ReportResult.TWICE), ReportResult.of(409, ""))
        for (line in listOf(ReportResult.OFFLINE, ReportResult.BUSY, ReportResult.DOWN, ReportResult.TWICE, ReportCopy.ASK, ReportCopy.NOT_SAVED, ReportCopy.NOT_MADE)) {
            assertTrue(line, PlainWords.isPlain(line))
        }
        for (line in listOf(ReportResult.OFFLINE, ReportResult.BUSY, ReportResult.DOWN)) {
            assertTrue("传不上去要指一条路", ReportCopy.SAVE in line && ReportCopy.COPY in line)
        }
        assertTrue("上传前说清楚不传什么", "音频" in ReportCopy.ASK && "隐私文件" in ReportCopy.ASK && "纯文本" in ReportCopy.ASK)
    }

    private class Received(val head: String, val body: ByteArray)

    /** 收一次请求，回 [answer]；[answer] 为空就直接挂断。 */
    private fun talk(answer: String, report: String): Pair<Received, ReportResult> {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            var got = Received("", ByteArray(0))
            val side = thread {
                server.accept().use { socket ->
                    got = read(socket.getInputStream())
                    if (answer.isNotEmpty()) socket.getOutputStream().apply { write(answer.toByteArray()); flush() }
                }
            }
            val result = ReportSender.send("http://127.0.0.1:${server.localPort}/api/report", report, "id-12345678")
            side.join(5_000)
            return got to result
        }
    }

    private fun read(input: InputStream): Received {
        val head = ByteArrayOutputStream()
        while (!head.toString("ISO-8859-1").endsWith("\r\n\r\n")) head.write(input.read().also { check(it >= 0) })
        val text = head.toString("ISO-8859-1")
        val length = Regex("(?i)content-length: (\\d+)").find(text)!!.groupValues[1].toInt()
        val body = ByteArray(length)
        var filled = 0
        while (filled < length) filled += input.read(body, filled, length - filled).also { check(it > 0) }
        return Received(text, body)
    }

    private fun reply(status: String, body: String) = "HTTP/1.1 $status\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"

    @Test fun theReportArrivesAsPlainTextAndTheNumberComesBack() {
        val (got, result) = talk(reply("200 OK", """{"ok":true,"code":"WVC-7"}"""), "鲸变诊断报告\n一切正常")
        assertEquals(ReportResult.Sent("WVC-7"), result)
        assertTrue(got.head, got.head.startsWith("POST /api/report HTTP/1.1\r\n"))
        assertEquals("鲸变诊断报告\n一切正常", got.body.toString(Charsets.UTF_8))
        val headers = got.head.lowercase().lines()
        assertTrue(headers.any { it == "content-type: text/plain; charset=utf-8" })
        assertTrue(headers.any { it == "x-request-id: id-12345678" })
        assertTrue("不把手机型号写进去", headers.any { it == "user-agent: whalevc" })
        assertFalse("没有任何密钥", headers.any { it.startsWith("authorization") || it.startsWith("cookie") })

        val (long, _) = talk(reply("200 OK", """{"ok":true,"code":"WVC-8"}"""), List(20_000) { "第 $it 行" }.joinToString("\n"))
        assertTrue("再长也不超过服务器肯收的", long.body.size in 1..ReportInbox.MAX_BYTES)
        assertTrue(long.body.toString(Charsets.UTF_8).endsWith("第 19999 行"))
    }

    @Test fun troubleOnTheWayIsToldAndNeverThrown() {
        assertEquals(ReportResult.Failed(ReportResult.DOWN), talk(reply("502 Bad Gateway", """{"ok":false}"""), "x").second)
        assertEquals(ReportResult.Failed(ReportResult.BUSY), talk(reply("429 Too Many Requests", "{}"), "x").second)
        val moved = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:9/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        assertEquals("让换个地方传，不跟着去", ReportResult.Failed(ReportResult.DOWN), talk(moved, "x").second)
        assertEquals("传到一半对方挂断", ReportResult.Failed(ReportResult.OFFLINE), talk("", "x").second)
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertEquals("根本连不上", ReportResult.Failed(ReportResult.OFFLINE), ReportSender.send("http://127.0.0.1:$closed/api/report", "x", "id-12345678"))
    }

    @Test fun theSavedPathIsWrittenOutInFull() {
        val name = ReportText.fileName(Date(0))
        assertTrue(name, Regex("whalevc_diagnostics_\\d{8}_\\d{6}\\.md").matches(name))
        assertEquals("手机存储/Download/WhaleVC/$name", ReportFiles.path("Download/WhaleVC/", name))
        assertTrue(ReportInbox.ADDRESS.startsWith("https://"))
    }
}
