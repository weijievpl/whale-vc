package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-106（Muse T-104 真机截图 t104-screen7-error-2s）：启动失败时同一段长报错不再三处刷屏——
 * 示波器图例只放极短状态字且不与「输出」粘连，Hero 红字只写原因，总线页横幅一行说完不压音色名。
 */
class StartFailurePolishTest {
    private fun src(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
    private fun root(rel: String): String =
        (File("../../$rel").takeIf { it.exists() } ?: File(rel)).readText().replace("\r\n", "\n")

    private val reason = "该音色缺少省电档所需的生成器（现有生成器只覆盖 350 ms，档位需要 550 ms），请切换到标准档或重新导入双档"

    @Test fun legendAndPillOnlyCarryAShortLabelWhileHeroCarriesTheReasonOnce() {
        val start = EngineStartFailure.notice(reason)
        val runtime = EngineStartFailure.notice(reason, starting = false)
        assertEquals("启动失败", EngineStartFailure.shortLabel(start))
        assertEquals("运行中途中断不叫「启动失败」", "已中断", EngineStartFailure.shortLabel(runtime))
        assertEquals("Hero 不重复「变声启动失败：」前缀", reason, EngineStartFailure.heroDetail(start))
        assertEquals(reason, EngineStartFailure.heroDetail(runtime))
        assertEquals("没有前缀的旧文本原样显示", "引擎异常", EngineStartFailure.heroDetail("引擎异常"))
        assertTrue("短标签足够短，图例一行放得下", EngineStartFailure.shortLabel(start).length <= 4)
    }

    @Test fun busBannerShrinksToOneLineOnlyForTheStickyStartFailure() {
        val start = EngineStartFailure.notice(reason)
        val runtime = EngineStartFailure.notice(reason, starting = false)
        assertEquals(EngineStartFailure.BANNER_ON_BUS_START, EngineStartFailure.bannerText(start, start, onBusPage = true))
        assertEquals(EngineStartFailure.BANNER_ON_BUS_RUNTIME, EngineStartFailure.bannerText(runtime, runtime, onBusPage = true))
        assertEquals("其它页没有 Hero：整句原因照旧", start, EngineStartFailure.bannerText(start, start, onBusPage = false))
        assertEquals("别的提示不受影响", "已导入 2 个模型", EngineStartFailure.bannerText("已导入 2 个模型", start, onBusPage = true))
        assertEquals("失败已被清掉时不缩写", start, EngineStartFailure.bannerText(start, null, onBusPage = true))
        for (short in listOf(EngineStartFailure.BANNER_ON_BUS_START, EngineStartFailure.BANNER_ON_BUS_RUNTIME)) {
            assertEquals("缩短后仍按失败分级（红色描边）", NoticeTone.ERROR, NoticePolicy.classify(short))
            assertTrue("一行能放下：$short", short.length <= 16)
        }
    }

    @Test fun waveLegendLabelOwnsItsCellAndCannotGlueToOutput() {
        val widgets = src("GlassWidgets.kt")
        val legend = widgets.substringAfter("// 顶部示波微图例").substringBefore("// 待命居中胶囊")
        val afterOutput = legend.substringAfter("Text(\"输出\"")
        assertFalse("不再用会被长文本挤成 0 宽的 Spacer(weight) 当分隔", afterOutput.contains("Spacer(Modifier.weight(1f))"))
        val label = afterOutput.substringAfter("text = modeLabel ?:").substringBefore("overflow = TextOverflow.Ellipsis")
        assertTrue("标签自己占满剩余宽度", label.contains(".weight(1f)"))
        assertTrue("与「输出」之间固定留白", label.contains(".padding(start = 12.dp)"))
        assertTrue("右对齐", label.contains("TextAlign.End"))
        assertTrue("单行省略", label.contains("maxLines = 1"))
        assertTrue("错误态可换语义色", label.contains("color = modeLabelColor ?:"))
        assertFalse("零 .5sp", Regex("""\d\.5\.sp|\.5sp""").containsMatchIn(legend))
    }

    @Test fun busScreenShowsTheLongReasonExactlyOnce() {
        val tier = com.rvc.app.nativeengine.NativeEngineConfig.Tier.POWER_SAVE
        val mismatch = EngineStartFailure.tierPreflight(35, tier)
        assertTrue(standardTierAction(EngineStartFailure.notice(mismatch), "power_save"))
        assertFalse(standardTierAction(EngineStartFailure.notice(mismatch), "standard"))
        assertFalse(standardTierAction(EngineStartFailure.notice(mismatch, starting = false), "power_save"))
        assertFalse(standardTierAction(EngineStartFailure.notice("缺少基础模型"), "power_save"))
        assertFalse(standardTierAction(null, "power_save"))
        val bus = src("GlassBusScreen.kt")
        assertTrue(bus.contains("BusFailureBanner("))
        assertTrue(bus.contains("val canSwitch = sameVoice && standardTierAction(startFailure, tier)"))
        assertTrue(bus.contains("vm.currentRoleId.value == failureVoice"))
        assertTrue(bus.contains("vm.setNativeTier(\"standard\")"))
        assertEquals(1, Regex(Regex.escape("EngineStartFailure.heroDetail(startFailure)")).findAll(bus).count())
        assertTrue(bus.contains("val startFailureLabel = startFailure?.let(EngineStartFailure::shortLabel)"))
        assertTrue("图例不再塞整句原因", bus.contains("val scopeModeLabel = startProgress ?: startFailureLabel ?: when {"))
        assertFalse(bus.contains("startProgress ?: startFailure ?:"))
        assertTrue("图例错误态用 Danger 语义色", bus.contains("modeLabelColor = if (scopeModeAlert) GlassPalette.Danger else null,"))
        assertTrue(bus.contains("scopeModeAlert = startFailureLabel != null && startProgress == null,"))
        assertTrue("Hero 红字只写原因", bus.contains("EngineStartFailure.heroDetail(startFailure),"))
        val shell = src("GlassAppShell.kt")
        assertTrue("横幅只在总线页缩写", shell.contains("val onBusPage = tabs[current] == GlassTab.BUS"))
        assertTrue(shell.contains("val engineStartError by vm.engineStartError.collectAsStateWithLifecycle()"))
        assertTrue("图标 / 描边按实际显示的文字分级", shell.contains("val noticeTone = remember(bannerText) { NoticePolicy.classify(bannerText) }"))
    }

    @Test fun readmesDescribeElevenOfElevenPreviewEverywhere() {
        val zh = root("README.md")
        val en = root("README_EN.md")
        assertTrue(zh.contains("内置模型均带封面，11/11 均可在下载前试听"))
        assertFalse("中文快速上手不再写「部分可试听」", zh.contains("部分可在下载前试听"))
        assertTrue(en.contains("All 11 built-in voices have covers, and 11/11 can be previewed before download."))
        assertFalse("英文不再写 some / 5 个可试听", en.contains("some can be previewed") || Regex("""\b5 (voices|of them)?\s*(can|support)""").containsMatchIn(en))
        assertEquals("中英文能力表行数一致", zh.lines().count { it.startsWith("| ") && it.contains("待真机验证") }, en.lines().count { it.startsWith("| ") && it.contains("pending device check") })
    }
}
