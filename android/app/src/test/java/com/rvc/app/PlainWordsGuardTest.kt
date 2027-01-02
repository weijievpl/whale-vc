/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-138：普通用户看得到的地方不出现内部编号、工程黑话和异常原话。日志、诊断报告和开发者页面不受限制。 */
class PlainWordsGuardTest {
    private val sources by lazy { SourceLiterals.mainFiles() }

    /** 交给日志、诊断或翻译层的不算上屏。 */
    private val logged = Regex(
        """(?:Log\.[a-z]+|RvcDiagnostics\.\w+|IslandDiagnostics\.\w+|InjectTrace\.\w+|debugLog|logNative|noteAction|keepOriginal|broken|timeline\.step|InjectorBlackBox[\w.]*|UserFacingLabels\.\w+)\((?:[^)]*,\s*)?[^"]*$""",
    )

    /** 引擎、注入、模型转换和各种探针：它们说的是原话，出门前由 [PlainWords] 翻译。 */
    private val engineSide = Regex(
        "^(?:nativeengine|inject|hotkey)/|^pthimport/(?:ModelCheck|PthImport|VoiceVariants)\\.kt$|^(?:AppAudioPreview|VirtualMic|VirtualMicEngine|ShellMicControl|OrtQnnProbe|" +
            "HtpDeploy|Catalog|UniversalVoiceCatalog|UniversalVoiceImportPlan|PresetFiles|DebugScreen|PlainWords)\\.kt$",
    )

    private fun shown(source: String) = SourceLiterals.chinese(source).filterNot { logged.containsMatchIn(it.before) }

    @Test fun noScreenPastesARawException() {
        val rawError = Regex("""\.message\b|simpleName|^(?:t|e|err|error|ex)$""")
        val pasted = sources.filterKeys { !engineSide.containsMatchIn(it) }.flatMap { (file, source) ->
            shown(source).filter { literal -> literal.code.any { rawError.containsMatchIn(it) } }.map { "$file ${it.text}" }
        }
        // 剩下的三句都在开发者页面：麦克风探针和系统录音策略探针。
        assertEquals(listOf("RvcViewModel.kt 探测失败: 某", "RvcViewModel.kt 探测失败: 某", "RvcViewModel.kt 探测异常: 某"), pasted)
    }

    @Test fun messagesCarryNoJargon() {
        val files = listOf(
            "AudioExperiencePanel.kt", "CalibrationRecorderSheet.kt", "EngineStartFailure.kt", "FittingRoomSheet.kt", "GitHubVoiceCatalogClient.kt",
            "MissingModelDialog.kt", "PreviewSession.kt", "QuickTile.kt", "ReplayPlayer.kt", "RvcAudioService.kt", "UpdateRow.kt", "UpdatePrompt.kt", "UpdateDownloads.kt", "UpdateSheet.kt",
            "VoicePlazaController.kt", "WhaleCommandCoordinator.kt", "fitting/FittingPolicy.kt", "fitting/FittingRoom.kt", "theme/CustomThemeStore.kt",
            // 总线、机架与通道抽屉
            "BusHomeCards.kt", "BusHomeCopy.kt", "BusStatusProjection.kt", "MicCheck.kt", "GlassMicroCapsule.kt", "GlassPageHeader.kt", "GlassRackScreen.kt",
            "GlassReplayCard.kt", "MyVoiceRules.kt", "RackGuide.kt", "RackLayout.kt", "RackScenes.kt", "EchidnaRackPresets.kt", "DenoiseLevel.kt", "RackProCards.kt", "EqCanvas.kt", "rack/RackPresets.kt", "rack/AirTouch.kt", "rack/RackDesk.kt", "rack/CompareDesk.kt", "rack/RackKnobs.kt", "RollingReplay.kt", "SelfTestReport.kt", "ShizukuSelfTestPolicy.kt",
            "VmicSelfTestPolicy.kt", "VoiceDial.kt", "audio/CalibrationPrompter.kt", "audio/RecorderSheetModel.kt", "audio/TuningAdvisor.kt", "audio/VitalityDesk.kt",
            "McpSheet.kt", "mcp/McpBench.kt", "mcp/McpBook.kt", "mcp/McpGate.kt", "mcp/McpHost.kt", "mcp/McpInbox.kt", "mcp/McpOps.kt", "mcp/McpService.kt", "RecipeSheet.kt", "audio/RecipeDesk.kt", "audio/RecipeCode.kt", "audio/ReferenceDesk.kt", "audio/ReferenceProbe.kt", "audio/ComfortZone.kt",
            "nativeengine/ReferenceProbeDevice.kt", "rack/PostRack.kt", "OwnerGateSheet.kt", "ownvoice/OwnerEnroll.kt", "ownvoice/OwnerGateDesk.kt", "ownvoice/OwnerVault.kt",
            // 设置页的零件；页面本身见 settingsKeepJargonForDevelopers
            "AccentBar.kt", "EngineSettingsCopy.kt", "MaterialTierPolicy.kt", "RomAdaptationHelper.kt", "SettingsLayout.kt", "ThemeSceneCards.kt",
            // 音色、工坊、弹窗与「听自己的变声」
            "CatalogSources.kt", "GlassCatalogSources.kt", "GlassModelLibrary.kt", "GlassOfflineConvert.kt", "GlassRealModelScreen.kt",
            "StarterSheet.kt", "StarterVoices.kt", "CommunityCard.kt", "CommunitySearch.kt", "CommunityFit.kt", "CommunityWords.kt", "CommunityPlaza.kt", "CommunityControls.kt",
            "RepoSheet.kt", "RepoVoices.kt", "RepoBrowser.kt", "IntroHints.kt", "CharacterNames.kt",
            "LocalVoices.kt", "LocalVoiceCard.kt", "SearchDesk.kt", "SearchHistory.kt", "SearchIntent.kt", "SearchNames.kt", "SearchPanel.kt", "SearchPlan.kt", "SearchSuggest.kt", "SearchWords.kt",
            "ModelLibraryState.kt", "ModelPassportSheet.kt", "FittingRoomSheet.kt", "OtherAppsGuide.kt", "OtherAppsSheet.kt", "ListenFlow.kt", "pthimport/ModelPassport.kt",
        )
        val found = files.flatMap { file ->
            shown(sources.getValue(file)).mapNotNull { literal -> PlainWords.JARGON.find(literal.text)?.let { "$file:${literal.line} [${it.value}] ${literal.text}" } }
        }
        assertEquals(found.joinToString("\n"), 0, found.size)
    }

    /** 设置页：开发者选项之前的六组不出现黑话；整页（含开发者开关）和其它界面都不出现内部编号。 */
    @Test fun settingsKeepJargonForDevelopers() {
        val page = sources.getValue("GlassSettingsScreen.kt")
        val everyday = page.substringBefore("// ===== 7. 开发者选项") + page.substringAfter("private fun NativeBaseModelRow(").substringBefore("private fun LiveTail19Switch(") +
            page.substringAfter("private fun LiveLine(")
        val found = shown(everyday).mapNotNull { literal -> PlainWords.JARGON.find(literal.text)?.let { "[${it.value}] ${literal.text}" } }
        assertEquals(found.joinToString("\n"), 0, found.size)

        val code = Regex("""（[A-EP]\d{1,2}(?!\d)[^）]*）|(?<![A-Za-z])T-\d{2,}|(?<![A-Za-z])PR-?[A-Z0-9]""")
        val leaked = sources.filterKeys { !engineSide.containsMatchIn(it) }.flatMap { (file, source) ->
            shown(source).filter { code.containsMatchIn(it.text) }.map { "$file:${it.line} ${it.text}" }
        }
        assertEquals(leaked.joinToString("\n"), 0, leaked.size)
    }

    /** 同一样东西全站只有一个叫法：能换的是「音色」，要补齐的是「必备资源」，配套的是「索引文件」。 */
    @Test fun oneThingHasOneName() {
        val old = Regex("我的模型|内置模型|本地模型|社区模型|模型源|基础模型|模型不完整|体检身份证|角色 ID：|检索索引|FP32 附图")
        val leaked = sources.filterKeys { !engineSide.containsMatchIn(it) }.flatMap { (file, source) ->
            shown(source).filter { old.containsMatchIn(it.text) }.map { "$file:${it.line} ${it.text}" }
        }
        assertEquals(leaked.joinToString("\n"), 0, leaked.size)
    }

    /** 弹给用户的提示和进度。视图模型里 `progress(` 报的是开发者页面一键体检的步骤，不算。 */
    private val notices by lazy {
        val toUser = Regex("""(?:_notice|_importResult|_downloadState|_engineStartStatus|_qnnStatus)\.value = [^;"]*$|(?<!\w)(?:ImportEnd|postNotice|showNotice|onMessage|publish|progress|stage)\([^;"]*$""")
        sources.filterKeys { !engineSide.containsMatchIn(it) }.flatMap { (file, source) ->
            shown(source).filter { toUser.containsMatchIn(it.before) && !(file == "RvcViewModel.kt" && Regex("""progress\([^"]*$""").containsMatchIn(it.before)) }
                .map { file to it }
        }
    }

    @Test fun everyNoticeIsPlain() {
        assertTrue("找到 ${notices.size} 句", notices.size > 120)
        val found = notices.mapNotNull { (file, literal) -> PlainWords.JARGON.find(literal.text)?.let { "$file:${literal.line} [${it.value}] ${literal.text}" } }
        assertEquals(found.joinToString("\n"), 0, found.size)
    }

    /** 「没有成功」里也有「成功」两个字：说失败的提示不能是绿色的对勾。AI 降噪没下载到不影响使用，是例外。 */
    @Test fun aFailureNeverWearsATick() {
        val failed = Regex("没(?:有|能)?[^，；。]{0,4}(?:成功|完成)|未能?[^，；。]{0,4}(?:成功|完成)")
        val wrong = notices.filter { (_, it) -> failed.containsMatchIn(it.text) && NoticePolicy.classify(it.text) == NoticeTone.SUCCESS }
            .map { (file, it) -> "$file:${it.line} ${it.text}" }.filterNot { "先用轻度降噪" in it }
        assertEquals(wrong.joinToString("\n"), 0, wrong.size)
        assertEquals("「没能」一律算失败", NoticeTone.ERROR, NoticePolicy.classify("没能完成检测"))
        val row = sources.getValue("UpdateRow.kt")
        assertTrue("「没找到更新信息」里没有失败两个字，红字要看结果", row.contains("color = if (failed) GlassPalette.DangerInk else GlassPalette.Ink2,") &&
            row.contains("is Updater.Result.Fail -> say(r.msg, bad = true)") && row.contains("color = if (step is Step.Failed) GlassPalette.DangerInk else GlassPalette.Ink2,"))
        assertEquals("文字和颜色只在一处一起换，前一次的红色不会留给下一句", listOf(1, 1),
            listOf("status", "failed").map { Regex("(?m)^\\s*$it = ").findAll(row).count() })
    }
}
