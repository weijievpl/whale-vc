/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.ownvoice.KaldiFbank
import com.rvc.app.ownvoice.KaldiFront
import com.rvc.app.ownvoice.VoicePrint
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * T-226：两种频谱前端的 C++ 版。经真实的 JNI 桥，和 Kotlin、和 NumPy 独立算的数对答案；
 * 再把「装不上、自检不过、中途出错、关掉以后」都走一遍，每一种都得由 Kotlin 接着算出同样的谱。
 */
class SpectrumNativeTest {
    private var switchedOn = true
    private var openBefore = 0

    @Before fun attachNative() {
        HostNativeBuild.loadSpectrum()
        switchedOn = WhaleHotPath.enabled
        WhaleHotPath.enabled = true
        openBefore = SpectrumNative.nativeAlive()
    }

    /** 每一条都查：开了几块 C++ 内存，就得放掉几块。 */
    @After fun nothingIsLeftOpen() {
        WhaleHotPath.enabled = switchedOn
        assertEquals("有没放掉的 C++ 工作区", openBefore, SpectrumNative.nativeAlive())
    }

    private fun astraKernel(load: () -> Unit = { HostNativeBuild.loadSpectrum() }) = SpectrumKernel({ SpectrumKernel.checkAstra() }, load)
    private fun fbankKernel(load: () -> Unit = { HostNativeBuild.loadSpectrum() }) = SpectrumKernel({ KaldiFront.check() }, load)

    private fun mel(front: AstraFront, pcm: FloatArray): FloatArray {
        val frames = AstraF0.frames(pcm.size)
        return FloatArray(AstraF0.MELS * frames).also { assertEquals(frames, front.logMel(pcm, it, frames)) }
    }

    private fun kotlinMel(pcm: FloatArray): FloatArray =
        FloatArray(AstraF0.MELS * AstraF0.frames(pcm.size)).also { AstraMel().logMel(pcm, it, AstraF0.frames(pcm.size)) }

    private fun fbank(front: KaldiFront, pcm: FloatArray, from: Int = 0) =
        FloatArray(KaldiFbank.FRAMES * KaldiFbank.BINS).also { front.into(pcm, from, it) }

    private fun kotlinFbank(pcm: FloatArray) = FloatArray(KaldiFbank.FRAMES * KaldiFbank.BINS).also { KaldiFbank().into(pcm, 0, it) }

    private fun say(error: Float) = String.format(Locale.US, "%.1e", error)

    // ===== 数对不对 =====

    @Test fun nativeAndKotlinAgreeEverywhere() {
        val lines = ArrayList<String>()
        val mels = astraKernel()
        AstraFront(mels).use { front ->
            for ((name, pcm) in SpectrumSignals.astra) {
                val error = HotPathSelfCheck.worst(kotlinMel(pcm), mel(front, pcm))
                lines += "AstraF0 $name ${say(error)}"
                assertTrue("AstraF0 $name 差了 $error", error < 1e-5f)
            }
        }
        assertEquals("每一段都是 C++ 算的", SpectrumSignals.astra.size.toLong(), mels.handled)
        val banks = fbankKernel()
        KaldiFront(banks).use { front ->
            for ((name, pcm) in SpectrumSignals.fbank) {
                val error = HotPathSelfCheck.worst(kotlinFbank(pcm), fbank(front, pcm))
                lines += "CAM++ $name ${say(error)}"
                assertTrue("CAM++ $name 差了 $error", error < 1e-5f)
            }
        }
        assertEquals("每一段都是 C++ 算的", SpectrumSignals.fbank.size.toLong(), banks.handled)
        HostNativeBuild.note("[T-226] C++ 和 Kotlin 最多差：${lines.joinToString("，")}（自检：${mels.verdict()} / ${banks.verdict()}）")
    }

    /** 答案由 `tools/spectrum_reference.py` 用 NumPy 双精度另算，不看这边的实现。 */
    @Test fun bothMatchTheNumPyReference() {
        val rows = checkNotNull(javaClass.getResourceAsStream("/t226_spectrum.tsv")).bufferedReader().readLines().map { it.split('\t') }
        val tables = HashMap<String, List<FloatArray>>()
        AstraFront(astraKernel()).use { front ->
            for ((name, pcm) in SpectrumSignals.astra) tables["astra/$name"] = listOf(mel(front, pcm), kotlinMel(pcm))
        }
        KaldiFront(fbankKernel()).use { front ->
            for ((name, pcm) in SpectrumSignals.fbank) tables["fbank/$name"] = listOf(fbank(front, pcm), kotlinFbank(pcm))
        }
        val worst = doubleArrayOf(0.0, 0.0)
        for ((kind, name, frame, band, value) in rows) {
            val made = tables.getValue("$kind/$name")
            val frames = made[0].size / AstraF0.MELS
            val at = if (kind == "astra") band.toInt() * frames + frame.toInt() else frame.toInt() * KaldiFbank.BINS + band.toInt()
            for (i in 0..1) {
                val error = abs(made[i][at] - value.toDouble())
                assertTrue("$kind $name 第 $frame 帧第 $band 带差了 $error", error < 1e-5)
                worst[i] = maxOf(worst[i], error)
            }
        }
        assertEquals("每段声音都抽到了", tables.keys, rows.map { "${it[0]}/${it[1]}" }.toSet())
        HostNativeBuild.note(String.format(Locale.US, "[T-226] 对 NumPy 的 %d 个数，C++ 最多差 %.1e，Kotlin 最多差 %.1e", rows.size, worst[0], worst[1]))
    }

    /** 长录音分批算，批与批的接缝上不能错；写的位置比帧数宽时，多出来的地方不能动。 */
    @Test fun longRecordingsAndWideRowsLandInTheRightPlace() {
        AstraFront(astraKernel()).use { front ->
            for (n in listOf(0, 1, 160, 513, 160 * 103, 160 * 104, 160 * 207 + 5, 160 * 208, 60_000)) {
                val pcm = FloatArray(n) { SpectrumSignals.astra.getValue("speech")[it % 26_240] }
                val total = AstraF0.frames(n)
                val stride = total + 3
                val out = FloatArray(AstraF0.MELS * stride) { 777f }
                assertEquals(total, front.logMel(pcm, out, stride))
                val want = kotlinMel(pcm)
                for (m in 0 until AstraF0.MELS) {
                    assertArrayEquals("$n 个样本第 $m 带", want.copyOfRange(m * total, (m + 1) * total), out.copyOfRange(m * stride, m * stride + total), 1e-5f)
                    for (j in total until stride) assertEquals("空着的地方", 777f, out[m * stride + j], 0f)
                }
            }
        }
        val talk = SpectrumSignals.fbank.getValue("speech")
        KaldiFront(fbankKernel()).use { front ->
            assertArrayEquals("从中间开始", fbank(front, talk), fbank(front, FloatArray(700) { 0.5f } + talk + FloatArray(9), 700), 0f)
        }
    }

    // ===== 用不了的时候 =====

    @Test fun kotlinTakesOverWheneverNativeCannotRun() {
        val pcm = SpectrumSignals.astra.getValue("speech")
        val talk = SpectrumSignals.fbank.getValue("speech")
        val wantMel = kotlinMel(pcm)
        val wantFbank = kotlinFbank(talk)
        val broken = mapOf<String, () -> SpectrumKernel>(
            "库不在" to { SpectrumKernel({ HotPathSelfCheck.Result(null, true) }) { throw UnsatisfiedLinkError("whale_dsp") } },
            "自检没过" to { SpectrumKernel({ HotPathSelfCheck.Result("谱", false) }) {} },
            "自检时崩了" to { SpectrumKernel({ throw IllegalStateException("x") }) {} },
        )
        for ((why, make) in broken) {
            val kernel = make()
            AstraFront(kernel).use { assertArrayEquals(why, wantMel, mel(it, pcm), 0f) }
            KaldiFront(make()).use { assertArrayEquals(why, wantFbank, fbank(it, talk), 0f) }
            assertFalse(why, kernel.active)
            assertEquals(why, 0L, kernel.handled)
            assertTrue(why, kernel.verdict().startsWith("Kotlin（"))
        }
    }

    /** 开发者开关随时能拨，下一窗就换；关掉前端以后再叫它，也还是算得出来，只是换成 Kotlin。 */
    @Test fun theSwitchAndClosingBothFallBackCleanly() {
        val pcm = SpectrumSignals.astra.getValue("noise")
        val want = kotlinMel(pcm)
        val kernel = astraKernel()
        val front = AstraFront(kernel)
        assertArrayEquals(want, mel(front, pcm), 1e-5f)
        assertEquals(1L, kernel.handled)
        WhaleHotPath.enabled = false
        assertArrayEquals("开关关着，逐位等于 Kotlin", want, mel(front, pcm), 0f)
        assertEquals("Kotlin（开发者对照，C++ 可用）", kernel.verdict())
        WhaleHotPath.enabled = true
        mel(front, pcm)
        assertEquals("拨回来接着用 C++", 2L, kernel.handled)
        front.close()
        front.close()
        assertArrayEquals("关了以后不碰已经放掉的内存", want, mel(front, pcm), 0f)
        assertEquals(2L, kernel.handled)
    }

    @Test fun oneThrowTurnsNativeOffForGood() {
        val kernel = astraKernel()
        AstraFront(kernel).use { front ->
            assertTrue(kernel.active)
            val lease = kernel.open({ 0L }, {})
            assertFalse("内存不够时没有工作区，但不算坏", lease.ready)
            AstraFront(kernel) { 0L }.use { starved ->
                assertEquals("别的都在用 C++，这一块其实是 Kotlin 算的", "Kotlin（C++ 内存不够）", starved.verdict())
                assertArrayEquals(kotlinMel(FloatArray(400) { 0.1f }), mel(starved, FloatArray(400) { 0.1f }), 0f)
            }
            assertEquals(kernel.verdict(), front.verdict())
            assertEquals(WhaleHotPath.REJECTED, lease.compute { 5 })
            assertTrue(kernel.active)
            val other = kernel.open(SpectrumNative::nativeOpenMel, SpectrumNative::nativeCloseMel)
            assertEquals(WhaleHotPath.REJECTED, other.compute { throw UnsatisfiedLinkError("nativeMel") })
            other.close()
            assertFalse("抛过一次就不再试", kernel.active)
            assertArrayEquals(kotlinMel(FloatArray(400) { 0.1f }), mel(front, FloatArray(400) { 0.1f }), 0f)
            assertTrue(kernel.verdict(), kernel.verdict().contains("UnsatisfiedLinkError"))
        }
    }

    /** 参数不对的，C++ 自己也认得出来：不写、不读界外；Kotlin 这一层先拦一道，报错和以前一样。 */
    @Test fun wrongSizesAreRefusedUntouched() {
        val handle = SpectrumNative.nativeOpenMel()
        val other = SpectrumNative.nativeOpenFbank()
        try {
            val pcm = FloatArray(1_600)
            for ((size, stride) in listOf(AstraF0.MELS * 11 - 1 to 11, AstraF0.MELS * 11 to 10, AstraF0.MELS * 11 to -11, 0 to 11, 100 to Int.MAX_VALUE)) {
                val out = FloatArray(size) { 5f }
                assertEquals(WhaleHotPath.REJECTED, SpectrumNative.nativeMel(handle, pcm, out, stride))
                assertTrue(out.all { it == 5f })
            }
            val talk = FloatArray(KaldiFbank.SAMPLES + 10)
            val out = FloatArray(KaldiFbank.FRAMES * KaldiFbank.BINS) { 5f }
            for (from in listOf(-1, 11, Int.MAX_VALUE, Int.MIN_VALUE)) assertEquals(WhaleHotPath.REJECTED, SpectrumNative.nativeFbank(other, talk, from, out))
            assertEquals(WhaleHotPath.REJECTED, SpectrumNative.nativeFbank(other, talk, 0, FloatArray(out.size - 1)))
            assertEquals("没有工作区", WhaleHotPath.REJECTED, SpectrumNative.nativeFbank(0L, talk, 0, out))
            assertEquals("没有工作区", WhaleHotPath.REJECTED, SpectrumNative.nativeMel(0L, pcm, FloatArray(AstraF0.MELS * 11), 11))
            assertTrue(out.all { it == 5f })
        } finally {
            SpectrumNative.nativeCloseMel(handle)
            SpectrumNative.nativeCloseFbank(other)
        }
        AstraFront(astraKernel()).use { front -> assertThrows(IllegalArgumentException::class.java) { front.logMel(FloatArray(1_600), FloatArray(AstraF0.MELS * 11), 10) } }
        KaldiFront(fbankKernel()).use { front ->
            assertThrows(IllegalArgumentException::class.java) { front.into(FloatArray(KaldiFbank.SAMPLES), 1, FloatArray(KaldiFbank.FRAMES * KaldiFbank.BINS)) }
        }
    }

    // ===== 线程和内存 =====

    /** 音高线程和防串麦线程各算各的，同时有人在关：结果一个数都不变，正算着的那块内存不会被抽走。 */
    @Test(timeout = 120_000) fun twoThreadsAndALateCloseNeverDisturbEachOther() {
        val pcm = SpectrumSignals.astra.getValue("noise")
        val talk = SpectrumSignals.fbank.getValue("speech")
        val mels = astraKernel()
        val banks = fbankKernel()
        val wantMel = AstraFront(mels).use { mel(it, pcm) }
        val wantFbank = KaldiFront(banks).use { fbank(it, talk) }
        repeat(12) { round ->
            val mine = AstraFront(mels)
            val side = KaldiFront(banks)
            val wrong = AtomicInteger()
            val stop = AtomicBoolean()
            val failure = AtomicReference<Throwable>()
            val laps = List(2) { AtomicInteger() }
            fun loop(lap: AtomicInteger, work: () -> Boolean) = Thread {
                try {
                    while (!stop.get()) {
                        if (!work()) wrong.incrementAndGet()
                        lap.incrementAndGet()
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }.apply { isDaemon = true; start() }
            // 两条都得走到，一条替不了另一条；有一条出错就不等了。
            fun waitFor(goal: List<Int>) {
                while (failure.get() == null && laps.indices.any { laps[it].get() < goal[it] }) Thread.sleep(1)
            }
            val threads = listOf(
                loop(laps[0]) { mel(mine, pcm).let { got -> got.indices.all { abs(got[it] - wantMel[it]) < 1e-5f } } },
                loop(laps[1]) { fbank(side, talk).let { got -> got.indices.all { abs(got[it] - wantFbank[it]) < 1e-5f } } },
            )
            waitFor(listOf(3, 3))
            // 第三条线程来关：关完以后那两条还在用，得自己换成 Kotlin。
            mine.close()
            side.close()
            // 关的时候可能正算着一次，所以多等一次，保证有一整次是关了以后才开始的。
            waitFor(laps.map { it.get() + 2 })
            stop.set(true)
            threads.forEach { it.join(20_000) }
            failure.get()?.let { throw AssertionError("第 $round 轮有一条线程出错", it) }
            assertTrue("第 $round 轮收得了工", threads.none { it.isAlive })
            assertEquals("第 $round 轮", 0, wrong.get())
        }
    }

    /** 接到音高和声纹那两条链上：算完要关，算着的时候 Java 这边不分配。 */
    @Test fun wiredIntoThePitchAndVoicePrintChains() {
        val pcm = SpectrumSignals.astra.getValue("noise")
        val mels = astraKernel()
        AstraPitch(AstraFront(mels)) { mel, logits -> for (i in logits.indices) logits[i] = mel[i % mel.size] }.use { pitch ->
            val byKotlin = AstraPitch { mel, logits -> for (i in logits.indices) logits[i] = mel[i % mel.size] }
            assertArrayEquals(byKotlin.window(pcm), pitch.window(pcm), 0.05f)
            repeat(30) { HotPathSignals.allocatedBytes() }
            repeat(20) { pitch.window(pcm) }
            val before = HotPathSignals.allocatedBytes()
            repeat(40) { pitch.window(pcm) }
            val each = (HotPathSignals.allocatedBytes() - before) / 40
            assertTrue("每窗分配 $each 字节", each < 16)
            assertEquals("一窗都没有退回 Kotlin", 0L, mels.rejected)
            assertEquals(61L, mels.handled)
        }
        val banks = fbankKernel()
        val talk = SpectrumSignals.fbank.getValue("speech")
        val seen = ArrayList<FloatArray>()
        VoicePrint(KaldiFront(banks)) { features, out -> seen += features.copyOf(); for (i in out.indices) out[i] = features[i] }.use { print ->
            assertTrue(print.of(talk, 0, FloatArray(VoicePrint.SIZE)))
        }
        assertArrayEquals(kotlinFbank(talk), seen.single(), 1e-5f)
        assertEquals(1L, banks.handled)
    }

    // ===== 主机检查器 =====

    /** 手机上走 NEON 那一支，电脑上走便携的那一支：两支都过地址、未定义行为和泄漏检查，全部结果的指纹一样。 */
    @Test fun sanitizersPassAndBothBranchesGiveTheSameBits() {
        val digests = listOf(false, true).map { neon ->
            val (exit, log) = HostNativeBuild.runSanitizedSpectrumSelfTest(neon)
            assertEquals("ASan / UBSan / LSan 自测：\n$log", 0, exit)
            assertTrue(log, log.contains("spectrum selftest OK"))
            if (!neon) HostNativeBuild.note("[T-226] 对照定义硬算（AddressSanitizer + UBSan + LeakSanitizer）：\n${log.trim()}")
            checkNotNull(Regex("digest ([0-9a-f]{16})").find(log)) { log }.groupValues[1]
        }
        assertEquals("NEON 那一支和便携的那一支逐位相同", digests[0], digests[1])
        val (exit, log) = HostNativeBuild.runSpectrumRaceCheck()
        assertEquals("ThreadSanitizer：\n$log", 0, exit)
        assertTrue(log, log.contains("spectrum race OK"))
        HostNativeBuild.note("[T-226] NEON 分支指纹 ${digests[1]} 与便携分支一致；ThreadSanitizer 三条线程 0 告警")
    }

    @Test fun nothingIsAllocatedOnceOpenAndTheCostIsReported() {
        val (exit, log) = HostNativeBuild.runSpectrumAllocationCount()
        assertTrue(log, log.contains("spectrum allocations and frees in 200 windows: 0"))
        assertEquals(log, 0, exit)
        val (measured, cost) = HostNativeBuild.runSpectrumBench()
        assertEquals(cost, 0, measured)

        fun median(work: () -> Unit): Long {
            repeat(150) { work() }
            return LongArray(101) { val from = System.nanoTime(); work(); (System.nanoTime() - from) / 1_000 }.sorted()[50]
        }
        val pcm = SpectrumSignals.astra.getValue("noise")
        val talk = SpectrumSignals.fbank.getValue("speech")
        val mel = FloatArray(AstraF0.MELS * AstraF0.FRAMES)
        val features = FloatArray(KaldiFbank.FRAMES * KaldiFbank.BINS)
        val oldMel = AstraMel()
        val oldFbank = KaldiFbank()
        AstraFront(astraKernel()).use { newMel ->
            KaldiFront(fbankKernel()).use { newFbank ->
                HostNativeBuild.note(
                    "[T-226] CI 主机上一窗的中位耗时（不代表手机）：AstraF0 谱 Kotlin ${median { oldMel.logMel(pcm, mel, AstraF0.FRAMES) }} us → C++ 连 JNI ${median { newMel.logMel(pcm, mel, AstraF0.FRAMES) }} us；" +
                        "CAM++ 谱 Kotlin ${median { oldFbank.into(talk, 0, features) }} us → C++ 连 JNI ${median { newFbank.into(talk, 0, features) }} us；C++ 单独跑：${cost.trim()}",
                )
            }
        }
    }
}
