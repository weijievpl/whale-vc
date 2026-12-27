/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 开箱试机音色：随安装包带的那一份真的能装、能听；退下来的九个不再摆出来，但不会丢。 */
class StarterVoicesTest {
    private val assets = File("src/main/assets")
    private val bundled = UniversalVoiceCatalog.parse(File(assets, "starter_voices.json").readText())
        .also { assertTrue("${it.issues} ${it.rejected}", it.issues.isEmpty() && it.rejected.isEmpty()) }
        .catalog!!.voices

    private fun named(id: String, name: String = id) = bundled.first().copy(id = id, name = name)

    @Test fun exactlyOneWomanAndOneManBothChineseAndFreeToUse() {
        assertEquals(StarterVoices.IDS, bundled.map { it.id })
        assertEquals(listOf("中文女声 · 温柔 · 试机音色", "中文男声 · 沉稳 · 试机音色"),
            bundled.map { VoiceLabel.line(it.tags, VoiceLabel.originOf(it.id, it.id, community = false)) })
        for (voice in bundled) {
            assertTrue(voice.id, voice.canOneTapDownload)
            assertEquals("mit", voice.license)
            assertNotNull("${voice.id} 要写明出处", voice.attribution)
            assertNotNull(SharedDownloader.validateHttpsSource("license", voice.licenseUrl!!))
        }
    }

    @Test fun bothFilesOfBothVoicesHaveASecondAddress() {
        for (voice in bundled) {
            val pth = UniversalVoiceCatalog.rankedSources(voice).map { it.url }
            val index = UniversalVoiceCatalog.rankedSources(voice.index!!).map { it.url }
            for (urls in listOf(pth, index)) {
                assertEquals("${voice.id}：国内能连的在前，断了还有一个", listOf("modelscope.cn", "github.com"), urls.map { java.net.URL(it).host })
            }
            assertTrue("模型和索引不会下串", pth.all { it.endsWith(".pth") } && index.all { it.endsWith(".index") })
        }
    }

    @Test fun theBundledVoicesCanBeInstalled() {
        val root = Files.createTempDirectory("starter").toFile()
        try {
            for (voice in bundled) {
                val plan = UniversalVoiceImportPlan.build(voice, root)
                assertEquals(voice.id, plan.roleId)
                assertEquals(voice.pth.size + voice.index!!.size, plan.totalBytes)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun thePreviewsShipInsideTheAppAndArePlayable() {
        for (voice in bundled) {
            val url = PreviewAudioPolicy.validateUrl(voice.previewAudioUrl)
            assertEquals("校验以后地址不变，才对得上安装包里的文件", voice.previewAudioUrl, url)
            val file = File(assets, StarterVoices.previewAsset(url)!!)
            assertTrue(file.length() in 10_000..PreviewAudioPolicy.MAX_BYTES)
            assertEquals("m4a", PreviewAudioPolicy.sniffFormat(file.inputStream().use { it.readNBytes(16) }))
            assertEquals(PreviewAudioPolicy.Source.CONVERSION, voice.previewSource)
        }
        assertEquals("没有多余的录音占地方", StarterVoices.IDS.size, File(assets, "starter_previews").list()!!.size)
    }

    @Test fun aNewRecordingOrAnotherVoiceIsStillDownloaded() {
        val known = bundled.first().previewAudioUrl!!
        assertNotNull(StarterVoices.previewAsset(known))
        assertNull("目录换了新录音", StarterVoices.previewAsset(known.replace("v=20261218", "v=20270101")))
        assertNull(StarterVoices.previewAsset(known.replace("yinlai_female_gentle", "rio")))
        assertNull(StarterVoices.previewAsset(null))
    }

    @Test fun offlineShowsTheBundledTwoAndOnlinePrefersTheCatalog() {
        assertEquals(bundled, StarterVoices.shown(emptyList(), bundled))
        val fresh = named("yinlai_male_deep", "目录里的新名字")
        val shown = StarterVoices.shown(listOf(fresh), bundled)
        assertEquals("目录里缺的那个用安装包里的补上，女声还在前", listOf("温柔女声", "目录里的新名字"), shown.map { it.name })
        assertTrue("安装包里的也读不到，就老实是空的", StarterVoices.shown(emptyList(), emptyList()).isEmpty())
    }

    @Test fun theEntrySaysWhichTwoUntilBothAreInstalled() {
        assertEquals("名字和真的能装的那两个一致", bundled.joinToString("、") { it.name }, StarterVoices.entryNote(emptyMap()))
        assertEquals("装了一个，另一个还等着", "温柔女声、沉稳男声", StarterVoices.entryNote(mapOf("yinlai_female_gentle" to "温柔女声")))
        assertEquals("都已装好", StarterVoices.entryNote(StarterVoices.IDS.associateWith { "本地_$it" }))
        assertEquals("以前装的别的音色不算", "温柔女声、沉稳男声", StarterVoices.entryNote(StarterVoices.RETIRED.associateWith { it }))
    }

    @Test fun theNineRetiredVoicesAreHiddenAndLaterOnesAreNot() {
        assertEquals(9, StarterVoices.RETIRED.size)
        assertTrue(StarterVoices.RETIRED.none { it in StarterVoices.IDS })
        val official = (StarterVoices.RETIRED + StarterVoices.IDS.reversed() + "added_next_year").map { named(it) }
        assertEquals(StarterVoices.IDS + "added_next_year", StarterVoices.shown(official, bundled).map { it.id })
    }

    /** 老用户装过退下来的音色：对账时照样认得，归属、标签都不丢。 */
    @Test fun aRetiredVoiceAlreadyOnThePhoneKeepsItsIdentity() {
        val view = CatalogSources.View(lastOfficial = StarterVoices.RETIRED.map { named(it, "显示名 $it") }, entries = bundled)
        val roles = listOf(
            BuiltinVoiceLink.RoleRef("猫白灵", linkedCatalogId = "maobailing", pthImported = true),
            BuiltinVoiceLink.RoleRef(BuiltinVoiceLink.legacyRoleId("显示名 rio"), linkedCatalogId = null, pthImported = true),
        )
        val matches = BuiltinVoiceLink.match(view.known.map { it.id to it.name }, roles)
        assertEquals(setOf("maobailing", "rio"), matches.keys)
        assertFalse(matches.getValue("maobailing").legacy)
        assertEquals("中文女声 · 官方下载", VoiceLabel.line(listOf("角色模型", "女声", "中文"), VoiceLabel.originOf("猫白灵", "maobailing", community = false)))
    }
}
