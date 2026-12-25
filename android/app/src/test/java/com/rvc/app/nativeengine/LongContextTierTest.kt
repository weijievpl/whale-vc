/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.audio.AcousticTuning
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-133：高音质档——两头多解几帧再丢掉、HuBERT 多听前面半秒，手机跟不上时自己退回平时的长度。 */
class LongContextTierTest {

    private val t = NativeRvcEngine.T
    private val xf = NativeRvcEngine.XF_FR
    private val tier = NativeEngineConfig.Tier.LONG_CONTEXT

    private fun src(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private fun window(live: Boolean = true) = LongHubertWindow(NativeRvcEngine.MAX_IN_FLIGHT, live)

    /** 接缝两边是同一段声音解了两次：这一块的开头，和上一块播完后面的那几帧。它们离解码区的两头各有几帧？ */
    private fun framesOutsideTheSeam(each: NativeEngineConfig.Tier): Pair<Int, Int> =
        each.emittedStart - (t - each.len) to t - (each.emittedStart + each.block + xf)

    @Test fun onlyThisTierKeepsBothSidesOfEverySeamAwayFromTheEdges() {
        for (each in NativeEngineConfig.Tier.entries) {
            assertEquals("${each.name}：丢掉的、播出的、淡化的加起来就是解码的", each.len, each.cut + each.block + xf + each.ahead)
            assertEquals("${each.name}：两头各留几帧", each.cut to each.ahead, framesOutsideTheSeam(each))
        }
        assertEquals("两头各 5 帧", 5 to 5, framesOutsideTheSeam(tier))
        assertEquals("标准档的接缝压在两头", 0 to 0, framesOutsideTheSeam(NativeEngineConfig.Tier.STANDARD))
        val older = listOf(NativeEngineConfig.Tier.STANDARD, NativeEngineConfig.Tier.POWER_SAVE, NativeEngineConfig.Tier.ADVANCED)
        assertEquals("老三档的播出位置一帧没动", listOf(65, 45, 70), older.map { it.emittedStart })
        assertEquals("老三档末尾没有多解的帧", listOf(0, 0, 0), older.map { it.ahead })
    }

    /** HuBERT 前端每 320 个样本出一行，一行要看 400 个样本。 */
    private fun hubertRows(samples16k: Int) = (samples16k - 400) / 320 + 1

    @Test fun theLongWindowIsTheUsualOneWithHalfASecondInFront() {
        val lead = (LongHubertWindow.SAMPLES - NativeRvcEngine.WIN48) / 3
        assertEquals("多出来的正好是 25 行，后面 50 行才能和平时逐行对齐", 25 * 320, lead)
        assertEquals(50, hubertRows(NativeRvcEngine.HUBERT_IN))
        assertEquals(75, hubertRows(LongHubertWindow.SAMPLES / 3))
        val long = window()
        val usual = NativeCaptureWindow(NativeRvcEngine.WIN48)
        val hop = tier.blockSamples
        val stream = HotPathSignals.voice(hop * 12, 140.0, 133)
        for (k in 0 until 12) {
            val pcm = stream.copyOfRange(k * hop, (k + 1) * hop)
            usual.append(pcm)
            val window48 = long.append(pcm)
            if (k % 4 == 2) continue // 静音块：只进历史，不算特征
            val long16 = checkNotNull(long.input(window48, hop))
            HotPathSignals.assertSameBits("第 $k 块和单独算整段一样", LiveDecimator().process(window48), long16)
            // 平时那一段最前面 16 个样本滤波时看不到更早的声音，本来就不准；其余逐位相同。
            val usual16 = LiveDecimator().process(usual.snapshot())
            HotPathSignals.assertSameBits(
                "第 $k 块的后 1.02 秒", usual16.copyOfRange(16, usual16.size), long16.copyOfRange(lead + 16, long16.size),
            )
        }
    }

    @Test fun steadyBlocksReuseTheirBuffers() {
        val long = window()
        val pcm = HotPathSignals.noise(tier.blockSamples, 5)
        repeat(12) { long.input(long.append(pcm), pcm.size) }
        repeat(30) { HotPathSignals.allocatedBytes() }
        val before = HotPathSignals.allocatedBytes()
        repeat(40) { long.input(long.append(pcm), pcm.size) }
        val perBlock = (HotPathSignals.allocatedBytes() - before) / 40
        assertTrue("一段是 292 KB，每块只剩 $perBlock 字节的零碎", perBlock < 256)
    }

    /** 多听出来的 25 行不进生成器：前面的行怎么变，拼出来的特征都逐位相同；用得上的第一行正好是检索的第一行。 */
    @Test fun rowsThatNeverReachTheGeneratorAreNotRetrieved() {
        val channels = 6
        for (rows in listOf(75, 50, 51, 40)) {
            val flat = HotPathSignals.noise(rows * channels, 9)
            val packed = packHubertPhone(flat, channels, t, 8)
            val unused = maxOf(0, rows - t / 2)
            val before = flat.copyOf().also { for (i in 0 until unused * channels) it[i] = 9f }
            assertArrayEquals("$rows 行：不检索的前 $unused 行用不上", packed, packHubertPhone(before, channels, t, 8), 0f)
            for (row in unused until rows) {
                val touched = flat.copyOf().also { it[row * channels] = 9f }
                assertFalse("$rows 行：第 $row 行用得上，必须检索", packed.contentEquals(packHubertPhone(touched, channels, t, 8)))
            }
        }
        val flat = HotPathSignals.noise(75 * channels, 9)
        val last = flat.copyOfRange(25 * channels, 75 * channels)
        assertArrayEquals("取的就是后 50 行", packHubertPhone(last, channels, t, 8), packHubertPhone(flat, channels, t, 8), 0f)
        val factors = FloatArray(t) { 0.5f + it / 200f }
        for (row in 0 until 50) {
            assertEquals("第 $row 行的检索比例", FrameWeights.rowFactor(factors, t, 50, row), FrameWeights.rowFactor(factors, t, 75, 25 + row), 0f)
        }
        val hubert = src("nativeengine/HubertFeature.kt")
        assertTrue(hubert.contains("val unused = maxOf(0, t - NativeRvcEngine.T / 2)\n"))
        assertTrue("从第一个用得上的行一直检索到最后一行", hubert.contains("val count = t - unused\n") && hubert.contains("ix.mixRows(flat, unused, count, rates)"))
        assertTrue(hubert.contains("FrameWeights.rowFactor(frameIndexFactors, NativeRvcEngine.T, t, unused + r)"))
    }

    /** 块长 400 ms。偶尔慢一次不管；长期超过 85% 才退回平时的长度，退了这一场就不再变。 */
    @Test fun aLastingOverloadGivesUpTheExtraHalfSecond() {
        val long = window()
        val samples = FloatArray(LongHubertWindow.SAMPLES)
        fun tripped(ms: Int) = long.health.onBlock(ms * 1_000_000L, tier.blockSamples)
        assertTrue("六成的负载跑多久都没事", (0 until 2_000).none { tripped(240) })
        assertFalse("一次 640 ms 的卡顿不算", tripped(640))
        assertTrue((0 until 100).none { tripped(240) })
        assertNotNull(long.input(samples, tier.blockSamples))
        assertEquals("HuBERT 听 1.52 秒", long.health.describe())
        val after = (1..50).firstOrNull { tripped(400) } ?: 99
        assertTrue("一直占满，第 $after 块退回", after in 5..10)
        assertNull(long.input(samples, tier.blockSamples))
        assertTrue(long.health.describe(), long.health.describe().startsWith("HuBERT 听 1.02 秒（特征占到块长的 8"))
        assertTrue("只报一次", (0 until 50).none { tripped(800) })
        val offline = window(live = false)
        assertTrue("文件转换不赶时间，不退", (0 until 200).none { offline.health.onBlock(2_000_000_000L, tier.blockSamples) })
        assertNotNull(offline.input(samples, tier.blockSamples))
    }

    @Test fun aHubertThatRefusesTheLongInputKeepsTheUsualLength() {
        val long = window()
        var heard = 0
        assertTrue(long.accepted { heard = it.size })
        assertEquals("试的就是以后要喂的长度", LongHubertWindow.SAMPLES / 3, heard)
        assertFalse(long.accepted { throw IllegalStateException("fixed shape") })
        assertNull(long.input(FloatArray(LongHubertWindow.SAMPLES), tier.blockSamples))
        assertEquals("HuBERT 听 1.02 秒（这份模型不收更长的输入）", long.health.describe())
    }

    @Test fun theEngineFeedsTheLongWindowToHubertAndNothingElse() {
        val engine = src("nativeengine/NativeRvcEngine.kt")
        val submit = engine.substringAfter("fun submitHop(").substringBefore("/** 音高：按当前音高会话")
        val order = listOf(
            "history.append(pcm48)", "val long48 = longHubert?.append(pcm48)", "featExec.execute {",
            "val a16 = decimator.process(win48, adv)", "val hubertIn = long48?.let { longHubert?.input(it, adv) } ?: a16",
            "hub.runHubert(\n                            hubertIn,", "health.onBlock(tQ - t0, adv)", "synExec.execute {",
        ).map { submit.indexOf(it) }
        assertTrue("记下 → 降采样 → 喂 HuBERT → 看负载：$order", order.all { it >= 0 } && order == order.sorted())
        assertEquals("只有 HuBERT 用它", 2, Regex("\\bhubertIn\\b").findAll(submit).count())
        assertTrue("别的档位没有这一份", engine.contains("if (config.tier != NativeEngineConfig.Tier.LONG_CONTEXT) null"))
        assertTrue("离线转换不看负载", engine.contains("live = config.purpose == GeneratorPurpose.LIVE)"))
        assertFalse("播出位置只算一处", engine.contains("T - XF_FR"))
        val emit = engine.substringAfter("    private fun emit(").substringBefore("\n    }\n")
        assertTrue("末尾多解的帧不播", emit.contains("val kept = minOf(y48.size - cutSamples, blockSamples + XF)"))
        val report = engine.substringAfter("private fun publishAcoustic() {").substringBefore("\n    }\n")
        assertTrue("报告只拿着状态，不拿着整窗缓冲", report.contains("val hubertHealth = longHubert?.health") && !report.substringAfter("updateAcousticSummary {").contains("longHubert"))
    }

    @Test fun theReportSaysHowLongHubertListens() {
        val plain = AcousticTuning.engineSummary(AcousticTuning.EngineSwitches(), 0, 0, 0, 0)
        assertFalse("别的档位不提", plain.contains("高音质档"))
        val line = AcousticTuning.engineSummary(AcousticTuning.EngineSwitches(), 0, 0, 0, 0, longContext = window().health.describe())
        assertEquals("$plain | 高音质档=HuBERT 听 1.52 秒", line)
    }

    @Test fun onlyChipsAsFastAsTheMeasuredOneGetTheOffer() {
        for (soc in listOf("SM8750", "SM8750P", " sm8850 ", "SM8845", "MT6991", "MT6991Z", "MT6993")) {
            assertTrue(soc, DeviceTierAutoTuner.offersLongContext(soc))
        }
        for (soc in listOf(null, "", "SM", "SM87", "SM8650", "SM8550", "SM8735", "SM7675", "MT6989", "MT6985", "MT6877", "Tensor G5", "s5e9955")) {
            assertFalse("$soc", DeviceTierAutoTuner.offersLongContext(soc))
        }
        assertFalse("自动选档从来不选它", DeviceTierAutoTuner.NativeEngineTier.entries.any { it.name == tier.name })
    }

    @Test fun theChoiceStatesItsCostAndSurvivesARestart() {
        val section = src("GlassSettingsScreen.kt").substringAfter("SettingsSection(\"处理档位\") {").substringBefore("SettingsSection(")
        assertTrue(section.contains("if (offersQuality) M3EngineChoice(\"long_context\", \"高音质\", \"400ms\", nativeTier, vm::setNativeTier, Modifier.weight(1f))"))
        assertTrue("已经选了它就一定看得到、换得回来", section.contains("} || nativeTier == \"long_context\""))
        for (cost in listOf("再晚约 0.3 秒", "更费电", "多占约 120 MB", "待真机实测", "换回标准档")) assertTrue(cost, section.contains(cost))
        val vm = src("RvcViewModel.kt")
        assertTrue("启动时的整理不把它改回标准档", vm.contains("\"standard\", \"power_save\", \"advanced\", \"long_context\" -> existing.lowercase()"))
        val setter = vm.substringAfter("fun setNativeTier(").substringBefore("fun setSpliceMode(")
        assertTrue("选中的卡片自己会亮，不再弹一句重复的话", setter.contains("\"long_context\")) return") && "_notice.value = \"高音质" !in setter)
        assertTrue("新导入的音色直接转它要的那张图", vm.contains("Tier.fromPref(_nativeTierSetting.value).len >\n                com.rvc.app.nativeengine.GeneratorOutputRate.STD_FRAMES) \"b50\" else \"std\","))
        assertEquals("默认仍是标准档", NativeEngineConfig.Tier.STANDARD, NativeEngineConfig.Tier.fromPref(null))
    }
}
