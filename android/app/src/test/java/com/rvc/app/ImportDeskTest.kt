/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.ModelPassport
import com.rvc.app.pthimport.PthImportErrors
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-197：导入完出不出卡片、卡片上写什么；一次导入只出一张，出了就不再另外提示，正在用的音色不会被换掉。 */
class ImportDeskTest {
    private val desk = ImportDesk()
    private val good = ModelPassport("v2", 48_000, embedder = "contentvec", indexVectors = 10)

    private fun role(id: String, name: String = id, passport: ModelPassport? = good) = RoleInfo(id, name, File("roles/$id"), passport)
    private fun made(vararg ids: String) = ImportTally(made = ids.map { ImportTally.Made(it) })
    private fun done(tally: ImportTally, op: String = desk.begin(), said: String = "说一句") = ImportDone(op, ImportFrom.LOCAL, tally, said)
    private val card get() = desk.card.value

    @Test fun aNewVoiceGetsOneCardAndNoNotice() {
        val it = done(made("hutao"))
        assertNull("出了卡片，就不再提示一遍", desk.finish(it, listOf(role("old"), role("hutao", "胡桃"))))
        assertEquals("导入成功", card!!.title)
        assertEquals("写的是列表里的名字，不是编号", listOf("胡桃"), card!!.voices.map { voice -> voice.role.name })
        assertNull(card!!.others)
        assertEquals("RVC v2 · 48 kHz · 有索引 · 可以移调", ImportCard.facts(card!!.voices[0].role))
        assertEquals(emptyList<String>(), ImportCard.warnings(card!!.voices[0]))
    }

    /** 调色盘调出来的也走这张卡，话要说对：不是导入。 */
    @Test fun aBlendIsNotCalledAnImport() {
        desk.finish(ImportDone(desk.begin(), ImportFrom.BLEND, ImportTally(made = listOf(ImportTally.Made("mix", file = "御姐 60% · 少年 40%"))), "调好了"), listOf(role("mix", "新音色")))
        val shown = checkNotNull(card)
        assertEquals("新音色调好了", shown.title)
        assertEquals("御姐 60% · 少年 40%", shown.voices.single().file)
    }

    @Test fun theSameImportNeverShowsTwice() {
        val it = done(made("a"))
        desk.finish(it, listOf(role("a")))
        assertNull(desk.finish(it, listOf(role("a"))))
        desk.close(it.op)
        assertNull("关掉了，同一次再报一遍也不弹", card)
        assertNull("也不改成提示", desk.finish(it, listOf(role("a"))))
        assertNull(card)
        val quiet = done(ImportTally(cancelled = 1))
        assertEquals("说一句", desk.finish(quiet, emptyList()))
        assertNull("提示也只说一遍", desk.finish(quiet, emptyList()))
    }

    @Test fun nothingNewMeansNoCard() {
        for ((what, tally) in mapOf(
            "取消" to ImportTally(cancelled = 2), "全没装上" to ImportTally(failed = 1), "本来就有" to ImportTally(kept = 1),
            "只补了一个文件" to ImportTally(patched = 1), "只有公共文件" to ImportTally(),
        )) {
            assertEquals(what, what, desk.finish(done(tally, said = what), listOf(role("old"))))
            assertNull(what, card)
        }
    }

    @Test fun aSecondImportWaitsForTheFirstCard() {
        val first = done(made("a"))
        val second = done(made("b"))
        val roles = listOf(role("a"), role("b"))
        desk.finish(first, roles)
        desk.finish(second, roles)
        assertEquals("看着的那张不会被顶掉", first.op, card!!.op)
        desk.close(first.op)
        assertEquals(second.op, card!!.op)
        desk.close(first.op)
        assertEquals("上一张的关闭点了两下，不会连下一张一起关掉", second.op, card!!.op)
        desk.close(second.op)
        assertNull(card)
    }

    @Test fun theCardKeepsUpWithTheList() {
        val it = done(made("a", "b"))
        desk.finish(it, listOf(role("a")))
        assertEquals("文件写好了，列表里还没有", 1, card!!.pending)
        desk.renewed(listOf(role("a", "改过的名字"), role("b")))
        assertEquals(0, card!!.pending)
        assertEquals(listOf("改过的名字", "b"), card!!.voices.map { voice -> voice.role.name })
        desk.renewed(listOf(role("b")))
        assertEquals("删掉的不再摆着", listOf("b"), card!!.voices.map { voice -> voice.role.name })
    }

    @Test fun oldPackagesWithoutARecordShowNoMadeUpFacts() {
        desk.finish(done(ImportTally(made = listOf(ImportTally.Made("a", "索引没用上")))), listOf(role("a", passport = null)))
        assertNull(ImportCard.facts(card!!.voices[0].role))
        assertEquals("要留意的还是要说", listOf("索引没用上"), ImportCard.warnings(card!!.voices[0]))
    }

    @Test fun theSameIndexTroubleIsSaidOnce() {
        val passport = good.copy(indexVectors = 0, indexNote = "是另一个音色的", embedder = "custom")
        desk.finish(done(ImportTally(made = listOf(ImportTally.Made("a", "索引没用上：是另一个音色的")))), listOf(role("a", passport = passport)))
        assertEquals(listOf("索引没用上：是另一个音色的", "训练时用的不是常见的特征模型，咬字可能不清楚"), ImportCard.warnings(card!!.voices[0]))
        assertEquals("导入时没说，就照体检结果说", listOf("索引文件没用上：是另一个音色的", "训练时用的不是常见的特征模型，咬字可能不清楚"), ImportCard.warnings(ImportCard.Voice(role("a", passport = passport), null)))
    }

    // ---- 一次好几个 ----

    private fun plan(vararg names: String) = BatchImportPlan(names.map { BatchImportPlan.Item(it, it) })

    @Test fun everyRowIsCountedWhereItBelongs() {
        val cancel = AtomicBoolean(false)
        val inner = plan("里面1.pth", "里面2.pth").apply {
            made(0, "in1")
            ok(0)
            fail(1, "文件打不开")
        }
        val plan = plan("新的.pth", "补的.pth", "有了.pth", "也有了.pth", "坏的.pth", "说明.txt", "一包.zip", "后面.pth")
        plan.skip(5, "不是 .pth / .zip")
        plan.runEach(cancel, { _, _ -> }) { i, _, _ ->
            when (i) {
                0 -> "索引没用上".also { plan.made(0, "new") }
                1 -> "补好了索引".also { plan.patched(1) }
                2 -> throw VoiceKept("c", "胡桃")
                3 -> error(PthImportErrors.ERR_VOICE_EXISTS)
                4 -> error("文件打不开")
                6 -> null.also { inner.foldInto(plan, 6) }
                else -> { cancel.set(true); throw CancellationException() }
            }
        }
        val tally = plan.tally()
        assertEquals("连从哪个文件来的一起记着", listOf(ImportTally.Made("new", "索引没用上", "新的.pth"), ImportTally.Made("in1", null, "里面1.pth")), tally.made)
        assertEquals(listOf(1, 2, 1, 2, 1), listOf(tally.patched, tally.kept, tally.skipped, tally.failed, tally.cancelled))
        assertEquals("哪几个没装上，压缩包里的也点名", listOf("坏的.pth", "说明.txt", "里面2.pth"), tally.misses.map { it.name })
        desk.finish(done(tally), listOf(role("new"), role("in1")))
        assertEquals("已导入 2 个，3 个未完成", card!!.title)
        assertEquals("已经有的 2 个 · 补好 1 个 · 跳过 1 个 · 失败 2 个 · 取消 1 个", card!!.others)
    }

    @Test fun severalWithoutTroubleJustSayHowMany() {
        desk.finish(done(made("a", "b", "c")), listOf(role("a"), role("b"), role("c")))
        assertEquals("已导入 3 个", card!!.title)
        val more = done(made("d") + ImportTally(kept = 1))
        desk.close(card!!.op)
        desk.finish(more, listOf(role("d")))
        assertEquals("已经有的不算没完成", "导入成功", card!!.title)
        assertNotNull(card!!.others)
    }

    // ---- 正在用的不被换掉 ----

    @Test fun importingNeverPicksAVoiceForYou() {
        val ids = listOf("a", "b")
        assertEquals("a", ImportDesk.current("a", ids, adopt = false))
        assertNull("原来一个都没有，装了新的也不替人选", ImportDesk.current(null, ids, adopt = false))
        assertNull("选着的那个不见了，也不悄悄换成别的", ImportDesk.current("gone", ids, adopt = false))
        assertEquals("平时刷新照旧：选着的不在了就用第一个", "a", ImportDesk.current("gone", ids, adopt = true))
        assertNull(ImportDesk.current(null, emptyList(), adopt = true))
        assertTrue(desk.begin() != desk.begin())
    }
}
