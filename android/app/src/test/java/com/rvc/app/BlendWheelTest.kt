/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.BlendWheel.Spot
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-239：轮盘上一个点换算成各占多少，和反过来。 */
class BlendWheelTest {
    private val counts = 2..6
    private fun spots() = (0..23).flatMap { a -> listOf(0f, .2f, .5f, .8f, 1f).map { r -> Spot(r * cos(a * .2618f), r * sin(a * .2618f)) } }
    private fun List<Double>.near(other: List<Double>, by: Double) = size == other.size && zip(other).all { (a, b) -> abs(a - b) <= by }

    @Test fun theRimStartsAtTheTopAndRunsClockwise() {
        val four = BlendWheel.rim(4)
        listOf(0f to -1f, 1f to 0f, 0f to 1f, -1f to 0f).forEachIndexed { i, (x, y) ->
            assertEquals(x, four[i].x, 1e-6f)
            assertEquals(y, four[i].y, 1e-6f)
        }
        for (n in counts) assertTrue(BlendWheel.rim(n).all { abs(hypot(it.x, it.y) - 1f) < 1e-6f })
    }

    @Test fun sharesAlwaysAddUpAndNobodyDisappears() {
        for (n in counts) for (at in spots()) {
            val shares = BlendWheel.shares(at, n)
            assertEquals("$n $at", 1.0, shares.sum(), 1e-9)
            assertTrue("$n $at $shares", shares.all { it >= BlendWheel.LEAST - 1e-12 })
        }
    }

    @Test fun theCentreIsEvenAndTheRimIsNearlyOne() {
        for (n in counts) {
            assertTrue(BlendWheel.shares(BlendWheel.CENTRE, n).near(List(n) { 1.0 / n }, 1e-6))
            BlendWheel.rim(n).forEachIndexed { i, on ->
                val shares = BlendWheel.shares(on, n)
                assertEquals("贴到谁身上，别的各留 1%", 1 - BlendWheel.LEAST * (n - 1), shares[i], 1e-9)
            }
        }
    }

    @Test fun movingCloserNeverTakesAway() {
        for (n in counts) BlendWheel.rim(n).forEachIndexed { i, on ->
            val walk = (0..20).map { BlendWheel.shares(Spot(on.x * it / 20, on.y * it / 20), n)[i] }
            assertTrue("$n $i $walk", walk.zipWithNext().all { (a, b) -> b >= a - 1e-12 })
        }
    }

    @Test fun aFingerOutsideIsBroughtToTheRim() {
        assertEquals(Spot(.6f, .8f), BlendWheel.inside(3f, 4f))
        assertEquals(Spot(.3f, -.4f), BlendWheel.inside(.3f, -.4f))
        assertEquals(BlendWheel.CENTRE, BlendWheel.inside(Float.NaN, 0f))
    }

    @Test fun aSliderMovesOneAndTheRestKeepTheirProportions() {
        val after = BlendWheel.set(listOf(.5, .3, .2), 0, .25)
        assertTrue("$after", after.near(listOf(.25, .45, .30), 1e-9))
        val most = BlendWheel.set(listOf(.5, .3, .2), 1, 5.0)
        assertTrue("拉到头，别的各留 1%：$most", most.near(listOf(.01, .98, .01), 1e-9))
        val least = BlendWheel.set(listOf(.98, .01, .01), 0, 0.0)
        assertTrue("$least", least.near(listOf(.01, .495, .495), 1e-9))
        for (n in counts) for (share in listOf(-1.0, .0, .013, .4, .999, 2.0)) {
            val got = BlendWheel.set(BlendWheel.shares(Spot(.7f, .2f), n), n - 1, share)
            assertEquals(1.0, got.sum(), 1e-9)
            assertTrue("$n $share $got", got.all { it >= BlendWheel.LEAST - 1e-12 })
        }
    }

    /** 焦点跟着滑杆走：盘上有的比例找得回来，本来就对得上就一点不动。 */
    @Test fun theFocusFollowsTheSliders() {
        for (n in counts) for (at in spots()) {
            val shares = BlendWheel.shares(at, n)
            assertEquals("对得上就不动", at, BlendWheel.follow(shares, at))
            val found = BlendWheel.follow(shares, BlendWheel.CENTRE)
            assertTrue("$n $at → $found", BlendWheel.shares(found, n).near(shares, .03))
        }
        val off = listOf(.4, .1, .4, .1, .0).map { it.coerceAtLeast(.01) }
        val spot = BlendWheel.follow(off, BlendWheel.CENTRE)
        assertTrue("盘上没有的比例也给一个盘里的点", hypot(spot.x, spot.y) <= 1.0001f)
    }
}
