/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.VoiceLabel.Origin
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 音色卡上那行小标签：是什么声音、从哪来。 */
class VoiceLabelTest {
    @Test fun languageAndGenderReadAsOneWord() {
        assertEquals("中文女声 · 温柔 · 试机音色", VoiceLabel.line(listOf("角色模型", "女声", "中文", "温柔"), Origin.STARTER))
        assertEquals("先写哪个都一样", "英文男声 · 官方下载", VoiceLabel.line(listOf("英文", "male"), Origin.OFFICIAL))
        assertEquals("女声、男声 · 全音域 · 本地导入", VoiceLabel.line(setOf("男声", "全音域", "女声"), Origin.LOCAL))
    }

    @Test fun nothingIsGuessedWhenNothingIsKnown() {
        assertEquals("本地导入", VoiceLabel.line(emptySet(), Origin.LOCAL))
        assertEquals("日文 · 魔搭导入", VoiceLabel.line(setOf("日文"), Origin.COMMUNITY))
        assertEquals("女声", VoiceLabel.line(setOf("女"), null))
        assertEquals("", VoiceLabel.line(setOf("角色"), null))
    }

    @Test fun aLongTagListStaysOnOneLine() {
        assertEquals("中文女声 · 甲 · 乙 · 本地导入", VoiceLabel.line(listOf("甲", "中文", "乙", "女声", "丙", "丁"), Origin.LOCAL))
    }

    @Test fun whereAVoiceCameFrom() {
        assertEquals(Origin.STARTER, VoiceLabel.originOf("温柔女声", "yinlai_female_gentle", community = false))
        assertEquals(Origin.OFFICIAL, VoiceLabel.originOf("Rio", "rio", community = false))
        assertEquals("不认得的编号不冒充官方", Origin.SOURCE, VoiceLabel.originOf("x", "someone_else", community = false))
        assertEquals(Origin.COMMUNITY, VoiceLabel.originOf("x", null, community = true))
        assertEquals(Origin.STORAGE, VoiceLabel.originOf("disk:x", null, community = false))
        assertEquals(Origin.LOCAL, VoiceLabel.originOf("x", null, community = false))
    }

    /** 从魔搭导入的要记得住：重开应用、改标签、切换使用都不丢；删掉再从手机导入同名的，就是本地导入。 */
    @Test fun communityVoicesAreRemembered() {
        val dir = Files.createTempDirectory("community").toFile()
        try {
            val store = RoleMetaStore.forFilesDir(dir)
            store.markCommunity(listOf("a", "b"))
            store.setTags("a", setOf("女声"))
            store.markUsed("a", 1_700_000_000_000L)
            val file = java.io.File(java.io.File(dir, "model_library"), RoleMetaStore.FILE_NAME)
            val reopened = RoleMetaStore(file).load()
            assertTrue(reopened.getValue("a").community && reopened.getValue("b").community)
            assertEquals(setOf("女声"), reopened.getValue("a").tags)
            store.remove("a")
            store.setTags("a", setOf("男声"))
            assertFalse(RoleMetaStore(file).load().getValue("a").community)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun olderFilesWithoutTheMarkMeanLocal() {
        val old = RoleMetaStore.decode("""{"version":1,"roles":{"a":{"tags":["女声"]}}}""")
        assertTrue(old.values.none { it.community })
        val both = mapOf("a" to RoleMeta(setOf("女声"), 1_700_000_000_000L, community = true), "b" to RoleMeta(setOf("男声"), null))
        assertEquals(both, RoleMetaStore.decode(RoleMetaStore.encode(both)))
    }
}
