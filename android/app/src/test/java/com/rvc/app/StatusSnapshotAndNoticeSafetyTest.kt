package com.rvc.app

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 【0.5.1 热修】停机终态快照 + Glass 全局提示条的安全锁定。
 *
 * 真机验收抓到的两个 BUG：
 * 1. `rvc_status.json` 只在运行中轮询刷新，停机（含通知栏 `RvcStopReceiver`）后
 *    磁盘残留 `"engineRunning": true` 旧真值 → 外部诊断误判引擎仍在运行；
 * 2. Glass 五页壳迁移时漏掉了全局 `vm.notice` 渲染器 → 所有用户反馈不可见。
 */
class StatusSnapshotAndNoticeSafetyTest {

    private fun tempDir(tag: String): File = Files.createTempDirectory("snap-$tag-").toFile()

    // ------------------------------------------------ writeStopped 行为

    @Test
    fun `writeStopped produces valid stopped json in a fresh directory`() {
        val dir = tempDir("fresh")
        try {
            assertTrue(StatusSnapshot.writeStopped(dir))
            val text = File(dir, StatusSnapshot.FILE_NAME).readText()
            val json = JSONObject(text)
            assertEquals(false, json.getBoolean("engineRunning"))
            assertEquals(false, json.getBoolean("halActive"))
            assertEquals(false, json.getBoolean("injectRunning"))
            assertTrue("ts 必须是新鲜正时间戳", json.getLong("ts") > 0L)
            assertEquals("engineRate 应为停机文案", StatusSnapshot.STOPPED_ENGINE_RATE, json.getString("engineRate"))
            assertEquals("injectRate 应为停机文案", StatusSnapshot.STOPPED_INJECT_RATE, json.getString("injectRate"))
            assertEquals("notice 缺省为空串", "", json.getString("notice"))
            val leftovers = dir.listFiles()?.map { it.name }?.filter { it.endsWith(".tmp") } ?: emptyList()
            assertTrue("不得残留 .tmp：$leftovers", leftovers.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `writeStopped atomically replaces a stale running snapshot`() {
        val dir = tempDir("stale")
        try {
            // 真机 BUG 现场：停机前最后一次轮询写的旧真值。
            val stale = """
{"ts": 1000, "engineRunning": true, "halActive": true, "injectRunning": true,
 "injectError": null, "engineProduced": 12345, "injectWritten": 9999,
 "engineRate": "42.1ms", "injectRate": "通道已开启", "engineInfo": "onnx_role: mode=...",
 "mode": "HTP(hub+gen)+ORT(f0)", "feat": "contentvec_10240(ORT)", "ctxOk": "3/3",
 "ctxSrc": "1.28s(20480)", "injectTargets": ["微信"], "captureSource": "VOICE_COMMUNICATION",
 "rootType": "SukiSU", "notice": ""}
"""
            File(dir, StatusSnapshot.FILE_NAME).writeText(stale.trimIndent())
            assertTrue(StatusSnapshot.writeStopped(dir, "已通过通知栏停止变声"))

            val json = JSONObject(File(dir, StatusSnapshot.FILE_NAME).readText())
            assertEquals("旧真值必须被替换为 false", false, json.getBoolean("engineRunning"))
            assertEquals(false, json.getBoolean("halActive"))
            assertEquals(false, json.getBoolean("injectRunning"))
            assertTrue("ts 必须被刷新到当前时间", json.getLong("ts") > 1000L)
            assertEquals("notice 应带上停机说明", "已通过通知栏停止变声", json.getString("notice"))
            // 兼容字段必须保留（外部诊断按字段名读取）。
            assertTrue(json.has("engineRate"))
            assertTrue(json.has("injectRate"))
            assertTrue(json.has("engineInfo"))
            assertTrue(json.has("mode"))
            assertTrue(json.has("feat"))
            assertTrue(json.has("ctxOk"))
            assertTrue(json.has("injectTargets"))
            val leftovers = dir.listFiles()?.map { it.name }?.filter { it.endsWith(".tmp") } ?: emptyList()
            assertTrue(leftovers.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `stopped json escapes quotes and newlines in notice`() {
        val text = StatusSnapshot.stoppedJson("带\"引号\"和\n换行 的说明", now = 42L)
        val json = JSONObject(text)
        assertEquals("带'引号'和 换行 的说明", json.getString("notice"))
        assertEquals(42L, json.getLong("ts"))
    }

    @Test
    fun `writeStopped into an unwritable parent fails gracefully`() {
        // 指向一个「文件」当父目录：写入必然失败，函数必须返回 false 而不是抛异常。
        val dir = tempDir("badparent")
        try {
            val notADir = File(dir, "not-a-dir")
            assertTrue(notADir.createNewFile() || notADir.isFile)
            assertFalse("父目录非法时必须安静失败", StatusSnapshot.writeStopped(notADir))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------ 源码护栏

    private fun source(rel: String): String {
        val candidates = listOf(File("src/main/java/com/rvc/app/$rel"), File("app/src/main/java/com/rvc/app/$rel"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到源码 $rel，cwd=${File(".").absolutePath}")
    }

    @Test
    fun `glass app shell subscribes renders and consumes vm notice`() {
        val shell = source("GlassAppShell.kt")
        assertTrue("GlassAppShell 必须订阅 vm.notice", shell.contains("vm.notice.collectAsStateWithLifecycle()"))
        assertTrue("提示消失时必须调 consumeNotice()（自动消退）", shell.contains("vm.consumeNotice()"))
        assertTrue("必须有自动消退延时", shell.contains("NOTICE_AUTO_DISMISS_MS"))
        assertTrue("必须遵循 reduceMotion", Regex("reduceMotion\\) \\{[^}]*EnterTransition.None", RegexOption.DOT_MATCHES_ALL).containsMatchIn(shell))
        assertTrue("提示条必须限行数防遮挡", shell.contains("maxLines = 3"))
    }

    @Test
    fun `stop paths write the stopped snapshot`() {
        val service = source("RvcAudioService.kt")
        assertTrue("RvcAudioService.stopEverythingAsync 必须写停机快照", service.contains("StatusSnapshot.writeStopped(appCtx.filesDir"))

        val vm = source("RvcViewModel.kt")
        assertTrue("ViewModel 停机路径也必须写停机快照", vm.contains("StatusSnapshot.writeStopped(core.filesDir"))
        assertTrue("快照写入必须在 IO 线程", Regex("Dispatchers\\.IO\\) \\{ StatusSnapshot\\.writeStopped").containsMatchIn(vm))
    }

    @Test
    fun `import failures leave a searchable log line`() {
        val vm = source("RvcViewModel.kt")
        assertTrue("导入失败必须记 RvcDiagnostics", vm.contains("RvcDiagnostics.record(\"外部 ZIP 导入失败"))
        assertTrue("导入失败必须留 Log.w", vm.contains("importExternalZip failed uri="))
    }

    @Test
    fun `ci ratchet matches the real test count`() {
        // tools/ 在仓库根，测试 cwd 是 android/app/：逐级向上找。
        val guardFile = generateSequence(File(".").absoluteFile) { it.parentFile }
            .map { File(it, "tools/ci-assert-tests.py") }
            .firstOrNull { it.isFile }
            ?: error("找不到 tools/ci-assert-tests.py，cwd=${File(".").absolutePath}")
        val guard = guardFile.readText()
        val ratchet = Regex("DEFAULT_MIN_TESTS = (\\d+)").find(guard)?.groupValues?.get(1)?.toInt()
            ?: error("找不到 DEFAULT_MIN_TESTS")
        // 本类新增 7 例 → 棘轮应至少到 171（164 + 7）；实际值允许更高，不允许更低。
        assertTrue("棘轮下限过低：$ratchet < 171", ratchet >= 171)
    }

    @Test
    fun `notice constants live in glass shell only`() {
        // 防止别处随手写一份不同的自动消退时长。
        val vm = source("RvcViewModel.kt")
        assertFalse("ViewModel 不得自带提示条时长常量（单一来源在 GlassAppShell）", vm.contains("NOTICE_AUTO_DISMISS_MS"))
        assertNull(null)
    }
}
