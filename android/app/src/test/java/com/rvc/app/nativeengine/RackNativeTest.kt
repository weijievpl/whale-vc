/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.EchidnaRack
import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import com.rvc.app.nativeengine.HotPathSignals.assertSameBits
import com.rvc.app.nativeengine.HotPathSignals.noise
import com.rvc.app.nativeengine.HotPathSignals.voice
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * T-130：机架改成「逐级整块、零拷贝、收尾只跨一次 JNI」之后，声音必须与改写前一模一样。
 * 编的是出货的 C++ 源码，经出货的 Kotlin 入口调用。
 */
class RackNativeTest {
    private val int = Int::class.java
    private val floats = FloatArray::class.java
    private val create = EchidnaRack::class.java
        .getDeclaredMethod("nativeCreate", int, int, int, int, String::class.java).apply { isAccessible = true }
    private val process = EchidnaRack::class.java
        .getDeclaredMethod("nativeProcess", Long::class.java, floats, floats, int, floats).apply { isAccessible = true }

    private val full = EchidnaRack.Params(
        masterEnabled = true, eqOn = true, eqGains = listOf(3f, -2f, 0f, 2.5f, 4f), compOn = true,
        highpassHz = 110f, reverbOn = true, deesserOn = true,
    )
    private val configs = listOf(full.toPostJson(), full.copy(reverbOn = false).toPostJson(), full.copy(masterEnabled = false).toPostJson())
    private val tiers = NativeEngineConfig.Tier.entries.map { it.blockSamples }.distinct()

    @Before fun attachNative() = HostNativeBuild.load()

    /** 单声道机架；进程里没有 libwhale_dsp.so，所以只能反射拿出货的建机架入口。 */
    private fun handle(json: String, maxFrames: Int = EchidnaRack.POST_MAX_FRAMES): Long {
        val handle = create.invoke(EchidnaRack, 48_000, 1, 0, maxFrames, json) as Long
        assertTrue("机架建不出来", handle != 0L)
        return handle
    }

    private fun rack(json: String, maxFrames: Int = EchidnaRack.POST_MAX_FRAMES) =
        EchidnaRack.Detached(handle(json, maxFrames), maxFrames)

    private fun envelope(size: Int, seed: Long) = RmsEnvelopeMix.envelope(noise(size, seed, 0.3f), 0, size)

    @Test fun theStagedRackMatchesTheOldPerSampleRackUnderSanitizers() {
        val (exit, log) = HostNativeBuild.runSanitizedRackSelfTest()
        assertEquals("ASan / UBSan / LSan 自测：\n$log", 0, exit)
        assertTrue(log, log.contains("rack selftest OK"))
        HostNativeBuild.note("[T-130] ${log.trim()}（AddressSanitizer + UBSan + LeakSanitizer）")
    }

    /** T-198：「自然清亮（去闷）」真的过一遍出货的机架：闷的那段低了，咬字那段高了，都是小幅度，响的地方不破。 */
    @Test fun theClearPresetTakesOffTheMuffleWithoutGettingHarsh() {
        val json = com.rvc.app.rack.RackPreset.CLEAR.on(com.rvc.app.EchidnaRack.Params()).toPostJson()
        /** 一秒纯音进去，后半秒的响度变了多少 dB。 */
        fun gain(hz: Double, levelDb: Double): Double = rack(json).use { rack ->
            val amp = Math.pow(10.0, levelDb / 20)
            val tone = FloatArray(48_000) { (amp * Math.sin(2 * Math.PI * hz * it / 48_000)).toFloat() }
            for (at in tone.indices step 4_800) {
                val block = tone.copyOfRange(at, at + 4_800)
                assertTrue(rack.processInPlace(block, block.size))
                block.copyInto(tone, at)
            }
            20 * Math.log10(Math.sqrt((24_000 until 48_000).sumOf { tone[it].toDouble() * tone[it] } / 24_000) * Math.sqrt(2.0) / amp)
        }
        val mid = gain(1_000.0, -54.0)
        val shape = listOf(100, 250, 300, 350, 400, 2_000, 3_500, 5_000, 8_000, 12_000, 16_000).associateWith { gain(it.toDouble(), -54.0) - mid }
        HostNativeBuild.note("[T-198] 去闷预设相对 1 kHz：" + shape.entries.joinToString("，") { "${it.key} Hz ${"%+.1f".format(it.value)} dB" })
        for (hz in listOf(250, 300, 350)) assertTrue("$hz Hz ${shape[hz]}", shape.getValue(hz) in -2.6..-0.9)
        for (hz in listOf(3_500, 5_000, 8_000)) assertTrue("$hz Hz ${shape[hz]}", shape.getValue(hz) in 1.5..3.5)
        assertTrue("低音不动", abs(shape.getValue(100)) < 0.6)
        assertTrue("最高的一段不再往上推", shape.getValue(16_000) < 1.0)

        val steadier = gain(500.0, -34.0) - gain(500.0, -8.0)
        assertTrue("响的收一点、轻的不动：$steadier", steadier in 2.0..8.0)
        assertTrue("齿音冒尖时收住", gain(8_000.0, -8.0) < gain(8_000.0, -54.0) - 3)

        rack(json).use { rack ->
            repeat(20) { k ->
                val loud = voice(4_800, 180.0, k + 1L).also { for (i in it.indices) it[i] *= 3f }
                assertTrue(rack.processInPlace(loud, loud.size))
                assertTrue("第 $k 块破了", loud.all { it.isFinite() && abs(it) <= 1f })
            }
        }
    }

    /** 不做快慢断言（共享 runner 抖动大）；-O0 就是以前预览包里机架的编译方式。 */
    @Test fun hostTimingsOfTheRackAreLoggedForTheReviewer() {
        for ((name, flags) in listOf("O0" to listOf("-O0"), "shipped" to HostNativeBuild.shippedFlags)) {
            val (exit, log) = HostNativeBuild.runRackBench(name, flags)
            assertEquals(log, 0, exit)
            val lines = log.trim().lines()
            assertEquals(log, 4, lines.size)
            for (line in lines) HostNativeBuild.note("[T-130] 主机实测 ${flags.joinToString(" ")}：$line")
        }
    }

    @Test fun oneCrossingSoundsExactlyLikeTheTwoSteps() {
        for ((c, json) in configs.withIndex()) {
            for (size in tiers) {
                for (rate in listOf(0f, 0.25f, 0.8f)) {
                    rack(json).use { merged ->
                        rack(json).use { stepwise ->
                            repeat(3) { k ->
                                val pcm = voice(size, 130.0 + 25 * k, k + 1L)
                                val wanted = envelope(size, 40L + k)
                                val expected = pcm.copyOf()
                                RmsEnvelopeMix.applyWith(expected, wanted, rate, FloatArray(wanted.size), FloatArray(wanted.size))
                                assertTrue(stepwise.processInPlace(expected, size))
                                val actual = pcm.copyOf()
                                assertTrue(merged.finishInPlace(actual, size, wanted, rate))
                                assertSameBits("配置 $c 块长 $size rate=$rate 第 $k 块", expected, actual)
                            }
                        }
                    }
                }
            }
        }
    }

    @Test fun theCaptureRackReportsPeaksAndLeavesTheInputAlone() {
        val json = EchidnaRack.Params(eqOn = true, eqGains = listOf(9f, 9f, 9f, 9f, 9f)).toJson()
        val separate = handle(json, 4_096)
        EchidnaRack.Detached(separate, 4_096).use {
            rack(json, 4_096).use { inPlace ->
                repeat(3) { k ->
                    val source = noise(960, 7L + k, 0.2f)
                    val input = source.copyOf()
                    val output = FloatArray(1_440) { 7f }
                    val peaks = FloatArray(2)
                    assertEquals(0, process.invoke(EchidnaRack, separate, input, output, 960, peaks))
                    assertSameBits("输入不动", source, input)
                    assertTrue("块外不写", (960 until 1_440).all { output[it] == 7f })
                    assertEquals("处理前峰值", source.maxOf { abs(it) }, peaks[0], 0f)
                    assertEquals("处理后峰值", (0 until 960).maxOf { abs(output[it]) }, peaks[1], 0f)
                    val buffer = source.copyOf()
                    assertTrue(inPlace.processInPlace(buffer, 960))
                    assertSameBits("原地处理与分开两块内存一样", output.copyOf(960), buffer)
                }
            }
        }
    }

    @Test fun refusedCallsNeverTouchTheBuffer() {
        val pcm = noise(24_000, 5L)
        val buffer = pcm.copyOf()
        val wanted = envelope(24_000, 6L)
        rack(configs[0], 14_400).use { rack ->
            assertFalse("超过建机架时的上限", rack.finishInPlace(buffer, 14_401, wanted, 0.3f))
            assertFalse("没有包络", rack.finishInPlace(buffer, 14_400, FloatArray(0), 0.3f))
            assertFalse("比缓冲长", rack.finishInPlace(buffer.copyOf(100), 101, wanted, 0.3f))
            rack.close()
            assertFalse("已关闭", rack.finishInPlace(buffer, 14_400, wanted, 0.3f))
        }
        // 帧表放在栈上：128 帧（61,440 个样本）以内才受理，出货最长一块是 50 帧。
        val long = noise(61_441, 5L)
        rack(configs[0], 65_536).use { rack ->
            val copy = long.copyOf()
            assertFalse(rack.finishInPlace(copy, 61_441, wanted, 0.3f))
            assertSameBits("被拒的块原样", long, copy)
            assertTrue(rack.finishInPlace(copy, 61_440, wanted, 0.3f))
        }
        assertSameBits("被拒的块原样", pcm, buffer)
        assertTrue("出货最长一块远在上限之内", RmsEnvelopeMix.frames(EchidnaRack.POST_MAX_FRAMES) <= 64)
    }

    @Test fun finishingABlockAllocatesNothing() {
        val pcm = voice(14_400, 150.0, 2L)
        val wanted = envelope(14_400, 3L)
        rack(configs[0]).use { rack ->
            repeat(30) { allocatedBytes() }
            repeat(10) { rack.finishInPlace(pcm, pcm.size, wanted, 0.3f) }
            val before = allocatedBytes()
            repeat(40) { rack.finishInPlace(pcm, pcm.size, wanted, 0.3f) }
            val perBlock = (allocatedBytes() - before) / 40
            assertTrue("每块分配 $perBlock 字节", perBlock < 16)
        }
    }

    private fun text(rel: String) = HostNativeBuild.appFile(rel).readText().replace("\r\n", "\n")

    @Test fun theBridgeBorrowsBlocksAndMatchesTheKotlinDeclarations() {
        val bridge = text("src/main/cpp/whale_dsp_jni.cpp")
        for (copying in listOf("GetFloatArrayRegion", "GetFloatArrayElements", "NewFloatArray", "inputScratch", "outputScratch")) {
            assertFalse("样本不再搬运：$copying", bridge.contains(copying))
        }
        assertEquals("只有两个峰值写回 Java", 1, Regex("SetFloatArrayRegion\\(").findAll(bridge).count())
        assertTrue(bridge.contains("env->SetFloatArrayRegion(peaks, 0, kPeaks, measured);"))
        val rack = text("src/main/java/com/rvc/app/EchidnaRack.kt")
        val externals = Regex("^ *private external fun (\\w+)\\(", RegexOption.MULTILINE).findAll(rack).map { it.groupValues[1] }.toSet()
        val exported = Regex("Java_com_rvc_app_EchidnaRack_(\\w+)\\(").findAll(bridge).map { it.groupValues[1] }.toList()
        assertEquals("nativeCreate nativeProcess nativeFinish nativeConfigure nativeDestroy nativeVersion".split(' ').toSet(), externals)
        assertEquals(externals, exported.toSet())
        assertEquals("每个入口恰好一个实现", externals.size, exported.size)
    }

    @Test fun theEngineMergesOnlyWhenNothingSitsBetweenTheTwoSteps() {
        val engine = text("src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt")
        val emit = engine.substringAfter("    private fun emit(").substringBefore("\n    }\n")
        val steps = listOf(
            "if (!smoothedGain.applyBlock(output, inputEnvelope, rateFrames, generator.serial)) {",
            "if (!formant && finishInOneCall(output, inputEnvelope, rmsMix)) return@finish",
            "RmsEnvelopeMix.applyWith(output, inputEnvelope, rmsMix, synthOutEnv, synthGains)",
        ).map { emit.indexOf(it) }
        assertTrue("平滑增益优先，合并其次，分步兜底：$steps", steps.first() >= 0 && steps == steps.sorted())
        val merged = engine.substringAfter("private fun finishInOneCall(").substringBefore("\n    }\n")
        assertTrue("直通不处理；开发者对照选了 Kotlin 就不合并",
            merged.contains("if (inputEnvelope == null || RmsEnvelopeMix.isBypass(rmsMix) || !WhaleHotPath.active) return false"))
        val preview = text("src/main/java/com/rvc/app/AppAudioPreview.kt")
        assertTrue("采集侧的峰值由机架带回", preview.contains("if (rack.process(block, rackOut, nproc, rackPeaks)) {"))
        assertTrue("体检口径不变", preview.contains("if (prePk > 1e-4 && outPk > prePk * 2.5 && outPk > 1.0) {"))
        assertEquals("缓冲在线程外分配一次", 1, Regex("FloatArray\\(2\\)").findAll(preview).count())
    }
}
