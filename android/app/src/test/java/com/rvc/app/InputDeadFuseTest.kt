package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 采集侧「麦克风连续 5 秒全零」熔断：只按同一代注入会话计数（生产类 [InputDeadFuse]）。 */
class InputDeadFuseTest {
    @Test fun zerosAccumulatedWhileInjectionWasDownNeverFireOnTheNextSession() {
        val fuse = InputDeadFuse(250)
        // 注入被拆期间，本地 AudioRecord 被前台抖音静音：旧实现这里已攒满 1000 个全零块。
        repeat(1_000) { assertFalse(fuse.onBlock(silent = true, injectGen = 0)) }
        // 仲裁器刚建好新一代注入：旧实现第一块就熔断，新会话连 shell 并发麦都来不及起来。
        repeat(249) { assertFalse("新会话必须重新计满 5 秒", fuse.onBlock(silent = true, injectGen = 7)) }
        assertTrue(fuse.onBlock(silent = true, injectGen = 7))
    }

    @Test fun firesExactlyOncePerGeneration() {
        val fuse = InputDeadFuse(250)
        var fired = 0
        repeat(600) { if (fuse.onBlock(silent = true, injectGen = 3)) fired++ }
        assertEquals(1, fired)
        assertEquals(250, fuse.consecutiveSilentBlocks)
    }

    @Test fun anyAudibleBlockResetsTheBudget() {
        val fuse = InputDeadFuse(250)
        repeat(249) { assertFalse(fuse.onBlock(silent = true, injectGen = 3)) }
        assertFalse(fuse.onBlock(silent = false, injectGen = 3))
        repeat(249) { assertFalse(fuse.onBlock(silent = true, injectGen = 3)) }
        assertTrue(fuse.onBlock(silent = true, injectGen = 3))
    }

    @Test fun replacementGenerationGetsAFreshBudgetAndCanFireAgain() {
        val fuse = InputDeadFuse(250)
        repeat(250) { fuse.onBlock(silent = true, injectGen = 3) }
        repeat(249) { assertFalse(fuse.onBlock(silent = true, injectGen = 4)) }
        assertTrue(fuse.onBlock(silent = true, injectGen = 4))
    }

    /** T-196：变声暂停着，用户要的就是安静。麦克风这时读到全零，不能把通道关掉让对方听到原声。 */
    @Test fun aPausedVoiceNeverTripsItAndTheCountStartsOverAfterwards() {
        val fuse = InputDeadFuse(250)
        repeat(249) { assertFalse(fuse.onBlock(silent = true, injectGen = 3)) }
        fuse.held = true
        repeat(10_000) { assertFalse(fuse.onBlock(silent = true, injectGen = 3)) }
        fuse.held = false
        repeat(249) { assertFalse("恢复以后重新数满 5 秒", fuse.onBlock(silent = true, injectGen = 3)) }
        assertTrue("真的坏了照样管", fuse.onBlock(silent = true, injectGen = 3))
    }

    /** T-198：被系统冻住之前数到一半的，放开以后不接着数。 */
    @Test fun blocksCountedBeforeAFreezeDoNotCarryOver() {
        val fuse = InputDeadFuse(250)
        repeat(249) { assertFalse(fuse.onBlock(silent = true, injectGen = 3)) }
        fuse.thawed()
        repeat(249) { assertFalse(fuse.onBlock(silent = true, injectGen = 3)) }
        assertTrue("麦克风真的坏了照样管", fuse.onBlock(silent = true, injectGen = 3))
        fuse.thawed()
        repeat(1_000) { assertFalse("同一代只关一次", fuse.onBlock(silent = true, injectGen = 3)) }
    }

    @Test fun limitMustBePositive() {
        assertThrows(IllegalArgumentException::class.java) { InputDeadFuse(0) }
    }

    @Test fun releaseReasonsAreHonestAndNeverBlameHelperExit() {
        assertEquals("20ms × 250 = 5 秒", 250, InputDeadFuse.DEFAULT_LIMIT_BLOCKS)
        assertTrue(InputDeadFuse.INPUT_DEAD_REASON.contains("全零"))
        assertFalse(InputDeadFuse.INPUT_DEAD_REASON.contains("helper"))
        assertFalse(InputDeadFuse.ENGINE_STARVE_REASON.contains("helper"))
    }
}
