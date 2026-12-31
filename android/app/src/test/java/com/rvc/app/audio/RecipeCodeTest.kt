/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.EchidnaRack
import com.rvc.app.rack.AirTouch
import com.rvc.app.rack.PostRack
import com.rvc.app.rack.PostRackUnfit
import com.rvc.app.rack.RackPreset
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.Random
import java.util.zip.CRC32
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-219 / W1：配方码的互通向量、边界、随机往返，和各种抄错、改过、藏东西的都不认。 */
class RecipeCodeTest {
    private val plain = EchidnaRack.Params()
    private fun rack(preset: RackPreset, air: AirTouch? = null) = PostRack.of(preset.on(plain).let { air?.on(it) ?: it })
    private fun recipe(rack: PostRack = PostRack.BYPASS) = Recipe(12, 55, 50, 33, 40, 50, rack)

    private fun good(code: String): Recipe = (RecipeCode.read(code) as? RecipeCode.Read.Good)?.recipe ?: throw AssertionError("不认：$code ${RecipeCode.read(code)}")
    private fun bad(why: RecipeCode.Bad, code: String) = assertEquals(code, RecipeCode.Read.No(why), RecipeCode.read(code))

    /** 不照自己的写法，照规格另写一遍封口，拿来造各种不该认的。 */
    private fun seal(body: ByteArray): String {
        val crc = CRC32().apply { update("WV1.".toByteArray()); update(body) }.value.toInt()
        val all = ByteBuffer.allocate(body.size + 4).order(ByteOrder.LITTLE_ENDIAN).put(body).putInt(crc).array()
        return "WV1." + Base64.getUrlEncoder().withoutPadding().encodeToString(all)
    }

    private fun open(code: String): ByteArray = Base64.getUrlDecoder().decode(code.removePrefix("WV1.")).let { it.copyOf(it.size - 4) }
    private fun tampered(code: String, at: Int, value: Int) = seal(open(code).also { it[at] = value.toByte() })

    // ---- 三条互通向量 ----

    private val girl = "WV1.AAxVADIhKFABAgIJ0N4A"
    private val low = "WV1.AP3n_wAyZAABAABZpAGP"
    private val own = "WV1.AQw3ADIhKDIB_wACAHgAAFoAkAHxWgDoAwBaALgLCloAQB8PUAAAAAAAAAAAAAAAABEwDzw"

    @Test fun theThreeSharedVectorsReadAndWriteBack() {
        val eq = listOf(120 to 0, 400 to -15, 1_000 to 0, 3_000 to 10, 8_000 to 15).mapIndexed { i, (hz, gain) -> PostRack.EqBand(hz, gain, if (i == 4) 80 else 90) }
        val expected = mapOf(
            girl to Recipe(12, 85, 50, 33, 40, 80, rack(RackPreset.NEAR, AirTouch.SOFT)),
            low to Recipe(-3, -25, 0, 50, 100, 0, PostRack.BYPASS),
            own to Recipe(12, 55, 50, 33, 40, 50, PostRack(eq = eq)),
        )
        for ((code, recipe) in expected) {
            assertEquals(recipe, good(code))
            assertEquals(code, RecipeCode.write(recipe))
        }
        assertEquals(listOf(24, 24, 75), expected.keys.map { it.length })
        assertEquals("照规格另算的封口也一样", expected.keys.toList(), expected.keys.map { seal(open(it)) })
        assertEquals("前后的空白不算", good(girl), good(" \t$girl\r\n"))
    }

    /** 第 1 版字典里每个编号各是哪些数。调预设时这条会红：旧的数要留给已经分享出去的配方。 */
    @Test fun theFirstDictionaryIsFrozen() {
        // 高通；五段 Hz/增益/Q；去齿音 Hz/门限/最多；压缩 门限/比例/启动/恢复/补偿；混响。单位同 PostRack。
        val racks = listOf(
            "0;120/0/90,400/-25/90,1000/0/90,3000/15/90,8000/25/90;6500/-56/20;-44/18/5/100/10;0",
            "80;165/-5/85,320/-17/100,1150/5/90,3300/12/90,9200/16/80;7200/-62/12;-46/20/7/110/12;2",
            "65;140/18/100,300/-16/110,900/-4/95,2600/14/100,7200/6/85;5800/-54/10;-42/23/12/145/14;0",
            "100;170/-12/85,420/-20/100,1200/6/95,3000/22/100,6000/10/95;6300/-58/12;-40/26/4/85/15;0",
            "95;170/-7/90,350/-16/110,1050/3/100,2750/15/95,7800/10/90;6000/-60/14;-48/28/3/130/20;0",
            "70;145/3/85,360/-12/100,1200/0/90,3100/10/95,9800/16/85;7400/-54/10;-36/16/18/190/6;12",
        )
        for ((i, expected) in racks.withIndex()) {
            val code = tampered(tampered(low, 9, i + 1), 10, 0)
            assertEquals(expected, line(good(code).rack))
            for ((k, top) in listOf("9000/80;-56/12", "10000/70;-62/16", "12000/60;-66/20").withIndex()) {
                val worn = good(tampered(code, 10, k + 1)).rack
                val plainRack = good(code).rack
                assertEquals("空气感不碰前四段", plainRack.eq!!.take(4), worn.eq!!.take(4))
                assertEquals(plainRack.copy(eq = null, soften = null), worn.copy(eq = null, soften = null))
                assertEquals(top, "${worn.eq!![4].hz}/${worn.eq!![4].q};${worn.soften!!.at}/${worn.soften!!.most}")
                assertEquals("${RackPreset.entries[i]} 第 ${k + 1} 档提多少", AIR_GAINS[i][k], worn.eq!![4].gain)
            }
        }
        assertEquals(PostRack.BYPASS, good(low).rack)
    }

    private fun line(r: PostRack) = listOf(
        "${r.highpass}", r.eq!!.joinToString(",") { "${it.hz}/${it.gain}/${it.q}" }, r.soften!!.let { "${it.hz}/${it.at}/${it.most}" },
        r.squeeze!!.let { "${it.at}/${it.ratio}/${it.attack}/${it.release}/${it.lift}" }, "${r.room}",
    ).joinToString(";")

    // ---- 边界和随机往返 ----

    @Test fun theEdgesFitAndOneStepPastDoesNot() {
        val lowest = Recipe(-24, -200, 0, 0, 0, 0, PostRack.BYPASS)
        val highest = Recipe(24, 200, 100, 50, 100, 100, rack(RackPreset.HALL, AirTouch.OPEN))
        for (edge in listOf(lowest, highest)) assertEquals(edge, good(RecipeCode.write(edge)))
        val past = listOf(
            lowest.copy(pitch = -25), highest.copy(pitch = 25), lowest.copy(formant = -201), highest.copy(formant = 201), highest.copy(index = 101),
            highest.copy(protect = 51), highest.copy(rms = 101), highest.copy(vitality = 101), lowest.copy(index = -1),
        )
        for (one in past) {
            assertThrows(IllegalArgumentException::class.java) { RecipeCode.write(one) }
            // 自己封好口，校验对得上，也一样不认。
            val body = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN).put(0).put(one.pitch.toByte()).putShort(one.formant.toShort())
                .put(one.index.toByte()).put(one.protect.toByte()).put(one.rms.toByte()).put(one.vitality.toByte()).put(1).put(0).put(0)
            bad(RecipeCode.Bad.UNSAFE, seal(body.array()))
        }
    }

    @Test fun tenThousandRandomRecipesComeBackTheSame() {
        val r = Random(219)
        fun IntRange.any() = first + r.nextInt(last - first + 1)
        fun bands(): List<PostRack.EqBand> {
            while (true) {
                val made = PostRack.EQ_HZ.map { PostRack.EqBand(it.any(), PostRack.GAIN.any(), PostRack.Q.any()) }
                if (PostRack(eq = made).fits()) return made
            }
        }
        var short = 0
        repeat(10_000) {
            val post = if (r.nextInt(3) == 0) rack(RackPreset.entries[r.nextInt(6)], AirTouch.entries.getOrNull(r.nextInt(4))) else PostRack(
                if (r.nextBoolean()) PostRack.HIGHPASS.any() else 0,
                if (r.nextBoolean()) bands() else null,
                if (r.nextBoolean()) PostRack.Soften(PostRack.SOFTEN_HZ.any(), PostRack.SOFTEN_AT.any(), PostRack.SOFTEN_MOST.any()) else null,
                if (r.nextBoolean()) PostRack.Squeeze(
                    PostRack.SQUEEZE_AT.any(), PostRack.SQUEEZE_RATIO.any(), PostRack.SQUEEZE_ATTACK.any(), PostRack.SQUEEZE_RELEASE.any(), PostRack.SQUEEZE_LIFT.any(),
                ) else null,
                (0..PostRack.ROOM_MOST).any(),
            )
            val recipe = Recipe((-24..24).any(), (-200..200).any(), (0..100).any(), (0..50).any(), (0..100).any(), (0..100).any(), post)
            val code = RecipeCode.write(recipe)
            assertEquals(recipe, good(code))
            assertTrue(code, code.length == 24 || code.length == 75)
            if (code.length == 24) short++
            // 装到机架上、再写一遍，还是同一串。
            val worn = Tuning(recipe.pitch, recipe.index / 100f, recipe.protect / 100f, recipe.rms / 100f, recipe.formant / 100f, post.on(plain), vitality = recipe.vitality)
            assertEquals(code, RecipeCode.write(Recipe.of(worn, worn.formant)))
        }
        assertTrue("出厂的都走短的：$short", short > 3_000)
    }

    // ---- 不认的 ----

    @Test fun anySingleWrongCharacterIsCaught() {
        val alphabet = ('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('-', '_', '=', '+', '/', '.', ' ', '中')
        for (code in listOf(girl, low, own)) for (i in code.indices) for (c in alphabet) {
            if (c == code[i]) continue
            val typo = code.substring(0, i) + c + code.substring(i + 1)
            assertTrue("第 $i 个字错成 $c 也认了：$typo", RecipeCode.read(typo) is RecipeCode.Read.No)
        }
    }

    @Test fun missingExtraAndForeignTextSaysWhy() {
        bad(RecipeCode.Bad.EMPTY, "")
        bad(RecipeCode.Bad.EMPTY, " \n ")
        bad(RecipeCode.Bad.OTHER, "https://example.com/$girl")
        bad(RecipeCode.Bad.OTHER, girl.lowercase())
        bad(RecipeCode.Bad.OTHER, girl.padEnd(RecipeCode.MOST_CHARS + 1))
        bad(RecipeCode.Bad.NEWER, "WV2." + girl.drop(4))
        for (broken in listOf(girl.dropLast(1), girl + "A", "$girl$girl", "$girl=", girl.take(12) + "\n" + girl.drop(12), "WV1.", own.dropLast(3))) {
            bad(RecipeCode.Bad.BROKEN, broken)
        }
        assertEquals("说法都不重样", RecipeCode.Bad.entries.size, RecipeCode.Bad.entries.map { it.say }.toSet().size)
    }

    /** 校验算对了也没用：以后的版本、对不上的编号、关着的项里藏的数，一个都不收。 */
    @Test fun aCorrectChecksumDoesNotMakeItSafe() {
        bad(RecipeCode.Bad.NEWER, tampered(girl, 0, 2))
        bad(RecipeCode.Bad.NEWER, tampered(girl, 8, 2))
        bad(RecipeCode.Bad.UNSAFE, tampered(girl, 9, 7))
        bad(RecipeCode.Bad.UNSAFE, tampered(girl, 10, 4))
        bad(RecipeCode.Bad.UNSAFE, tampered(low, 10, 1))
        bad(RecipeCode.Bad.UNSAFE, tampered(girl, 9, 255))
        bad(RecipeCode.Bad.UNSAFE, tampered(girl, 0, 1))
        bad(RecipeCode.Bad.UNSAFE, tampered(own, 0, 0))
        bad(RecipeCode.Bad.UNSAFE, tampered(own, 9, 1))
        bad(RecipeCode.Bad.UNSAFE, tampered(own, 10, 1))
        // 高三位、没开的高通、没开的去齿音和压缩、没开的混响。
        for ((at, value) in listOf(11 to 0x22, 12 to 80, 38 to 1, 41 to 1, 42 to -40, 47 to 1, 48 to 5)) bad(RecipeCode.Bad.UNSAFE, tampered(own, at, value))
        // 开了却写 0；增益越界；两段挤在一起；频率出了自己那一段。
        for ((at, value) in listOf(11 to 0x03, 15 to 61, 15 to -61, 13 to 10)) bad(RecipeCode.Bad.UNSAFE, tampered(own, at, value))
        val crowded = PostRack(eq = listOf(200, 210, 1_000, 3_000, 8_000).map { PostRack.EqBand(it, 0, 90) })
        assertThrows(IllegalArgumentException::class.java) { RecipeCode.write(recipe(crowded)) }
        // 出厂的那几套不许写成长的，同一套只有一种写法。
        val long = open(own)
        ByteBuffer.wrap(long).order(ByteOrder.LITTLE_ENDIAN).apply { for (i in 11 until long.size) put(i, 0) }
        bad(RecipeCode.Bad.UNSAFE, seal(long))
        // 最后一个字里多出来的两位。
        val last = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        bad(RecipeCode.Bad.UNSAFE, own.dropLast(1) + last[last.indexOf(own.last()) + 1])
    }

    // ---- 从现在这一套写出来 ----

    @Test fun whatIsWrittenIsWhatIsHeard() {
        val mic = plain.copy(gateOn = true, gateThresholdDb = -41f, captureHighpassHz = 70f, highpassOn = false)
        val now = Tuning(12, 0.285f, 0.33f, 0.4f, 0.553f, mic, vitality = null)
        val made = Recipe.of(now, 0.55f)
        assertEquals("半格往远离 0 的那头走，麦克风那一头不写", Recipe(12, 55, 29, 33, 40, 0, PostRack.BYPASS), made)
        assertEquals(-29, Recipe.of(now, -0.285f).formant)
        assertEquals(0, Recipe.of(now, -0f).formant)
        assertThrows(PostRackUnfit::class.java) { Recipe.of(now, 2.4f) }
        assertThrows(PostRackUnfit::class.java) { Recipe.of(now, Float.NaN) }
        assertThrows(PostRackUnfit::class.java) { Recipe.of(now.copy(protect = 0.7f), 0f) }
    }

    private companion object {
        /** 六套预设各配三档空气感，第五段提多少（一格 0.1 dB）。 */
        val AIR_GAINS = listOf(listOf(-20, 21, 35), listOf(-20, 19, 31), listOf(-20, 8, 14), listOf(-20, 10, 17), listOf(-20, 13, 22), listOf(-20, 25, 40))
    }
}
