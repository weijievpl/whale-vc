/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import com.rvc.app.OutputSpscRing
import com.rvc.app.VoiceOutlet
import com.rvc.app.nativeengine.HostNativeBuild
import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import com.rvc.app.nativeengine.HotPathSignals.voice
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** T-205 R01–R04：编的是出货的 C++ 源码，走出货的 JNI 桥和 Kotlin 入口。 */
class RackStageTest {
    private val block = 960
    private val off = EchidnaRack.Params(masterEnabled = true, highpassOn = false)

    @Before fun attachNative() = HostNativeBuild.load()

    private fun open(p: EchidnaRack.Params, clock: RackStage.Clock = RackStage.Clock(System::nanoTime)): RackStage {
        val stage = RackStage.open(48_000, block, clock)
        assertNotNull("后级建不出来", stage)
        assertTrue("参数没收下", stage!!.publish(p, revision = 1))
        return stage
    }

    private fun tone(hz: Double, amp: Float, n: Int = 48_000) = FloatArray(n) { (amp * sin(2 * PI * hz * it / 48_000)).toFloat() }

    /** 整段按 20 毫秒一块送过去。 */
    private fun RackStage.play(input: FloatArray, generation: Int = 1): FloatArray {
        val out = input.copyOf()
        val chunk = FloatArray(block)
        for (at in 0..out.size - block step block) {
            out.copyInto(chunk, 0, at, at + block)
            assertTrue(process(chunk, block, generation, at.toLong()))
            chunk.copyInto(out, at)
        }
        return out
    }

    private fun db(ratio: Double) = 20 * log10(ratio)

    private fun rms(x: FloatArray, from: Int = 0): Double = sqrt((from until x.size).sumOf { x[it].toDouble() * x[it] } / (x.size - from))

    /** 后半秒的音量变化：滤波和压缩都稳下来了。 */
    private fun gainDb(p: EchidnaRack.Params, hz: Double, amp: Float = 0.02f): Double = open(p).use { stage ->
        val dry = tone(hz, amp)
        db(rms(stage.play(dry), 24_000) / rms(dry, 24_000))
    }

    // ---- C++ 自测

    @Test fun theKernelPassesItsOwnSelfTestUnderSanitizers() {
        val (exit, log) = HostNativeBuild.runSanitizedRackProSelfTest()
        if (exit != 0) HostNativeBuild.note("[T-205] 后级自测没过：\n${log.trim()}")
        assertEquals("ASan / UBSan / LSan 自测：\n$log", 0, exit)
        assertTrue(log, log.contains("rack pro selftest OK"))
        HostNativeBuild.note("[T-205] ${log.trim()}（AddressSanitizer + UBSan + LeakSanitizer）")
    }

    @Test fun controlAndPlaybackNeverRace() {
        val (exit, log) = HostNativeBuild.runRackProRaceCheck()
        assertEquals("ThreadSanitizer：\n$log", 0, exit)
        assertTrue(log, log.contains("rack pro race OK"))
    }

    @Test fun theKernelNeverTouchesTheHeapOncePrepared() {
        val (exit, log) = HostNativeBuild.runRackProAllocationCount()
        assertTrue(log, log.contains("rack pro allocations and frees in 5000 blocks: 0"))
        assertEquals(log, 0, exit)
        val (measured, cost) = HostNativeBuild.runRackProBench()
        assertEquals(cost, 0, measured)
        HostNativeBuild.note("[T-205] 主机上的单块耗时（不代表手机）：\n${cost.trim()}")
    }

    // ---- 每个数都送到了它该去的地方

    @Test fun everyKnobReachesTheRightPlace() {
        val hz = listOf(90f, 350f, 1_250f, 2_900f, 9_000f)
        for (band in hz.indices) {
            val p = off.copy(eqOn = true, eqHz = hz, eqQ = List(5) { 1.2f }, eqGains = List(5) { if (it == band) 4.5f else 0f })
            assertEquals("第 ${band + 1} 段在自己的频率上正好是 4.5 dB", 4.5, gainDb(p, hz[band].toDouble()), 0.1)
            assertEquals("均衡关着就不动", 0.0, gainDb(p.copy(eqOn = false), hz[band].toDouble()), 0.01)
        }
        fun wide(q: Float) = gainDb(off.copy(eqOn = true, eqQ = listOf(0.9f, 0.9f, q, 0.9f, 0.9f), eqGains = listOf(0f, 0f, 6f, 0f, 0f)), 1_600.0)
        assertTrue("Q 越大管得越窄", wide(0.5f) > wide(3f) + 2)

        val steep = off.copy(highpassOn = true, highpassHz = 150f, captureHighpassHz = 40f)
        assertEquals("高通：低一个八度约 -12 dB", -12.3, gainDb(steep, 75.0), 0.5)
        assertEquals("麦克风那头的高通不归这一级管", 0.0, gainDb(steep.copy(highpassOn = false), 45.0), 0.01)

        // -6 dBFS 的音，门限 -20，4:1，补 2 dB：14 × 0.75 = 10.5，压到 -8.5 dB。
        val comp = off.copy(compOn = true, compThresholdDb = -20f, compRatio = 4f, compMakeupDb = 2f)
        assertEquals(-8.5, gainDb(comp, 1_000.0, 0.5012f), 0.35)
        assertEquals("小声的只有补偿", 2.0, gainDb(comp, 1_000.0, 0.01f), 0.05)

        val hiss = off.copy(deesserOn = true, deesserHz = 7_000f, deesserThresholdDb = -30f, deesserMaxCutDb = 9f)
        assertTrue("擦音压下来", gainDb(hiss, 14_000.0, 0.25f) < -5)
        assertTrue("上限说了算", gainDb(hiss.copy(deesserMaxCutDb = 2f), 14_000.0, 0.25f) > -2.1)
        assertEquals("胸腔音不受影响", 0.0, gainDb(hiss, 200.0, 0.25f), 0.05)
    }

    /** 启动和释放用的是这一份参数里的，不是写死的。 */
    @Test fun attackAndReleaseFollowTheParameters() {
        val comp = off.copy(compOn = true, compThresholdDb = -30f, compRatio = 5f, compMakeupDb = 0f)
        val loud = tone(1_000.0, 0.5f)
        val soft = tone(1_000.0, 0.02f)
        fun level(attack: Float, release: Float, input: FloatArray, ms: IntRange) = open(comp.copy(compAttackMs = attack, compReleaseMs = release)).use { stage ->
            stage.play(input).copyOfRange(ms.first * 48, ms.last * 48).let { db(rms(it)) }
        }
        assertTrue("启动 1 毫秒比 40 毫秒压得早", level(40f, 100f, loud, 5..15) > level(1f, 100f, loud, 5..15) + 4)
        val drop = loud + soft
        assertTrue("释放 40 毫秒比 400 毫秒回来得早", level(5f, 40f, drop, 1_150..1_200) > level(5f, 400f, drop, 1_150..1_200) + 4)
    }

    @Test fun theRoomTailFollowsTheWetKnob() {
        fun tail(p: EchidnaRack.Params) = open(p).use { stage ->
            rms(stage.play(voice(24_000, 180.0, 5L) + FloatArray(9_600)), 24_000 + 2_400)
        }
        val hall = RackPreset.HALL.on(EchidnaRack.Params())
        assertTrue("有回响", tail(hall) > 1e-4)
        assertTrue("湿度越大回响越响", tail(hall.copy(reverbWetPercent = 20f)) > tail(hall) * 1.3)
        assertEquals("关掉就一点不剩", 0.0, tail(hall.copy(reverbOn = false, eqOn = false, highpassOn = false)), 1e-6)
    }

    @Test fun everyPresetStaysBelowTheCeiling() {
        val shout = FloatArray(48_000) { (2.5f * sin(2 * PI * 210 * it / 48_000) + 0.6f * sin(2 * PI * 7_300 * it / 48_000)).toFloat() }
        val sharp = off.copy(eqOn = true, eqGains = List(5) { 6f }, compOn = true, compRatio = 1f, compMakeupDb = 4f)
        for (p in RackPreset.entries.map { it.on(off) } + off.copy(masterEnabled = false) + sharp) open(p).use { stage ->
            val out = stage.play(shout)
            assertTrue("最高 ${out.maxOf { abs(it) }}", out.all { it.isFinite() && abs(it) <= 0.891251f })
            val seen = RackReadings()
            assertTrue(stage.read(seen))
            assertEquals(0, seen.badSamples)
            if (!p.masterEnabled) assertTrue("机架关着也有保护", seen.protectedSamples > 0)
            assertTrue(seen.peakIn > 2.5f && seen.peakOut <= 0.891251f)
        }
    }

    // ---- 对比

    @Test fun theDryVoiceComesBackBitForBit() {
        val p = RackPreset.NEAR.on(off)
        val dry = voice(48_000, 210.0, 7L)
        open(p).use { stage ->
            val seen = RackReadings()
            stage.play(dry.copyOf(9_600))
            assertTrue(stage.read(seen))
            assertEquals(1, seen.revision)
            assertEquals("平时听的是润色过的", 1f, seen.polished, 0f)
            assertEquals(RackReadings.Match.OFF, seen.match)
            assertTrue("压缩真的在动", seen.compressionDb > 0f)

            stage.compare(seen.epoch, RackSide.DRY, match = false)
            val out = stage.play(dry)
            assertSameBits("5 毫秒以后就是干声本身", dry.copyOfRange(240, 48_000), out.copyOfRange(240, 48_000))
            assertTrue(stage.read(seen))
            assertEquals(0f, seen.polished, 0f)

            stage.compare(seen.epoch, RackSide.COMMITTED, match = false)
            stage.play(dry)
            assertTrue(stage.read(seen))
            assertEquals("回来了", 1f, seen.polished, 0f)
        }
    }

    @Test fun matchingBringsBothSidesToTheSameLoudness() {
        val dry = voice(96_000, 160.0, 9L)
        val seen = RackReadings()
        // 只补 4 dB、不压缩：响多少是算得出来的。补偿是慢慢加上来的，先放够一秒再量。
        open(off.copy(compOn = true, compRatio = 1f, compMakeupDb = 4f)).use { stage ->
            stage.play(dry.copyOf(48_000))
            assertTrue(stage.read(seen))
            fun hear(side: RackSide): Double {
                stage.compare(seen.epoch, side, match = true)
                return db(rms(stage.play(dry), 48_000))
            }
            val polished = hear(RackSide.POLISHED)
            assertTrue(stage.read(seen))
            assertEquals(RackReadings.Match.DONE, seen.match)
            assertEquals("润色响 4 dB", 4f, seen.louderDb, 0.05f)
            assertEquals("只压响的那一边", 0f to seen.louderDb, seen.dryCutDb to seen.polishedCutDb)
            assertEquals("两边一样响", hear(RackSide.DRY), polished, 0.1)
        }
        // 润色狠狠压小了十几 dB：最多只让 6 dB，配不平就说配不平。
        open(off.copy(compOn = true, compThresholdDb = -40f, compRatio = 5f, compMakeupDb = 0f)).use { stage ->
            stage.play(dry.copyOf(4_800))
            stage.read(seen)
            stage.compare(seen.epoch, RackSide.DRY, match = true)
            stage.play(dry)
            stage.read(seen)
            assertEquals(RackReadings.Match.UNEVEN, seen.match)
            assertEquals(6f to 0f, seen.dryCutDb to seen.polishedCutDb)
        }
    }

    @Test fun aComparisonDiesWithTheEngineItBelongedTo() {
        val dry = voice(48_000, 210.0, 7L)
        val seen = RackReadings()
        for (ended in listOf<(RackStage) -> Int>({ it.hush(); 1 }, { 2 })) open(RackPreset.CLEAR.on(off)).use { stage ->
            stage.play(dry.copyOf(4_800))
            stage.read(seen)
            val old = seen.epoch
            stage.compare(old, RackSide.DRY, match = true)
            stage.play(dry.copyOf(4_800))
            stage.read(seen)
            assertEquals(0f, seen.polished, 0f)

            val generation = ended(stage)
            stage.play(dry, generation)
            stage.read(seen)
            assertEquals("暂停过、换过引擎就回到平时", 1f, seen.polished, 0f)
            assertTrue(seen.epoch != old)
            stage.compare(old, RackSide.DRY, match = false)
            stage.play(dry, generation)
            stage.read(seen)
            assertEquals("迟到的一次点击不作数", 1f, seen.polished, 0f)
        }
    }

    // ---- 暂停和换引擎：连着真的播放环一起走

    @Test fun nothingOfTheOldEngineSurvivesAPauseOrASwap() {
        val hall = RackPreset.HALL.on(off).copy(reverbWetPercent = 20f)
        val first = voice(14_400, 170.0, 3L)
        val second = voice(14_400, 240.0, 4L)
        for (pause in listOf(true, false)) open(hall).use { stage ->
            val ring = OutputSpscRing()
            val outlet = VoiceOutlet(ring)
            val buffer = FloatArray(block)
            /** 播放线程的一块，和 AppAudioPreview 里同一个次序。 */
            fun play(): FloatArray {
                val voiced = outlet.read(buffer) != VoiceOutlet.SILENT
                if (voiced) assertTrue(stage.process(buffer, block, outlet.turn, outlet.position)) else stage.hush()
                return buffer
            }
            outlet.admit("旧")
            outlet.write("旧", first)
            repeat(10) { play() }
            assertTrue("对照：旧的真的在响", rms(buffer) > 0.01)
            outlet.admit(null)
            if (pause) repeat(20) { assertArrayEquals("暂停后第 $it 块", FloatArray(block), play(), 0f) }
            outlet.admit("新")
            outlet.write("新", second)
            val heard = ArrayList<Float>()
            repeat(second.size / block) { heard += play().toList() }

            // 同样的话说给一台从没响过的后级听。
            val fresh = open(hall).use { clean ->
                val cleanOutlet = VoiceOutlet(OutputSpscRing())
                cleanOutlet.admit("新")
                cleanOutlet.write("新", second)
                List(second.size / block) {
                    cleanOutlet.read(buffer)
                    clean.process(buffer, block, cleanOutlet.turn, cleanOutlet.position)
                    buffer.toList()
                }.flatten()
            }
            assertEquals(if (pause) "暂停后再说" else "说着说着换引擎", fresh, heard)
        }
    }

    // ---- 播放线程的规矩

    @Test fun theRealtimePathAllocatesNothing() {
        val pcm = voice(block, 150.0, 2L)
        open(RackPreset.HALL.on(off)).use { stage ->
            repeat(50) { allocatedBytes() }
            repeat(200) { stage.process(pcm, block, 1, it.toLong()); stage.hush() }
            val before = allocatedBytes()
            repeat(2_000) { stage.process(pcm, block, 1, it * 960L); if (it % 100 == 0) stage.hush() }
            val total = allocatedBytes() - before
            assertTrue("2000 块一共分配了 $total 字节", total < 2_000)
        }
    }

    @Test fun badNumbersLeaveTheCurrentSoundAlone() {
        val good = RackPreset.RADIO.on(off)
        val dry = voice(9_600, 130.0, 6L)
        val expected = open(good).use { it.play(dry) }
        val bad = listOf(
            good.copy(eqGains = listOf(0f, 0f, Float.NaN, 0f, 0f)), good.copy(eqHz = listOf(120f, 400f, 1_000f, 3_000f, 30_000f)),
            good.copy(eqQ = List(5) { 0f }), good.copy(compRatio = 0.5f), good.copy(compAttackMs = 0f), good.copy(compReleaseMs = Float.POSITIVE_INFINITY),
            good.copy(deesserHz = 30_000f), good.copy(reverbWetPercent = 90f), good.copy(highpassHz = -5f),
        )
        open(good).use { stage ->
            for ((i, p) in bad.withIndex()) assertFalse("第 $i 个不该收", stage.publish(p, revision = 9))
            assertSameBits("继续用原来的", expected, stage.play(dry))
            val seen = RackReadings()
            stage.read(seen)
            assertEquals(1, seen.revision)
        }
    }

    @Test fun wrongSizesAreRefusedWithoutTouchingTheSound() {
        assertNull("只认 48 kHz", RackStage.open(44_100, block))
        assertNull(RackStage.open(48_000, 0))
        assertNull(RackStage.open(48_000, -1))
        open(RackPreset.GAME.on(off)).use { stage ->
            val pcm = voice(block + 1, 150.0, 2L)
            val before = pcm.copyOf()
            assertFalse("比建的时候说好的长", stage.process(pcm, block + 1, 1, 0))
            assertFalse(stage.process(pcm, 0, 1, 0))
            assertFalse("数组没那么长", stage.process(FloatArray(10), 11, 1, 0))
            assertSameBits("原样", before, pcm)
        }
    }

    @Test fun closingWhileItPlaysIsSafe() {
        repeat(20) { round ->
            val stage = open(RackPreset.HALL.on(off))
            val done = AtomicBoolean(false)
            val broken = AtomicReference<String?>(null)
            val dry = voice(block, 150.0, 2L)
            val player = thread {
                val pcm = FloatArray(block)
                var refused = 0
                while (!done.get() || refused < 3) {
                    dry.copyInto(pcm)
                    if (!stage.process(pcm, block, 1, 0)) {
                        refused++
                        if (!pcm.contentEquals(dry)) broken.compareAndSet(null, "拆掉以后还动了样本")
                    }
                    stage.hush()
                }
            }
            val knobs = thread { repeat(200) { stage.publish(RackPreset.entries[it % 6].on(off), it) } }
            Thread.sleep((round % 4).toLong())
            stage.close()
            stage.close()
            done.set(true)
            player.join(5_000)
            knobs.join(5_000)
            assertNull(broken.get(), broken.get())
            assertFalse(player.isAlive)
            assertFalse("拆了以后什么都不收", stage.publish(off, 1))
            assertFalse(stage.read(RackReadings()))
        }
    }

    // ---- 跟不上

    @Test fun aPhoneThatCannotKeepUpFallsBackToTheDryVoice() {
        var now = 0L
        var each = 200_000L
        // 每块看两次表：第二次比第一次晚 each。
        var reads = 0
        val clock = RackStage.Clock { if (reads++ % 2 == 1) now += each; now }
        val dry = voice(48_000, 210.0, 7L)
        open(RackPreset.CLEAR.on(off), clock).use { stage ->
            stage.play(dry.copyOf(9_600))
            each = 12_000_000L
            stage.play(dry.copyOf(block * 2))
            each = 9_000_000L
            stage.play(dry.copyOf(block))
            each = 12_000_000L
            stage.play(dry.copyOf(block * 2))
            assertFalse("断断续续慢几下不算", stage.load.overloaded)
            stage.play(dry.copyOf(block))
            assertTrue("连着三块都到 10 毫秒", stage.load.overloaded)
            each = 200_000L
            val out = stage.play(dry)
            assertSameBits("平滑退回干声，之后一直是干声", dry.copyOfRange(block, 48_000), out.copyOfRange(block, 48_000))
            assertEquals(10 + 2 + 1 + 2 + 1 + 50, stage.load.blocks.toInt())
            assertEquals(6L, stage.load.over3ms)
            assertEquals(12_000_000L, stage.load.slowestNs)
            assertTrue(stage.describe().contains("最慢 12.00 ms") && stage.describe().contains("跟不上"))
        }
    }

    @Test fun onePlaceIsChosenPerSession() {
        for (split in listOf(true, false)) for (wanted in listOf(true, false)) for (overloaded in listOf(true, false)) {
            val expected = if (!split) RackPlacement.UNSPLIT else if (wanted && !overloaded) RackPlacement.PLAYBACK else RackPlacement.SYNTHESIS
            assertEquals(expected, RackPlacement.choose(split, wanted, overloaded))
        }
    }

    /** 界面这一头：没在变声时什么都不做；开始的那一刻读到的是最新的；旧会话收尾不会拆掉新会话的。 */
    @Test fun theLiveHandleFollowsTheSession() {
        val seen = RackReadings()
        assertFalse(LiveRack.live)
        assertFalse(LiveRack.publish(off))
        assertNull(LiveRack.compare(RackSide.DRY, false))
        assertFalse(LiveRack.read(seen))
        val first = open(off)
        val second = open(off)
        val earlier = Any()
        val current = Any()
        val dry = voice(9_600, 210.0, 7L)
        try {
            LiveRack.attach(earlier, first) { RackPreset.CLEAR.on(off) }
            LiveRack.attach(current, second) { RackPreset.NEAR.on(off) }
            LiveRack.detach(earlier)
            assertTrue(LiveRack.live)
            assertSameBits("用的是开始那一刻读到的", open(RackPreset.NEAR.on(off)).use { it.play(dry) }, second.play(dry))
            assertTrue(LiveRack.read(seen))
            val epoch = seen.epoch
            assertEquals(epoch, LiveRack.compare(RackSide.DRY, false))
            second.play(dry)
            assertTrue(LiveRack.read(seen))
            assertEquals(0f, seen.polished, 0f)
            val before = seen.revision
            assertTrue(LiveRack.publish(RackPreset.LIVE.on(off)))
            second.play(dry)
            LiveRack.read(seen)
            assertTrue("每交一份，编号往前走", seen.revision > before)
            LiveRack.detach(current)
            assertFalse(LiveRack.publish(off))
        } finally {
            LiveRack.detach(current)
            first.close()
            second.close()
        }
    }

    /** T-205 R08：新音色的机架和它的第一个音一起到，不早不晚；旧音色到最后一个样本都是自己的机架。 */
    @Test fun aNewVoiceBringsItsRackInWithItsFirstSound() {
        val old = RackPreset.HALL.on(off)
        val new = RackPreset.RADIO.on(off)
        val dry = voice(28_800, 190.0, 8L)
        val untouched = open(old).use { it.play(dry) }
        val session = Any()
        val stage = open(old)
        val chunk = FloatArray(block)
        val seen = RackReadings()
        fun hear(blocks: IntRange): List<Float> = blocks.flatMap {
            dry.copyInto(chunk, 0, it * block, (it + 1) * block)
            stage.process(chunk, block, 1, it * 960L)
            chunk.toList()
        }
        fun same(blocks: IntRange) = untouched.toList().subList(blocks.first * block, (blocks.last + 1) * block)
        try {
            LiveRack.attach(session, stage) { old }
            assertEquals(same(0..4), hear(0..4))
            stage.read(seen)
            val before = seen.revision
            LiveRack.expect("新")
            assertTrue(LiveRack.publish(new, "新"))
            assertEquals("模型还在装：旧音色照旧", same(5..9), hear(5..9))
            LiveRack.land("新", at = 15 * 960L)
            assertEquals("新音色的音还排在后面", same(10..14), hear(10..14))
            stage.read(seen)
            assertEquals(before, seen.revision)
            val after = hear(15..29)
            stage.read(seen)
            assertTrue(seen.revision > before)
            assertTrue("轮到它的时候换上了", rms(FloatArray(after.size) { after[it] - untouched[15 * block + it] }) > 0.005)
            assertTrue("换的那一下没有咔哒", (1 until after.size).maxOf { abs(after[it] - after[it - 1]) } < 0.12f)
        } finally {
            LiveRack.detach(session)
            stage.close()
        }
    }
}
