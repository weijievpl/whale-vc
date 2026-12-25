/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 模型库视觉改版（PR-D2b）的源码守卫：120Hz、色值收口、参数实时生效、删除与外部模型保护。 */
class ModelLibraryUiGuardTest {
    private fun source(path: String): String =
        listOf(File("src/main/java/com/rvc/app/$path"), File("app/src/main/java/com/rvc/app/$path"))
            .firstOrNull(File::isFile)?.readText() ?: error("Missing source: $path")

    private val libraryFiles = listOf("GlassModelLibrary.kt", "GlassRealModelScreen.kt", "ModelLibraryState.kt")

    @Test fun noFullScreenBlurOrBackdropCapture() {
        val banned = listOf(".layerBackdrop(", "rememberLayerBackdrop", "Haze", "hazeChild", ".fadeVerticalEdges(", ".blur(", "RenderEffect", "createBlurEffect")
        libraryFiles.forEach { path ->
            val text = source(path)
            banned.forEach { token -> assertFalse("$path 不得使用 $token", text.contains(token)) }
        }
    }

    @Test fun libraryColorsOnlyComeFromGlassPalette() {
        libraryFiles.forEach { path ->
            val text = source(path)
            assertFalse("$path 不得新增裸色值", Regex("0x[0-9A-Fa-f]{6,8}").containsMatchIn(text.replace("0x7fffffff", "")))
            assertFalse(text.contains("Color.White"))
            assertFalse(text.contains("Color.Black"))
            assertFalse(text.contains("Color.Red"))
        }
        val palette = source("GlassPalette.kt")
        listOf("fun librarySelectedRim()", "fun miniBarBg()", "fun filterChipSelectedBg()", "fun segmentSelectedBg()",
            "fun libraryImportTileDash()", "fun sculptureColors(", "fun sheetSurface()").forEach {
            assertTrue("GlassPalette 缺少 token $it", palette.contains(it))
        }
    }

    /** T-119：没有封面的音色改用默认琉璃插画，六种底板都有浅 / 深两套；首字渐变已退场。 */
    @Test fun defaultCoverPlatesHaveLightAndDarkSets() {
        val plates = source("GlassPalette.kt").substringAfter("fun sculptureColors(index: Int)").substringBefore("\n    }\n")
        assertEquals(6, Regex("if \\(light\\) Color\\(0x\\w+\\) to Color\\(0x\\w+\\) else Color\\(0x\\w+\\) to Color\\(0x\\w+\\)").findAll(plates).count())
        assertTrue(source("RoleAvatar.kt").contains("AstraArtwork(AstraArt.forVoice(name)"))
        assertFalse(source("GlassModelLibrary.kt").contains("GradientCover("))
    }

    @Test fun paramsSheetUsesLiveSettersAndNeverStopsPreview() {
        val library = source("GlassModelLibrary.kt")
        val sheet = library.substringAfter("internal fun VoiceParamsSheet(").substringBefore("internal fun ImportChooserDialog(")
        listOf("vm.setDebugKey(", "vm.setDebugFormant(", "vm.setDebugRms(", "vm.setDebugIdx(", "vm.setDebugProt(", "vm.resetVoiceParams()").forEach {
            assertTrue("参数面板缺少 $it", sheet.contains(it))
        }
        assertFalse(sheet.contains("setHalActive"))
        assertEquals("五个滑块", 5, Regex("""WhaleSlider\(""").findAll(sheet).count())
    }

    /** 五根滑杆加「恢复默认」约 670dp 高：小屏、横屏或大字号下超出一屏，要能滚到底，底色不变。 */
    @Test fun paramsSheetScrollsToItsLastControl() {
        val library = source("GlassModelLibrary.kt")
        val sheet = library.substringAfter("internal fun VoiceParamsSheet(").substringBefore("internal fun ImportChooserDialog(")
        val opening = sheet.substringAfter("WhaleSheet(").substringBefore("WhaleParamLine(")
        assertTrue(opening.contains("scrollable = true,") && opening.contains("grouped = false,"))
        assertTrue("最后一项也在抽屉里", sheet.indexOf("WhaleButton(\"恢复默认\"") > sheet.lastIndexOf("WhaleSlider("))
    }

    @Test fun menuKeepsDiskModelsNonDestructive() {
        val library = source("GlassModelLibrary.kt")
        val menu = library.substringAfter("internal fun RoleCardMenuDialog(")
        assertTrue(menu.contains("val isDiskRole = role.modelId.startsWith(\"disk:\")"))
        assertTrue(menu.contains("这个音色在手机存储里，改名或删除请用文件管理器"))
        assertTrue(menu.contains("再次点击确认删除"))
        assertTrue(menu.contains("更换封面图片"))
        assertTrue(menu.contains("分类标签"))
    }

    /** T-138：缺的是哪个文件只有诊断报告需要；卡片和提示说的是怎么办。 */
    @Test fun anIncompleteVoiceSaysWhatToDo() {
        val card = source("GlassRealModelScreen.kt").substringAfter("gridItems(visibleRoles, ").substringBefore("gridItem(\"import-tile\")")
        assertTrue(card.contains("missing != null -> \"文件不全\""))
        val click = card.substringAfter("onClick = {").substringBefore("onClickLabel")
        assertTrue(click.contains("vm.postNotice(\"这个音色文件不全，用不了。先删掉，再重新导入\")"))
        assertTrue("点了才记一次，不跟着重组重复记", click.contains("RvcDiagnostics.record("))
        assertEquals("原因不上屏", 1, Regex("\\\$missing").findAll(card).count())
        assertEquals("说的是用不了，颜色也要对得上", NoticeTone.ERROR, NoticePolicy.classify("这个音色文件不全，用不了。先删掉，再重新导入"))
    }

    @Test fun deleteGoesThroughViewModelTransaction() {
        val screen = source("GlassRealModelScreen.kt")
        assertTrue(screen.contains("onDelete = { vm.deleteRole(role.modelId) }"))
        val vm = source("RvcViewModel.kt")
        val delete = vm.substringAfter("fun deleteRole(modelId: String)").substringBefore("fun renameRole(")
        assertTrue(delete.contains("RoleDeletionTransaction.run("))
        assertTrue(delete.contains("roleMetaStore.remove(modelId)"))
    }

    @Test fun lastUsedIsOnlyRecordedOnAcceptedSwitch() {
        val vm = source("RvcViewModel.kt")
        val switch = vm.substringAfter("fun setCurrentRole(id: String) {").substringBefore("fun deleteRole(")
        val guard = switch.indexOf("isStreamQdqRole")
        val mark = switch.indexOf("markUsed(id, usedAt)")
        assertTrue(guard in 0 until mark)
        assertTrue(switch.indexOf("_currentRoleId.value = id") < mark)
    }

    @Test fun cardsExposeSemanticsForTalkBack() {
        val library = source("GlassModelLibrary.kt")
        assertTrue(library.contains("stateDescription = \"使用中\""))
        assertTrue(library.contains("onLongClickLabel"))
        assertTrue(library.contains("contentDescription = description"))
        assertTrue(library.contains("role = Role.Tab"))
    }

    @Test fun libraryNeverTouchesInjectorService() {
        libraryFiles.forEach { path -> assertFalse(source(path).contains("WhaleInjectorService")) }
    }
}
