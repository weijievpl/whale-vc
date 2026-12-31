/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.RoleReferenceStore.Confidence
import com.rvc.app.RoleReferenceStore.Probe
import com.rvc.app.RoleReferenceStore.Source
import com.rvc.app.audio.ReferenceBlocked
import com.rvc.app.audio.ReferenceProbe
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-219 / R1：参考音高谁盖得过谁、测的结果记到哪里、写坏了怎么办。全在真的目录里读写。 */
class RoleReferenceStoreTest {
    private val dir: File = Files.createTempDirectory("role-reference").toFile()
    private val file = File(dir, RoleReferenceStore.FILE)

    @After fun clean() {
        dir.deleteRecursively()
    }

    private val bands = listOf(-20f, -15f, -9f, -4f, -12f)
    private fun material(hz: Float, digest: String? = "m1") = RoleReferenceStore.saveMaterial(dir, RoleReferenceProfiler.Profile(hz, bands, "我的录音.wav", 42L), digest)
    private fun hint(hz: Float, source: Source, vararg weights: String = arrayOf("m1")) = RoleReferenceStore.saveHint(dir, hz, source, source.title, weights.toList())
    private fun probe(hz: Float, confidence: Confidence = Confidence.HIGH, digest: String = "m1", why: String? = null) =
        Probe(hz, confidence, digest, ReferenceProbe.PROBE_REV, ReferenceProbe.METER_REV, 180, 0.4f, why)

    private fun measured(p: Probe, adopt: Boolean = true, weights: Set<String> = setOf("m1"), seen: Long = now().revision) =
        RoleReferenceStore.saveProbe(dir, p, adopt, seen) { weights }

    private fun now() = RoleReferenceStore.read(dir)
    private fun json() = JSONObject(file.readText())

    @Test fun onlyAMoreTrustedSourceReplacesWhatIsThere() {
        assertTrue(hint(210f, Source.TARGET))
        assertTrue("手选的目标，测出来的盖得过", measured(probe(200f)))
        assertTrue("测出来的，目录标的盖得过", hint(190f, Source.CATALOG))
        assertFalse(hint(230f, Source.TARGET))
        assertTrue("记一笔，不采用", measured(probe(201f)))
        assertEquals(190f, now().hz, 0f)
        assertTrue(material(180f))
        assertFalse(hint(210f, Source.CATALOG))
        assertFalse(hint(210f, Source.TARGET))
        measured(probe(202f))
        assertEquals(180f to Source.MATERIAL, now().let { it.hz to it.source })
        assertTrue("自己再导入一次，当然换", material(175f))
        assertEquals(175f, now().hz, 0f)
    }

    @Test fun anUnsureResultStaysInTheReviewCorner() {
        assertTrue(measured(probe(206f, Confidence.REVIEW, why = "太窄")))
        assertEquals("老版本读到的是 0，不会拿去用", 0.0, json().getDouble("refF0Hz"), 0.0)
        assertNull(RoleReferenceProfiler.read(dir)?.refF0Hz?.takeIf { it > 0f })
        assertNull(now().usable(setOf("m1")))
        assertEquals(probe(206f, Confidence.REVIEW, why = "太窄"), now().probe)
        assertFalse("测过了，不再自动测", now().wantsProbe("m1", setOf("m1")))
        assertTrue("换了模型要重测", now().wantsProbe("m2", setOf("m2")))
        assertTrue("用户点了使用", RoleReferenceStore.confirmProbe(dir, setOf("m1")))
        assertEquals(206f, now().usable(setOf("m1")) ?: 0f, 0f)
        assertTrue(now().confirmed)
        assertFalse("亲口认过的，目录标的也不换", hint(150f, Source.CATALOG))
        measured(probe(300f))
        assertEquals(206f, now().hz, 0f)
        assertEquals("新测的只给他看", 300f, now().probe!!.hz, 0f)
    }

    /** 开发者开关没开时，把握再大也只记一笔。 */
    @Test fun withoutTheSwitchNothingIsAdopted() {
        assertTrue(measured(probe(206f), adopt = false))
        assertFalse(now().known)
        assertEquals(Confidence.HIGH, now().probe?.confidence)
        assertTrue(measured(probe(206f), adopt = true))
        assertEquals(Source.MEASURED, now().source)
        assertEquals(0.4, json().getJSONObject("referenceV2").getDouble("spreadSt"), 1e-6)
    }

    @Test fun aLateResultForAnotherModelOrAnEditedVoiceIsNotUsed() {
        assertFalse("模型换掉了，一个字都不写", measured(probe(206f), weights = setOf("m2")))
        assertFalse(file.exists())
        val seen = now().revision
        hint(210f, Source.TARGET)
        measured(probe(206f), seen = seen)
        assertEquals("测的时候用户点了目标", 210f, now().hz, 0f)
        val gone = File(dir, "gone")
        assertThrows(IllegalArgumentException::class.java) { RoleReferenceStore.saveProbe(gone, probe(206f), true, 0L) { setOf("m1") } }
        assertFalse("不重建删掉的目录", gone.exists())
    }

    @Test fun aReferenceForTheOldModelNeitherAppliesNorBlocks() {
        material(180f, "old")
        assertNull(now().usable(setOf("m1")))
        assertEquals("清单里没有摘要就不拦", 180f, now().usable(emptySet()) ?: 0f, 0f)
        assertTrue(now().wantsProbe("m1", setOf("m1")))
        assertTrue(hint(210f, Source.CATALOG))
        assertEquals(210f, now().usable(setOf("m1")) ?: 0f, 0f)
        assertFalse("别的模型测出来的认不了", RoleReferenceStore.confirmProbe(dir, setOf("m1")))
    }

    /** 后来又多了一档模型、它排到了前头：原来那一档还在，给它定的参考音高照样算数。 */
    @Test fun anotherTierDoesNotMakeTheReferenceForeign() {
        material(180f, "m1")
        assertFalse("自己导入的，点一下目标盖不掉", hint(210f, Source.TARGET, "m2", "m1"))
        measured(probe(200f, digest = "m2"), weights = setOf("m2", "m1"))
        assertEquals(180f to Source.MATERIAL, now().let { it.hz to it.source })
        assertTrue("真的整个换掉了，才让位", hint(210f, Source.TARGET, "m2", "m3"))
        assertEquals("m2", now().digest)
    }

    @Test fun filesFromOlderVersionsKeepTheirMeaning() {
        fun old(label: String, hz: Double = 206.0) =
            file.writeText(JSONObject().put("refF0Hz", hz).put("sourceLabel", label).put("updatedAt", 7L).put("spectralBands5", org.json.JSONArray(bands.map { it.toDouble() })).toString())
        old("某段录音.mp3")
        assertEquals(Source.KEPT, now().source)
        assertFalse("说不清来源的也不自动盖掉", hint(150f, Source.CATALOG))
        old(RoleReferenceProfiler.TARGET_ESTIMATE_LABEL)
        assertEquals(Source.TARGET, now().source)
        assertTrue(hint(150f, Source.CATALOG))
        old(RoleReferenceProfiler.CATALOG_LABEL)
        assertEquals(Source.CATALOG, now().source)
        for (bad in listOf(0.0, 40.0, 900.0)) {
            old("x", bad)
            assertFalse("$bad", now().known)
        }
    }

    @Test fun unknownFieldsAndTheOldFieldsSurviveEveryWrite() {
        material(180f)
        file.writeText(json().put("extension", "keep").also { it.getJSONObject("referenceV2").put("later", 3) }.toString())
        measured(probe(200f))
        hint(200f, Source.CATALOG)
        material(181f)
        val saved = json()
        assertEquals("keep", saved.getString("extension"))
        assertEquals(3, saved.getJSONObject("referenceV2").getInt("later"))
        assertEquals("没有真写的那一次不涨版本", 3L, now().revision)
        assertEquals(bands, RoleReferenceProfiler.read(dir)!!.spectralBands5)
        assertEquals("旁边不留半成品", listOf(RoleReferenceStore.FILE), dir.list()!!.toList())
    }

    @Test fun damagedAndNewerFilesAreNotTrampled() {
        file.writeText("{ broken")
        val broken = assertThrows("自动测的不碰坏文件，也不能装作存好了", ReferenceBlocked::class.java) { measured(probe(206f)) }
        assertTrue(broken.say, "导入一次参考音" in broken.say)
        assertEquals("{ broken", file.readText())
        assertTrue(material(180f))
        assertEquals("坏的那份留着", "{ broken", File(dir, RoleReferenceStore.DAMAGED).readText())
        assertEquals(180f, now().hz, 0f)

        file.writeText(json().also { it.getJSONObject("referenceV2").put("version", 2) }.toString())
        val newer = file.readText()
        assertFalse(material(150f))
        val later = assertThrows(ReferenceBlocked::class.java) { measured(probe(206f)) }
        assertTrue(later.say, "升级" in later.say)
        assertEquals("更新的版本写的，一个字不动", newer, file.readText())
    }

    @Test fun anOversizedResultKeepsTheLastGoodFile() {
        file.writeText(JSONObject().put("refF0Hz", 190.0).put("note", "x".repeat(RoleReferenceProfiler.MAX_META_BYTES - 200)).toString())
        val before = file.readText()
        assertThrows(IllegalArgumentException::class.java) { material(180f) }
        assertEquals(before, file.readText())
        assertEquals(listOf(RoleReferenceStore.FILE), dir.list()!!.toList())
    }

    @Test fun writersAtTheSameTimeDoNotLoseEachOther() {
        val go = CountDownLatch(1)
        val all = List(4) { n -> thread { go.await(); repeat(20) { material(100f + n * 20 + it); measured(probe(200f + it)) } } }
        go.countDown()
        all.forEach { it.join() }
        assertEquals("每次写入都算数", 160L, now().revision)
        assertNotNull(now().probe)
        assertTrue(now().hz in 100f..180f)
    }
}
