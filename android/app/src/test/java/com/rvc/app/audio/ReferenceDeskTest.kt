/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.RoleReferenceStore.Confidence
import com.rvc.app.RoleReferenceStore.Probe
import com.rvc.app.RoleReferenceStore.Reference
import com.rvc.app.RoleReferenceStore.Source
import com.rvc.app.audio.ReferenceDesk.Progress
import com.rvc.app.audio.ReferenceDesk.Stage
import java.io.File
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-219 / R1：一次只测一个，有正事就让路，删了、换了的不写。 */
class ReferenceDeskTest {
    private val good = ReferenceProbe.Verdict(206f, Confidence.HIGH, 200, 0.2f, null)
    private fun job(id: String, digest: String = "$id-1") = ReferenceJob(id, File(id), digest)

    /** 假的那一头：[work] 决定一次测量怎么走。 */
    private inner class Lab : ReferenceLab {
        @Volatile var idle = true
        @Volatile var work: (ReferenceJob, () -> Boolean) -> ReferenceSweep.End = { _, _ -> ReferenceSweep.End.Told(good) }
        val measured: MutableList<ReferenceJob> = Collections.synchronizedList(ArrayList())
        val saved: MutableList<ReferenceJob> = Collections.synchronizedList(ArrayList())
        val sweeps: MutableList<ReferenceSweep> = Collections.synchronizedList(ArrayList())
        /** 存不下的话，是为什么。 */
        @Volatile var refusal: String? = null
        @Volatile var most = 0
        private var inside = 0

        override fun free() = idle
        override fun revision(job: ReferenceJob) = 7L
        override fun measure(job: ReferenceJob, sweep: ReferenceSweep, wanted: () -> Boolean): ReferenceSweep.End {
            synchronized(this) { most = maxOf(most, ++inside) }
            measured += job
            sweeps += sweep
            try {
                return work(job, wanted)
            } finally {
                synchronized(this) { inside-- }
            }
        }

        override fun save(job: ReferenceJob, verdict: ReferenceProbe.Verdict, seen: Long): Boolean {
            assertEquals("带着开始测时的版本", 7L, seen)
            refusal?.let { throw ReferenceBlocked(it) }
            return saved.add(job)
        }
    }

    private class Bench(val lab: Lab, val desk: ReferenceDesk, val told: List<String>) {
        fun stage(id: String): Progress? = desk.progress.value[id]
        suspend fun until(done: () -> Boolean) = withTimeout(5_000) { while (!done()) delay(1) }
    }

    private fun bench(use: suspend Bench.() -> Unit) = runBlocking {
        val lab = Lab()
        val told = ArrayList<String>()
        val scope = CoroutineScope(coroutineContext)
        Bench(lab, ReferenceDesk(scope, Dispatchers.IO, lab, lookMs = 2, settleMs = 1) { told += it }, told).use()
        coroutineContext.cancelChildren()
    }

    @Test fun oneAtATimeAndTheUserGoesFirst() = bench {
        lab.idle = false
        for (id in listOf("a", "b", "c")) desk.want(job(id), byUser = false)
        desk.want(job("d"), byUser = true)
        delay(20)
        assertTrue("手机忙着，一个都不动", lab.measured.isEmpty())
        assertEquals(setOf("a", "b", "c", "d"), desk.progress.value.filterValues { it.stage == Stage.WAITING }.keys)
        lab.idle = true
        until { told.size == 4 }
        assertEquals(listOf("d", "a", "b", "c"), told)
        assertEquals("同时只测一个", 1, lab.most)
        assertEquals(4, lab.saved.size)
        assertTrue("测完了不留状态", desk.progress.value.isEmpty())
    }

    @Test fun theSameModelIsMeasuredOnItsOwnOnlyOnce() = bench {
        desk.want(job("a"), byUser = false)
        until { told.size == 1 }
        desk.want(job("a"), byUser = false)
        delay(20)
        assertEquals(1, lab.measured.size)
        assertNull(stage("a"))
        desk.want(job("a"), byUser = true)
        until { told.size == 2 }
        desk.want(job("a", "a-2"), byUser = false)
        until { told.size == 3 }
        assertEquals(listOf("a-1", "a-1", "a-2"), lab.measured.map { it.digest })
    }

    /** 测到一半开了变声：让开，停下来以后用同一份进度接着测。 */
    @Test fun itYieldsAndGoesOnWithTheSameSweep() = bench {
        lab.work = { _, wanted ->
            while (wanted()) Thread.sleep(1)
            ReferenceSweep.End.Yielded
        }
        desk.want(job("a"), byUser = false)
        until { stage("a")?.stage == Stage.MEASURING && lab.measured.size == 1 }
        lab.idle = false
        until { stage("a")?.stage == Stage.WAITING }
        assertTrue(lab.saved.isEmpty())
        lab.work = { _, _ -> ReferenceSweep.End.Told(good) }
        lab.idle = true
        until { told.size == 1 }
        assertTrue("接着测，不从头来", lab.sweeps.size == 2 && lab.sweeps[0] === lab.sweeps[1])
    }

    @Test fun aDeletedOrReplacedVoiceIsNeverSaved() = bench {
        lab.work = { _, wanted ->
            while (wanted()) Thread.sleep(1)
            ReferenceSweep.End.Told(good)
        }
        desk.want(job("a"), byUser = false)
        until { lab.measured.size == 1 }
        desk.drop("a")
        until { lab.sweeps.size == 1 && desk.progress.value.isEmpty() }
        delay(20)
        assertTrue("音色删了，结果不要", lab.saved.isEmpty() && told.isEmpty())

        desk.want(job("b"), byUser = false)
        until { lab.measured.size == 2 }
        lab.work = { _, _ -> ReferenceSweep.End.Told(good) }
        desk.want(job("b", "b-2"), byUser = false)
        until { told.size == 1 }
        assertEquals("换了模型，只存新的", listOf("b-2"), lab.saved.map { it.digest })
    }

    @Test fun aFailureSaysWhyAndDoesNotStopTheRest() = bench {
        val all = mapOf<String, () -> ReferenceSweep.End>(
            "a" to { throw ReferenceBlocked("手机内存不够，关掉别的应用再测") }, "b" to { throw OutOfMemoryError() }, "c" to { ReferenceSweep.End.Late },
            "d" to { ReferenceSweep.End.Told(good) },
        )
        lab.work = { job, _ -> all.getValue(job.id)() }
        for (id in all.keys) desk.want(job(id), byUser = false)
        until { told.size == 1 }
        assertEquals(Progress(Stage.STUCK, say = "手机内存不够，关掉别的应用再测"), stage("a"))
        assertEquals(Progress(Stage.STUCK, say = "这次没测成，再试一次"), stage("b"))
        assertEquals(Stage.LATE, stage("c")?.stage)
        assertEquals(listOf("d"), lab.saved.map { it.id })
        // 时间到了的，点「接着测」用的还是原来那份进度。
        lab.work = { _, _ -> ReferenceSweep.End.Told(good) }
        desk.want(job("c"), byUser = true)
        until { told.size == 2 }
        assertTrue(lab.sweeps[2] === lab.sweeps[4])
        // 测完了却存不下：照实说，不当成测好了。
        lab.refusal = "记录坏了"
        desk.want(job("e"), byUser = false)
        until { stage("e")?.stage == Stage.STUCK }
        assertEquals("记录坏了", stage("e")?.say)
        assertEquals("没有当成存好了", 2, told.size)
    }

    // ---- 标定卡上那一行 ----

    private val mine = setOf("m1")
    private fun probe(hz: Float, confidence: Confidence = Confidence.HIGH, why: String? = null) = Probe(hz, confidence, "m1", 1, 1, 200, 0f, why)
    private fun look(r: Reference, p: Progress? = null, pitched: Boolean = true) = ReferenceLook.of(r, mine, p, pitched)

    @Test fun theRowSaysWhereTheNumberComesFromAndWhatToDo() {
        val catalog = Reference(206f, Source.CATALOG, digest = "m1")
        assertEquals("参考音高 206 Hz · 目录标注", look(catalog).title)
        assertEquals(ReferenceLook.Action.MEASURE, look(catalog).action)
        assertEquals("待补参考音高", look(Reference()).title)
        assertEquals("测过一样的，只留重测", ReferenceLook.Action.AGAIN, look(catalog.copy(probe = probe(206.2f))).action)
        val apart = look(catalog.copy(probe = probe(218.3f)))
        assertEquals("手机测出来是 218 Hz，和现在的差 1.0 半音", apart.note)
        assertEquals("要用得自己点", ReferenceLook.Action.USE, apart.action)
        val unsure = look(Reference(probe = probe(206f, Confidence.REVIEW, "合适的那一段太窄")))
        assertTrue(unsure.note!!, "拿不准" in unsure.note!!)
        assertEquals(ReferenceLook.Action.USE, unsure.action)
        val none = look(Reference(probe = probe(0f, Confidence.REVIEW, "高低都一样顺")))
        assertEquals("没有数就没有「使用」", ReferenceLook.Action.AGAIN, none.action)
        assertEquals("自己确认过", look(Reference(206f, Source.MEASURED, confirmed = true, digest = "m1")).title.substringAfter("· "))
    }

    @Test fun aNumberForAnotherModelIsNotShownAsUsable() {
        val old = Reference(180f, Source.MATERIAL, digest = "m0", probe = probe(180f).copy(digest = "m0"))
        assertFalse("180" in look(old).title)
        assertEquals("别的模型测的不能点使用", ReferenceLook.Action.MEASURE, look(old).action)
        assertNull(look(old, pitched = false).action)
        val steps = mapOf(Stage.WAITING to null, Stage.MEASURING to null, Stage.LATE to ReferenceLook.Action.RESUME, Stage.STUCK to ReferenceLook.Action.AGAIN)
        for ((stage, action) in steps) assertEquals("$stage", action, look(Reference(), Progress(stage, say = "原因")).action)
    }
}
