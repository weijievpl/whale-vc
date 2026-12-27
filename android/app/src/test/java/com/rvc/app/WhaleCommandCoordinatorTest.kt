package com.rvc.app

import com.rvc.app.island.IslandCommand
import com.rvc.app.island.IslandStateBus
import com.rvc.app.ui.design.WhaleTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhaleCommandCoordinatorTest {
    @Test fun offToggleEngineRequestsRunning() = assertEquals(EngineMode.RUNNING, EngineModePolicy.targetFor(IslandCommand.ToggleEngine, EngineMode.OFF))
    @Test fun previewToggleEngineRequestsOff() = assertEquals(EngineMode.OFF, EngineModePolicy.targetFor(IslandCommand.ToggleEngine, EngineMode.PREVIEW))
    @Test fun explicitStopAlwaysRequestsOff() = assertEquals(EngineMode.OFF, EngineModePolicy.targetFor(IslandCommand.StopEngine, EngineMode.BYPASS))
    @Test fun injectingToggleEngineRequestsOff() = assertEquals(EngineMode.OFF, EngineModePolicy.targetFor(IslandCommand.ToggleEngine, EngineMode.INJECTING))
    @Test fun bypassToggleEngineRequestsRunning() = assertEquals(EngineMode.RUNNING, EngineModePolicy.targetFor(IslandCommand.ToggleEngine, EngineMode.BYPASS))
    @Test fun offToggleBypassRequestsBypass() = assertEquals(EngineMode.BYPASS, EngineModePolicy.targetFor(IslandCommand.ToggleBypass, EngineMode.OFF))
    @Test fun bypassToggleBypassRequestsRunning() = assertEquals(EngineMode.RUNNING, EngineModePolicy.targetFor(IslandCommand.ToggleBypass, EngineMode.BYPASS))
    @Test fun visualCommandsDoNotChangeEngineTarget() = assertEquals(null, EngineModePolicy.targetFor(IslandCommand.ToggleExpand, EngineMode.OFF))
    @Test fun offProjectionIsNotRunning() {
        assertEquals(EngineMode.OFF, EngineModePolicy.project(false, false, false))
    }
    @Test fun previewProjectionHasNoInjection() {
        assertEquals(EngineMode.PREVIEW, EngineModePolicy.project(true, false, false))
    }
    @Test fun injectingProjectionWinsOverPreview() {
        assertEquals(EngineMode.INJECTING, EngineModePolicy.project(true, true, false))
    }
    @Test fun bypassProjectionWinsOverRuntimeFlags() {
        assertEquals(EngineMode.INJECTING, EngineModePolicy.project(true, true, true))
        assertEquals(EngineMode.PREVIEW, EngineModePolicy.project(true, false, true))
        assertEquals(EngineMode.BYPASS, EngineModePolicy.project(false, false, true))
    }
    @Test fun earbackAndVoiceCommandsAreNotEngineTransitions() {
        assertFalse(EngineModePolicy.targetFor(IslandCommand.SetEarbackEnabled(true), EngineMode.INJECTING) != null)
        assertTrue(EngineModePolicy.targetFor(IslandCommand.SelectVoice("role"), EngineMode.INJECTING) == null)
    }

    // ---- T-120：岛上点了启动 / 停止之后，状态必须有着落 ----

    private class Fake(private val run: () -> Boolean) : WhaleCommandCoordinator.Backend {
        override fun execute(command: IslandCommand, targetMode: EngineMode?): Boolean = run()
    }

    /** 协调器和总线是进程级单例：用完恢复成待命，不影响别的测试。 */
    private fun withBackend(run: () -> Boolean, check: () -> Unit) {
        val backend = Fake(run)
        WhaleCommandCoordinator.attachPrimary(backend)
        try {
            check()
        } finally {
            WhaleCommandCoordinator.detachPrimary(backend)
            WhaleCommandCoordinator.syncRuntime(engineRunning = false, injectRunning = false, bypass = false)
            IslandStateBus.update { it.copy(notice = null) }
        }
    }

    @Test fun startingIsShownWhileTheBackendWorks() {
        val seen = mutableListOf<EngineMode>()
        withBackend({ seen += WhaleCommandCoordinator.currentMode(); true }) {
            assertTrue(WhaleCommandCoordinator.dispatch(IslandCommand.ToggleEngine))
            assertEquals("后端动手之前就已经是「正在启动」", listOf(EngineMode.STARTING), seen)
            assertEquals("正在启动变声…", IslandStateBus.snapshot.value.runtimeStatus)
        }
    }

    /** 没选角色之类当场就知道启动不了：后端报回来的「没成」不能再被「正在启动」盖掉。 */
    @Test fun anImmediateFailureIsNotOverwrittenByStarting() {
        withBackend({ WhaleCommandCoordinator.startFailed(); true }) {
            WhaleCommandCoordinator.dispatch(IslandCommand.ToggleEngine)
            assertEquals(EngineMode.OFF, WhaleCommandCoordinator.currentMode())
            val island = IslandStateBus.snapshot.value
            assertEquals("鲸变已就绪", island.runtimeStatus)
            assertFalse(island.engineRunning)
            assertEquals("没能开始变声，打开鲸变看原因", island.notice?.text)
        }
    }

    @Test fun aRuntimeInterruptionIsNotCalledAFailedStart() {
        withBackend({ true }) {
            WhaleCommandCoordinator.syncRuntime(engineRunning = true, injectRunning = true)
            WhaleCommandCoordinator.startFailed(starting = false)
            assertEquals(EngineMode.OFF, WhaleCommandCoordinator.currentMode())
            assertEquals("变声中断了，打开鲸变看原因", IslandStateBus.snapshot.value.notice?.text)
        }
    }

    /** 人在微信里只看得到灵动岛：变声开着、对方却听不到时，岛上不能还写「变声运行中」。 */
    @Test fun theIslandSaysWhenOthersCannotHearTheVoice() {
        withBackend({ true }) {
            fun words() = IslandStateBus.snapshot.value.runtimeStatus
            try {
                val broken = MicCheck.Verdict(MicCheck.Reach.BROKEN, "", "", brief = "通道断了")
                WhaleCommandCoordinator.syncRuntime(engineRunning = true, injectRunning = true)
                WhaleCommandCoordinator.reportReach(broken)
                assertEquals("通道断了", IslandStateBus.snapshot.value.notice?.text)
                WhaleCommandCoordinator.syncRuntime(engineRunning = true, injectRunning = false)
                assertEquals("提示过期后还写着", "通道断了", words())
                val seq = IslandStateBus.snapshot.value.notice?.seq
                WhaleCommandCoordinator.reportReach(broken.copy(detail = "原因更新了"))
                assertEquals("一直断着不反复弹", seq, IslandStateBus.snapshot.value.notice?.seq)
                assertEquals("岛上的点跟着变红", WhaleTone.DANGER, IslandStateBus.snapshot.value.lamp)
                WhaleCommandCoordinator.reportReach(MicCheck.Verdict(MicCheck.Reach.SENDING, "正向微信送声", ""))
                assertEquals("好了就说送给了谁", "正向微信送声", words())
                assertEquals(WhaleTone.OK, IslandStateBus.snapshot.value.lamp)
                WhaleCommandCoordinator.syncRuntime(engineRunning = true, injectRunning = true)
                WhaleCommandCoordinator.reportReach(null)
                assertEquals("通道开着但没查清：不说已开，点是灰的", "变声运行中" to WhaleTone.NEUTRAL, words() to IslandStateBus.snapshot.value.lamp)
                WhaleCommandCoordinator.reportReach(broken)
                WhaleCommandCoordinator.syncRuntime(engineRunning = false, injectRunning = false)
                assertEquals("停了就不再说通道", "鲸变已就绪", words())
            } finally {
                WhaleCommandCoordinator.reportReach(null)
            }
        }
    }

    @Test fun aCommandNobodyHandlesLeavesTheModeAlone() {
        withBackend({ false }) {
            WhaleCommandCoordinator.syncRuntime(engineRunning = true, injectRunning = false)
            assertFalse(WhaleCommandCoordinator.dispatch(IslandCommand.ToggleEngine))
            assertEquals(EngineMode.PREVIEW, WhaleCommandCoordinator.currentMode())
            assertEquals("变声运行中", IslandStateBus.snapshot.value.runtimeStatus)
        }
    }
}
