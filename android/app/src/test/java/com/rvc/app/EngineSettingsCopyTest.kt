/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.F0Choice
import com.rvc.app.nativeengine.F0Core
import com.rvc.app.nativeengine.NativeBaseModels.Kind
import com.rvc.app.nativeengine.NativeEngineConfig.Tier
import com.rvc.app.nativeengine.NativeModelStore
import com.rvc.app.nativeengine.StreamEar
import com.rvc.app.nativeengine.StreamEarMode
import com.rvc.app.nativeengine.StreamListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 设置页「引擎与资源」：平时三档、只说选中的那一档；高音质档收进开发者选项但换得回来；缺什么就一个按钮。 */
class EngineSettingsCopyTest {
    private val all = listOf(Kind.HUBERT, Kind.RMVPE)

    @Test fun threeTiersWithOneNameEach() {
        assertEquals(listOf("省电", "标准（推荐）", "低延迟"), EngineSettingsCopy.tiers.map { it.title })
        assertEquals("存的还是原来那几个值，旧设置照样认得", listOf(Tier.POWER_SAVE, Tier.STANDARD, Tier.ADVANCED), EngineSettingsCopy.tiers.map { Tier.fromPref(it.pref) })
        for (tier in EngineSettingsCopy.tiers) {
            assertEquals("首页和出错提示里是同一个叫法", tier.title.removeSuffix("（推荐）") + "档", EngineStartFailure.tierName(Tier.fromPref(tier.pref)))
        }
    }

    @Test fun onlyTheChosenTierIsExplained() {
        val lines = Tier.entries.map { EngineSettingsCopy.tierLine(if (it == Tier.STANDARD) "standard" else it.name.lowercase()) }
        assertEquals("每一档说的不一样", Tier.entries.size, lines.distinct().size)
        for (line in lines) {
            assertEquals("只有一句：$line", 1, line.count { it == '。' })
            assertTrue(line, PlainWords.isPlain(line) && "实测" !in line)
        }
        assertEquals("认不出来的旧值按标准档说", EngineSettingsCopy.tierLine("standard"), EngineSettingsCopy.tierLine("whatever"))
    }

    @Test fun thePitchMarksFollowThePhoneAndTheSwitch() {
        assertEquals(listOf("auto" to "自动", "astraf0" to "AstraF0", "fcpe" to "FCPE", "rmvpe" to "RMVPE"), EngineSettingsCopy.pitches)
        fun marks(bigCores: Int, astraFirst: Boolean = false) = EngineSettingsCopy.pitches.map { EngineSettingsCopy.pitchNote(it.first, bigCores, astraFirst) }
        assertEquals("两个大核", listOf("默认", "试用", "自动时先用它", "可选"), marks(2))
        assertEquals("旗舰", listOf("默认", "试用", "可选", "自动时先用它"), marks(6))
        assertEquals("没读出来", listOf("默认", "试用", "可选", "自动时先用它"), marks(0))
        assertEquals("开了开关", listOf("默认", "自动时先用它", "可选", "可选"), marks(6, astraFirst = true))
    }

    /** 点了 AstraF0 却没装：照样能开始，这里说清用的是哪个，旁边就能补上。 */
    @Test fun thePitchLineSaysWhatIsReallyUsed() {
        val all = F0Core.entries.toSet()
        fun plan(asked: F0Core?, ready: Set<F0Core>) = F0Choice.plan(asked, 6, ready)
        assertEquals("本次使用 FCPE · AstraF0 未安装", EngineSettingsCopy.pitchLine(plan(F0Core.ASTRA, setOf(F0Core.FCPE)), null))
        assertEquals("开始变声时用 AstraF0", EngineSettingsCopy.pitchLine(plan(F0Core.ASTRA, all), null))
        assertEquals("RMVPE 未安装，下载后才能变声", EngineSettingsCopy.pitchLine(plan(null, emptySet()), null))
        assertEquals("变声中说真正在用的，不是点名要的", "正在用 RMVPE", EngineSettingsCopy.pitchLine(plan(F0Core.ASTRA, all), "RMVPE"))
        assertEquals("正在用 FCPE（本次使用 FCPE · AstraF0 未安装）", EngineSettingsCopy.pitchLine(plan(F0Core.ASTRA, setOf(F0Core.FCPE)), "FCPE"))
        assertEquals(Kind.ASTRAF0, EngineSettingsCopy.pitchToFetch(plan(F0Core.ASTRA, setOf(F0Core.FCPE)), setOf(F0Core.FCPE)))
        assertEquals("已经有了就不再给下载", null, EngineSettingsCopy.pitchToFetch(plan(F0Core.ASTRA, all), all))
        assertEquals("「自动」照旧时不推 AstraF0", null, EngineSettingsCopy.pitchToFetch(plan(null, setOf(F0Core.RMVPE)), setOf(F0Core.RMVPE)))
    }

    @Test fun anOldQualityUserCanFindTheWayBack() {
        assertTrue("告诉他点哪里换回来", EngineSettingsCopy.tierLine("long_context").let { "高音质档" in it && "「标准」" in it })
        assertTrue("芯片跟不上也看得到开关", EngineSettingsCopy.offersQuality("SM7675", "long_context"))
        assertTrue(EngineSettingsCopy.usesQuality("long_context"))
        val off = EngineSettingsCopy.qualityPref(false)
        assertEquals("关掉就是标准档", Tier.STANDARD, Tier.fromPref(off))
        assertFalse(EngineSettingsCopy.usesQuality(off))
        assertFalse("跟不上的芯片关掉以后就不再给", EngineSettingsCopy.offersQuality("SM7675", off))
        assertTrue("跟得上的还能再打开", EngineSettingsCopy.offersQuality("SM8750", off))
        assertEquals(Tier.LONG_CONTEXT, Tier.fromPref(EngineSettingsCopy.qualityPref(true)))
    }

    @Test fun oneButtonSaysHowMuchThereIsToDownload() {
        assertEquals("一键下载必备资源（约 212 MB）", EngineSettingsCopy.download(all, denoiseMissing = true))
        assertEquals("只算还缺的", "一键下载必备资源（约 95 MB）", EngineSettingsCopy.download(listOf(Kind.RMVPE), denoiseMissing = false))
        assertEquals("只差降噪时不吓人", "一键下载必备资源（523 KB）", EngineSettingsCopy.download(emptyList(), denoiseMissing = true))
        assertNull("都齐了就没有这个按钮", EngineSettingsCopy.download(emptyList(), denoiseMissing = false))
    }

    @Test fun theStateNeverSaysReadyWhileSomethingIsMissing() {
        assertEquals("还没下载", EngineSettingsCopy.resourceState(all, denoiseMissing = false))
        assertEquals("还差一个文件", EngineSettingsCopy.resourceState(listOf(Kind.HUBERT), denoiseMissing = true))
        assertEquals("还差 AI 降噪", EngineSettingsCopy.resourceState(emptyList(), denoiseMissing = true))
        for (lacking in listOf(all, listOf(Kind.HUBERT), listOf(Kind.RMVPE), emptyList())) for (denoise in listOf(true, false)) {
            assertEquals("写着已就绪，就没有东西要下", EngineSettingsCopy.resourceState(lacking, denoise) == "已就绪", EngineSettingsCopy.download(lacking, denoise) == null)
        }
    }

    /** 普通设置的开关和开发者选项的三选一是同一个值：开就是「试用」，关就是「关」，没选过是关。 */
    @Test fun theEverydaySwitchForTheNewEarOnlyKnowsOnAndOff() {
        assertEquals(StreamEarMode.LIVE, EngineSettingsCopy.earMode(true))
        assertEquals(StreamEarMode.OFF, EngineSettingsCopy.earMode(false))
        for (on in listOf(true, false)) assertEquals("拨到哪边就显示哪边", on, EngineSettingsCopy.earOn(EngineSettingsCopy.earMode(on)))
        assertFalse("没选过", EngineSettingsCopy.earOn(StreamEarMode.of(null)))
        assertFalse("只对照时出声的不是它", EngineSettingsCopy.earOn(StreamEarMode.SHADOW))
        assertEquals("下载 117 MB", EngineSettingsCopy.earDownload())
    }

    /** 开着却用不上的档位要说出来，而且和引擎真正的规矩一致。 */
    @Test fun theNewEarRowSaysWhatItReallyDoes() {
        val prefs = Tier.entries.associateBy { if (it == Tier.STANDARD) "standard" else it.name.lowercase() }
        val notes = HashSet<String>()
        for ((pref, tier) in prefs) for (mode in StreamEarMode.entries) for (ready in listOf(true, false)) {
            val note = EngineSettingsCopy.earNote(ready, mode, pref)
            notes += note
            assertEquals(tier, Tier.fromPref(pref))
            assertTrue(note, PlainWords.isPlain(note))
            val useless = ready && mode == StreamEarMode.LIVE && StreamListener.unfit(tier, StreamEar.WIDTH) != null
            assertEquals("$pref $mode $ready：$note", useless, "换回「标准」" in note)
        }
        assertEquals("没下载、关、只对照、开着、开着但用不上，五种说法", 5, notes.size)
        assertEquals("没有模型时，选过什么都一样", 1, StreamEarMode.entries.map { EngineSettingsCopy.earNote(false, it, "standard") }.toSet().size)
    }

    @Test fun theErrorMessageNamesTheSameButton() {
        val said = NativeModelStore.missingBaseModelMessage("音高模型")
        assertTrue(said, "「${EngineSettingsCopy.DOWNLOAD_ALL}」" in said)
        assertTrue("按钮上的字就是以它开头", EngineSettingsCopy.download(all, false)!!.startsWith(EngineSettingsCopy.DOWNLOAD_ALL))
    }
}
