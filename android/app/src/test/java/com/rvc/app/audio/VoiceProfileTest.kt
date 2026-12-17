/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.RackGuidePolicy
import com.rvc.app.audio.VoiceProfileAnalyzer.Segment
import com.rvc.app.audio.VoiceProfileAnalyzer.Style
import java.io.File
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 C1：个人声纹档案（5 秒快标 + 25 秒四段精调），只存统计量、不存录音、可删除。 */
class VoiceProfileTest {

    private fun tone(amp: Float, seconds: Int, hz: Float = 150f) = FloatArray(16_000 * seconds) { (amp * sin(2 * PI * hz * it / 16_000)).toFloat() }

    private fun noise(amp: Float, seconds: Int): FloatArray {
        var x = 7L
        return FloatArray(16_000 * seconds) {
            x = (1103515245L * x + 12345L) and 0x7fffffffL
            (amp * ((x.toDouble() / 2147483648.0) * 2.0 - 1.0)).toFloat()
        }
    }

    private fun f0Ramp(frames: Int, from: Float, to: Float) = FloatArray(frames) { from + (to - from) * it / (frames - 1) }

    @Test
    fun quickProfileStoresPercentilesLoudnessAndFoldsOctaveErrors() {
        val f0 = f0Ramp(500, 100f, 160f).also { for (i in 0 until it.size step 25) it[i] *= 2f }
        val p = VoiceProfileAnalyzer.analyze(listOf(Segment(null, tone(0.1f, 5), f0)), VoiceProfile.Mode.QUICK, now = 1L)
        assertNotNull(p)
        p!!
        assertEquals(106f, p.f0P10, 1.5f)
        assertEquals(130f, p.f0P50, 1.5f)
        assertTrue("偶发倍频误判被折回，不会把 p90 拉高一个八度：${p.f0P90}", p.f0P90 in 150f..160f)
        assertEquals("响度 = 0.1 振幅正弦的 dBFS", (20 * log10(0.1 / sqrt(2.0))).toFloat(), p.loudnessDb, 0.2f)
        assertNull("快标没有清辅音段", p.sibilanceDb)
        assertEquals(VoiceProfile.Mode.QUICK, p.mode)
    }

    @Test
    fun fineProfileUsesTheFourStylesForRangeDynamicsAndSibilance() {
        val segments = listOf(
            Segment(Style.FLAT, tone(0.1f, 6), f0Ramp(600, 120f, 140f)),
            Segment(Style.HIGH, tone(0.3f, 6), f0Ramp(600, 180f, 220f)),
            Segment(Style.SOFT, tone(0.03f, 6), FloatArray(600) { if (it % 3 == 0) 130f else 0f }),
            Segment(Style.CONSONANT, noise(0.1f, 7), FloatArray(700) { 900f }),
        )
        val p = VoiceProfileAnalyzer.analyze(segments, VoiceProfile.Mode.FINE, now = 2L)
        assertNotNull(p)
        p!!
        assertEquals("动态范围 = 高昂 − 轻声 = 20dB", 20f, p.dynamicRangeDb, 0.5f)
        assertTrue("高昂段把 p90 抬到 200Hz 以上：${p.f0P90}", p.f0P90 > 200f)
        assertTrue("清辅音段的高 F0 不参与音高统计", p.f0P90 < 230f)
        assertNotNull("精调有齿音度", p.sibilanceDb)
        val dark = VoiceProfileAnalyzer.analyze(listOf(Segment(null, tone(0.1f, 5), f0Ramp(500, 120f, 140f))), VoiceProfile.Mode.QUICK)!!
        val brightPcm = tone(0.1f, 5).also { b -> val n = noise(0.05f, 5); for (i in b.indices) b[i] += n[i] }
        val bright = VoiceProfileAnalyzer.analyze(listOf(Segment(null, brightPcm, f0Ramp(500, 120f, 140f))), VoiceProfile.Mode.QUICK)!!
        assertTrue("带高频的声音更亮：${bright.brightnessDb} > ${dark.brightnessDb}", bright.brightnessDb > dark.brightnessDb)
    }

    @Test
    fun tooLittleVoiceGivesNoProfile() {
        assertNull(VoiceProfileAnalyzer.analyze(listOf(Segment(null, tone(0.1f, 5), FloatArray(500) { if (it < 20) 130f else 0f })), VoiceProfile.Mode.QUICK))
        assertNull(VoiceProfileAnalyzer.analyze(emptyList(), VoiceProfile.Mode.QUICK))
    }

    @Test
    fun storageIsOneLineOfNumbersAndRejectsGarbage() {
        val p = VoiceProfile(VoiceProfile.Mode.FINE, 96f, 118f, 152f, 0.6f, -24f, 18f, -9f, -3f, 1_700_000_000_000L)
        val line = p.encode()
        assertEquals(p, VoiceProfile.decode(line))
        assertEquals("11 个字段、无录音", 11, line.split('|').size)
        assertTrue("一行数字，几十个字符", line.length < 120)
        assertNull(VoiceProfile.decode("v1|FINE|abc"))
        assertNull(VoiceProfile.decode("v0|FINE|96|118|152|0.6|-24|18|-9|-3|1"))
        assertNull("p10 > p50 视为损坏", VoiceProfile.decode(p.copy(f0P10 = 200f).encode()))
        assertNull(VoiceProfile.decode(null))
        assertEquals(VoiceProfile.Mode.QUICK, VoiceProfile.decode(p.copy(mode = VoiceProfile.Mode.QUICK, sibilanceDb = null).encode())?.mode)
    }

    @Test
    fun calibrationLengthsAndPitchTowardTheRole() {
        assertEquals(5, VoiceProfileAnalyzer.QUICK_SECONDS)
        assertEquals("四段精调共 25 秒", 25, VoiceProfileAnalyzer.FINE_SECONDS)
        assertTrue(Style.entries.all { it.prompt.isNotBlank() })
        assertEquals(12, RackGuidePolicy.pitchToward(110f, 220f))
        assertEquals(-5, RackGuidePolicy.pitchToward(200f, 150f))
    }

    @Test
    fun rawAudioNeverTouchesDiskAndTheProfileCanBeDeleted() {
        for (file in listOf("VoiceCalibrationCapture.kt", "audio/VoiceProfile.kt")) {
            val src = File("src/main/java/com/rvc/app/$file").readText()
            for (io in listOf("FileOutputStream", "writeBytes", "File(", "openFileOutput")) {
                assertFalse("$file 不写文件：$io", src.contains(io))
            }
        }
        // 【PR 3】录音移到录音机 Sheet：快标 5 秒、精调逐段念四种语气，删除声纹也在那里。
        val sheet = File("src/main/java/com/rvc/app/CalibrationRecorderSheet.kt").readText()
        assertTrue(sheet.contains("segment(CalibrationPrompter.quick(CalibrationPrompter.Phase.RECORDING), VoiceProfileAnalyzer.QUICK_SECONDS)"))
        assertTrue("精调逐段念四种语气", sheet.contains("val styles = VoiceProfileAnalyzer.Style.entries"))
        assertTrue(sheet.contains("GlassMicroCapsule(text = \"删除声纹\", onClick = { vm?.clearVoiceProfile(); calibrationPlans = emptyList(); status = \"已删除个人声纹\" })"))
        val vm = File("src/main/java/com/rvc/app/RvcViewModel.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.substringAfter("fun clearVoiceProfile() {").substringBefore("\n    }").contains("remove(com.rvc.app.audio.VoiceProfile.PREF_KEY)"))
    }
}
