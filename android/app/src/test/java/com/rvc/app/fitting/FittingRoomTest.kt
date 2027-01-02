/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.fitting

import com.rvc.app.PreviewSession
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-135 试衣间：录一次，来回换着听；一次只做一件事，别处要用麦克风时让得干净。 */
class FittingRoomTest {
    private class FakeStage : FittingStage {
        val log = CopyOnWriteArrayList<String>()
        var refuse: String? = null
        var spoiled: Exception? = null
        var said = 1f
        /** 渲染到一半时要做的事。 */
        var during: (Look, cancelled: () -> Boolean) -> Unit = { _, _ -> }
        private val renders = AtomicInteger()
        val overlapped = AtomicInteger()

        override fun enter(): String? = refuse
        override fun leave() {
            if (renders.get() > 0) overlapped.incrementAndGet()
            log += "leave"
        }
        override fun warm(voice: String) { log += "warm $voice" }
        override fun record(onLevel: (Float) -> Unit, done: () -> Boolean): FloatArray {
            log += "record"
            repeat(10) { if (!done()) onLevel(0.1f) }
            return FloatArray(48_000) { said }
        }
        override fun tidy(raw: FloatArray): Take {
            log += "tidy"
            spoiled?.let { throw it }
            return Take(raw, raw.copyOf())
        }
        override fun pitchOf(take: Take): Float? = 110f
        override fun dress(take: Take, look: Look, into: FloatArray, cancelled: () -> Boolean, onReady: (Int) -> Unit) {
            if (renders.incrementAndGet() > 1) overlapped.incrementAndGet()
            log += "dress ${look.voice}${look.pitch}"
            try {
                spoiled?.let { throw it }
                during(look, cancelled)
                if (cancelled()) return
                into.fill(look.pitch.toFloat())
                onReady(into.size / 2)
                onReady(into.size)
            } finally {
                renders.decrementAndGet()
            }
        }
        override fun play(clip: Clip, cancelled: () -> Boolean, onPosition: (Float) -> Unit) {
            onPosition(1f)
            log += "play ${clip.samples[0].toInt()}"
        }

        fun count(prefix: String) = log.count { it.startsWith(prefix) }
    }

    private object Shelf : FittingShelf {
        override fun startingLook(voice: String, sampleHz: Float?) = Look.of(voice, if (sampleHz == null) 0 else 5, 0f, 0.3f, 0.33f, 1f)
        override fun matchingPitch(voice: String, sampleHz: Float?): Int? = if (voice == "b") null else 5
    }

    private fun room(stage: FakeStage, idleMs: Long = 60_000, scope: CoroutineContext = Dispatchers.Unconfined, background: CoroutineContext = EmptyCoroutineContext) =
        FittingRoom(CoroutineScope(scope), stage, Shelf, background, idleMs)

    private fun waitFor(what: String, true_: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!true_()) {
            assertTrue("等了十秒也没有：$what", System.nanoTime() < deadline)
            Thread.sleep(2)
        }
    }

    @Test fun afterRecordingYouHearTheVoiceRightAway() {
        val stage = FakeStage()
        val room = room(stage)
        room.record("a")
        assertEquals(listOf("record", "tidy", "dress a5", "play 5"), stage.log - "warm a")
        assertTrue("算之前引擎已经开好", stage.log.indexOf("warm a") in 0 until stage.log.indexOf("dress a5"))
        val shown = room.state.value
        assertEquals(FittingStep.READY, shown.step)
        assertEquals("起步的调按这段录音对准", 5, shown.look?.pitch)
        assertEquals(5, shown.matchingPitch)
        assertEquals(1f, shown.sample?.seconds)
        assertNull("算完、播完都收了", shown.percent ?: shown.sound)
        assertEquals(10, room.levels.count)
        room.playOriginal()
        assertEquals("原声一字不改", "play 1", stage.log.last())
    }

    /** 还缺文件或音色时先录下来，补齐之后同一段接着变，不用重说。 */
    @Test fun aTakeCanWaitForItsVoice() {
        val stage = FakeStage()
        val room = room(stage)
        room.record(null)
        assertEquals("不去开引擎", listOf("record", "tidy"), stage.log.toList())
        assertEquals(FittingStep.READY, room.state.value.step)
        assertNull(room.state.value.look)
        room.playOriginal()
        assertEquals("等的时候能先听原声", "play 1", stage.log.last())
        room.tryOn(room.lookOf("a"))
        assertEquals("音调照样按这段录音对准", 5, room.state.value.look?.pitch)
        assertEquals("没有再录一次", 1, stage.count("record"))
        assertEquals("play 5", stage.log.last())
    }

    @Test fun startingOverKeepsTheVoiceButNotTheTake() {
        val stage = FakeStage()
        val room = room(stage)
        room.record("b")
        room.forgetTake()
        assertEquals(FittingStep.EMPTY, room.state.value.step)
        assertEquals("b", room.state.value.look?.voice)
        assertNull(room.state.value.sample)
        assertEquals("自己不会去录，等人按下按钮", 1, stage.count("record"))
        room.playOriginal()
        assertEquals("旧录音已经没了", 1, stage.count("play"))
    }

    @Test fun comparingBackAndForthNeverRendersTwice() {
        val stage = FakeStage()
        val room = room(stage)
        room.record("a")
        room.tryOn(room.lookOf("b"))
        assertNull("这个音色没有参考音高", room.state.value.matchingPitch)
        room.tryOn(room.lookOf("a"))
        room.tryOn(room.lookOf("b"))
        assertEquals(2, stage.count("dress"))
        assertEquals(4, stage.count("play"))
        val higher = room.lookOf("a").copy(pitch = 7)
        room.tryOn(higher)
        assertEquals("动了参数才重算", 3, stage.count("dress"))
        assertEquals("调过的跟着音色走", higher, room.lookOf("a"))
        assertEquals("别的音色不受影响", 5, room.lookOf("b").pitch)
        assertEquals("引擎一直热着", 0, stage.count("leave"))
    }

    @Test fun aRefusalIsShownAndTheSampleStays() {
        val stage = FakeStage()
        val room = room(stage)
        room.record("a")
        stage.refuse = "正在实时变声"
        room.record("a")
        assertEquals("正在实时变声", room.state.value.message)
        assertNotNull(room.state.value.sample)
        assertEquals(FittingStep.READY, room.state.value.step)
        room.playOriginal()
        assertEquals("也不会在变声时放出声音", 1, stage.count("play"))
        stage.refuse = null
        room.tryOn(room.lookOf("b"))
        assertNull("能用了，提示就消失", room.state.value.message)
        assertEquals(2, stage.count("play"))
    }

    @Test fun aBadTakeIsExplainedAndAFailureDoesNotJamTheRoom() {
        val stage = FakeStage().apply { spoiled = FittingError(FittingPolicy.TOO_QUIET) }
        val room = room(stage)
        room.record("a")
        assertEquals(FittingState(FittingStep.EMPTY, message = FittingPolicy.TOO_QUIET), room.state.value)
        room.tryOn(Shelf.startingLook("a", null))
        assertEquals("没有样本就没有可听的", 0, stage.count("dress"))
        stage.spoiled = null
        room.record("a")
        stage.spoiled = IllegalStateException("模型坏了")
        room.tryOn(room.lookOf("b"))
        assertEquals("模型坏了", room.state.value.message)
        assertNull(room.state.value.percent)
        stage.spoiled = null
        room.tryOn(room.lookOf("b"))
        assertEquals("失败的那次没有留下来", 3, stage.count("dress"))
        assertNull(room.state.value.message)
    }

    @Test fun theEngineIsGivenBackWhenNobodyTouchesIt() {
        val stage = FakeStage()
        val room = room(stage, idleMs = 30)
        room.record("a")
        waitFor("闲下来放掉引擎") { stage.count("leave") == 1 }
        assertNotNull("样本还在", room.state.value.sample)
        room.tryOn(room.lookOf("a"))
        assertEquals("算过的不用再开引擎", 1, stage.count("dress"))
    }

    /** 松手和切后台撞在一起时，松手那一下可能晚到：记下就好，不能在后台开引擎、放声音、碰麦克风。 */
    @Test fun aLateTouchInTheBackgroundIsOnlyRemembered() {
        val stage = FakeStage()
        val room = room(stage)
        room.record("a")
        room.goAway()
        assertEquals("引擎和麦克风当场放掉", "leave", stage.log.last())
        val late = room.lookOf("a").copy(pitch = 13)
        room.tryOn(late)
        room.playOriginal()
        room.record("a")
        assertEquals(listOf(1, 1, 1), listOf("record", "dress", "play").map(stage::count))
        assertEquals("拖到哪儿还是记得的", late, room.state.value.look)
        assertEquals("样本没有丢", FittingStep.READY, room.state.value.step)
        assertNotNull(room.state.value.sample)
        assertNull("也不冒一句看不懂的提示", room.state.value.message)
        room.comeBack()
        room.tryOn(room.lookOf("a"))
        assertEquals("回来点一下就能听", "play 13", stage.log.last())
    }

    @Test fun closingTheDoorLeavesNothingBehind() {
        val stage = FakeStage()
        val room = room(stage)
        room.record("a")
        room.tryOn(room.lookOf("a").copy(pitch = 9))
        room.close()
        assertEquals(FittingState(), room.state.value)
        assertEquals("leave", stage.log.last())
        assertEquals("上次调的也忘掉", 0, room.lookOf("a").pitch)
        room.playOriginal()
        assertEquals("leave", stage.log.last())
    }

    @Test fun nobodyHasToWaitForARoomThatWasNeverUsed() = runBlocking<Unit> {
        val stage = FakeStage()
        val room = room(stage)
        room.vacate()
        assertTrue(stage.log.isEmpty())
        room.record("a")
        room.vacate()
        assertEquals("返回时已经放干净", "leave", stage.log.last())
        assertNotNull(room.state.value.sample)
    }

    /** 真线程上连点三下：前一次收完尾才轮到下一次，中间那次直接跳过，没算完的不算数。 */
    @Test fun rapidTapsNeverShareTheEngine() = runBlocking<Unit> {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            val stage = FakeStage()
            val room = room(stage, scope = main, background = Dispatchers.IO)
            suspend fun tap(what: () -> Unit) = withContext(main) { what() }
            tap { room.record("a") }
            waitFor("第一次播完") { stage.count("play") == 1 }
            val rendering = CountDownLatch(1)
            val drained = CountDownLatch(1)
            stage.during = { look, cancelled ->
                if (look.pitch == 1) {
                    rendering.countDown()
                    waitFor("被叫停") { cancelled() }
                    // 叫停以后还要收一会儿尾。
                    drained.await(5, TimeUnit.SECONDS)
                }
            }
            val look = room.lookOf("a")
            tap { room.tryOn(look.copy(pitch = 1)) }
            assertTrue(rendering.await(5, TimeUnit.SECONDS))
            tap { room.tryOn(look.copy(pitch = 2)) }
            tap { room.tryOn(look.copy(pitch = 3)) }
            assertEquals("界面不等收尾，马上换过来", 3, room.state.value.look?.pitch)
            Thread.sleep(50)
            assertEquals("上一次没收完尾，下一次不动引擎", 0, stage.count("dress a3"))
            drained.countDown()
            waitFor("最后点的那一套") { stage.count("play 3") == 1 }
            assertEquals("中间那次没有白算", 0, stage.count("dress a2"))
            stage.during = { _, _ -> }
            tap { room.tryOn(look.copy(pitch = 1)) }
            waitFor("没算完的要重算") { stage.count("dress a1") == 2 }
            withContext(main) { room.vacate() }
            assertEquals("leave", stage.log.last())
            assertEquals("引擎从来没有同时被两件事用着", 0, stage.overlapped.get())
        }
    }

    @Test fun finishingEarlyKeepsWhatWasSaid() = runBlocking<Unit> {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            val listening = CountDownLatch(1)
            val stage = object : FittingStage by FakeStage() {
                override fun record(onLevel: (Float) -> Unit, done: () -> Boolean): FloatArray {
                    listening.countDown()
                    waitFor("说够了") { done() }
                    return FloatArray(24_000) { 1f }
                }
            }
            val room = FittingRoom(CoroutineScope(main), stage, Shelf, Dispatchers.IO)
            withContext(main) { room.record("a") }
            assertTrue(listening.await(5, TimeUnit.SECONDS))
            assertEquals(FittingStep.RECORDING, room.state.value.step)
            withContext(main) { room.finishRecording() }
            waitFor("录到的留下来") { room.state.value.sample?.seconds == 0.5f }
            withContext(main) { room.record("a") }
            waitFor("又在录") { room.state.value.step == FittingStep.RECORDING }
            withContext(main) { room.hush() }
            waitFor("取消就什么都不留") { room.state.value == FittingState() }
        }
    }

    // ---- 真机那一半的接线 ----

    private fun src(path: String) = File("src/main/java/com/rvc/app/$path").readText().replace("\r\n", "\n")

    @Test fun theRoomAndTheLiveVoiceShutEachOtherOut() {
        PreviewSession.resetForTest()
        try {
            val lease = PreviewSession.acquireExclusiveLease(PreviewSession.FITTING_HOLDER)
            assertNotNull(lease)
            assertNull("试衣时开不了变声", PreviewSession.beginIfNoDiag())
            assertTrue(PreviewSession.busyMessage().startsWith(PreviewSession.FITTING_HOLDER))
            lease?.close()
            assertNotNull(PreviewSession.beginIfNoDiag())
            assertNull("变声时进不了试衣间", PreviewSession.acquireExclusiveLease(PreviewSession.FITTING_HOLDER))
        } finally {
            PreviewSession.resetForTest()
        }
        val vm = src("RvcViewModel.kt")
        val start = vm.substringAfter("fun setHalActive(active: Boolean, forceStop: Boolean = false) {").substringBefore("private var oneTapInjectionJob")
        assertTrue("开变声前先请试衣间让出来", start.indexOf("fitting.vacate()") in start.indexOf("pendingStop?.join()") until start.indexOf("AppAudioPreview.start("))
        val convert = vm.substringAfter("fun startOfflineConvert(uri: Uri) {").substringBefore("fun cancelOfflineConvert() {")
        assertTrue("离线转换也是", convert.indexOf("fitting.vacate()") in 0 until convert.indexOf("OfflineAudioConverter.convert("))
        assertTrue("页面没了也关门", vm.substringAfter("override fun onCleared() {").substringBefore("\n    }").contains("fitting.close()"))
        val leave = src("fitting/FittingDevice.kt").substringAfter("override fun leave() {").substringBefore("\n    }\n")
        assertTrue("引擎真正退出才归还租约", leave.contains("OfflineLeaseRelease(owner") && leave.contains("releaseWhenExited(leaving.exited)"))
        assertFalse("不绕过唯一的归还者", leave.contains("owner.close()"))
        val next = src("fitting/FittingDevice.kt").substringAfter("private fun engineFor(").substringBefore("\n    }\n")
        assertTrue("上一台没退干净就不开第二台", next.indexOf("throw FittingError(LEAVING)") in next.indexOf("it.stop()") until next.indexOf("FittingEngine(context"))
    }

    @Test fun whatYouHearIsWhatTheLiveVoiceWillDo() {
        val engine = src("fitting/FittingEngine.kt")
        assertTrue("不占 NPU、不带附图", engine.contains("purpose = GeneratorPurpose.OFFLINE,") && engine.contains("backend = NativeEngineConfig.BackendPreference.ORT,") && !engine.contains("variant ="))
        for (setting in listOf("\"tier\", \"standard\"", "F0Choice.route(prefs, context.filesDir)", "\"splice_mode\", \"AUTO\"")) {
            assertTrue("$setting 和离线转换同一口径", engine.contains(setting) && src("OfflineAudioConverter.kt").contains(setting))
        }
        assertTrue("后级机架用自己的句柄", engine.contains("detachedPostRack = postRack,") && !engine.contains("processPost("))
        val tidy = src("fitting/FittingDevice.kt").substringAfter("override fun tidy(").substringBefore("\n    }\n")
        val steps = listOf("TakeDenoiser.clean(", "TailGate().process(", "throughRack(it, clean)", "FittingPolicy.trim(raw, clean)").map { tidy.indexOf(it) }
        assertTrue("先降噪、再收口、再过机架：$steps", steps.all { it >= 0 } && steps == steps.sorted())
        val vm = src("RvcViewModel.kt")
        val look = vm.substringAfter("override fun startingLook(").substringBefore("\n        }\n")
        val adopt = vm.substringAfter("internal fun adopt(").substringBefore("\n    }\n")
        for (key in listOf("saved(\"key\")", "saved(\"prot\")", "ledger.load(voice,", "VoiceParamText.INDEX_RATE_KEY", "VoiceParamText.RMS_MIX_KEY")) assertTrue("起步看 $key", look.contains(key))
        for (value in listOf("_debugKey.value = look.pitch", "_debugFormant.value", "_debugIdx.value", "_debugProt.value", "_debugRms.value", "persistParams()")) assertTrue("选用时记下 $value", adopt.contains(value))
        assertEquals("音域映射只有一处算法", listOf(1, 0), listOf("ComfortZone\\.of\\(", "PitchRangeMapper\\.Config\\(").map { Regex(it).findAll(vm).count() })
    }

    /** 界面上写着「只在内存里」，就真的不能落盘。 */
    @Test fun theSampleNeverTouchesTheDisk() {
        val folder = File("src/main/java/com/rvc/app/fitting")
        val files = folder.listFiles().orEmpty()
        assertTrue(files.size >= 6)
        for (file in files) assertFalse(file.name, Regex("FileOutputStream|openFileOutput|outputStream\\(|writeBytes\\(|writeText\\(|RandomAccessFile|MediaStore").containsMatchIn(file.readText()))
        assertFalse(src("VoiceCalibrationCapture.kt").contains("FileOutputStream"))
    }
}
