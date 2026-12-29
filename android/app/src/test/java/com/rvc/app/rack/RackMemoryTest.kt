/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import com.rvc.app.RoleInfo
import com.rvc.app.RoleManager
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 音色机架存在手机里的那一份，和认音色用的摘要。 */
class RackMemoryTest {
    private val dir = Files.createTempDirectory("rack-memory").toFile()
    private val file = File(dir, "model_library/rack_memory.json")
    private val rack = RackPreset.HALL.on(EchidnaRack.Params())

    @After fun clean() {
        dir.deleteRecursively()
    }

    @Test fun whatWasSavedComesBackExactly() {
        val memory = RackMemory.forFilesDir(dir)
        assertEquals("从没存过", emptyMap<String, RackNote>(), memory.load())
        val notes = mapOf(
            "a" to RackNote(setOf("1", "2"), rack), "胡桃 v2" to RackNote(setOf("3"), RackPreset.CLEAR.on(rack), before = rack),
            "关掉的" to RackNote(setOf("4"), rack.copy(masterEnabled = false)),
        )
        assertTrue(memory.save(notes))
        assertEquals(notes, RackMemory.forFilesDir(dir).load())
        assertTrue(memory.save(notes - "a"))
        assertEquals(notes - "a", memory.load())
        assertEquals("旁边没留下写到一半的", listOf("rack_memory.json"), file.parentFile!!.list()!!.toList())
    }

    @Test fun oneBrokenEntryLosesOnlyItself() {
        val memory = RackMemory(file)
        memory.save(mapOf("好" to RackNote(setOf("1"), rack), "坏" to RackNote(setOf("2"), rack), "没摘要" to RackNote(setOf("3"), rack), "备份坏" to RackNote(setOf("4"), rack, rack)))
        val json = JSONObject(file.readText())
        json.getJSONObject("voices").run {
            getJSONObject("坏").put("rack", "{\"schema\":2,\"eq\":")
            getJSONObject("没摘要").remove("weights")
            getJSONObject("备份坏").put("before", "???")
        }
        file.writeText(json.toString())
        assertEquals(mapOf("好" to RackNote(setOf("1"), rack), "备份坏" to RackNote(setOf("4"), rack)), memory.load())
        for (junk in listOf("", "[]", "{", "{\"voices\":[]}", "{\"voices\":{\"a\":7}}")) {
            file.writeText(junk)
            assertEquals(junk, emptyMap<String, RackNote>(), memory.load())
        }
    }

    @Test fun aNoteFitsOnlyItsOwnModel() {
        val note = RackNote(setOf("full", "half"), rack)
        assertTrue(note.fits(RackVoice("a", setOf("full", "half"))))
        assertTrue("少了一档还是它", note.fits(RackVoice("a", setOf("full"))))
        assertFalse(note.fits(RackVoice("a", setOf("other"))))
        assertFalse("还不知道是哪个模型", note.fits(RackVoice("a", null)))
        assertFalse(note.fits(RackVoice("a", emptySet())))
    }

    /** 摘要取自安装时逐个校验过的清单：只认两档生成器，改名、换索引都不变。 */
    @Test fun digestsFollowTheGeneratorsAndNothingElse() {
        fun digest(c: Char) = c.toString().repeat(64)
        var turn = 0
        fun role(name: String, index: Char, half: Boolean, files: Boolean = true): RoleInfo? {
            val id = "voice"
            val home = File(dir, "roles${turn++}/$id").apply { mkdirs() }
            fun entry(file: String, sha: String) = JSONObject().put("name", file).put("sha256", sha)
            val manifest = JSONObject().put("model_id", id).put("name", name).put("generator", "g.onnx").put("index", "v.index")
            if (half) manifest.put("generator_b50", "g50.onnx")
            if (files) {
                val list = org.json.JSONArray().put(entry("g.onnx", digest('A'))).put(entry("v.index", digest(index)))
                if (half) list.put(entry("g50.onnx", digest('b')))
                manifest.put("files", list)
            }
            File(home, "manifest.json").writeText(manifest.toString())
            val out = HashMap<String, RoleInfo>()
            RoleManager.scanPackagedRoles(home.parentFile!!, out) {}
            return out[id]
        }
        assertEquals(setOf(digest('a')), role("甲", 'c', half = false)?.weights)
        assertEquals("改名、换索引", setOf(digest('a')), role("乙", 'd', half = false)?.weights)
        assertEquals(setOf(digest('a'), digest('b')), role("甲", 'c', half = true)?.weights)
        assertEquals("清单里没有摘要也照样列得出来", emptySet<String>(), role("甲", 'c', half = false, files = false)?.weights)
    }
}
