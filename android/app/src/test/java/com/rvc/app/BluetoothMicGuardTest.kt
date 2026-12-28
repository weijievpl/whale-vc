/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.HotPathSignals
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-130：连着蓝牙、不在通话时手机麦克风被占住（全零），要尽快重新接管并说清楚；其余情况不乱动手。 */
class BluetoothMicGuardTest {
    private val headset = InputCandidate(id = 31, type = 7, isSource = true)
    private val nothing = scene()
    private val linkOn = scene(sco = true)

    private fun scene(inCall: Boolean = false, silenced: Boolean = false, routed: Int? = null, call: Int? = null, sco: Boolean = false) =
        BluetoothMicGuard.sceneOf(inCall, silenced, routed, call, sco)

    private fun guard(noiseGated: Boolean = false, connected: Boolean = true) = BluetoothMicGuard().apply {
        onInputOpened(noiseGated)
        if (connected) onDevicesAdded(listOf(headset))
    }

    /** 按 20 毫秒一块往下走。[plan] = 全零与否、持续多久；返回什么时候做了什么。每块之后聚块线程查一次现场。 */
    private fun run(g: BluetoothMicGuard, plan: List<Pair<Boolean, Int>>, noiseGated: Boolean = false, look: (Int) -> Int = { nothing }): List<Pair<Int, BluetoothMicGuard.Step>> {
        val out = mutableListOf<Pair<Int, BluetoothMicGuard.Step>>()
        var t = 0
        for ((silent, ms) in plan) {
            repeat(ms / 20) {
                t += 20
                val step = g.onBlock(silent, 960)
                if (step != BluetoothMicGuard.Step.NONE) out += t to step
                if (step == BluetoothMicGuard.Step.RETAKE) g.onInputOpened(noiseGated)
                val ticket = g.lookTicket()
                if (ticket != 0) g.answer(ticket, look(t))
            }
        }
        return out
    }

    private val retake = BluetoothMicGuard.Step.RETAKE
    private val tell = BluetoothMicGuard.Step.TELL

    @Test
    fun aDeadMicIsRetakenWithinASecondAndExplainedBeforeTheFuse() {
        val g = guard()
        assertFalse(g.phoneMicOnly)
        val steps = run(g, listOf(true to 60_000))
        assertEquals("0.6 秒没声音就重新接管，试两次，再说清楚，只说一遍", listOf(620 to retake, 1_840 to retake, 3_060 to tell), steps)
        assertTrue("都赶在 5 秒全零熔断之前", steps.all { it.first < InputDeadFuse.DEFAULT_LIMIT_BLOCKS * 20 })
        assertTrue("之后再开录音都指定手机麦克风", g.phoneMicOnly)
        assertTrue(g.suspect)
    }

    @Test
    fun soundAfterRetakingEndsTheEpisode() {
        val g = guard()
        assertEquals(listOf(620 to retake), run(g, listOf(true to 1_000, false to 600, true to 20_000)))
        assertFalse(g.suspect)
        // 只冒出一声杂音不算恢复：接着重试、接着提醒。
        val blip = run(guard(), listOf(true to 1_000, false to 20, true to 1_500, false to 20, true to 10_000))
        assertEquals(listOf(retake, retake, tell), blip.map { it.second })
    }

    @Test
    fun nothingHappensWithoutABluetoothMicrophone() {
        val g = guard(connected = false)
        g.onDevicesAdded(listOf(InputCandidate(9, 8, isSource = false), InputCandidate(15, 15, isSource = true)))
        assertTrue(run(g, listOf(true to 600_000)).isEmpty())
        assertEquals("连现场都不去看", 0, g.lookTicket())
        g.onDevicesAdded(listOf(headset))
        assertEquals("蓝牙一连上就开始算", listOf(620 to retake), run(g, listOf(true to 1_000)))
        g.onDevicesRemoved(listOf(headset))
        assertTrue("断开就停手", run(g, listOf(true to 10_000)).isEmpty())
    }

    @Test
    fun callsMutedRecordingsAndWiredMicrophonesAreLeftAlone() {
        val long = listOf(true to 60_000)
        assertTrue("通话时蓝牙该用它自己的麦克风", run(guard(), long) { scene(inCall = true, sco = true) }.isEmpty())
        assertTrue("别的 App 在录，重开也没用", run(guard(), long) { scene(silenced = true, sco = true) }.isEmpty())
        for (wired in listOf(3, 11, 22)) {
            assertTrue("耳麦按了静音，不能替用户切到手机麦克风", run(guard(), long) { scene(routed = wired, sco = true) }.isEmpty())
        }
        val hungUp = run(guard(), listOf(true to 6_000)) { t -> scene(inCall = t < 5_000) }
        assertEquals("挂断后一秒内接管", listOf(5_720 to retake), hungUp)
    }

    @Test
    fun quietRoomsAndPausesAreNotMistakenForALockedMicrophone() {
        assertTrue("自带降噪的录音源，安静时本来就全零", run(guard(noiseGated = true), listOf(true to 60_000), noiseGated = true).isEmpty())
        val speech = List(100) { listOf(false to 1_000, true to 1_900) }.flatten()
        assertTrue("说话的停顿", run(guard(), speech).isEmpty())
        val longPauses = List(100) { listOf(false to 1_000, true to 4_000) }.flatten()
        assertEquals("全零太久又没有旁证：每次连上蓝牙只猜一回", listOf(4_040 to retake), run(guard(), longPauses))
    }

    @Test
    fun anOpenBluetoothCallLinkIsProofEnough() {
        assertEquals(620 to retake, run(guard(noiseGated = true), listOf(true to 1_000), noiseGated = true) { linkOn }.single())
        val midSentence = run(guard(), listOf(false to 3_000, true to 3_000)) { linkOn }
        assertEquals("说着话被占住：停 2 秒就接管", listOf(5_020 to retake), midSentence)
        assertEquals("三种旁证等价", setOf(linkOn), setOf(scene(call = 7), scene(call = 26), scene(routed = 7)))
        assertEquals("手机自己的麦克风和听筒不算", nothing, scene(routed = 15, call = 1))
    }

    @Test
    fun reconnectingStartsOverAndAFlakyDeviceIsCapped() {
        val g = guard()
        assertEquals(3, run(g, listOf(true to 10_000)).size)
        g.onDevicesRemoved(listOf(headset))
        g.onDevicesAdded(listOf(headset.copy(id = 44)))
        assertEquals("换个设备重新来过", 3, run(g, listOf(true to 10_000)).size)
        val flaky = run(guard(), List(50) { listOf(true to 5_000, false to 1_000) }.flatten()) { linkOn }
        assertEquals("时好时坏也不会没完没了", BluetoothMicGuard.MAX_RETAKES_PER_CONNECT, flaky.count { it.second == retake })
    }

    @Test
    fun aLateAnswerFromAnEarlierLookIsNotUsed() {
        val g = guard()
        repeat(30) { g.onBlock(true, 960) }
        val first = g.lookTicket()
        assertTrue(first != 0)
        // 还没查完就出声了，随后又没声音：旧的那次结果不能拿来当现在的现场。
        g.onBlock(false, 960)
        repeat(30) { g.onBlock(true, 960) }
        val second = g.lookTicket()
        assertTrue(second != first)
        g.answer(first, nothing)
        assertEquals(BluetoothMicGuard.Step.NONE, g.onBlock(true, 960))
        g.answer(second, nothing)
        assertEquals(retake, g.onBlock(true, 960))
    }

    @Test
    fun messagesSayWhatHappenedAndWhatToDo() {
        assertEquals(NoticeTone.INFO, NoticePolicy.classify(BluetoothMicGuard.RETAKE_TEXT))
        for (text in listOf(BluetoothMicGuard.STILL_SILENT_TEXT, BluetoothMicGuard.FUSE_REASON)) {
            assertEquals(text, NoticeTone.ERROR, NoticePolicy.classify(text))
            assertTrue(text, text.contains("断开蓝牙") && text.contains("通话音频"))
        }
        assertTrue("没法百分百断定，不能说死", BluetoothMicGuard.STILL_SILENT_TEXT.contains("可能"))
    }

    @Test
    fun theCaptureThreadOnlyCountsAndNeverAsksTheSystem() {
        val g = guard()
        repeat(30) { HotPathSignals.allocatedBytes() }
        repeat(2_000) { g.onBlock(it % 200 < 150, 960) }
        val before = HotPathSignals.allocatedBytes()
        repeat(20_000) { g.onBlock(it % 200 < 150, 960) }
        assertEquals("采集线程每块零分配", 0L, (HotPathSignals.allocatedBytes() - before) / 20_000)

        val preview = File("src/main/java/com/rvc/app/AppAudioPreview.kt").readText().replace("\r\n", "\n")
        val capture = preview.substringAfter("val capture = Thread({").substringBefore("val playback = Thread({")
        for (query in listOf("getSystemService", "communicationDevice", "isBluetoothScoOn", "activeRecordingConfiguration", "lookAtSilentMic(", "bluetoothMic.answer(")) {
            assertFalse("采集线程不得查系统：$query", capture.contains(query))
        }
        val fuse = capture.indexOf("inputDeadFuse.onBlock(")
        val watch = capture.indexOf("bluetoothMic.onBlock(isSilent = pk < 1e-4, samples = n)")
        val replay = capture.indexOf("if (replayHold.active()) {")
        assertTrue("看的是真实输入，不是回听时填的零", fuse in 0 until watch && watch < replay)
        val hopLoop = preview.substringAfter("onStatus(\"三线程原生音频管线已启动\")").substringBefore("private fun signalTripleFatal(")
        assertTrue(hopLoop.contains("if (lookTicket != 0) bluetoothMic.answer(lookTicket, lookAtSilentMic(context, activeLocalRecRef.get()?.live))"))
        assertTrue(preview.contains("if (bluetoothMic.phoneMicOnly) openRecoveryRecord() else openRecordOn(preferredInput)"))
        assertTrue(preview.contains("if (bluetoothMic.phoneMicOnly) -1 else selectedCaptureId,"))
        val policy = File("src/main/java/com/rvc/app/BluetoothMicGuard.kt").readText()
        assertFalse(policy.contains("import android.") || policy.contains("synchronized"))
    }
}
