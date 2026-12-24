/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.audio.ModelVoiceCard.Kind
import java.io.File
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 声学 C2：模型声学名片（角色高还原 / 全音域高自然替身）+ 切模型自动移调 + 对数域音域软映射。 */
class ModelVoiceCardTest {

    private fun profile(p10: Float, p50: Float, p90: Float) =
        VoiceProfile(VoiceProfile.Mode.QUICK, p10, p50, p90, 0.6f, -24f, 12f, -9f, null, 1L)

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test
    fun tagsDecideTheCardAndTheTwoKindsPullInOppositeDirections() {
        assertEquals(Kind.FULL_RANGE, ModelVoiceCard.kindOf(setOf("全音域")))
        assertEquals(Kind.ROLE, ModelVoiceCard.kindOf(setOf("角色")))
        assertEquals("两个标签都有时按全音域", Kind.FULL_RANGE, ModelVoiceCard.kindOf(setOf("角色", "全音域")))
        assertEquals(Kind.GENERIC, ModelVoiceCard.kindOf(setOf("男声")))
        val role = ModelVoiceCard.defaults(Kind.ROLE)
        val full = ModelVoiceCard.defaults(Kind.FULL_RANGE)
        val generic = ModelVoiceCard.defaults(Kind.GENERIC)
        assertTrue("角色高还原：检索更高", role.indexRate > generic.indexRate && generic.indexRate > full.indexRate)
        assertTrue("全音域宽动态：包络最跟随说话人", full.rmsMix < role.rmsMix)
        assertTrue("包络都落在 RVC 常用区间 0.25–0.40", listOf(role, full, generic).all { it.rmsMix in 0.25f..0.40f })
        // 【声学 D1】口径确认：全音域「高保护」= protect 数值更小（0 最强、0.5 关闭），完整保留清辅音与气声。
        assertEquals(0.25f, full.protect, 0f)
        assertTrue("全音域保护比角色模型更强", full.protect < role.protect)
        assertTrue("只有角色模型锁舒适区", role.lockComfortZone && !full.lockComfortZone && !generic.lockComfortZone)
        assertEquals("通用模型与此前默认一致", 0.30f, generic.indexRate, 0f)
    }

    @Test
    fun autoPitchAlignsTheUsersMedianWithTheModelsReference() {
        assertEquals(13, ModelVoiceCard.autoPitch(profile(100f, 118f, 150f), 245f))
        assertEquals(-12, ModelVoiceCard.autoPitch(profile(180f, 220f, 280f), 110f))
        assertNull("没声纹", ModelVoiceCard.autoPitch(null, 245f))
        assertNull("模型没有参考音高", ModelVoiceCard.autoPitch(profile(100f, 118f, 150f), null))
        val line = ModelVoiceCard.describe(Kind.ROLE, 245f, profile(100f, 118f, 150f))
        assertTrue(line.startsWith("角色模型 · 高还原") && line.contains("锁舒适区") && line.contains("建议移调 +13 半音"))
        assertTrue(ModelVoiceCard.describe(Kind.FULL_RANGE, 245f, null).contains("建立声纹后可自动移调"))
    }

    @Test
    fun matchedSpansAndCentersPassThroughUntouched() {
        val c = PitchRangeMapper.Config(125f * 2f.pow(-5f / 12f), 125f, 125f * 2f.pow(5f / 12f), roleCenterHz = 250f)
        assertEquals("用户跨度 = 角色跨度：起伏不缩放", 1f, c.k, 1e-4f)
        val f0 = floatArrayOf(125f, 140f, 0f, 100f)
        assertEquals(0, PitchRangeMapper.apply(f0, f0.size, c, pitchShiftSt = 12f))
        assertEquals(125f, f0[0], 0.01f)
        assertEquals(140f, f0[1], 0.01f)
        assertEquals("清音帧不动", 0f, f0[2], 0f)
        assertEquals(100f, f0[3], 0.01f)
    }

    @Test
    fun screamsAreSoftlyHeldInsideTheRolesComfortZone() {
        val c = PitchRangeMapper.Config(125f * 2f.pow(-5f / 12f), 125f, 125f * 2f.pow(5f / 12f), roleCenterHz = 250f)
        val ceiling = 250f * 2f.pow(7f / 12f)
        val scream = floatArrayOf(400f, 600f, 900f)
        assertEquals("三帧都被收拢", 3, PitchRangeMapper.apply(scream, 3, c, 12f))
        for (f in scream) assertTrue("移调后不超过舒适区上沿：${f * 2f}", f * 2f <= ceiling + 0.05f)
        var previous = 0f
        for (hz in listOf(60f, 100f, 200f, 300f, 600f, 900f)) {
            val mapped = PitchRangeMapper.mapHz(hz, c, 12f)
            assertTrue("单调不降：$hz → $mapped", mapped >= previous - 1e-3f)
            previous = mapped
        }
        val edge = 250f * 2f.pow(5f / 12f) / 2f
        assertEquals("软拐点起点连续", edge, PitchRangeMapper.mapHz(edge, c, 12f), 0.05f)
    }

    @Test
    fun wideVoicesAreCompressedButAnUnshiftedUserIsNotFlattened() {
        val wide = PitchRangeMapper.Config(80f, 125f, 200f, roleCenterHz = 250f)
        assertEquals("起伏系数夹在 0.7", 0.7f, wide.k, 1e-4f)
        assertEquals(173.43f, PitchRangeMapper.mapHz(200f, wide, 12f), 0.1f)
        val mismatch = PitchRangeMapper.Config(110f * 2f.pow(-5f / 12f), 110f, 110f * 2f.pow(5f / 12f), roleCenterHz = 245f)
        assertEquals("用户刻意不移调：舒适区包住用户自己的中心，不压成一条线", 120f, PitchRangeMapper.mapHz(120f, mismatch, 0f), 0.01f)
        val invalid = floatArrayOf(150f)
        assertEquals(0, PitchRangeMapper.apply(invalid, 1, PitchRangeMapper.Config(300f, 200f, 100f, 250f), 0f))
        assertEquals("非法配置不改动", 150f, invalid[0], 0f)
    }

    @Test
    fun vmEngineAndUiWireTheCardWithoutOverridingManualValues() {
        val vm = src("RvcViewModel.kt")
        val restore = vm.substringAfter("private fun restoreParams(").substringBefore("private fun onVoiceParamsChanged()")
        assertTrue("没有手动记录的项才用名片默认值", restore.contains("_debugRms.value = savedRms ?: VoiceParamText.format(card.rmsMix)") &&
            restore.contains("_debugIdx.value = savedIdx ?: VoiceParamText.format(card.indexRate)"))
        val saved = restore.indexOf("if (savedKey != null || savedProt != null) {")
        val auto = restore.indexOf("ModelVoiceCard.autoPitch(_voiceProfile.value, roleRefF0(mid))")
        assertTrue("已保存移调时直接返回，自动移调绝不覆盖手动值", saved in 0 until auto)
        assertTrue("用户手动预设优先于自动移调", restore.contains("val auto = if (preset.source == \"user\") null else"))
        val session = vm.substringAfter("private fun updateRangeSession(").substringBefore("\n    }\n")
        assertTrue(session.contains("val config = comfortZone(mid, ref, tagsOverride)"))
        val zone = vm.substringAfter("private fun comfortZone(").substringBefore("\n    }\n")
        assertTrue(zone.contains("return if (lock && profile != null && ref != null)") && zone.contains(".lockComfortZone"))
        val engine = src("nativeengine/NativeRvcEngine.kt")
        val feature = engine.substringAfter("fun submitHop(").substringAfter("featExec.execute {").substringBefore("synExec.execute {")
        val map = feature.indexOf("com.rvc.app.audio.PitchRangeMapper.apply(f0, T, rangeConfig, params.pitchShift)")
        assertTrue("在 F0 后处理之后、protect 与 f0ToPitch 之前", map > feature.indexOf("f0Refiner.refine(") &&
            map < feature.indexOf("NativeProtect.applyFlat(") && map < feature.indexOf("Rmvpe.f0ToPitch(f0"))
        val fit = src("AudioExperiencePanel.kt").replace("\r\n", "\n").substringAfter("\"按声纹贴合\",").substringBefore("\n                )")
        assertTrue("贴合是卡片里的主按钮，没有参考音高时置灰", fit.contains("onClick = { vm?.applyProfileFitToCurrentModel() },") &&
            fit.contains("style = WhaleButtonStyle.PRIMARY,") && fit.contains("enabled = roleProfile != null,"))
        assertTrue(src("GlassSettingsScreen.kt").contains("AcousticTuning.KEY_RANGE_MAP, on"))
        assertFalse("引擎侧不直接读声纹偏好（由 ViewModel 维护会话配置）", engine.contains("VoiceProfile.PREF_KEY"))
    }
}
