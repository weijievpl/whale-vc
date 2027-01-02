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
    fun `stopped json carries all nine threading fields and keeps legacy fields`() {
        val json = JSONObject(StatusSnapshot.stoppedJson("停机", now = 7L, threadingMode = "single"))
        // 9 个新字段必须存在且为停机终态值。
        assertEquals("single", json.getString("threading_mode"))
        assertEquals(0L, json.getLong("input_overruns"))
        assertEquals(0L, json.getLong("input_dropped_slots"))
        assertEquals(0L, json.getLong("output_overruns"))
        assertEquals(0L, json.getLong("output_underruns"))
        assertEquals(0, json.getInt("in_ring_ms"))
        assertEquals(0, json.getInt("out_ring_ms"))
        assertEquals(0, json.getInt("in_ring_peak_ms"))
        assertEquals(0, json.getInt("out_ring_peak_ms"))
        // 已有字段名与类型保持 100% 向后兼容。
        for (key in listOf("ts","engineRunning","halActive","injectRunning","injectError","engineProduced",
            "injectWritten","engineRate","injectRate","engineInfo","mode","feat","ctxOk","ctxSrc",
            "injectTargets","captureSource","rootType","notice")) {
            assertTrue("缺少既有字段 $key", json.has(key))
        }
        assertEquals(false, json.getBoolean("engineRunning"))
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
        val capsule = source("GlassNotice.kt")
        assertTrue("GlassAppShell 必须订阅 vm.notice", shell.contains("vm.notice.collectAsStateWithLifecycle()"))
        assertTrue("提示消失时必须调 consumeNotice()（自动消退）", shell.contains("vm.consumeNotice()"))
        assertTrue("自动消退时长必须来自 NoticePolicy 分级", shell.contains("delay(NoticePolicy.durationMs("))
        assertTrue("必须把 reduceMotion 交给提示胶囊", shell.contains("reduceMotion = reduceMotion,"))
        assertTrue("减弱动效时提示胶囊直接落位、不做动画", capsule.contains("if (reduceMotion) progress.snapTo(1f)"))
        assertTrue("提示条必须限行数防遮挡", capsule.contains("maxLines = 3"))
    }

    @Test
    fun `stop paths write the stopped snapshot`() {
        val service = source("RvcAudioService.kt")
        assertTrue(
            "通知栏停机出口必须走世代防覆写写入",
            service.contains("StatusSnapshot.writeStoppedIf(") && service.contains("expectedGeneration = stopGen"),
        )

        val vm = source("RvcViewModel.kt")
        assertTrue("ViewModel 停机出口必须走世代防覆写写入", vm.contains("StatusSnapshot.writeStoppedIf("))
        assertTrue("快照写入必须在 IO 线程", Regex("Dispatchers\\.IO\\) \\{\\s*$", RegexOption.MULTILINE).containsMatchIn(vm))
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
        // 【审计返工 B3】棘轮必须与**最终实测总数严格相等**（由 verify.sh / CI 的
        // tests 属性核对），这里至少不低于热修后的理论下限。
        assertTrue("棘轮下限过低：$ratchet < 182", ratchet >= 182)
    }

    @Test
    fun `notice constants live in glass shell only`() {
        // 防止别处随手写一份不同的自动消退时长：时长的唯一来源是 NoticePolicy，只由 Shell 计时。
        val vm = source("RvcViewModel.kt")
        val shell = source("GlassAppShell.kt")
        assertFalse("ViewModel 不得自带提示条时长常量", vm.contains("NOTICE_AUTO_DISMISS_MS"))
        assertFalse("ViewModel 不得自行计算提示条时长", vm.contains("NoticePolicy.durationMs"))
        assertFalse("Shell 不得再保留固定 4 秒常量", shell.contains("NOTICE_AUTO_DISMISS_MS"))
        assertNull(null)
    }

    // ------------------------------------------ 【审计返工 B1】竞态回归

    private fun staleRunningJson(): String =
        """{"ts": 999, "engineRunning": true, "halActive": true, "injectRunning": true,
"engineRate": "42.1ms", "injectRate": "通道已开启", "engineInfo": "old", "mode": "HTP",
"feat": "contentvec", "ctxOk": "3/3", "ctxSrc": "x", "injectTargets": [],
"captureSource": "", "rootType": "", "notice": ""}"""

    @Test
    fun `writeRunningIf refuses to overwrite the stopped snapshot after state flips`() {
        val dir = tempDir("race-check")
        try {
            assertTrue(StatusSnapshot.writeStopped(dir, "已停止"))
            val stale = staleRunningJson()
            // 状态复核失败：迟到的运行态写入必须放弃。
            assertFalse(
                "复核为 false 时不得写入",
                StatusSnapshot.writeRunningIf(dir, stale) { false },
            )
            val json = JSONObject(File(dir, StatusSnapshot.FILE_NAME).readText())
            assertEquals("磁盘必须仍是停机终态", false, json.getBoolean("engineRunning"))
            assertEquals(false, json.getBoolean("halActive"))
            val leftovers = dir.listFiles()?.map { it.name }?.filter { it.endsWith(".tmp") } ?: emptyList()
            assertTrue(leftovers.isEmpty())

            // 复核通过：正常原子写入成功。
            assertTrue(StatusSnapshot.writeRunningIf(dir, stale) { true })
            assertEquals(true, JSONObject(File(dir, StatusSnapshot.FILE_NAME).readText()).getBoolean("engineRunning"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `concurrent running and stopped writers always end at the stopped state`() {
        val dir = tempDir("race-stress")
        try {
            val running = java.util.concurrent.atomic.AtomicBoolean(true)
            val stopAfter = 200
            val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
            try {
                repeat(400) { i ->
                    pool.execute {
                        if (running.get()) {
                            StatusSnapshot.writeRunningIf(dir, staleRunningJson()) { running.get() }
                        } else {
                            StatusSnapshot.writeStopped(dir, null)
                        }
                        if (i == stopAfter) {
                            running.set(false)
                            StatusSnapshot.writeStopped(dir, "最终停机")
                        }
                    }
                }
            } finally {
                pool.shutdown()
                assertTrue("并发任务未在时限内结束", pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS))
            }
            val text = File(dir, StatusSnapshot.FILE_NAME).readText()
            val json = JSONObject(text) // 必须是完整可解析 JSON（不允许半截文件）
            assertEquals("竞态结束后磁盘必须是停机终态", false, json.getBoolean("engineRunning"))
            assertEquals(false, json.getBoolean("halActive"))
            val leftovers = dir.listFiles()?.map { it.name }?.filter { it.endsWith(".tmp") } ?: emptyList()
            assertTrue("并发后不得残留 .tmp：$leftovers", leftovers.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `source guards for reworked write paths and notice geometry`() {
        val shell = source("GlassAppShell.kt")
        // Notice 声明必须在底栏容器之后（z-order 最高）。
        // 【第四波 8c】旧 GlassBottomTabs 已删除，锚点改为现役底栏 WhaleSlidingBottomBar。
        val tabsIdx = shell.indexOf("WhaleSlidingBottomBar(")
        val noticeIdx = shell.indexOf("全局 vm.notice 提示条")
        assertTrue("找不到底栏 WhaleSlidingBottomBar", tabsIdx >= 0)
        assertTrue("找不到 Notice 块", noticeIdx >= 0)
        assertTrue("Notice 必须声明在底栏之后（z-order）", noticeIdx > tabsIdx)
        val noticeBlockIdx = shell.indexOf("全局 vm.notice 提示条")
        // 【第一波 1a】提示条改为顶部提示胶囊：块内必须调用 WhaleNoticeCapsule，且带 statusBarsPadding。
        val noticeAnimIdx = shell.indexOf("WhaleNoticeCapsule(", noticeBlockIdx)
        val statusPaddingIdx = shell.indexOf(".statusBarsPadding()", noticeAnimIdx)
        assertTrue("找不到 Notice 自己的 WhaleNoticeCapsule（块内）", noticeAnimIdx > noticeBlockIdx)
        assertTrue("提示胶囊必须带 statusBarsPadding（不压状态栏 / 挖孔）",
            statusPaddingIdx > noticeAnimIdx)

        // 【紧急补修】底栏 Box（.height(BarHeight) 容器）必须在 Notice 之前闭合：
        // 否则 Notice 会被套进 66dp 高的容器，真机高度被压成 0dp 完全不可见。
        // 用括号层级判定：从底栏 Box 开括号到 Notice 开括号之间，净深度必须回到
        // 底栏 Box 开启前的水平（即底栏 Box 已闭合）。
        val tabBarOpen = shell.indexOf("WhaleSlidingBottomBar(")
        val tabBarBoxOpen = shell.lastIndexOf("        ) {", tabBarOpen)
        val netDepth = shell.substring(tabBarBoxOpen, noticeAnimIdx)
            .fold(0) { acc, c ->
                when (c) {
                    '{' -> acc + 1
                    '}' -> acc - 1
                    else -> acc
                }
            }
        assertTrue(
            "底栏 Box 必须在 Notice 之前闭合（当前净深度 $netDepth，Notice 被套进了 66dp 容器）",
            netDepth <= 0,
        )
        // Notice 的 modifier 链必须是 align(TopCenter) → statusBarsPadding → padding：
        // 提示胶囊紧贴外层 Box 声明，中间没有再套一层容器。
        val modifierChain = shell.substring(noticeAnimIdx, statusPaddingIdx + 60)
        assertTrue(
            "Notice 的 modifier 链必须是 align(TopCenter) → statusBarsPadding → padding（无中间容器）",
            modifierChain.contains(".align(Alignment.TopCenter)") &&
                modifierChain.contains(".statusBarsPadding()"),
        )
        assertTrue("提示胶囊必须再下移到收起态灵动岛之下（避让挖孔处的灵动岛）",
            shell.contains("top = NoticeGeometry.extraTopDp(statusBarTopDp).dp"))
        assertFalse("提示条不得再浮在底栏上方压住页面内容（旧 BarHeight + 22dp）",
            shell.contains("bottom = GlassBottomNavGeometry.BarHeight + 22.dp"))
        assertTrue("退场必须保留文本变量",
            shell.contains("var displayedNotice by remember { mutableStateOf(\"\") }"))
        // T-119：胶囊文字就是 displayedNotice（淡出期间不闪空）；总线页上的常驻启动失败由恢复卡说，横幅让位。
        assertTrue("提示胶囊必须用 displayedNotice（淡出期间不闪空）",
            shell.contains("text = displayedNotice,") && shell.contains("visible = bannerVisible,") &&
                shell.contains("val bannerVisible = noticeText != null && EngineStartFailure.bannerVisible(noticeText, engineStartError, onBusPage)"))

        val vm = source("RvcViewModel.kt")
        assertTrue("运行态写入必须走 StatusSnapshot.writeRunningIf",
            vm.contains("StatusSnapshot.writeRunningIf("))
        assertFalse("不得再裸调 rvc_status.json 的 writeText",
            vm.contains("f.writeText(statusJson)"))
        assertTrue("构造前必须跳过非运行态", vm.contains("lastInj = AppAudioPreview.injectWritten"))
        val migrateIdx = vm.indexOf("if (_halActive.value) {")
        assertTrue("找不到停机迁移分支", migrateIdx >= 0)
        val migrateBody = vm.substring(migrateIdx, vm.indexOf("\n                    if (_injectRunning", migrateIdx))
        assertTrue("迁移分支内必须补写世代核验终态",
            migrateBody.contains("StatusSnapshot.writeStoppedIf(") &&
                migrateBody.contains("expectedGeneration = stopGen"))
        assertTrue("导入失败 URI 必须截断脱敏", vm.contains("safeUri"))

        // 【第 9 轮收口】advanceGeneration 必须与写快照共享 writeLock。
        val snap = source("StatusSnapshot.kt")
        val genStart = snap.indexOf("fun advanceGeneration(")
        assertTrue("找不到 advanceGeneration", genStart >= 0)
        val genBody = snap.substring(genStart, snap.indexOf("}", genStart) + 1)
        assertTrue("advanceGeneration 必须与写快照共享 writeLock",
            genBody.contains("synchronized(writeLock)"))

        val service = source("RvcAudioService.kt")
        val stopStart = service.indexOf("fun stopEverythingAsync(")
        assertTrue("找不到 stopEverythingAsync", stopStart >= 0)
        val stopEnd = service.indexOf("fun start(", stopStart)
        val stopBody = service.substring(stopStart, if (stopEnd > stopStart) stopEnd else service.length)
        assertTrue("stopEverythingAsync 必须用 runTeardownIfCurrent", stopBody.contains("StatusSnapshot.runTeardownIfCurrent(stopGen)"))
        assertTrue("破坏性 stop/release 必须在 runTeardownIfCurrent 块里", stopBody.contains("VirtualMicEngine.release(appCtx)") && stopBody.contains("stop(appCtx)"))

        val vmStart = vm.indexOf("fun setHalActive(")
        val nativeRoleGuard = vm.indexOf("if (!RoleManager.isStreamQdqRole", vmStart)
        val firstAdvance = vm.indexOf("StatusSnapshot.advanceGeneration()", nativeRoleGuard)
        val serviceStart = vm.indexOf("RvcAudioService.start(getApplication())", firstAdvance)
        assertTrue("原生角色必须校验后才推进世代", nativeRoleGuard >= 0 && firstAdvance > nativeRoleGuard)
        assertTrue("原生启动前必须推进世代号并早于 service.start", serviceStart > firstAdvance)
        assertTrue("统一原生角色启动入口必须推进世代号", Regex("StatusSnapshot\\.advanceGeneration\\(\\)").findAll(vm).count() >= 1)
    }

    // ------------------------------------------ 【第 8 轮返工】停机世代防覆写

    private fun liveRunningJson(): String =
        """{"ts": 5000, "engineRunning": true, "halActive": true, "injectRunning": true,
"engineRate": "19.8ms", "injectRate": "通道已开启", "engineInfo": "new gen", "mode": "HTP",
"feat": "contentvec", "ctxOk": "3/3", "ctxSrc": "x", "injectTargets": [],
"captureSource": "", "rootType": "", "notice": "gen2 live"}"""

    @Test
    fun `stale stop after restart does not overwrite live running snapshot`() {
        val dir = tempDir("gen-live")
        try {
            // Gen 1 停机流程：先捕获世代号，然后「清理」被一个闩阻塞（模拟异步停机很慢）。
            val stopGen = StatusSnapshot.currentGeneration()
            val gate = java.util.concurrent.CountDownLatch(1)
            val running = java.util.concurrent.atomic.AtomicBoolean(false)
            val stopper = Thread {
                gate.await(10, java.util.concurrent.TimeUnit.SECONDS)
                StatusSnapshot.writeStoppedIf(
                    dir, "old-stop", expectedGeneration = stopGen,
                ) { !running.get() }
            }
            stopper.start()

            // 停机清理期间，用户重启了引擎 → 新世代 + 新运行态落盘。
            StatusSnapshot.advanceGeneration()
            running.set(true)
            assertTrue(
                "新世代运行态必须能写入",
                StatusSnapshot.writeRunningIf(dir, liveRunningJson()) { running.get() },
            )

            // 放行旧停机线程 → 它的世代已过期，必须被拒绝。
            gate.countDown()
            stopper.join(10_000)
            assertFalse(
                "旧世代的停机收尾必须被拒绝（否则会覆写新运行态）",
                File(dir, StatusSnapshot.FILE_NAME).readText().contains("\"engineRunning\": false"),
            )
            val json = JSONObject(File(dir, StatusSnapshot.FILE_NAME).readText())
            assertEquals("磁盘必须仍是新世代运行态", true, json.getBoolean("engineRunning"))
            assertEquals("gen2 live", json.getString("notice"))
            val leftovers = dir.listFiles()?.map { it.name }?.filter { it.endsWith(".tmp") } ?: emptyList()
            assertTrue(leftovers.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `stale gen1 stop is rejected even when gen2 engine stops again`() {
        val dir = tempDir("gen-stopped")
        try {
            // Gen 1 停机捕获世代号（但一直没落盘）。
            val staleGen = StatusSnapshot.currentGeneration()
            // Gen 2 启动 → 推进世代 → 又再次停机（写 Gen2 终态，带自定义 notice）。
            StatusSnapshot.advanceGeneration()
            val gen2 = StatusSnapshot.currentGeneration()
            assertTrue(
                StatusSnapshot.writeStoppedIf(dir, "gen2 已停止", expectedGeneration = gen2) { true },
            )
            // 场景 A：迟到的 Gen1 停机（世代不符）→ 即使引擎确实已停，也必须拒绝。
            assertFalse(
                "Gen1 旧收尾不得覆写 Gen2 终态",
                StatusSnapshot.writeStoppedIf(dir, "old-stop", expectedGeneration = staleGen) { true },
            )
            // 场景 B：世代相同但引擎其实已重新运行 → isStillStopped 二次复核拦截。
            assertFalse(
                "引擎运行中时不得写停机终态",
                StatusSnapshot.writeStoppedIf(dir, "wrong", expectedGeneration = gen2) { false },
            )
            val json = JSONObject(File(dir, StatusSnapshot.FILE_NAME).readText())
            assertEquals("Gen2 的 notice 必须完好", "gen2 已停止", json.getString("notice"))
            assertEquals(false, json.getBoolean("engineRunning"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `all production stop exits use generation-guarded writes`() {
        val service = source("RvcAudioService.kt")
        assertTrue("通知栏停机出口必须捕获世代号", service.contains("val stopGen = StatusSnapshot.currentGeneration()"))
        assertTrue("通知栏停机出口必须走 writeStoppedIf", service.contains("StatusSnapshot.writeStoppedIf("))
        assertTrue("必须传 expectedGeneration", service.contains("expectedGeneration = stopGen"))
        assertFalse("不得再有无条件 writeStopped(", service.contains("StatusSnapshot.writeStopped(appCtx.filesDir"))

        val vm = source("RvcViewModel.kt")
        assertTrue("ViewModel 停机出口必须走 writeStoppedIf", vm.contains("StatusSnapshot.writeStoppedIf("))
        assertTrue("M3 统一原生 start 入口必须推进世代号", Regex("StatusSnapshot\\.advanceGeneration\\(\\)").findAll(vm).count() >= 1)
        assertFalse("不得再有无条件 writeStopped(core", vm.contains("StatusSnapshot.writeStopped(core.filesDir"))
        assertTrue("ViewModel 停机必须把全部 teardown 交给按世代收尾的 VoiceStop", vm.contains("VoiceStop.run(") && vm.contains("generation = stopGen,"))
        val nativeStart = vm.indexOf("fun setHalActive(")
        val roleGuard = vm.indexOf("if (!RoleManager.isStreamQdqRole", nativeStart)
        val advanceIdx = vm.indexOf("StatusSnapshot.advanceGeneration()", roleGuard)
        val serviceStartIdx = vm.indexOf("RvcAudioService.start(getApplication())", advanceIdx)
        assertTrue("Native advanceGeneration 必须在 stream-qdq 校验后且早于 service.start", roleGuard >= 0 && advanceIdx > roleGuard && serviceStartIdx > advanceIdx)
        assertTrue("Service 停机副作用必须在 runTeardownIfCurrent 后", service.contains("StatusSnapshot.runTeardownIfCurrent(stopGen)"))
    }

    // ------------------------------------------ 【第 9 轮收口】世代锁互斥

    @Test
    fun `advanceGeneration blocks until in-flight writeStoppedIf exits writeLock`() {
        val dir = tempDir("gen-lock")
        try {
            // 1) 捕获 Gen1。
            val gen1 = StatusSnapshot.currentGeneration()
            // 2) 线程 1：writeStoppedIf 的 isStillStopped lambda 运行在
            //    synchronized(writeLock) 内部、世代校验之后、writeAtomically 之前——
            //    正是审计指出的「已过世代检查 → 原子提交前」窗口。
            val insideLock = java.util.concurrent.CountDownLatch(1)
            val allowCommit = java.util.concurrent.CountDownLatch(1)
            val commitThread = Thread {
                StatusSnapshot.writeStoppedIf(dir, "gen1-stop", expectedGeneration = gen1) {
                    insideLock.countDown()
                    allowCommit.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    true
                }
            }
            commitThread.start()
            // 3) 等 100% 确定线程 1 正卡在目标窗口内。
            assertTrue("线程 1 未能进入临界区", insideLock.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // 4) 线程 2 尝试推进新世代并写 Gen2 运行态。
            val gen2Advanced = java.util.concurrent.CountDownLatch(1)
            val gen2Written = java.util.concurrent.atomic.AtomicBoolean(false)
            val advancer = Thread {
                StatusSnapshot.advanceGeneration()
                gen2Advanced.countDown()
                gen2Written.set(StatusSnapshot.writeRunningIf(dir, liveRunningJson()) { true })
            }
            advancer.start()

            // 5) 关键断言：临界区未退出前，新世代推进**无法**插队穿过 writeLock。
            assertFalse(
                "advanceGeneration 未与 writeLock 互斥：临界区提交前新世代就插队了（回归！）",
                gen2Advanced.await(150, java.util.concurrent.TimeUnit.MILLISECONDS),
            )

            // 6) 放行提交，等待两线程结束：新世代在停机落盘**之后**才推进，
            //    随即写 Gen2 运行态并成为磁盘最终内容。
            allowCommit.countDown()
            commitThread.join(10_000)
            advancer.join(10_000)
            assertTrue("释放临界区后新世代必须能推进", gen2Advanced.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Gen2 运行态必须成功落盘", gen2Written.get())

            val json = JSONObject(File(dir, StatusSnapshot.FILE_NAME).readText())
            assertEquals("磁盘最终必须是 Gen2 的运行态", true, json.getBoolean("engineRunning"))
            assertEquals("gen2 live", json.getString("notice"))
            val leftovers = dir.listFiles()?.map { it.name }?.filter { it.endsWith(".tmp") } ?: emptyList()
            assertTrue(leftovers.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------ 【第 10 轮】lifecycleLock 包住破坏性 teardown

    @Test
    fun `teardown in progress blocks next generation start until release and stopService complete`() {
        val dir = tempDir("teardown-lock")
        try {
            val gen1 = StatusSnapshot.currentGeneration()
            val running = java.util.concurrent.atomic.AtomicBoolean(true)
            val insideRelease = java.util.concurrent.CountDownLatch(1)
            val allowRelease = java.util.concurrent.CountDownLatch(1)
            val gen2Started = java.util.concurrent.CountDownLatch(1)
            val events = java.util.concurrent.CopyOnWriteArrayList<String>()
            val teardownResult = java.util.concurrent.atomic.AtomicBoolean(false)
            val gen2Write = java.util.concurrent.atomic.AtomicBoolean(false)

            val teardown = Thread {
                teardownResult.set(StatusSnapshot.runTeardownIfCurrent(gen1) {
                    events += "stopPreview"
                    running.set(false)
                    events += "releaseInject"
                    insideRelease.countDown()
                    allowRelease.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    events += "stopService"
                    StatusSnapshot.writeStoppedIf(
                        dir, "gen1-stop", expectedGeneration = gen1,
                    ) { !running.get() }
                    events += "writeStopped"
                })
            }
            teardown.start()
            assertTrue("Gen1 teardown 未进入 release 窗口", insideRelease.await(5, java.util.concurrent.TimeUnit.SECONDS))

            val starter = Thread {
                StatusSnapshot.advanceGeneration()
                events += "gen2Advance"
                events += "gen2StartService"
                running.set(true)
                gen2Write.set(StatusSnapshot.writeRunningIf(dir, liveRunningJson()) { running.get() })
                events += "gen2WriteRunning"
                gen2Started.countDown()
            }
            starter.start()

            // teardown 的破坏性清理尚未完成时，Gen2 不得推进/拉起服务。
            assertFalse(
                "新会话不能穿过仍在执行 release/stopService 的旧停机临界区",
                gen2Started.await(150, java.util.concurrent.TimeUnit.MILLISECONDS),
            )
            allowRelease.countDown()
            teardown.join(10_000)
            starter.join(10_000)

            assertTrue("Gen1 teardown 应执行", teardownResult.get())
            assertTrue("Gen2 启动应在 teardown 完成后执行", gen2Started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Gen2 运行态必须成功写入", gen2Write.get())
            assertEquals(
                "事件顺序必须是旧 teardown 完整结束后才允许新启动",
                listOf("stopPreview", "releaseInject", "stopService", "writeStopped", "gen2Advance", "gen2StartService", "gen2WriteRunning"),
                events.toList(),
            )
            val json = JSONObject(File(dir, StatusSnapshot.FILE_NAME).readText())
            assertEquals(true, json.getBoolean("engineRunning"))
            assertEquals("gen2 live", json.getString("notice"))
            assertTrue(dir.listFiles()?.none { it.name.endsWith(".tmp") } == true)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `stale teardown after restart skips all destructive side effects`() {
        val dir = tempDir("stale-teardown")
        try {
            val gen1 = StatusSnapshot.currentGeneration()
            // Gen2 先启动并写入运行态。
            StatusSnapshot.advanceGeneration()
            val running = java.util.concurrent.atomic.AtomicBoolean(true)
            assertTrue(StatusSnapshot.writeRunningIf(dir, liveRunningJson()) { running.get() })

            val stopPreview = java.util.concurrent.atomic.AtomicInteger(0)
            val releaseInject = java.util.concurrent.atomic.AtomicInteger(0)
            val stopService = java.util.concurrent.atomic.AtomicInteger(0)
            val writeStopped = java.util.concurrent.atomic.AtomicInteger(0)
            val ran = StatusSnapshot.runTeardownIfCurrent(gen1) {
                stopPreview.incrementAndGet()
                releaseInject.incrementAndGet()
                stopService.incrementAndGet()
                StatusSnapshot.writeStoppedIf(dir, "old", expectedGeneration = gen1) { true }
                writeStopped.incrementAndGet()
            }
            assertFalse("Gen1 迟到 teardown 必须整体跳过", ran)
            assertEquals(0, stopPreview.get())
            assertEquals(0, releaseInject.get())
            assertEquals(0, stopService.get())
            assertEquals(0, writeStopped.get())
            val json = JSONObject(File(dir, StatusSnapshot.FILE_NAME).readText())
            assertEquals("Gen2 运行态必须保持", true, json.getBoolean("engineRunning"))
            assertEquals("gen2 live", json.getString("notice"))
        } finally {
            dir.deleteRecursively()
        }
    }


}