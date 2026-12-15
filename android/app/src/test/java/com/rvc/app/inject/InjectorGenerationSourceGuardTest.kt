package com.rvc.app.inject

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PR-D3A 源码守卫：迟到的旧代际操作（cycle / rebuild / 推流线程）只能回收自己局部持有的对象，
 * 共享 policy/mixObj/track 与终态字段只能在 genLock 内按令牌摘取或发布。
 */
class InjectorGenerationSourceGuardTest {
    private val service: String by lazy {
        val rel = "com/rvc/app/inject/WhaleInjectorService.kt"
        File("src/main/java/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/$rel").readText() }
    }

    private fun fn(name: String, until: String): String =
        service.substringAfter("private fun $name(").substringBefore(until)

    @Test fun staleCycleBranchNeverTouchesSharedState() {
        val cycle = fn("cyclePolicy", "// ------------------------------------------------------------ 纯 PUSH 主循环")
        val afterBuild = cycle.substringAfter("buildAndRegister(targetUids, c, m, armPresets, token)")
            .substringBefore("slog('W', \"重新接管第")
        assertTrue(afterBuild.contains("CycleBuildOutcome.EXIT_UNTOUCHED -> return@Thread"))
        for (forbidden in listOf("unregister", "track?.", "track = null", "policy = null", "detachSharedLocked", "running = false", "lastError")) {
            assertFalse("stale branch must not contain $forbidden", afterBuild.contains(forbidden))
        }
    }

    @Test fun cycleTouchesSharedStateOnlyThroughTokenCheckedDetach() {
        val cycle = fn("cyclePolicy", "// ------------------------------------------------------------ 纯 PUSH 主循环")
        val detaches = Regex("detachSharedLocked\\(\\)").findAll(cycle).count()
        val guarded = Regex("if \\(isCurrentCycleLocked\\(token\\)\\) detachSharedLocked\\(\\) else null").findAll(cycle).count()
        assertEquals(2, detaches)
        assertEquals(detaches, guarded)
        assertTrue(cycle.contains("if (isCurrentCycleLocked(token)) { lastError = finalErr; running = false; true } else false"))
        assertFalse(cycle.contains("track = null"))
        // 不再存在直接读写共享 policy 的裸 unregister()。
        assertFalse(service.contains("private fun unregister()"))
        assertFalse(Regex("[^.\\w]unregister\\(\\)").containsMatchIn(service))
    }

    @Test fun buildAndRegisterCleansOnlyLocallyOwnedObjects() {
        val build = fn("buildAndRegister", "/** cycle 令牌是否仍是当前会话的当前 cycle")
        val catchBlock = build.substringAfter("} catch (e: Throwable) {")
        assertTrue(catchBlock.contains("localPol?.let { unregisterPolicyObject(audioManager, it) }"))
        assertTrue(catchBlock.contains("localTrack?.let"))
        assertFalse(catchBlock.contains("detachSharedLocked"))
        assertFalse(catchBlock.contains("policy = null"))
        assertTrue(build.contains("val committed = synchronized(genLock)"))
        assertTrue(build.contains("scopeAll = newScopeAll"))
        assertFalse("范围标志不得在发布前写共享字段", build.contains("scopeAll = uids.isEmpty()"))
    }

    @Test fun pushThreadIsSingleWriterPerGeneration() {
        assertTrue(service.contains("liveLoop(workerGen)"))
        assertTrue(service.contains("while (running && armGen == gen)"))
        assertTrue(service.contains("if (gen != armGen) return false"))
        assertTrue(service.contains("if (running && armGen == gen) disarmIfCurrent(gen, \"liveLoop 结束\")"))
        assertFalse(service.contains("if (running) disarm(\"liveLoop 结束\")"))
        val writeOut = fn("writeOut", "/** 卡住时的现场")
        assertTrue(writeOut.contains("if (expectedArmGen != armGen) return false"))
        assertTrue(writeOut.contains("WRITE_BLOCKING"))
    }

    @Test fun disarmRetiresFirstStopsBeforeJoinAndReleasesAfter() {
        val disarm = fn("disarm", "/** 推流线程退出时调用")
        val retire = disarm.indexOf("retireOpsLocked()")
        val stop = disarm.indexOf("runCatching { it.stop() }")
        val join = disarm.indexOf("w.join(500)")
        val release = disarm.indexOf("runCatching { it.release() }")
        assertTrue(retire in 0 until stop)
        assertTrue("stop 必须先于 join，打断 WRITE_BLOCKING", stop < join)
        assertTrue("release 必须在 join 之后", join < release)
        assertTrue(disarm.contains("synchronized(genLock) { detachSharedLocked() }"))
    }

    @Test fun rebuildClearsItsFlagOnEveryExitAndReadsPolicyUnderToken() {
        val rebuild = fn("rebuildTrack", "/** 必须持有 [genLock]")
        assertTrue(rebuild.contains("} finally {"))
        assertTrue(rebuild.contains("fresh?.let { runCatching { it.stop() }; runCatching { it.release() } }"))
        assertTrue(rebuild.contains("if (!isCurrentRebuildLocked(token)) null else policy?.let"))
        assertFalse("runCatching 内的 return 会跳过标志清理", rebuild.contains("runCatching {\n        val pol"))
        val timed = fn("rebuildTrackTimed", "/** 同步重建注入轨道")
        assertTrue(timed.contains("InjectorOpToken(armGen, activeRebuildId)"))
    }

    @Test fun generationLockIsSeparateFromServiceMonitorAndKeepsWechatA11yBoost() {
        assertFalse("代际锁不得再借用 this（disarm 持 this join 推流线程）", service.contains("synchronized(this)"))
        assertTrue(service.contains("private val genLock = Any()"))
        val guard = service.substringAfter("private fun guardCleanup(").substringBefore("fun guardExit(")
        assertTrue(guard.contains("retireOpsLocked()"))
        assertTrue(guard.contains("releaseDetached(detached)"))
        assertTrue(service.contains("private fun sysA11yUids()"))
        assertTrue(service.contains("private fun a11yBoost("))
    }
}
