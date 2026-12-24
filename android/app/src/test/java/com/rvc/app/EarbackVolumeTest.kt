/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import kotlin.math.abs
import kotlin.math.log10
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-130：耳返有自己的音量，0–100% 一格 1%，拖动当场生效，对方听到的不受影响。 */
class EarbackVolumeTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
    private fun String.occurrences(part: String): Int = split(part).size - 1

    @Test fun everyStepIsLouderAndHalfSoundsLikeHalf() {
        assertEquals("拖到底就是没声音", 0f, EarbackVolume.gain(0), 0f)
        assertEquals("拖满就是原样", 1f, EarbackVolume.gain(100), 0f)
        val steps = (0..100).map(EarbackVolume::gain)
        assertTrue("一百格每一格都更响", steps.zipWithNext().all { (a, b) -> b > a })
        assertEquals("一半是 −12 dB，听感差不多减半", -12f, 20f * log10(EarbackVolume.gain(50)), .1f)
        assertEquals(EarbackVolume.gain(0), EarbackVolume.gain(-7), 0f)
        assertEquals(EarbackVolume.gain(100), EarbackVolume.gain(250), 0f)
        assertEquals("没拖过就是老样子", 100, EarbackVolume.DEFAULT_PERCENT)
    }

    /** 低延迟输出那一路自己乘音量：换音量的那一块从旧音量走到新音量，相邻采样之间没有台阶。 */
    @Test fun changingTheVolumeNeverJumpsBetweenBlocks() {
        val block = FloatArray(480) { 1f }
        val out = FloatArray(480)
        val heard = ArrayList<Float>()
        var from = EarbackVolume.gain(100)
        for (percent in listOf(100, 60, 0, 0, 35, 100)) {
            val to = EarbackVolume.gain(percent)
            OboeOutputPolicy.copyWithGainRamp(block, out, from, to)
            assertEquals("这一块结束时已经到位", to, out.last(), 1e-6f)
            heard += out.toList()
            from = to
        }
        val worst = heard.zipWithNext().maxOf { (a, b) -> abs(a - b) }
        assertTrue("最大台阶 $worst", worst <= 1f / 480f + 1e-6f)
        assertArrayEquals("原来那份（也是送去注入的那份）一个采样都没动", FloatArray(480) { 1f }, block, 0f)
        val flat = FloatArray(480)
        OboeOutputPolicy.copyWithLocalGain(block, flat, .25f)
        OboeOutputPolicy.copyWithGainRamp(block, out, .25f, .25f)
        assertArrayEquals("音量没变时和直接乘完全一样", flat, out, 0f)
    }

    @Test fun thePlaybackLoopAppliesItLiveAndOnlyToTheEarback() {
        val preview = src("AppAudioPreview.kt")
        assertTrue(preview.contains("private fun localOutputGain(): Float = localPlaybackGain * earbackGain"))
        assertFalse("每一处写音量都算上耳返音量", preview.contains("0f else localPlaybackGain"))
        val loop = preview.substringAfter("val playback = Thread({").substringBefore("}, \"rvc-playback\")")
        val run = loop.substringAfter("while (!sess.stopping && PreviewSession.isOwner(sid) && !PreviewSession.isStopped(sid)) {\n                    val workStartNs")
        assertTrue("循环里每块看一眼，变了才写一次", run.contains("val localGain = localOutputGain()") && run.contains("if (wantedGain != trackGain) {"))
        assertEquals("音轨音量只在这一处写", 1, run.occurrences("track.setVolume("))
        assertTrue("第一块必写", loop.substringBefore("val localSink").contains("var trackGain = -1f"))
        val ramp = run.indexOf("OboeOutputPolicy.copyWithGainRamp(playBuf, localPlaybackBuf, oboeGain, localGain)")
        val inject = run.indexOf("VirtualMicEngine.writeRvcOutput(playBuf, OUTPUT_RATE, injectGain)")
        assertTrue("注入送的还是原来那一份", ramp in 0 until inject)
        assertFalse(src("VirtualMicEngine.kt").contains("earbackGain"))
        assertFalse("回听不跟着变小", src("GlassReplayCard.kt").contains("earbackGain"))
    }

    @Test fun theChoiceIsKeptAndShownOnlyWhileTheEarbackIsOn() {
        val vm = src("RvcViewModel.kt")
        val set = vm.substringAfter("fun setEarbackVolume(percent: Int) {").substringBefore("\n    }\n")
        assertTrue("当场生效", set.contains("AppAudioPreview.earbackGain = EarbackVolume.gain(next)"))
        assertTrue("下次打开还在", set.contains("putInt(EarbackVolume.PREFERENCE_KEY, next)"))
        assertFalse("不用重开变声", set.contains("setHalActive") || set.contains("AppAudioPreview.stop"))
        assertTrue("启动时先读回来", vm.substringBefore("private val _telemetryEnabled").contains("AppAudioPreview.earbackGain = EarbackVolume.gain("))
        assertTrue("听不见自己时，报告里看得到是不是调到了 0", vm.contains("append(\" earbackVolume=\")"))

        val listen = src("GlassBusScreen.kt").substringAfter("// ---- 「听」：耳返监听开关").substringBefore("// ---- 横向音色速切条")
        val fold = listen.substringAfter("GlassSwitch(on = earbackEnabled").substringBefore("WhaleHairline(")
        assertTrue("跟在开关下面，关着时收起", fold.contains("visible = earbackEnabled,") && fold.contains("{ EarbackVolumeRow(vm) }"))
        assertTrue("尊重减弱动效", fold.contains("if (reduceMotion) fadeIn(snap())") && fold.contains("if (reduceMotion) fadeOut(snap())"))
        val row = src("BusHomeCards.kt").substringAfter("internal fun EarbackVolumeRow(").substringBefore("\n}\n")
        assertTrue("0–100%，一格 1%", row.contains("valueRange = 0f..1f,") && row.contains("step = .01f,"))
        assertTrue(row.contains("vm.setEarbackVolume((it * 100f).roundToInt())"))
        assertEquals("一百零一个刻度都到得了", (0..100).toList(), (0..100).map { Math.round(RackSliderMath.snap(it / 100f, 0f, 1f, .01f) * 100f) })
    }
}
