package com.rvc.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 源码守卫：Root-Shizuku（uid 0）下注入进程必须经 su 2000 降权自启、绝不回退 uid 0 用户服务；
 * uid 0 进程绝不开 shell 并发麦；注入进程退成 unbound 后遥测第 6 节仍有黑匣子。
 */
class RootShizukuSu2000BlackBoxSourceGuardTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }

    private fun body(text: String, start: String, end: String): String {
        assertTrue("缺少锚点：$start", text.contains(start))
        return text.substringAfter(start).substringBefore(end)
    }

    @Test fun startConnectRoutesRootShizukuThroughSu2000WithoutUid0Fallback() {
        val l = src("inject/WhaleShizukuLauncher.kt")
        val sc = body(l, "private fun startConnect(ctx: Context)", "/** 不走 Shizuku UserService")
        assertTrue(sc.contains("InjectorLaunchPolicy.initialRoute(serverUid, compat, sp.getBoolean(\"self_ok\", false))"))
        assertTrue(sc.contains("if (route == InjectorLaunchPolicy.Route.USER_SERVICE) { doBind(ctx); return }"))
        val rootFail = body(sc, "if (!InjectorLaunchPolicy.mayFallbackToUserService(serverUid)) {", "Log.w(TAG, \"快速自启")
        assertTrue(rootFail.contains("failPending(why)"))
        assertFalse("Root-Shizuku 自启失败不得回退 uid 0 用户服务", rootFail.contains("doBind("))
        assertTrue(l.contains("private fun shizukuServerUid(): Int = runCatching { Shizuku.getUid() }.getOrDefault(-1)"))
        // selfLaunch 的 su 2000 降权命令保持不变
        assertTrue(l.contains("setsid nohup su 2000 -c 'sh \$dir/start.sh' >\$logF 2>&1 </dev/null &"))
    }

    @Test fun uid0InjectorNeverOpensShellMicAndNeverForcesNativeAttribution() {
        val gate = src("inject/ShellMicLifecycleGate.kt")
        assertTrue(gate.contains("processUid == SHELL_UID && attributionUid == SHELL_UID"))
        assertFalse(gate.contains("ROOT_UID"))
        val svc = src("inject/WhaleInjectorService.kt")
        val start = body(svc, "private fun startShellMic(source: Int, sampleRate: Int): ShellMicStartOutcome {", "val published = synchronized(micLock)")
        assertTrue(start.contains("forceNativeFallback = false,"))
        assertTrue(start.contains("slog('W', why)"))
        assertTrue(start.contains("slog('I', \"shell-mic#\$myToken 已创建 uid=\$uidNow path=\${res.path}"))
    }

    @Test fun launcherMirrorsShellLogsAndDeathCauseIntoBlackBox() {
        val l = src("inject/WhaleShizukuLauncher.kt")
        val connected = body(l, "override fun onServiceConnected(", "override fun onServiceDisconnected(")
        assertTrue(connected.contains("startLogSync(service)"))
        assertTrue(connected.contains("WhaleInjectorService.TX_PING"))
        val sync = body(l, "private fun startLogSync(b: IBinder) {", "/** 拉取 shell 注入服务最近")
        assertTrue(sync.contains("WhaleInjectorService.TX_LOG_DUMP, { it.writeLong(since) }"))
        assertTrue(sync.contains("InjectorBlackBox.shared.mirrorShell(got.second)"))
        assertTrue(sync.contains("Thread.sleep(InjectorBlackBox.SYNC_INTERVAL_MS)"))
        assertTrue(sync.contains("\"injector-log-sync\").apply { isDaemon = true; start() }"))
        val disc = body(l, "private fun noteDisconnect() {", "fun diagnoseDeath(")
        assertTrue(disc.contains("InjectorBlackBox.shared.noteDeath(detail)"))
        val death = body(l, "fun diagnoseDeath(", "private fun killStaleInjector(")
        assertTrue(death.contains("shellmain.log"))
        assertTrue(death.contains("InjectorBlackBox.shared.mirrorShell("))
    }

    @Test fun shellMicStartResultIsRecordedOnEveryReturnPath() {
        val l = src("inject/WhaleShizukuLauncher.kt")
        val start = body(l, "fun startShellMic(source: Int, sampleRate: Int = WhaleInjectorService.SR): ShellMicStartResult {", "/** startShellMic 结果进黑匣子")
        assertTrue(start.contains("\"注入服务无应答（可能已断开）\").also(::noteShellMicResult)"))
        assertTrue(start.contains(".also(::noteShellMicResult)\n") || start.contains(".also(::noteShellMicResult)\r\n"))
    }

    @Test fun telemetrySectionSixAlwaysPrintsBlackBoxAndBlackBoxStaysOffRealtimePaths() {
        val vm = src("RvcViewModel.kt")
        val report = body(vm, "fun buildTelemetryReportMarkdown(): String = buildString {", "private val _glassSkin")
        assertTrue(report.contains("com.rvc.app.inject.InjectorBlackBox.shared.formatMarkdown()"))
        assertFalse(report.contains("（未连接或暂无记录）"))
        // 黑匣子只在控制 / 后台线程使用：实时采集与注入推送路径不得直接写它
        assertFalse(src("AppAudioPreview.kt").contains("InjectorBlackBox"))
        assertFalse(src("inject/ShizukuPushWriter.kt").contains("InjectorBlackBox"))
        assertFalse(src("inject/WhaleInjectorService.kt").contains("InjectorBlackBox"))
    }
}
