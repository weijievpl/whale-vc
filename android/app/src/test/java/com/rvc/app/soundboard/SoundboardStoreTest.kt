/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app.soundboard

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SoundboardStoreTest {
    private fun dir(): File = Files.createTempDirectory("soundboard-").toFile()

    @Test fun savedSlotRoundTripsBitExactAcrossInstances() {
        val d = dir()
        try {
            val pcm = FloatArray(100_003) { (it % 97) / 97f - 0.5f }
            SoundboardStore(d).save(2, "掌声", pcm, 2.08f)
            val fresh = SoundboardStore(d) // 模拟进程重启
            assertArrayEquals(pcm, fresh.load(2), 0f)
            val info = fresh.list()[2]!!
            assertEquals("掌声", info.name)
            assertEquals(pcm.size * 4L, info.bytes)
            assertEquals(2.08f, info.durationSeconds, 1e-6f)
        } finally { d.deleteRecursively() }
    }

    @Test fun emptySlotsAreNullAndNotLoadable() {
        val d = dir()
        try {
            val s = SoundboardStore(d)
            assertEquals(4, s.list().size)
            assertTrue(s.list().all { it == null })
            assertNull(s.load(0))
        } finally { d.deleteRecursively() }
    }

    @Test fun totalSizeCapCountsOtherSlotsButAllowsReplacingSameSlot() {
        val d = dir()
        try {
            val s = SoundboardStore(d)
            val big = FloatArray(5 * 1024 * 1024) // 20 MiB
            s.save(0, "a", big, 1f)
            try {
                s.save(1, "b", big, 1f)
                fail("两段 20 MiB 超过 32 MiB 上限")
            } catch (_: IllegalArgumentException) {
            }
            s.save(0, "a2", big, 1f) // 替换同一槽不重复计数
            assertEquals("a2", s.list()[0]!!.name)
            assertNull(s.list()[1])
        } finally { d.deleteRecursively() }
    }

    @Test fun truncatedPcmFileIsTreatedAsEmptySlot() {
        val d = dir()
        try {
            val s = SoundboardStore(d)
            s.save(1, "x", FloatArray(1_000) { 0.1f }, 0.02f)
            File(d, "slot_1.pcm").writeBytes(ByteArray(10))
            assertNull(s.list()[1])
            assertNull(s.load(1))
        } finally { d.deleteRecursively() }
    }

    @Test fun corruptManifestFallsBackToAllEmpty() {
        val d = dir()
        try {
            d.mkdirs(); File(d, SoundboardStore.MANIFEST).writeText("{not json")
            assertTrue(SoundboardStore(d).list().all { it == null })
        } finally { d.deleteRecursively() }
    }

    @Test fun removeDeletesFileAndManifestEntry() {
        val d = dir()
        try {
            val s = SoundboardStore(d)
            s.save(3, "y", FloatArray(10) { 1f }, 0f)
            s.remove(3)
            assertNull(s.list()[3])
            assertFalse(File(d, "slot_3.pcm").exists())
        } finally { d.deleteRecursively() }
    }

    @Test fun noTemporaryFilesAreLeftBehind() {
        val d = dir()
        try {
            SoundboardStore(d).save(0, "z", FloatArray(64) { 0.5f }, 0f)
            assertTrue(d.listFiles()!!.none { it.name.endsWith(".tmp") })
        } finally { d.deleteRecursively() }
    }

    @Test fun namesAreTrimmedBoundedAndDefaulted() {
        val d = dir()
        try {
            val s = SoundboardStore(d)
            assertEquals("音效 1", s.save(0, "   ", FloatArray(4), 0f).name)
            assertEquals(SoundboardStore.MAX_NAME_CHARS, s.save(1, "x".repeat(100), FloatArray(4), 0f).name.length)
        } finally { d.deleteRecursively() }
    }

    @Test fun invalidSlotOrEmptyClipIsRejected() {
        val d = dir()
        try {
            val s = SoundboardStore(d)
            listOf({ s.save(4, "a", FloatArray(4), 0f) }, { s.save(-1, "a", FloatArray(4), 0f) }, { s.save(0, "a", FloatArray(0), 0f) })
                .forEach { call -> try { call(); fail() } catch (_: IllegalArgumentException) {} }
        } finally { d.deleteRecursively() }
    }

    private fun main(rel: String): String = listOf(File("src/main/java"), File("app/src/main/java"), File("android/app/src/main/java"))
        .first { it.isDirectory }.resolve(rel).readText()

    @Test fun islandRendersOnlyLoadedSlotsWithoutDeadButtons() {
        val console = main("com/rvc/app/island/IslandConsole.kt")
        assertFalse("不得再渲染固定 4 个音效按钮", console.contains("repeat(4)"))
        assertTrue(console.contains("SoundboardLibrary.slots.collectAsState()"))
        assertTrue(console.contains("val loadedEffects = soundSlots.filterNotNull()"))
        assertFalse(console.contains("\"音效 \${i + 1}\""))
    }

    @Test fun libraryIsAPersistentProcessSingleton() {
        val lib = main("com/rvc/app/soundboard/SoundboardLibrary.kt")
        assertTrue(lib.contains("private constructor("))
        assertTrue(lib.contains("SoundboardStore(File(context.applicationContext.filesDir, \"soundboard\"))"))
        assertTrue(main("com/rvc/app/RvcDiagnostics.kt").contains("SoundboardLibrary.restoreInBackground(this)"))
        assertFalse(main("com/rvc/app/AudioExperiencePanel.kt").contains("SoundboardLibrary(context"))
    }
}
