package com.rvc.app.nativeengine

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-107 A1（Astra v0.9.6 规格 2C · D1）：角色原子应用——D1 中心随生效的生成器一起换，
 * 新角色首块中心正确、历史为空，旧代已排队的块不受影响，C2 与 D1 不叠移调。
 */
class RoleAtomicApplyTest {
    private val t = NativeRvcEngine.T
    private val block = 30
    private val emittedStart = t - NativeRvcEngine.XF_FR - block
    private val energy = FloatArray(t) { 0.01f }
    private val confident = FloatArray(t) { 1f }
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private fun step(d: AdaptiveFrameDriver, seq: Long, hz: Float) =
        d.step(seq, block, emittedStart, block, FloatArray(t) { hz }, confident, energy, 0f, 0.4f, 0.33f, 1f)

    @Test fun centerPrefersReferenceThenC2Then180() {
        assertEquals(212f, RoleCenterPolicy.center(212f, 150f), 0f)
        assertEquals("参考无效 → C2", 150f, RoleCenterPolicy.center(Float.NaN, 150f), 0f)
        assertEquals("参考越界 → C2", 150f, RoleCenterPolicy.center(900f, 150f), 0f)
        assertEquals("都没有 → 180 Hz", 180f, RoleCenterPolicy.center(null, null), 0f)
        assertEquals("C2 越界也不用", 180f, RoleCenterPolicy.center(30f, 20f), 0f)
        val a = RoleCenterPolicy.snapshotKey("A", 200f, "v1|x")
        assertNotEquals("换角色", a, RoleCenterPolicy.snapshotKey("B", 200f, "v1|x"))
        assertNotEquals("同 ID 新参考", a, RoleCenterPolicy.snapshotKey("A", 210f, "v1|x"))
        assertNotEquals("重建声纹", a, RoleCenterPolicy.snapshotKey("A", 200f, "v1|y"))
        assertEquals("快照没变", a, RoleCenterPolicy.snapshotKey("A", 200f, "v1|x"))
    }

    @Test fun newRoleDriverStartsWithEmptyHistoryAndItsOwnCenter() {
        val counters = AdaptiveFrameDriver.Counters()
        val a = AdaptiveFrameDriver.forRole(t, 120f, "A", counters)
        // A 角色已经积累了一段正常音域历史，冲高时在做软拐点修正。
        repeat(80) { step(a, it.toLong(), 150f) }
        repeat(5) { step(a, 80L + it, 700f) }
        assertTrue("A 在修正：${a.pitchCorr[emittedStart + block - 1]}", a.pitchCorr[emittedStart + block - 1] < -0.5f)
        val b = AdaptiveFrameDriver.forRole(t, 300f, "B", counters)
        val fresh = AdaptiveFrameDriver.forRole(t, 300f, "fresh", AdaptiveFrameDriver.Counters())
        step(b, 85L, 700f)
        step(fresh, 85L, 700f)
        assertArrayEquals("B 首块与全新驱动逐帧一致：没有继承 A 的中位 / EMA / 序号", fresh.pitchCorr, b.pitchCorr, 0f)
        assertArrayEquals(fresh.indexScale, b.indexScale, 0f)
        assertEquals(300f, b.roleCenterHz, 0f)
        // A→B→C：C 同样从零开始，A 的旧驱动（旧代排队块用的那只）照旧能算，互不串写。
        val c = AdaptiveFrameDriver.forRole(t, 180f, "C", counters)
        val before = a.pitchCorr.copyOf()
        step(c, 86L, 150f)
        assertArrayEquals("C 的计算不改 A", before, a.pitchCorr, 0f)
        assertTrue("诊断计数跨驱动累计", counters.kneeFrames > 0 && a.kneeFrames == b.kneeFrames)
    }

    @Test fun centerChangesTheComfortCeiling() {
        val low = AdaptiveFrameDriver.forRole(t, 100f, "low", AdaptiveFrameDriver.Counters())
        val high = AdaptiveFrameDriver.forRole(t, 400f, "high", AdaptiveFrameDriver.Counters())
        repeat(60) { step(low, it.toLong(), 150f); step(high, it.toLong(), 150f) }
        repeat(5) { step(low, 60L + it, 450f); step(high, 60L + it, 450f) }
        val i = emittedStart + block - 1
        assertTrue("同一段冲到 450 Hz：低中心角色修正更多（${low.pitchCorr[i]} vs ${high.pitchCorr[i]}）", low.pitchCorr[i] < high.pitchCorr[i])
    }

    @Test fun onlyALongSilenceResetsTheTrackerHistory() {
        fun outputs(d: AdaptiveFrameDriver) = d.pitchCorr + d.indexScale + d.protect
        fun run(gapBlocks: Long): FloatArray {
            val d = AdaptiveFrameDriver.forRole(t, 180f, "k", AdaptiveFrameDriver.Counters())
            repeat(80) { step(d, it.toLong(), 150f) }
            repeat(5) { step(d, 80L + gapBlocks + it, 700f) }
            return outputs(d)
        }
        val fresh = outputs(AdaptiveFrameDriver.forRole(t, 180f, "k", AdaptiveFrameDriver.Counters()).also { f -> repeat(5) { step(f, it.toLong(), 700f) } })
        val longGap = (AdaptiveFrameDriver.LONG_GAP_MS / (block * 10L)) + 1
        assertArrayEquals("长静音后恢复：与全新驱动一致", fresh, run(longGap), 0f)
        assertFalse("句间短停顿：25 秒中位照常承接", fresh.contentEquals(run(2)))
    }

    @Test fun engineAppliesTheDriverWithTheGeneratorAndNeverStacksC2() {
        val engine = src("nativeengine/NativeRvcEngine.kt")
        assertTrue("特征线程按本块租到的生成器取驱动", engine.contains("val driver = generatorAtFeature.driver"))
        val load = engine.substringAfter("private fun loadGeneratorSession(").substringBefore("private fun ensureHotSwapCurrent(")
        assertTrue("加载线程按目标角色预建", load.indexOf("AdaptiveFrameDriver.forRole(") in 0 until load.indexOf("initialDriver = targetDriver"))
        assertTrue(load.contains("request.profileRev"))
        val apply = engine.substringAfter("private fun applyGeneratorSession(").substringBefore("\n    }\n")
        assertTrue("与生成器同一切换点发布", apply.indexOf("activeGenerator = candidate") in 0 until apply.indexOf("frameDriver = candidate.driver"))
        val update = engine.substringAfter("fun updateRoleCenter(").substringBefore("\n    }\n")
        assertTrue("只认当前生效的角色（迟到 / 旧角色忽略）", update.contains("if (session.role.dir.absoluteFile != roleDir.absoluteFile) return false"))
        assertTrue("快照没变不清历史", update.contains("if (session.driver?.snapshotKey == key) return true"))
        assertTrue("冷启动同一口径", engine.contains("val center = RoleCenterPolicy.center(\n                runCatching { com.rvc.app.RoleReferenceProfiler.read(config.roleDir)?.refF0Hz }.getOrNull(),"))
        assertTrue("C2 生效时 D1 不叠软拐点", engine.contains("if (driver != null && rangeConfig == null) driver.applyPitch(f0)"))
        val vm = src("RvcViewModel.kt")
        assertTrue(vm.contains("profileRev = _voiceProfile.value?.encode(),"))
        val range = vm.substringAfter("private fun updateRangeSession(").substringBefore("\n    }\n")
        assertTrue("参考 / 声纹变了即时换驱动", range.contains("AppAudioPreview.updateNativeRoleCenter(dir, ref, profile?.encode())"))
    }
}
