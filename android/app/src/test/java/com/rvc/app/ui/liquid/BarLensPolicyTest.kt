/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.liquid

import com.rvc.app.FloatingBarGeometry
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 着色器里的弯折算法照抄一份：离边缘 [depth] dp 处有多「边」。改了着色器，这里要一起改。 */
internal fun LensCut.edgeAt(depth: Float): Float = (1f - depth / band).coerceIn(0f, 1f)

/** 离边缘 [depth] 处看到的，是离边缘多远的东西。 */
internal fun LensCut.seenAt(depth: Float): Float = edgeAt(depth).let { depth + it * it * it * bend }

/** 离边缘 [depth] 处铺的底色有多厚。 */
internal fun LensCut.veilAt(depth: Float, center: Float, rim: Float): Float = edgeAt(depth).let { center + (rim - center) * it * it }

class BarLensPolicyTest {
    @Test fun allFourConditionsAreNeeded() {
        assertTrue(BarLensPolicy.enabled(33, layeredGlass = true, reduceMotion = false) { true })
        assertTrue(BarLensPolicy.enabled(37, layeredGlass = true, reduceMotion = false) { true })
        assertFalse("Android 12 没有着色器折射", BarLensPolicy.enabled(32, layeredGlass = true, reduceMotion = false) { true })
        assertFalse("哑光、工程、纯平档", BarLensPolicy.enabled(37, layeredGlass = false, reduceMotion = false) { true })
        assertFalse("减弱动效", BarLensPolicy.enabled(37, layeredGlass = true, reduceMotion = true) { true })
        assertFalse("这台手机不认着色器", BarLensPolicy.enabled(37, layeredGlass = true, reduceMotion = false) { false })
    }

    @Test fun theShaderIsNotEvenCompiledWhereItIsNotWanted() {
        var asked = 0
        val probe = { asked++; true }
        BarLensPolicy.enabled(29, layeredGlass = true, reduceMotion = false, works = probe)
        BarLensPolicy.enabled(37, layeredGlass = false, reduceMotion = false, works = probe)
        BarLensPolicy.enabled(37, layeredGlass = true, reduceMotion = true, works = probe)
        assertEquals(0, asked)
        BarLensPolicy.enabled(37, layeredGlass = true, reduceMotion = false, works = probe)
        assertEquals(1, asked)
    }

    /** 只采样了胶囊自己那一块，看到外面去就是透明的洞。 */
    @Test fun theLensNeverLooksOutsideItsOwnPill() {
        for ((cut, height) in listOf(BarLensPolicy.BAR to FloatingBarGeometry.BAR_HEIGHT_DP, BarLensPolicy.DROPLET to DROPLET_HEIGHT)) {
            for (step in 0..(height * 5).toInt()) {
                val depth = step / 10f
                val seen = cut.seenAt(depth)
                // 红蓝两色各往两边再错开一点。
                val fringe = (seen - depth) * cut.split
                assertTrue("$depth 处看到 $seen", seen - fringe >= 0f && seen + fringe <= height)
            }
        }
    }

    /** 水滴停住时，图标（14–36dp）和字（39–54dp）几乎不弯：差不到三分之一 dp，看不出来。 */
    @Test fun iconAndLabelStayStraightInsideTheRestingDroplet() {
        for (y in (14..36) + (39..54)) {
            val fromTop = y - DROPLET_INSET
            val depth = minOf(fromTop, DROPLET_HEIGHT - fromTop)
            assertTrue("$y 处弯了", BarLensPolicy.DROPLET.seenAt(depth) - depth < .33f)
        }
        assertTrue("边上要真的弯", BarLensPolicy.DROPLET.seenAt(0f) >= 6f && BarLensPolicy.BAR.seenAt(0f) >= 12f)
    }

    @Test fun theDropletStretchesWhileItMovesAndSettlesRound() {
        val tail = DropletTail()
        assertEquals("刚出现时是圆的", 0f, tail.follow(120f, SLOT, FRAME), 0f)
        val moved = tail.follow(240f, SLOT, FRAME)
        assertTrue("一动就拉长：$moved", moved > .5f)
        var last = moved
        var frames = 0
        while (last > 0f) {
            val next = tail.follow(240f, SLOT, FRAME)
            assertTrue("只会往回缩", next < last)
            last = next
            assertTrue("半秒内停下来", ++frames < 60)
        }
        assertEquals(0f, tail.follow(240f, SLOT, FRAME), 0f)
    }

    @Test fun stretchIsTheSameBothWaysAndNeverRunsAway() {
        val right = DropletTail().apply { follow(0f, SLOT, FRAME) }.follow(60f, SLOT, FRAME)
        val left = DropletTail().apply { follow(60f, SLOT, FRAME) }.follow(0f, SLOT, FRAME)
        assertEquals(right, left, 1e-5f)
        assertEquals("再快也只拉到头", 1f, DropletTail().apply { follow(0f, SLOT, FRAME) }.follow(1e6f, SLOT, FRAME), 0f)
    }

    /** 同样过 1/60 秒，走一步和走两步停在同一处：60 帧和 120 帧的手机看起来一样。 */
    @Test fun stretchDoesNotDependOnTheFrameRate() {
        val slow = DropletTail().apply { follow(0f, SLOT, 1f / 60) }
        val fast = DropletTail().apply { follow(0f, SLOT, 1f / 120) }
        repeat(6) {
            val once = slow.follow(90f, SLOT, 1f / 60)
            fast.follow(90f, SLOT, 1f / 120)
            assertEquals(once, fast.follow(90f, SLOT, 1f / 120), 1e-4f)
        }
    }

    @Test fun aLongPauseOrAMissingSizeDoesNotThrowTheDropletOff() {
        val tail = DropletTail().apply { follow(0f, SLOT, FRAME) }
        val held = tail.follow(100f, SLOT, 10f)
        assertTrue("卡了十秒也只当过了一小会儿", held > 0f)
        assertEquals(0f, tail.follow(100f, 0f, FRAME), 0f)
        assertEquals(0f, tail.follow(Float.NaN, SLOT, FRAME), 0f)
        assertEquals("时间没走，尾巴也不动", held, tail.follow(100f, SLOT, 0f), 0f)
    }

    @Test fun stretchingKeepsTheSameAmountOfWater() {
        for (step in 0..10) {
            val stretch = step / 10f
            assertTrue(abs(DropletTail.wide(stretch) * DropletTail.thin(stretch) - 1f) < 1e-5f)
        }
        assertEquals(1f, DropletTail.wide(0f), 0f)
    }

    private companion object {
        const val FRAME = 1f / 120
        const val SLOT = 330f
        const val DROPLET_INSET = 5f
        val DROPLET_HEIGHT = FloatingBarGeometry.BAR_HEIGHT_DP - 2 * DROPLET_INSET
    }
}
