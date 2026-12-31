/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.GeneratorOutputRate
import com.rvc.app.nativeengine.NativeEngineConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-138：引擎、下载器、安装器说的行话，上屏前都翻成一看就懂的一句；原话留给诊断报告。 */
class PlainWordsTest {
    private val sources by lazy { SourceLiterals.mainFiles() }

    @After fun nobodyKeepsListening() {
        PlainWords.keepOriginal = {}
    }

    @Test fun engineStatusesBecomeOneShortSentence() {
        val spoken = mapOf(
            "正在加载原生 48kHz 角色引擎…" to "正在加载音色…",
            "机架引擎创建失败，本次不启用机架" to "音效机架没能打开，这次先不用它",
            "检测到外放声音被麦克风录回（自激）。已自动降低播放音量。" to "外放的声音又被录了进去，已自动调低音量",
            "NPU 失速（SLOW），正在改用 CPU" to "NPU 没跟上，正在改用 CPU",
            "NPU 合成失败，正在改用 CPU" to "NPU 没跟上，正在改用 CPU",
            "NPU 推理超过 4 倍块长仍未返回，已停止采用它的结果；若一直没有声音，请停止变声并重启应用" to "NPU 没跟上，正在改用 CPU；一直没有声音就重启应用",
            "已改用 CPU，变声继续" to "已改用 CPU，变声继续",
            "末级 FP32 未启用（超时），使用标准 QDQ" to "高精度实验这次没用上，继续用标准精度",
            "末级 FP32 失速（SLOW），正在改用标准 QDQ" to "高精度实验没跟上，正在改用标准精度",
            "已改用标准 QDQ，变声继续" to "已改用标准精度，变声继续",
            "角色热切换失败（a）：session，已回落停止重启" to "换音色失败，变声已停止，请重新开启",
            "合成失败：Shape mismatch（本块已补静音）" to "有一小段声音处理失败，已跳过",
            "采集失败：连续重建采集失败" to "变声已中断：麦克风断开后没能接上，请检查耳机或麦克风",
            "试听启动失败：OutOfMemoryError" to "变声启动失败：手机内存不够，请关掉几个应用再试",
            "AI 降噪跟不上，已换回轻度降噪" to "AI 降噪跟不上，已换回轻度降噪",
            "本次使用 FCPE · AstraF0 未安装" to "选的音高算法还没下载，这次先用另一种；下载在设置的开发者选项里",
            "本次使用 RMVPE · AstraF0 算不出来" to "原来的音高算法这次没用上，已换成另一种，变声继续",
            "播放失败：音高模型都用不了（FCPE、RMVPE）：Shape mismatch" to "变声已中断：识别音高的文件都用不了，请到「设置 → 引擎与资源」重新下载",
        )
        for ((raw, plain) in spoken) assertEquals(raw, plain, PlainWords.status(raw))
    }

    /** 启动时一闪而过的进度、没有变化的状态，说出来只会打断人。 */
    @Test fun progressNobodyCanActOnStaysInTheLog() {
        for (raw in listOf(
            "三线程原生音频管线已启动", "原生角色就绪：派蒙 · 300ms", "轻度降噪已启用",
            "原生引擎已停止", "输出走耳机 → 已关闭系统 AGC/降噪/回声消除（保留原始麦克风信号）",
        )) assertNull(raw, PlainWords.status(raw))
    }

    @Test fun everySayingIsPlainShortAndStable() {
        val sayings = PlainWords.REASONS.map { it.second } + PlainWords.STATUSES.mapNotNull { it.second } +
            listOf(PlainWords.SEE_REPORT, PlainWords.UNKNOWN, PlainWords.noTier("高音质档"))
        assertTrue(sayings.size > 50)
        for (said in sayings) {
            assertTrue(said, PlainWords.isPlain(said))
            assertTrue("提示胶囊三行放得下：$said", said.length <= 46)
            assertFalse("句末不带句号：$said", said.endsWith("。"))
            assertEquals("再翻一次不变", said, PlainWords.reason(said))
        }
    }

    /** 引擎源码里报的每一句都过一遍：有问题的不能翻没了，也不能只剩一句「出了点问题」。 */
    @Test fun nothingTheEngineReportsIsLostOrVague() {
        val statuses = listOf("AppAudioPreview.kt", "nativeengine/NativeRvcEngine.kt", "nativeengine/RouteGeneration.kt")
            .flatMap { SourceLiterals.chinese(sources.getValue(it)) }
            .filter { Regex("""onStatus\([^"]*$""").containsMatchIn(it.before) }
        assertTrue("找到 ${statuses.size} 句", statuses.size >= 30)
        for (status in statuses.filterNot { it.text.startsWith(EngineStartFailure.PREVIEW_FAILURE_PREFIX) }) {
            val plain = PlainWords.status(status.text)
            val tone = NoticePolicy.classify(status.text)
            if (tone == NoticeTone.ERROR || tone == NoticeTone.WARN) assertNotNull("有问题就得说：${status.text}", plain)
            if (plain == null) continue
            assertTrue("${status.text} → $plain", PlainWords.isPlain(plain) && plain.length <= 46)
            if ("正在改用" in status.text || "仍未返回" in status.text) assertFalse("还没换成，不能说已经换了：$plain", "已改用" in plain)
            assertFalse("${status.text} → $plain", PlainWords.SEE_REPORT in plain)
        }
    }

    /** 会抛到界面上的那些异常，写的是什么都不要紧，出来的都得是人话。 */
    @Test fun whateverIsThrownComesOutPlain() {
        val thrown = Regex("""(?:throw |error\(|require\w*\(|check\w*\(|Exception\(|Refused\(|lastError = |return )[^"]*$""")
        val files = listOf(
            "RoleManager.kt", "SafeZipInstaller.kt", "SharedDownloader.kt", "ArchivePathSafety.kt", "RoleRegistrationPolicy.kt",
            "RoleReferenceProfiler.kt", "ModelHubNetwork.kt", "VirtualMicEngine.kt", "inject/WhaleShizukuLauncher.kt", "update/Updater.kt",
            "nativeengine/StreamQdqRole.kt", "nativeengine/QnnPack.kt", "pthimport/PthImport.kt", "pthimport/PthInstall.kt",
            "pthimport/FaissImport.kt", "pthimport/TierGraph.kt", "soundboard/SoundboardDecoder.kt", "soundboard/SoundboardStore.kt",
        )
        var checked = 0
        for (file in files) {
            for (literal in SourceLiterals.chinese(sources.getValue(file)).filter { thrown.containsMatchIn(it.before) }) {
                val plain = PlainWords.reason(literal.text)
                assertTrue("$file:${literal.line} ${literal.text} → $plain", PlainWords.isPlain(plain))
                checked++
            }
        }
        assertTrue("查了 $checked 句", checked > 200)
    }

    @Test fun theOriginalGoesToTheReport() {
        val kept = ArrayList<String>()
        PlainWords.keepOriginal = { kept.add(it) }
        assertEquals("这个音色的文件不完整或被改过，请删掉后重新导入", PlainWords.reason("角色 a 的 manifest 缺 files[]（无法验签）"))
        assertEquals("NPU 这次没用上，已改用 CPU", PlainWords.status("NPU 不可用，已回退 CPU（QnnDsp 0x1f）"))
        assertEquals(listOf("角色 a 的 manifest 缺 files[]（无法验签）", "NPU 不可用，已回退 CPU（QnnDsp 0x1f）"), kept)
        assertEquals("本来就是人话的不必再记", "模型坏了", PlainWords.reason("模型坏了"))
        assertEquals(2, kept.size)
        assertEquals(PlainWords.SEE_REPORT, PlainWords.reason("kaboom"))
        assertEquals("说了「记在诊断报告里」就真的记了", "kaboom", kept.last())
        val report = sources.getValue("RvcDiagnostics.kt")
        assertTrue(report.contains("PlainWords.keepOriginal = { record(") && report.contains("fun recentEvents(): List<String>"))
        assertTrue("诊断报告带上最近事件", sources.getValue("RvcViewModel.kt").contains("RvcDiagnostics.recentEvents()"))
    }

    @Test fun anExceptionIsExplainedByItsMessageOrItsKind() {
        assertEquals("连不上下载地址，请检查网络后再试", PlainWords.why(java.net.UnknownHostException("hf.co")))
        assertEquals("对方平台暂时出了问题，不是你的网络，过一会儿再试", PlainWords.why(IllegalStateException("模型下载失败（HTTP 502）")))
        assertEquals("对方说问得太勤，过一会儿再试", PlainWords.why(IllegalStateException("ModelScope请求失败（HTTP 429）")))
        assertEquals("对方平台没有给，可能要先登录，也可能已经下架", PlainWords.why(IllegalStateException("模型下载失败（HTTP 403）")))
        assertEquals("找不到这个文件，可能已经被移走", PlainWords.why(java.io.FileNotFoundException("/x/y (ENOENT)")))
        assertEquals("没有权限读取这个文件，请重新选一次", PlainWords.why(SecurityException()))
        assertEquals("只要第一行，不带调用栈", "模型坏了", PlainWords.why(IllegalStateException("模型坏了\n  at com.rvc")))
        assertEquals(PlainWords.SEE_REPORT, PlainWords.why(IllegalStateException()))
        assertEquals(listOf(PlainWords.UNKNOWN, PlainWords.UNKNOWN), listOf(PlainWords.reason(null), PlainWords.reason("  ")))
    }

    /** 启动前拦下的和引擎里才发现的「缺这一档」是同一句话，总线页都能给出「切换标准档」。 */
    @Test fun aMissingTierReadsTheSameWhereverItIsNoticed() {
        val tier = NativeEngineConfig.Tier.POWER_SAVE
        val engine = checkNotNull(GeneratorOutputRate.tierMismatchReason(NativeEngineConfig.Tier.STANDARD.len, tier.len, EngineStartFailure.tierName(tier)))
        assertEquals("启动前报的就是引擎那句原话", engine, EngineStartFailure.tierPreflight(NativeEngineConfig.Tier.STANDARD.len, tier))
        val kept = ArrayList<String>()
        PlainWords.keepOriginal = { kept.add(it) }
        val shown = EngineStartFailure.notice(PlainWords.reason(engine))
        assertEquals("变声启动失败：" + PlainWords.noTier("省电档"), shown)
        assertEquals("差多少毫秒留给诊断报告", listOf(engine), kept)
        assertTrue(EngineStartFailure.suggestsStandardTier(shown, "power_save"))
        assertEquals("恢复卡每次重组都会问，问一次不能多记一条", 1, kept.size)
    }
}
