/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.audio.ModelVoiceCard
import com.rvc.app.audio.VoiceProfile
import com.rvc.app.nativeengine.F0Refiner
import com.rvc.app.nativeengine.NativeRvcEngine
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 听感 P0：男低音 → 女声场景的三处代码根因（前级高通切基频、目标音域不生效、起音半频误判被删）。 */
class VoiceQualityFixTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private fun highpass(json: String): Pair<Boolean, String>? =
        Regex("\"highpass\":\\{\"enabled\":(true|false),\"frequency_hz\":([0-9.]+)\\}").find(json)?.let { (it.groupValues[1] == "true") to it.groupValues[2] }

    @Test
    fun thePreStageHighpassNeverCutsAMaleFundamental() {
        val m2f = EchidnaRackPresets.all.first { it.id == EchidnaRackPresets.Id.M2F }.params
        assertEquals("预设意图仍是 110Hz", 110f, m2f.highpassHz, 0f)
        assertEquals("前级只滤隆隆声：60Hz（98Hz 男低音的基频完整进音高识别）", true to "60.0", highpass(m2f.toPreJson()))
        assertEquals("110Hz 挪到后级，作用在变声后的女声上", true to "110.0", highpass(m2f.toPostJson()))
        val low = EchidnaRack.Params(highpassOn = true, highpassHz = 50f)
        assertEquals(true to "50.0", highpass(low.toPreJson()))
        assertEquals("不高于上限时后级不重复", false, highpass(low.toPostJson())?.first)
        val off = EchidnaRack.Params(highpassOn = false, highpassHz = 120f)
        assertEquals(false, highpass(off.toPreJson())?.first)
        assertEquals(false, highpass(off.toPostJson())?.first)
        assertTrue(EchidnaRack.PRE_HIGHPASS_MAX_HZ < 65f)
    }

    @Test
    fun subHarmonicOnsetsOfALowMaleVoiceFoldBackInsteadOfBecomingUnvoiced() {
        val t = NativeRvcEngine.T
        val onset = FloatArray(t) { if (it < 20) 0f else 98f }.also { it[20] = 49f }
        val r = F0Refiner(t).also { it.prosodyGuard = true }
        r.refine(onset, 1, 30, 65)
        assertEquals("起音帧的半频误判折回 98Hz，不被当成气泡音删掉", 98f, onset[20], 0.5f)
        assertEquals(0L, r.fryFrames)
        val run = FloatArray(t) { 98f }.also { for (k in 40..43) it[k] = 49f }
        val r2 = F0Refiner(t).also { it.prosodyGuard = true }
        r2.refine(run, 1, 30, 65)
        assertTrue("元音中段一串半频误判由八度纠错整段折回", (40..43).all { kotlin.math.abs(run[it] - 98f) < 0.5f })
        assertTrue(r2.octaveFixes >= 4)
    }

    @Test
    fun targetCapsulesWriteThePitchAndAnEstimatedReference() {
        val bass = VoiceProfile(VoiceProfile.Mode.QUICK, 80f, 98f, 118f, 0.6f, -24f, 12f, -9f, null, 1L)
        assertEquals("98Hz → 女声 210Hz = +13 半音", 13, ModelVoiceCard.autoPitch(bass, 210f))
        val dir = Files.createTempDirectory("target-ref").toFile()
        try {
            RoleReferenceProfiler.writeCatalogReference(dir, 210f, RoleReferenceProfiler.TARGET_ESTIMATE_LABEL)
            val saved = RoleReferenceProfiler.read(dir)
            assertEquals(210f, saved?.refF0Hz ?: 0f, 0.01f)
            assertEquals("目标音域估算", saved?.sourceLabel)
            RoleReferenceProfiler.writeCatalogReference(dir, 250f)
            assertEquals("目录写入沿用原标签", "catalog preset", RoleReferenceProfiler.read(dir)?.sourceLabel)
            RoleReferenceProfiler.writeCatalogReference(dir, 160f, RoleReferenceProfiler.TARGET_ESTIMATE_LABEL)
            assertEquals("只覆盖目标估算，不覆盖目录标的", 250f, RoleReferenceProfiler.read(dir)?.refF0Hz ?: 0f, 0f)
        } finally {
            dir.deleteRecursively()
        }
        val panel = src("AudioExperiencePanel.kt")
        assertTrue("点一格即生效", panel.contains("onPick = { hz -> mine.picked = hz; vm.applyTargetRange(hz.toFloat()) },"))
        assertFalse("没点过、也没有参考音时不假装选了哪一档", panel.contains("mutableIntStateOf(210)") || panel.contains("DEFAULT_TARGET_HZ)"))
        val apply = src("RvcViewModel.kt").substringAfter("fun applyTargetRange(targetHz: Float)").substringBefore("\n    }\n")
        assertTrue("有声纹就写引擎移调", apply.contains("setDebugKey(pitch.toString())"))
        assertTrue("写完参考音高，音域映射随之更新", apply.contains("changeReference(role)"))
    }
}
