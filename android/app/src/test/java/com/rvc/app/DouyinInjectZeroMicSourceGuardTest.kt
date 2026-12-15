package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 源码守卫：抖音按住说话「注入通道已断开：helper 已退出」/ 5 秒全零麦 / 6 个注入目标被关 5 个。
 * 锁定 ViewModel 与采集线程里的关键结构，防止回退。
 */
class DouyinInjectZeroMicSourceGuardTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }

    private fun body(text: String, start: String, end: String): String {
        assertTrue("缺少锚点：$start", text.contains(start))
        return text.substringAfter(start).substringBefore(end)
    }

    @Test fun arbiterNeverWritesTheUserInjectTargets() {
        val vm = src("RvcViewModel.kt")
        val apply = body(vm, "private fun applyArbiterPresets(", "/** 仲裁器内部开关注入")
        assertFalse("仲裁器不得改写用户勾选的 6 类录音源", apply.contains("_injectTargets"))
        assertEquals(
            "_injectTargets 只能由 setInjectTargets（用户点芯片）写入",
            1, Regex("_injectTargets\\.value\\s*=").findAll(vm).count(),
        )
        val start = body(vm, "private suspend fun startArbiterTargetUidInjection()", "private fun readRecordActivity()")
        assertFalse(start.contains("_injectTargets"))
        assertTrue(start.contains("VirtualMicEngine.Target.entries.filter { it.preset in arbiterPresets }"))
    }

    @Test fun arbiterNeverTearsDownUserOwnedInjection() {
        val vm = src("RvcViewModel.kt")
        val tick = body(vm, "private suspend fun tickArbiter()", "/** 仲裁器最近一次")
        assertTrue(tick.contains("userOwned = open && !arbiterOwnsInjection"))
        val open = body(vm, "private fun openInjectAsync()", "val completion")
        assertTrue("用户 / 一键变声建立的注入归用户所有", open.contains("arbiterOwnsInjection = false"))
        val close = body(vm, "suspend fun setInjectRunning(on: Boolean)", "return \"注入通道已关闭")
        assertTrue(close.indexOf("arbiterOwnsInjection = false") in 0 until close.indexOf("VirtualMicEngine.release("))
        val start = body(vm, "private suspend fun startArbiterTargetUidInjection()", "private fun readRecordActivity()")
        val guard = start.indexOf("&& !arbiterOwnsInjection) return")
        assertTrue("迟到的仲裁 Open 不得拆用户的注入", guard >= 0 && guard < start.indexOf("VirtualMicEngine.release(ctx)"))
        assertTrue(start.contains("arbiterOwnsInjection = ok"))
    }

    @Test fun arbiterTargetsExcludeOwnShellMicAndSystemUids() {
        val arbiter = src("InjectArbiter.kt")
        val targets = body(arbiter, "fun targets(active: Map<Int, Rec>, selfUid: Int)", "/**")
        assertTrue(targets.contains("r.uid != selfUid"))
        assertTrue(targets.contains("isAppUid(r.uid)"))
        assertTrue(targets.contains("r.pkg != SHELL_PACKAGE"))
        // 排除口径必须与注入服务一致：arm() 拒绝 uid < 10000，shell 并发麦登记为 com.android.shell。
        assertTrue(src("inject/WhaleInjectorService.kt").contains("if (uids.any { it < 10000 })"))
        assertTrue(src("inject/ShellAudioRecord.kt").contains("\"com.android.shell\""))
        assertEquals(10_000, InjectArbiter.FIRST_APPLICATION_UID)
        assertEquals("com.android.shell", InjectArbiter.SHELL_PACKAGE)
    }

    @Test fun inputDeadFuseCountsOnlyWhileInjectingAndReleasesOnlyItsGeneration() {
        val preview = src("AppAudioPreview.kt")
        assertTrue(preview.contains("val inputDeadFuse = InputDeadFuse(SILENT_LIMIT)"))
        assertTrue(preview.contains("val fuseGen = VirtualMicEngine.runningGeneration()"))
        assertTrue(preview.contains("inputDeadFuse.onBlock(silent = pk < 1e-4, injectGen = fuseGen)"))
        assertFalse("不得再有跨注入会话累计的全零计数", preview.contains("silentBlocks++"))
        val release = body(preview, "private fun releaseInjectAsync(", "fun stop()")
        assertTrue(release.contains("VirtualMicEngine.releaseGenerationForFuse(context, gen, userReason)"))
        assertFalse("熔断不得再无代际地 release 当前会话", release.contains("VirtualMicEngine.release(context)"))
    }

    @Test fun fuseReleaseIsLockFreeOnCaptureAndRecordsReasonFirst() {
        val engine = src("VirtualMicEngine.kt")
        val gen = body(engine, "fun runningGeneration(): Int {", "\n    }")
        assertFalse("采集线程上不得争 lifecycle 锁", gen.contains("synchronized") || gen.contains("life."))
        val fuse = body(engine, "fun releaseGenerationForFuse(", "/** Release only if this generation")
        val reason = fuse.indexOf("lastError = reason")
        assertTrue("原因必须先于释放写入，看门狗才能如实提示", reason >= 0 && reason < fuse.indexOf("releaseIfOwner(gen, ctx)"))
        val vm = src("RvcViewModel.kt")
        assertTrue(vm.contains("val why = VirtualMicEngine.lastError ?: \"helper 已退出\""))
    }

    @Test fun shellConcurrentMicRedLinesArePreserved() {
        val injector = src("inject/WhaleInjectorService.kt")
        assertTrue(injector.contains("private fun sysA11yUids(): List<Int>"))
        assertTrue(injector.contains("private fun a11yBoost(on: Boolean, quiet: Boolean = false): Boolean"))
        assertFalse(src("InjectArbiter.kt").contains("AccessibilityService"))
    }
}
