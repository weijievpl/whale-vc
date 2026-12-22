package com.rvc.app

import com.rvc.app.nativeengine.NativeEngineConfig
import com.rvc.app.nativeengine.StreamQdqRole
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-101：省电档缺生成器等启动失败必须显式、常驻可见，不能静默回到「待命」。 */
class EngineStartFailureTest {
    private fun src(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test fun powerSaveOnAStandardOnlyRoleIsRejectedBeforeTheEngineStarts() {
        val filesDir = Files.createTempDirectory("t101-role").toFile()
        try {
            val stage = File(RoleManager.rolesDir(filesDir), ".pth-stage-solo").apply { mkdirs() }
            val std = File(stage, "solo_stream_qdq.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            RoleManager.registerImportedRole(filesDir, "solo", std, null, null, 40_000, "v2", true)
            val role = StreamQdqRole.open(File(RoleManager.rolesDir(filesDir), "solo"))
            val powerSave = NativeEngineConfig.Tier.POWER_SAVE
            val reason = EngineStartFailure.tierPreflight(role.generatorFrames(role.generatorFor(powerSave)), powerSave)
            assertNotNull("只有标准档生成器却选省电档：启动前就拦下", reason)
            assertTrue(reason!!.contains("省电档") && reason.contains("请切换到标准档"))
            for (ok in listOf(NativeEngineConfig.Tier.STANDARD, NativeEngineConfig.Tier.ADVANCED)) {
                assertNull("$ok 用标准档生成器足够", EngineStartFailure.tierPreflight(role.generatorFrames(role.generatorFor(ok)), ok))
            }
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test fun startFailureStatusesBecomeAnExplicitNotice() {
        val raw = "该音色缺少省电档所需的生成器（现有生成器只覆盖 350 ms，档位需要 550 ms），请切换到标准档或重新导入双档"
        assertEquals(raw, EngineStartFailure.reasonOf("试听失败：$raw"))
        assertNull("普通进度不是失败", EngineStartFailure.reasonOf("正在加载原生 48kHz 角色引擎…"))
        assertNull(EngineStartFailure.reasonOf("原生引擎已停止"))
        assertNull(EngineStartFailure.reasonOf("试听失败：  "))
        val notice = EngineStartFailure.notice(raw)
        assertEquals("变声启动失败：$raw", notice)
        assertEquals(NoticeTone.ERROR, NoticePolicy.classify(notice))
        assertEquals("变声已中断：$raw", EngineStartFailure.notice(raw, starting = false))
        assertEquals(raw, EngineStartFailure.reasonFromNotice(notice))
        assertTrue("没有原因也给出可操作的话", EngineStartFailure.notice(null).contains("诊断日志"))
    }

    @Test fun heroShowsTheFailureUntilTheNextStart() {
        val err = "变声启动失败：该音色缺少省电档所需的生成器"
        assertEquals(err, BusStatusProjection.startFailure(running = false, starting = false, engineStartError = err))
        assertNull("运行中不显示旧失败", BusStatusProjection.startFailure(running = true, starting = false, engineStartError = err))
        assertNull("启动中显示进度", BusStatusProjection.startFailure(running = false, starting = true, engineStartError = err))
        assertNull(BusStatusProjection.startFailure(running = false, starting = false, engineStartError = null))
        val bus = src("GlassBusScreen.kt")
        assertTrue(bus.contains("val startFailure = BusStatusProjection.startFailure(running, starting, engineStartError)"))
        assertTrue(bus.contains("failedLabel != null -> failedLabel"))
        assertTrue("原因整句常驻总线", bus.contains("detail = EngineStartFailure.heroDetail(startFailure),"))
        val banner = src("AstraBusControls.kt").substringAfter("internal fun BusFailureBanner(").substringBefore("\n}\n")
        assertTrue(banner.contains("Text(detail,") && banner.contains("color = GlassPalette.Danger"))
        assertTrue(banner.contains("liveRegion = LiveRegionMode.Polite"))
        assertTrue("整句可换行且不可截断", !banner.contains("maxLines") && !banner.contains("Ellipsis"))
        val shell = src("GlassAppShell.kt")
        assertTrue(shell.contains("onBusPage && engineStartError != null && noticeText == engineStartError"))
        assertTrue(shell.contains("visible = noticeText != null && !inlineFailure"))
        assertTrue(bus.contains("val scopeModeLabel = startProgress ?: startFailureLabel ?: when {"))
    }

    @Test fun viewModelRoutesEveryStartFailureThroughOneVisibleExit() {
        val vm = src("RvcViewModel.kt")
        val exit = vm.substringAfter("private fun reportStartFailure(").substringBefore("\n    }\n")
        for (line in listOf("_halActive.value = false", "_engineStartStatus.value = null", "_engineStartError.value = msg", "_notice.value = msg")) {
            assertTrue("统一失败出口：$line", exit.contains(line))
        }
        val start = vm.substringAfter("fun setHalActive(active: Boolean, forceStop: Boolean = false) {").substringBefore("private var oneTapInjectionJob")
        val preflight = start.indexOf("EngineStartFailure.tierPreflight(")
        assertTrue("档位预检在前台服务与引擎启动之前", preflight in 0 until start.indexOf("RvcAudioService.start(getApplication())"))
        assertTrue(start.contains("val startFailure = EngineStartFailure.reasonOf(msg)"))
        assertTrue("引擎异常不再只进日志", start.contains("reportStartFailure(startFailure, starting = startNoticeGate.isStarting(now))"))
        assertTrue("200 ms 后已停：沿用明确原因", start.contains("reportStartFailure(reason)"))
        assertFalse("不再拼「引擎启动失败：最后一条状态」", start.contains("\"引擎启动失败：\${_engineDetail.value}\""))
        assertTrue("新的一次启动清掉旧失败", start.indexOf("_engineStartError.value = null") in 0 until preflight)
        val tier = vm.substringAfter("fun setNativeTier(value: String) {").substringBefore("fun setSpliceMode(")
        assertTrue("改档位清掉档位失败", tier.contains("_engineStartError.value = null"))
    }
}
