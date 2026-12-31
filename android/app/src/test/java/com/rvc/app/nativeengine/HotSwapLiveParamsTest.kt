package com.rvc.app.nativeengine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审查 B01：运行中热切换角色时，新角色恢复出的移调 / 检索 / 保护 / 包络要与新生成器同一切换点生效，
 * 不能继续沿用旧角色的参数快照；加载期间用户又拖了滑块，则以用户为准。
 */
class HotSwapLiveParamsTest {
    private fun src(rel: String): String =
        File("src/main/java/com/rvc/app/$rel").let { if (it.exists()) it.readText() else File("android/app/src/main/java/com/rvc/app/$rel").readText() }
            .replace("\r\n", "\n")

    private val oldRole = LiveVoiceParams.clamped(10f, 0.5f, 0.4f, 0.33f)
    private val newRole = LiveVoiceParams.clamped(0f, 0.3f, 0.5f, 0.33f)
    private fun board() = RoleVoiceBoard { _, _ -> null }

    @Test fun swapPublishesTheNewRoleParamsWhenNobodyChangedThemMeanwhile() {
        val board = board()
        val a = board.start("A", oldRole, null, null)
        val b = board.request("B", newRole, null)
        assertSame("加载期间旧角色照旧", oldRole, a.value.params)
        board.activate(b)
        assertSame(newRole, b.value.params)
    }

    @Test fun userSliderDuringLoadingWinsOverTheStaleSwapRequest() {
        val board = board()
        val a = board.start("A", oldRole, null, null)
        val b = board.request("B", newRole, null)
        val userMoved = LiveVoiceParams.clamped(3f, 0.3f, 0.5f, 0.33f)
        assertTrue(board.updateParams("B", userMoved))
        assertSame("界面已经是新角色：滑块不改旧角色的声音", oldRole, a.value.params)
        board.activate(b)
        assertSame("加载期间用户改过参数，落地时不覆盖", userMoved, b.value.params)
    }

    @Test fun lastUserSnapshotWinsEvenWhenItsValuesEqualTheRequest() {
        val board = board()
        board.start("A", oldRole, null, null)
        val b = board.request("B", newRole, null)
        board.updateParams("B", LiveVoiceParams.clamped(5f, 0.3f, 0.5f, 0.33f))
        // 用户把参数拖回与请求时相同的数值：仍以最后一次操作为准。
        val back = LiveVoiceParams.clamped(0f, 0.3f, 0.5f, 0.33f)
        assertEquals(newRole, back)
        board.updateParams("B", back)
        board.activate(b)
        assertSame(back, b.value.params)
    }

    @Test fun hotSwapCarriesRestoredParamsFromViewModelToTheSwapPoint() {
        val vm = src("RvcViewModel.kt")
        val switch = vm.substringAfter("restoreParams(id)\n        if (AppAudioPreview.isRunning()) {").substringBefore("if (!accepted)")
        assertTrue("切换时把恢复出的参数随请求带下去", switch.contains("val restored = params()") &&
            switch.contains("requestNativeRoleHotSwap(selected.dir, restored)"))

        val preview = src("AppAudioPreview.kt").substringAfter("fun requestNativeRoleHotSwap(").substringBefore("\n    }\n")
        // T-116 P2-A1：请求同时带上本角色的音域快照（C2 / 参考音高 / 声纹），与参数一起冻结。
        assertTrue(preview.contains("engine.requestRoleHotSwap(roleDir, params, com.rvc.app.audio.PitchRangeSession.forRole(roleDir))"))

        val engine = src("nativeengine/NativeRvcEngine.kt")
        val request = engine.substringAfter("fun requestRoleHotSwap(").substringBefore("\n    }\n")
        assertTrue("新角色的取值写进待生效的那一格", request.contains("voice = voiceBoard.request(roleKey, params, range, weightsOf(targetRoleDir)),"))
        val load = engine.substringAfter("private fun loadGeneratorSession(").substringBefore("private fun ensureHotSwapCurrent(")
        assertTrue("快照跟着新生成器会话走", load.contains("voice = voice, serial = generatorSerial.incrementAndGet(),"))
        val apply = engine.substringAfter("private fun applyGeneratorSession(").substringBefore("\n    }\n")
        assertTrue("换生成器这一个指针，参数同时生效", apply.indexOf("activeGenerator = candidate") in 0 until apply.indexOf("voiceBoard.activate(candidate.voice)"))
        assertFalse("引擎里没有第二份参数", engine.contains("liveParams"))
    }
}
