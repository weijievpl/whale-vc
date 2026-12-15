/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RoleMetaStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun store(): Pair<RoleMetaStore, File> {
        val filesDir = tmp.newFolder("files")
        val file = File(File(filesDir, "model_library"), RoleMetaStore.FILE_NAME)
        return RoleMetaStore.forFilesDir(filesDir) to file
    }

    @Test fun missingFileLoadsEmpty() {
        val (s, _) = store()
        assertTrue(s.load().isEmpty())
    }

    @Test fun tagsAndLastUsedRoundTripThroughDisk() {
        val (s, file) = store()
        s.setTags("role-a", listOf("female", "角色"))
        s.markUsed("role-a", 1_700_000_000_000L)
        assertTrue(file.isFile)
        val reloaded = RoleMetaStore(file).load()
        assertEquals(RoleMeta(setOf(RoleTags.FEMALE, RoleTags.CHARACTER), 1_700_000_000_000L), reloaded["role-a"])
    }

    @Test fun corruptJsonFallsBackToEmpty() {
        val (s, file) = store()
        file.parentFile!!.mkdirs()
        file.writeText("{not json")
        assertTrue(s.load().isEmpty())
        // 损坏后仍可写入新数据并覆盖坏文件。
        s.markUsed("r", 42L)
        assertEquals(42L, s.load()["r"]?.lastUsedAtMs)
    }

    @Test fun writeIsAtomicAndLeavesNoTempFile() {
        val (s, file) = store()
        s.setTags("r", listOf("男声"))
        assertFalse(File(file.parentFile, "${file.name}.tmp").exists())
        assertEquals(setOf("男声"), s.load()["r"]?.tags)
    }

    @Test fun seedTagsNeverOverwritesUserEdits() {
        val (s, _) = store()
        s.setTags("r", listOf("女声"))
        s.seedTagsIfEmpty("r", listOf("male"))
        assertEquals(setOf("女声"), s.load()["r"]?.tags)
        s.seedTagsIfEmpty("fresh", listOf("male", "anime"))
        assertEquals(setOf("男声", "角色"), s.load()["fresh"]?.tags)
    }

    @Test fun clearingAllDataRemovesTheEntry() {
        val (s, _) = store()
        s.setTags("r", listOf("男声"))
        s.setTags("r", emptyList())
        assertNull(s.load()["r"])
    }

    @Test fun removeDropsOnlyThatRole() {
        val (s, _) = store()
        s.markUsed("a", 1L)
        s.markUsed("b", 2L)
        s.remove("a")
        assertEquals(setOf("b"), s.load().keys)
    }

    @Test fun decodeIgnoresNonStringTagsAndInvalidTimestamps() {
        val json = """{"version":1,"roles":{"x":{"tags":["male",3,null,"女"],"lastUsedAtMs":-9},"":{"tags":["male"]}}}"""
        val out = RoleMetaStore.decode(json)
        assertEquals(setOf("x"), out.keys)
        assertEquals(RoleMeta(setOf(RoleTags.MALE, RoleTags.FEMALE), null), out["x"])
    }

    @Test fun encodeDecodeIsStableForUnicodeIds() {
        val map = mapOf("disk:胡桃" to RoleMeta(setOf("角色"), 5L), "plain" to RoleMeta(emptySet(), 9L))
        assertEquals(map, RoleMetaStore.decode(RoleMetaStore.encode(map)))
    }
}
