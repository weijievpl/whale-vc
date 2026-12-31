/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.nativeengine.HotPathSignals.allocatedBytes
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-216：边用边选线程摆法。用时都是造出来的；真机上哪种摆法快、快多少，要看真机报告。 */
class SteadyScheduleTest {
    private val base = StageLayout(parallelF0 = true, tightWorkers = false)
    private val tight = base.copy(tightWorkers = true)
    private val queued = base.copy(parallelF0 = false)
    private val both = setOf(SteadySchedule.Choice.WORKERS, SteadySchedule.Choice.PITCH)

    private class Notes : SteadySchedule.Memory {
        var saved: String? = null
        var recalls = 0
        override fun recall(conditions: Long, heat: SteadySchedule.Heat): SteadySchedule.Verdict? {
            recalls++
            return SteadyNotes.recall(saved, "条件$conditions", heat)
        }
        override fun keep(conditions: Long, heat: SteadySchedule.Heat, verdict: SteadySchedule.Verdict) {
            saved = SteadyNotes.remember(saved, "条件$conditions", heat, verdict)
        }
    }

    /** 一部假手机：每块按当时的摆法给出用时。摆法换了以后，已经排上队的 [queue] 块还是旧摆法。 */
    private inner class Phone(choices: Set<SteadySchedule.Choice> = both, val notes: Notes = Notes(), val queue: Int = 1) {
        val picker = SteadySchedule(base, choices, 300, notes)
        val waiting = ArrayDeque<StageLayout>().apply { repeat(queue) { add(base) } }
        val seen = ArrayList<StageLayout>()
        var trouble = 0L
        var heat = 0
        var conditions = 1L
        var slack = 80
        var pitch = 40
        var work: (StageLayout) -> Int = { 160 }
        var lag: (StageLayout, Int) -> Int = { _, _ -> 200 }
        var breakAt = -1
        var blocks = 0

        fun play(count: Int) = repeat(count) {
            waiting.addLast(picker.now)
            val used = waiting.removeFirst()
            seen += used
            if (blocks == breakAt) trouble++
            // 每块上下跳几毫秒，偶尔有一块被系统打断。
            val jitter = blocks * 7 % 5 + if (blocks % 8 == 3) 40 else 0
            picker.onBlock(used, lag(used, blocks) + jitter, work(used), pitch, slack, trouble, heat, conditions)
            blocks++
        }
    }

    @Test fun aFasterLayoutIsAdoptedAfterAlternatingWindowsAndUsedAtOnceNextTime() {
        val phone = Phone().apply { lag = { used, _ -> if (used.tightWorkers) 170 else 200 } }
        phone.play(200)
        assertEquals(tight, phone.picker.now)
        assertTrue(phone.picker.describe(), phone.picker.describe().startsWith(tight.toString()))
        // 工作线程那一样定下来之后，才轮到音高；它没有更快，就留在刚选的摆法上。
        assertTrue("一次只试一样", phone.seen.toSet() == setOf(base, tight, tight.copy(parallelF0 = false)))
        val again = Phone(notes = phone.notes).apply { lag = phone.lag }
        again.play(1)
        assertEquals("下次开启直接用", tight, again.picker.now)
        again.play(300)
        assertEquals("试过的不再试", setOf(base, tight), again.seen.toSet())
        assertEquals("排着的那一块还是旧的", 2, again.seen.indexOf(tight))
    }

    @Test fun noDifferenceASmallGainOrASlowDriftChangesNothing() {
        val lags = listOf<(StageLayout, Int) -> Int>(
            { _, _ -> 200 },
            { used, _ -> if (used == base) 200 else 188 },
            // 越来越热、越来越慢，和摆法无关。
            { _, block -> 150 + block },
            // 越来越快也一样。
            { _, block -> 400 - block },
            // 只是跳得厉害。
            { _, block -> 160 + block / 8 * 37 % 60 },
            { used, _ -> if (used == base) 200 else 260 },
        )
        for ((which, given) in lags.withIndex()) {
            val phone = Phone().apply { lag = given }
            phone.play(220)
            assertEquals("第 $which 种", base, phone.picker.now)
            val before = phone.seen.size
            phone.play(100)
            assertEquals("第 $which 种：有了定论就不再试", setOf(base), phone.seen.drop(before).toSet())
            val again = Phone(notes = phone.notes).apply { lag = given }
            again.play(200)
            assertEquals("第 $which 种：下次开启也不再试", setOf(base), again.seen.toSet())
        }
    }

    @Test fun aBreakWhileTryingGoesBackAtOnceAndIsNotRepeated() {
        val probe = Phone().apply { lag = { used, _ -> if (used.tightWorkers) 150 else 200 } }
        probe.play(60)
        val start = probe.seen.indexOf(tight)
        // 断音晚一块才看得到：试的那几块里断、刚换回来时断，都算在它头上。
        for (at in listOf(start, start + 4, start + 15)) {
            val phone = Phone(setOf(SteadySchedule.Choice.WORKERS)).apply { lag = probe.lag; breakAt = at }
            phone.play(at + 1)
            assertEquals("第 $at 块断音，当场换回", base, phone.picker.now)
            phone.play(200)
            assertEquals(base, phone.picker.now)
            assertTrue("换回后只剩排着的那一块", phone.seen.drop(at + 1).count { it == tight } <= 1)
            val again = Phone(setOf(SteadySchedule.Choice.WORKERS), phone.notes).apply { lag = probe.lag }
            again.play(200)
            assertEquals("下次也不再试", setOf(base), again.seen.toSet())
        }
        // 算超时、富余见底，和断音一样对待。
        val slow = Phone(setOf(SteadySchedule.Choice.WORKERS)).apply { work = { if (it == base) 160 else 310 } }
        slow.play(200)
        assertTrue("${slow.seen.count { it == tight }}", slow.seen.count { it == tight } <= 2)
    }

    @Test fun aBreakOfTheOldLayoutIsNotHeldAgainstTheNewOne() {
        val probe = Phone().apply { lag = { used, _ -> if (used.tightWorkers) 150 else 200 } }
        probe.play(200)
        // 第三轮新的跑完、回到原来的摆法，过了交接的几块之后才断。
        val seen = probe.seen
        val first = seen.indexOf(tight)
        val back = (first until seen.size).first { seen[it] == base }
        val phone = Phone(setOf(SteadySchedule.Choice.WORKERS)).apply { lag = probe.lag; breakAt = back + 4 }
        phone.play(200)
        assertEquals("这次先不试了", base, phone.picker.now)
        assertNull("但不记账", phone.notes.saved)
        val again = Phone(setOf(SteadySchedule.Choice.WORKERS), phone.notes).apply { lag = probe.lag }
        again.play(200)
        assertEquals("下次开启重新试", tight, again.picker.now)
    }

    @Test fun nothingIsTriedWithoutRoom() {
        val fast: (StageLayout, Int) -> Int = { used, _ -> if (used == base) 200 else 100 }
        val busy = Phone().apply { lag = fast; work = { 256 } }
        val empty = Phone().apply { lag = fast; slack = 14 }
        val unknown = Phone().apply { lag = fast; slack = AudioTimelineTelemetry.UNMEASURED }
        val hot = Phone().apply { lag = fast; heat = 3 }
        for (phone in listOf(busy, empty, unknown, hot)) {
            phone.play(300)
            assertEquals(setOf(base), phone.seen.toSet())
        }
        // 音高改成排队要晚一整个音高的时间：垫不住就只试不会变晚的那一样。
        val thin = Phone().apply { lag = { used, _ -> if (used.parallelF0) 200 else 100 }; slack = 50 }
        thin.play(300)
        assertEquals(setOf(base, tight), thin.seen.toSet())
        thin.slack = 60
        thin.play(200)
        assertEquals("富余回来了再试", queued, thin.picker.now)
    }

    @Test fun heatIsRememberedSeparatelyAndSevereHeatAlwaysMeansTheOldLayout() {
        val phone = Phone(setOf(SteadySchedule.Choice.WORKERS)).apply { lag = { used, _ -> if (used == tight && heat < 2) 150 else 200 } }
        phone.play(150)
        assertEquals(tight, phone.picker.now)
        phone.heat = 3
        phone.play(1)
        assertEquals("明显降频", base, phone.picker.now)
        phone.heat = 2
        phone.play(150)
        assertEquals("中等热的时候另外试过：不值得", base, phone.picker.now)
        phone.heat = 1
        phone.play(1)
        assertEquals("凉下来接着用凉的时候选的", tight, phone.picker.now)
    }

    @Test fun aChoiceThatTurnsBadIsTakenBackForGood() {
        var worse = false
        val phone = Phone(setOf(SteadySchedule.Choice.WORKERS)).apply { lag = { used, _ -> if (used == tight) { if (worse) 230 else 150 } else 200 } }
        phone.play(150)
        assertEquals(tight, phone.picker.now)
        phone.play(400)
        assertEquals("一直好就一直用", tight, phone.picker.now)
        worse = true
        phone.play(7)
        assertEquals("一两块慢不算", tight, phone.picker.now)
        phone.play(24)
        assertEquals("连着两轮不如原来就退", base, phone.picker.now)
        phone.play(200)
        assertEquals(base, phone.picker.now)
        val again = Phone(setOf(SteadySchedule.Choice.WORKERS), phone.notes)
        again.play(200)
        assertEquals(setOf(base), again.seen.toSet())
    }

    @Test fun anotherVoiceStartsOverAndKeepsItsOwnAnswer() {
        val phone = Phone(setOf(SteadySchedule.Choice.WORKERS)).apply { lag = { used, _ -> if (used == tight && conditions == 1L) 150 else 200 } }
        phone.play(150)
        assertEquals(tight, phone.picker.now)
        phone.conditions = 2
        phone.play(1)
        assertEquals("换了音色，旧结论不作数", base, phone.picker.now)
        phone.play(150)
        assertEquals(base, phone.picker.now)
        phone.conditions = 1
        phone.play(1)
        assertEquals("换回来就接着用", tight, phone.picker.now)
    }

    @Test fun aSettledPickerAllocatesNothing() {
        val picker = SteadySchedule(base, both, 300, Notes())
        fun block(k: Int) = picker.onBlock(picker.now, 200 + k % 5, 160, 40, 80, 0L, 0, 1L)
        repeat(400) { block(it) }
        val before = allocatedBytes()
        repeat(5_000) { block(it) }
        assertTrue("分配了 ${allocatedBytes() - before} 字节", allocatedBytes() - before < 4_096)
    }

    @Test fun onlyWhatThisChipAndThisUserLeaveOpenIsTried() {
        fun choices(cores: List<CpuCore>, schedule: InferenceSchedule = InferenceSchedule()): Set<SteadySchedule.Choice> {
            val plan = CpuTopology.planHomogeneousStages(cores)
            val f0 = CpuTopology.planAuxStages(cores).f0Cores
            fun workers(tight: Boolean) = mapOf(
                InferenceStage.FEATURE to CpuTopology.workerCores(cores, plan.featCores, plan.featThreads, 6, tight),
                InferenceStage.SYNTH to CpuTopology.workerCores(cores, plan.synCores, plan.synThreads, 6, tight),
            )
            return InferenceSchedulePolicy.steadyChoices(schedule, f0, workers(false), workers(true), cores.map { it.id })
        }
        val elite = (0..5).map { CpuCore(it, 3_532_800L) } + listOf(CpuCore(6, 4_320_000L), CpuCore(7, 4_320_000L))
        assertEquals(both, choices(elite))
        assertEquals("关掉就什么都不试", emptySet<SteadySchedule.Choice>(), choices(elite, InferenceSchedule(steadyTuning = false)))
        assertEquals("用户要排队算，就不替他改回并行", setOf(SteadySchedule.Choice.WORKERS), choices(elite, InferenceSchedule(parallelF0 = false)))
        assertEquals(setOf(SteadySchedule.Choice.PITCH), choices(elite, InferenceSchedule(workersInCluster = true)))
        // 核的编号倒过来，结论一样：不认编号。
        assertEquals(both, choices(elite.map { it.copy(id = 7 - it.id) }.sortedBy { it.id }))
        val same = (0..7).map { CpuCore(it, 2_000_000L) }
        assertFalse("八个核一样的芯片，收紧了也还是这八个", SteadySchedule.Choice.WORKERS in choices(same))
    }

    @Test fun notesSurviveARoundTripAndIgnoreWhatTheyCannotRead() {
        val cool = SteadySchedule.Heat.COOL
        val verdict = SteadySchedule.Verdict(tight, 187, setOf(SteadySchedule.Choice.WORKERS))
        val setup = SteadyNotes.setupOf("手机", "系统", "图", null, listOf(0, 1), 3)
        assertEquals(16, setup.length)
        assertFalse(setup == SteadyNotes.setupOf("手机", "系统 2", "图", null, listOf(0, 1), 3))
        var saved: String? = SteadyNotes.remember(null, setup, cool, verdict)
        assertEquals(verdict, SteadyNotes.recall(saved, setup, cool))
        assertNull("冷热分开", SteadyNotes.recall(saved, setup, SteadySchedule.Heat.WARM))
        assertNull(SteadyNotes.recall(saved, "别的", cool))
        val none = SteadySchedule.Verdict(base, SteadySchedule.NO_LIMIT, emptySet())
        saved = SteadyNotes.remember(saved, setup, cool, none)
        assertEquals("同一种情况只留最新的", none, SteadyNotes.recall(saved, setup, cool))
        for (i in 0 until 100) saved = SteadyNotes.remember(saved, "第$i", cool, verdict)
        assertEquals(SteadyNotes.MOST, saved!!.split(';').size)
        assertNull("最旧的让出来", SteadyNotes.recall(saved, setup, cool))
        assertEquals(verdict, SteadyNotes.recall(saved, "第99", cool))
        for (broken in listOf(null, "", ";;", "$setup,COOL", "$setup,COOL,1,1,多,WORKERS", "$setup,COOL,1,1,-3,")) {
            assertNull("$broken", SteadyNotes.recall(broken, setup, cool))
        }
    }

    @Test fun runningWorkersCanBeTightenedAndLetGoAgain() {
        val masks = object : CoreMasks {
            val threads = hashMapOf(0 to 0xFFL, 11 to 0xFFL, 12 to 0xFFL, 13 to 0xFFL)
            override fun read(threadId: Int) = threads[threadId] ?: 0L
            override fun write(mask: Long, threadId: Int): Boolean {
                threads[threadId] = mask
                return true
            }
        }
        val root = Files.createTempDirectory("tasks").toFile()
        for ((id, name) in listOf(11 to "whale-ort-syn", 12 to "whale-ort-feat", 13 to "rvc-playback")) {
            File(root, "$id").apply { mkdirs() }.let { File(it, "comm").writeText("$name\n") }
        }
        val threads = InferenceThreads(masks, root)
        val everyCore = (0..7).toList()
        assertEquals(2, threads.moveWorkers(mapOf(InferenceStage.SYNTH to listOf(6, 7), InferenceStage.FEATURE to (0..5).toList()), everyCore))
        assertEquals(listOf(0xC0L, 0x3FL, 0xFFL), listOf(masks.read(11), masks.read(12), masks.read(13)))
        assertEquals("cpu6-7", threads.allowance(InferenceStage.SYNTH))
        assertEquals("放开要真的放开", 2, threads.moveWorkers(mapOf(InferenceStage.SYNTH to emptyList(), InferenceStage.FEATURE to emptyList()), everyCore))
        assertEquals(listOf(0xFFL, 0xFFL, 0xFFL), listOf(masks.read(11), masks.read(12), masks.read(13)))
        assertEquals("不限", threads.allowance(InferenceStage.SYNTH))
        assertEquals("已经是这样就不写", 0, threads.moveWorkers(emptyMap(), everyCore))
        assertEquals("自己这条线程不碰", 0xFFL, masks.read())
        root.deleteRecursively()
    }

    @Test fun theReportSaysWhatWasChosen() {
        val report = AudioTimelineTelemetry()
        report.beginSession(AudioTimelineTelemetry.SessionMeta(deviceModel = "x"))
        assertFalse(report.formatMarkdownReport().contains("边用边选"))
        val phone = Phone(setOf(SteadySchedule.Choice.WORKERS)).apply { lag = { used, _ -> if (used == tight) 150 else 200 } }
        report.updateSteadySummary { "摆法 ${phone.picker.describe()}" }
        phone.play(1)
        assertTrue(report.formatMarkdownReport().contains("- 边用边选: 摆法 音高同时算、工作线程不收紧（还没试完；换过 0 次）\n"))
        phone.play(150)
        val line = report.formatMarkdownReport().lines().single { it.startsWith("- 边用边选") }
        assertTrue(line, line.contains("音高同时算、工作线程收进同簇（换成音高同时算、工作线程收进同簇（p95 154 ms，原来 204 ms）；换过 "))
    }
}
