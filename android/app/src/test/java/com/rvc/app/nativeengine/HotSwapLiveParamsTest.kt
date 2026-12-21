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

    @Test fun swapPublishesTheNewRoleParamsWhenNobodyChangedThemMeanwhile() {
        val cell = SnapshotCell(oldRole)
        val base = cell.value
        assertTrue(cell.replaceIfSame(base, newRole))
        assertSame(newRole, cell.value)
    }

    @Test fun userSliderDuringLoadingWinsOverTheStaleSwapRequest() {
        val cell = SnapshotCell(oldRole)
        val base = cell.value
        val userMoved = LiveVoiceParams.clamped(3f, 0.5f, 0.4f, 0.33f)
        cell.set(userMoved)
        assertFalse("加载期间用户改过参数，落地时不覆盖", cell.replaceIfSame(base, newRole))
        assertSame(userMoved, cell.value)
    }

    @Test fun replaceComparesSnapshotIdentityNotEquality() {
        val cell = SnapshotCell(oldRole)
        val base = cell.value
        // 用户把参数拖回与原来数值相同的新快照：仍视为用户操作过，不被旧请求覆盖。
        val sameValuesNewSnapshot = LiveVoiceParams.clamped(10f, 0.5f, 0.4f, 0.33f)
        assertEquals(base, sameValuesNewSnapshot)
        cell.set(sameValuesNewSnapshot)
        assertFalse(cell.replaceIfSame(base, newRole))
        assertSame(sameValuesNewSnapshot, cell.value)
    }

    @Test fun hotSwapCarriesRestoredParamsFromViewModelToTheSwapPoint() {
        val vm = src("RvcViewModel.kt")
        val switch = vm.substringAfter("restoreParams(id)\n        if (AppAudioPreview.isRunning()) {").substringBefore("if (!accepted)")
        assertTrue("切换时把恢复出的参数随请求带下去", switch.contains("val restored = params()") &&
            switch.contains("selected.dir, restored.key, restored.rms, restored.idx, restored.prot,"))

        val preview = src("AppAudioPreview.kt").substringAfter("fun requestNativeRoleHotSwap(").substringBefore("\n    }\n")
        // T-107 A1：请求同时带上声纹修订，目标角色的 D1 驱动按冻结快照预建。
        assertTrue(preview.contains("engine.requestRoleHotSwap(roleDir, params, profileRev)"))

        val engine = src("nativeengine/NativeRvcEngine.kt")
        val request = engine.substringAfter("fun requestRoleHotSwap(").substringBefore("\n    }\n")
        assertTrue("请求时记下当前快照作为基准", request.contains("paramsBase = params?.let { liveParams },"))
        val apply = engine.substringAfter("private fun applyGeneratorSession(").substringBefore("\n    }\n")
        val swapIdx = apply.indexOf("activeGenerator = candidate")
        val publishIdx = apply.indexOf("liveParamsCell.replaceIfSame(baseParams, nextParams)")
        assertTrue("参数与生成器在同一切换点发布", swapIdx >= 0 && publishIdx > swapIdx)
        assertFalse("特征线程仍只做一次无锁读", engine.contains("@Volatile private var liveParams"))
    }
}
