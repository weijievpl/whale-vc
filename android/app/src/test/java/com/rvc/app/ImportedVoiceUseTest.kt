/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.NativeHotSwapState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-197：「使用此音色」。没在变声只是选中；在变声先问，真换成了才算数，换不成就放回原来那个。 */
class ImportedVoiceUseTest {
    /** 一部假手机：参数跟着音色走，换音色走到哪由测试说了算。 */
    private class FakePhone : ImportedVoiceUse.Phone {
        override var live = false
        override var current: String? = "old"
        val states = MutableStateFlow<NativeHotSwapState>(NativeHotSwapState.Idle)
        val keys = mapOf("old" to 5, "new" to 0, "other" to 3)
        var key = 5
        var refuse = false
        var gone: String? = null
        var swaps = 0
        var stops = 0
        val used = ArrayList<String>()
        lateinit var failed: (String) -> Unit

        override fun choose(id: String): String? = gone ?: null.also { putBack(id) }

        override fun swap(id: String, failed: (String) -> Unit): ImportedVoiceUse.Swap? {
            if (refuse) return null
            swaps++
            this.failed = failed
            states.value = NativeHotSwapState.Loading("dir-$id")
            return ImportedVoiceUse.Swap("dir-$id", states)
        }

        override fun putBack(id: String?) {
            current = id
            key = keys[id] ?: 0
        }

        override fun stop() {
            stops++
            live = false
        }

        override fun used(id: String) {
            used += id
        }

        val said = ArrayList<String>()

        override fun say(text: String) {
            said += text
        }
    }

    private val phone = FakePhone()

    private fun run(test: suspend (ImportedVoiceUse) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            test(ImportedVoiceUse(scope, phone, waitMs = 400))
        } finally {
            scope.cancel()
        }
    }

    private suspend fun ImportedVoiceUse.settle() = withTimeout(5_000) { while (step.value.switching != null) delay(1) }

    /** 正在变声，点了使用，也点了头，那边已经在装了。 */
    private suspend fun ImportedVoiceUse.begin() {
        phone.live = true
        use("new")
        confirm()
        withTimeout(5_000) { while (phone.states.value !is NativeHotSwapState.Loading) delay(1) }
    }

    @Test fun whenIdleItIsOnlySelected() = run { use ->
        use.use("new")
        assertEquals("new", phone.current)
        assertEquals("参数换成它自己的", 0, phone.key)
        assertEquals(listOf("new"), phone.used)
        assertEquals("不开变声，也没有东西要换", listOf(false, 0), listOf(phone.live, phone.swaps))
        assertEquals(ImportedVoiceUse.Step(), use.step.value)
        use.use("new")
        assertEquals("已经选着它了，再点没有动静", listOf("new"), phone.used)
    }

    @Test fun whileTalkingItAsksFirst() = run { use ->
        phone.live = true
        use.use("new")
        assertEquals("new", use.step.value.asking)
        assertEquals("还没点头，什么都没动", listOf("old", 5, 0), listOf(phone.current, phone.key, phone.swaps))
        use.cancel()
        assertEquals(ImportedVoiceUse.Step(), use.step.value)
        assertEquals("old", phone.current)
        use.confirm()
        delay(5)
        assertEquals("已经说了不换，迟到的一下不算", 0, phone.swaps)
    }

    @Test fun itCountsOnlyOnceTheNewVoiceIsReallyOut() = run { use ->
        use.begin()
        use.confirm()
        use.use("other")
        assertEquals("new", use.step.value.switching)
        assertTrue("接下请求不等于换好了", phone.used.isEmpty())
        phone.states.value = NativeHotSwapState.Applied("dir-new")
        use.settle()
        assertEquals(listOf("new"), phone.used)
        assertEquals("只换一次，也没停过", listOf(1, 0), listOf(phone.swaps, phone.stops))
        assertEquals(ImportedVoiceUse.Step(), use.step.value)
    }

    @Test fun aRefusedSwapPutsEverythingBack() = run { use ->
        phone.live = true
        phone.refuse = true
        use.use("new")
        use.confirm()
        use.settle()
        assertEquals(listOf("old", 5), listOf(phone.current, phone.key))
        assertEquals("现在换不过去，还是原来的音色", use.step.value.said)
        assertEquals("变声没断过", listOf(true, 0), listOf(phone.live, phone.stops))
        assertTrue(phone.used.isEmpty())
    }

    @Test fun aFailedSwapSaysTheVoiceChangerStoppedAndNeverRestartsIt() = run { use ->
        use.begin()
        phone.states.value = NativeHotSwapState.Fallback("dir-new", "模型文件打不开")
        phone.failed("模型文件打不开")
        use.settle()
        assertEquals("换音色失败：模型文件打不开；变声已停止，请重新开启", use.step.value.said)
        assertEquals(listOf("old", 5), listOf(phone.current, phone.key))
        assertEquals("停得干净，不自己重开", listOf(false, 1, 1), listOf(phone.live, phone.stops, phone.swaps))
        use.forget()
        assertNull("下一张卡上不再摆着这句", use.step.value.said)
    }

    @Test fun closingTheCardMidwayStillTellsYouItFailed() = run { use ->
        use.begin()
        use.forget()
        assertEquals("关了卡，换音色接着走", "new", use.step.value.switching)
        phone.states.value = NativeHotSwapState.Fallback("dir-new", "模型文件打不开")
        phone.failed("模型文件打不开")
        use.settle()
        assertEquals(listOf("换音色失败：模型文件打不开；变声已停止，请重新开启"), phone.said)
        assertNull("不留到下一张卡上", use.step.value.said)
        assertEquals("old", phone.current)
        use.begin()
        phone.states.value = NativeHotSwapState.Applied("dir-new")
        use.settle()
        assertEquals("换成了就不用多说", 1, phone.said.size)
    }

    @Test fun theReasonMayArriveAfterItHasAlreadyStopped() = run { use ->
        use.begin()
        phone.states.value = NativeHotSwapState.Idle
        delay(5)
        assertEquals("new", use.step.value.switching)
        phone.failed("模型文件打不开")
        use.settle()
        assertTrue(use.step.value.said!!.startsWith("换音色失败：模型文件打不开"))
        assertEquals("old", phone.current)
    }

    @Test fun pickingAnotherVoiceMeanwhileWins() = run { use ->
        use.begin()
        phone.putBack("other")
        phone.states.value = NativeHotSwapState.Loading("dir-other")
        use.settle()
        assertEquals("后来选的说了算，不去动它", listOf("other", 3, 0), listOf(phone.current, phone.key, phone.stops))
        assertNull(use.step.value.said)
        assertTrue(phone.used.isEmpty())
    }

    /** 这次没换成的消息来得晚，人已经换成别的在用了：不能拿旧的失败去停新的。 */
    @Test fun aLateFailureNeverStopsTheVoicePickedAfterIt() = run { use ->
        use.begin()
        phone.states.value = NativeHotSwapState.Fallback("dir-new", "模型文件打不开")
        delay(5)
        phone.putBack("other")
        phone.states.value = NativeHotSwapState.Applied("dir-other")
        use.settle()
        assertEquals(listOf("other", 3), listOf(phone.current, phone.key))
        assertEquals("变声没断", listOf(true, 0), listOf(phone.live, phone.stops))
        assertNull(use.step.value.said)
    }

    @Test fun stoppingByHandIsNotAFailure() = run { use ->
        use.begin()
        phone.live = false
        phone.states.value = NativeHotSwapState.Idle
        use.settle()
        assertNull(use.step.value.said)
        assertEquals("选的还是它，下次开变声就用它", listOf("new", 0), listOf(phone.current, phone.stops))
    }

    @Test fun aVoiceThatCannotBeUsedSaysWhy() = run { use ->
        phone.gone = "未找到这个音色，可能已经被删除"
        use.use("new")
        assertEquals("未找到这个音色，可能已经被删除", use.step.value.said)
        assertEquals("old", phone.current)
        use.forget()
        phone.live = true
        use.use("new")
        use.confirm()
        assertEquals("未找到这个音色，可能已经被删除", use.step.value.said)
        assertEquals(listOf(0, 0), listOf(phone.swaps, phone.stops))
    }

    @Test fun ifItStoppedWhileAskingItIsJustSelected() = run { use ->
        phone.live = true
        use.use("new")
        phone.live = false
        use.confirm()
        assertEquals(listOf("new", 0), listOf(phone.current, phone.swaps))
        assertEquals(listOf("new"), phone.used)
    }
}
