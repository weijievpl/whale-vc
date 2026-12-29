/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** VoiceModels 的网页里写着哪几段样音：只认标准写法和那一个地方的地址，别的宁可说没有。 */
class VoiceSamplesTest {
    private val home = "https://s3.us-west-000.backblazeb2.com/bbvoe3"

    private fun row(base: String = "female", kind: String = "speaking", pitch: Any = 0, url: String = "$home/$kind-$base/x.p$pitch.mp3", id: String = "\"$kind-$base-$pitch\"") =
        """{"sample_id":$id,"pitch":$pitch,"base":"$base","kind":"$kind","audio_url":"${url.replace("/", "\\/")}","mos":null,"audible_gender":"unknown","is_plain_sample":false,"accord_groups":[]}"""

    private fun page(vararg rows: String) = "<html><p>const cast</p><script>\n(() => {\n    const samples = [${rows.joinToString(",")}];\n    const samplesById = new Map(samples.map((s) => [s.sample_id, s]));\n})();</script></html>"

    private fun cell(voice: SampleVoice, pitch: SamplePitch = SamplePitch.SAME) = SampleCell(voice, pitch)

    @Test fun thePageSaysWhichSamplesThereAre() {
        val said = checkNotNull(VoiceSamples.read(page(*listOf("male", "female").flatMap { base -> listOf(-16, -12, -8, -4, 0, 4, 8, 12, 16).map { row(base, "singing", it) } }.toTypedArray())))
        assertEquals("女声排在男声前面，先放原调", cell(SampleVoice.FEMALE_SINGING), said.first)
        assertEquals("$home/singing-male/x.p-12.mp3", said.url(cell(SampleVoice.MALE_SINGING, SamplePitch.DOWN)))
        assertTrue(cell(SampleVoice.FEMALE_SINGING, SamplePitch.UP) in said)
        assertFalse("这一页没有说话的，就是没有", SampleVoice.FEMALE_SPEAKING in said)
        assertNull(said.url(cell(SampleVoice.FEMALE_SPEAKING)))
        assertNull(said.nearest(SampleVoice.MALE_SPEAKING, SamplePitch.SAME))
    }

    @Test fun theDefaultFollowsAFixedOrder() {
        fun first(vararg rows: String) = VoiceSamples.read(page(*rows))?.first
        assertEquals(cell(SampleVoice.FEMALE_SPEAKING), first(row("male", "singing"), row("female", "singing"), row("male"), row()))
        assertEquals("先看原调，再看谁", cell(SampleVoice.MALE_SINGING), first(row(pitch = 12), row("male", "singing")))
        assertEquals("都没有原调，先高后低", cell(SampleVoice.MALE_SPEAKING, SamplePitch.UP), first(row(pitch = -12), row("male", pitch = 12)))
        val said = checkNotNull(VoiceSamples.read(page(row(), row(pitch = 12), row("male", pitch = 12), row("male", pitch = -12))))
        assertEquals("换个人，调能不动就不动", cell(SampleVoice.MALE_SPEAKING, SamplePitch.DOWN), said.nearest(SampleVoice.MALE_SPEAKING, SamplePitch.DOWN))
        assertEquals("没有原调就挪到最近能听的", cell(SampleVoice.MALE_SPEAKING, SamplePitch.UP), said.nearest(SampleVoice.MALE_SPEAKING, SamplePitch.SAME))
    }

    @Test fun badRowsAreSkippedAndTheFirstGoodOneCounts() {
        val good = row(url = "$home/a/good.mp3")
        val said = VoiceSamples.read(
            page(
                "null", "7", "\"x\"", "[]", row(id = "null", url = "$home/a/1.mp3"), row(id = "\" \"", url = "$home/a/2.mp3"), row(base = "Female", url = "$home/a/3.mp3"),
                row(kind = "whisper", url = "$home/a/4.mp3"), row(pitch = "\"0\"", url = "$home/a/5.mp3", id = "\"5\""), row(pitch = "0.0", url = "$home/a/6.mp3"), row(pitch = 16, url = "$home/a/7.mp3"),
                row(url = "https://evil.example/bbvoe3/8.mp3"), good, row(url = "$home/a/later.mp3"),
            ),
        )
        assertEquals("$home/a/good.mp3", said?.url(cell(SampleVoice.FEMALE_SPEAKING)))
        assertNull("只剩 ±16 的，等于没有", VoiceSamples.read(page(row(pitch = 16), row(pitch = -16))))
    }

    @Test fun aPageThatLooksDifferentIsNotGuessedAt() {
        assertNotNull(VoiceSamples.read(page(row())))
        for ((why, html) in mapOf(
            "两种空页" to page(), "没有这一行" to "<html></html>", "什么都没有" to "",
            "写了两遍" to page(row()) + page(row()),
            "没写完" to page(row()).substringBefore("];"),
            "多一个逗号" to page(row(), ""), "单引号" to page(row().replace('"', '\'')), "带注释" to page(row() + "/* */"),
            "太多" to page(*Array(VoiceSamples.MOST + 1) { row() }),
            "换了名字" to page(row()).replace("const samples =", "const samplesList ="), "不是一串" to page(row()).replace("[{", "{").replace("}]", "}"),
        )) assertNull(why, VoiceSamples.read(html))
        assertNotNull("刚好到顶", VoiceSamples.read(page(*Array(VoiceSamples.MOST) { row() })))
        assertNotNull("字里有括号、有引号，不会读岔", VoiceSamples.read(page(row(id = "\"a];const samples\\\" [\""), row())))
    }

    @Test fun onlyTheSampleShelfIsTrusted() {
        for (yes in listOf("$home/speaking-female/a_B-1.p12.mp3", "$home/a%20b.mp3", "https://s3.us-west-000.backblazeb2.com:443/bbvoe3/x.mp3")) assertEquals(yes, VoiceSamples.address(yes))
        for (no in listOf(
            "http://s3.us-west-000.backblazeb2.com/bbvoe3/x.mp3", "https://s3.us-west-000.backblazeb2.com:8443/bbvoe3/x.mp3", "https://s3.us-west-000.backblazeb2.com.evil.example/bbvoe3/x.mp3",
            "https://evil.example/bbvoe3/x.mp3", "https://me@s3.us-west-000.backblazeb2.com/bbvoe3/x.mp3", "https://S3.us-west-001.backblazeb2.com/bbvoe3/x.mp3",
            "https://s3.us-west-000.backblazeb2.com/other/x.mp3", "$home/../other/x.mp3", "$home/%2e%2e/other/x.mp3", "$home/a%2Fb.mp3", "$home/a%5Cb.mp3", "$home/a%252fb.mp3", "$home//x.mp3", "$home/./x.mp3",
            "$home/x.mp3?to=evil", "$home/x.mp3#y", "$home/x.wav", "$home/x.mp3/", "$home/a b.mp3", "$home/a\\b.mp3", "$home/声音.mp3", "$home/a\nb.mp3", "", "x.mp3", "$home/" + "x".repeat(2_100) + ".mp3",
        )) assertNull(no.take(80), VoiceSamples.address(no))
    }

    @Test fun onlyTheirOwnCardsHaveSamples() {
        fun card(source: CommunitySource, repo: String, url: String) =
            ModelScopeCatalog.ModelCard(repo, "x", "voice-models", null, null, null, null, emptyList(), null, modelUrl = url, source = source)
        assertEquals("amS", VoiceSamples.idOf(card(CommunitySource.VOICE_MODELS, "voice-models/amS", "https://voice-models.com/model/amS")))
        assertNull("网页对不上", VoiceSamples.idOf(card(CommunitySource.VOICE_MODELS, "voice-models/amS", "https://voice-models.com/model/amR")))
        assertNull(VoiceSamples.idOf(card(CommunitySource.VOICE_MODELS, "voice-models/a.b", "https://voice-models.com/model/a.b")))
        assertNull(VoiceSamples.idOf(card(CommunitySource.HUGGINGFACE, "voice-models/amS", "https://voice-models.com/model/amS")))
    }

    // ---- 读 JSON ----

    @Test fun strictReadingKnowsWhereItEnded() {
        val text = """x [1, -2.5, 3e2, "a\u4e2d\n\/", {"k": [true, false, null]}, {}, []] ; tail"""
        val json = StrictJson(text, 1)
        assertEquals(listOf(1L, -2.5, 300.0, "a中\n/", mapOf("k" to listOf(true, false, null)), emptyMap<String, Any?>(), emptyList<Any?>()), json.read())
        assertEquals(" ; tail", text.substring(json.end))
    }

    @Test fun strictReadingRefusesEverythingElse() {
        for (bad in listOf(
            "", " ", "[", "[1", "[1,", "[1,]", "[,1]", "[1 2]", "{", "{\"a\"}", "{\"a\":}", "{\"a\":1,}", "{a:1}", "{'a':1}", "'a'", "\"a", "\"\\x\"", "\"\\u12g4\"", "\"\\u12", "\"a\nb\"",
            "01x".drop(2), "-", "1.", ".5", "+1", "[01]", "1e", "tru", "[nul]", "undefined", "[1/**/]", "[".repeat(50) + "]".repeat(50),
        )) assertTrue(bad.take(20), runCatching { StrictJson(bad).read() }.exceptionOrNull() is StrictJson.Broken)
    }
}
