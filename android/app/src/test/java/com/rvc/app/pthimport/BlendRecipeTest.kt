/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-239：调色的配方——归一、挡住不像话的、存得下读得回。 */
class BlendRecipeTest {
    private fun parts(vararg weights: Double) = weights.mapIndexed { i, w -> BlendPart("id$i", "音色$i", w) }

    @Test fun weightsOfAnySizeBecomeSharesThatAddUpToOne() {
        assertEquals(listOf(0.75, 0.25), BlendRecipe.of(parts(3.0, 1.0)).parts.map { it.share })
        for (weights in listOf(doubleArrayOf(0.1, 0.2, 0.3), doubleArrayOf(1e308, 1e308, 1e308), doubleArrayOf(1e-300, 2e-300), DoubleArray(6) { it + 1.0 })) {
            val shares = BlendRecipe.of(parts(*weights)).parts.map { it.share }
            assertEquals(1.0, shares.sum(), 1e-12)
            assertEquals("次序和大小关系不变", weights.map { it / weights[0] }.map { "%.6f".format(it) }, shares.map { "%.6f".format(it / shares[0]) })
        }
    }

    @Test fun recipesThatMakeNoSenseAreRefused() {
        for (bad in listOf(
            parts(1.0), parts(*DoubleArray(7) { 1.0 }), parts(1.0, 0.0), parts(1.0, -0.5), parts(1.0, Double.NaN), parts(1.0, Double.POSITIVE_INFINITY),
            parts(1e308, 1e-308), parts(1.0, 1.0).map { it.copy(roleId = "same") },
        )) assertThrows(BlendRefused::class.java) { BlendRecipe.of(bad) }
    }

    @Test fun percentsAlwaysAddUpToAHundred() {
        assertEquals(listOf(34, 33, 33), BlendRecipe.percents(listOf(1.0, 1.0, 1.0)))
        assertEquals(listOf(60, 40), BlendRecipe.percents(listOf(0.6, 0.4)))
        val random = java.util.Random(239)
        repeat(300) {
            val shares = List(2 + random.nextInt(5)) { random.nextDouble() + 1e-6 }
            val percents = BlendRecipe.percents(shares)
            assertEquals(100, percents.sum())
            shares.zip(percents) { share, percent -> assertEquals(share / shares.sum() * 100, percent.toDouble(), 1.0) }
        }
        assertEquals(listOf(0, 0), BlendRecipe.percents(listOf(0.0, 0.0)))
        assertEquals("音色0 75% · 音色1 25%", BlendRecipe.of(parts(3.0, 1.0)).brief())
    }

    @Test fun theRecipeIsReadBackFromTheManifest() {
        val recipe = BlendRecipe.of(parts(2.0, 5.0, 1.0))
        val back = BlendRecipe.read(JSONObject(JSONObject().put(BlendRecipe.KEY, recipe.toJson()).toString()))!!
        assertEquals(recipe.parts.map { it.roleId to it.name }, back.parts.map { it.roleId to it.name })
        recipe.parts.zip(back.parts) { a, b -> assertEquals(a.share, b.share, 1e-12) }
        assertNull("普通的音色没有配方", BlendRecipe.read(JSONObject()))
        for (broken in listOf<Any>("x", JSONArray(), JSONArray().put(JSONObject().put("roleId", "a")), JSONArray().put(1).put(2))) assertNull(BlendRecipe.read(JSONObject().put(BlendRecipe.KEY, broken)))
    }

    @Test fun onlyVoicesBuiltTheSameWayCanBeMixed() {
        val mine = ModelPassport("v2", 48_000)
        assertNull(BlendRecipe.mismatch(mine, mine.copy(speakers = 3, indexVectors = 500, embedder = "contentvec")))
        assertNull("还没选第一个", BlendRecipe.mismatch(null, mine))
        for ((other, word) in listOf(
            mine.copy(sampleRate = 40_000) to "40 kHz", mine.copy(version = "v1") to "v1", mine.copy(pitched = false) to "音高", mine.copy(vocoder = PthTraits.MRF_VOCODER) to PthTraits.MRF_VOCODER,
        )) assertTrue(BlendRecipe.mismatch(mine, other).orEmpty().contains(word))
        assertNotNull("旧格式的没有体检记录", BlendRecipe.mismatch(mine, null))
    }
}
