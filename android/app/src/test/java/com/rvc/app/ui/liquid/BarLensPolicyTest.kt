/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.liquid

import com.rvc.app.FloatingBarGeometry
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 着色器里的弯折算法照抄一份：离边缘 [depth] dp 处有多「边」。改了着色器，这里要一起改。 */
internal fun LensCut.edgeAt(depth: Float): Float = (1f - depth / band).coerceIn(0f, 1f)

/** 从边上往里走 [depth]，看到的是离这条边多远的东西。[span] 是这个方向上一共多长，[push] 是这个方向上最多弯多少。 */
internal fun LensCut.seenAt(depth: Float, span: Float, push: Float = rise): Float =
    edgeAt(depth).let { span / 2 - (span / 2 - depth) * zoom + it * it * it * push }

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
        val pieces = (0..10).map { Triple(BarLensPolicy.droplet(it / 10f), DROPLET_WIDTH, DROPLET_HEIGHT) } +
            Triple(BarLensPolicy.BAR, FloatingBarGeometry.BAR_WIDTH_DP, FloatingBarGeometry.BAR_HEIGHT_DP)
        for ((cut, width, height) in pieces) for ((span, push) in listOf(width to cut.bend, height to cut.rise)) {
            for (step in 0..(span * 5).toInt()) {
                val depth = step / 10f
                val seen = cut.seenAt(depth, span, push)
                // 红蓝两色各往两边再错开一点。
                val fringe = cut.edgeAt(depth).let { it * it * it * push } * cut.split
                assertTrue("$cut 的 $depth 处看到 $seen", seen - fringe >= 0f && seen + fringe <= span)
            }
        }
    }

    /** 水滴停住时，图标和字几乎不弯：差不到三分之一 dp，看不出来。 */
    @Test fun iconAndLabelStayStraightInsideTheRestingDroplet() {
        for (y in ICON_TOP.toInt()..LABEL_BOTTOM.toInt() + 1) {
            val fromTop = y - FloatingBarGeometry.DROPLET_INSET_DP
            val depth = minOf(fromTop, DROPLET_HEIGHT - fromTop)
            assertTrue("$y 处弯了", BarLensPolicy.DROPLET.seenAt(depth, DROPLET_HEIGHT) - depth < .33f)
        }
        assertTrue("边上要真的弯", BarLensPolicy.DROPLET.seenAt(0f, DROPLET_HEIGHT) >= 6f && BarLensPolicy.BAR.seenAt(0f, FloatingBarGeometry.BAR_HEIGHT_DP) >= 9f)
    }

    /** 按住时水滴鼓起来，里面的东西仍按原来的大小摆，所以上下边看到的得是图标和字以外的空处，不能把它们拉到边上。 */
    @Test fun swellingNeverSmearsTheIconOrTheLabelAcrossTheEdge() {
        val middle = FloatingBarGeometry.BAR_HEIGHT_DP / 2
        for (step in 0..10) {
            val swell = step / 10f
            val cut = BarLensPolicy.droplet(swell)
            val tall = BarLensPolicy.tall(swell, 0f)
            // 最边上那 1dp 里看到的，换算回胶囊里的位置。
            for (depth in listOf(0f, .5f, 1f)) {
                val reach = (DROPLET_HEIGHT / 2 - cut.seenAt(depth, DROPLET_HEIGHT)) * tall
                assertTrue("涨到 $swell 时上边看到了图标：$reach", middle - reach < ICON_TOP)
                assertTrue("涨到 $swell 时下边看到了字：$reach", middle + reach > LABEL_BOTTOM)
            }
        }
    }

    /** 停住时整个在胶囊里；按住、拖得再快，也始终鼓出胶囊的上下边。 */
    @Test fun theDropletFitsAtRestAndBulgesOutWhilePressed() {
        assertEquals(1f, BarLensPolicy.wide(0f, 0f), 0f)
        assertEquals(1f, BarLensPolicy.tall(0f, 0f), 0f)
        assertEquals("平时的磨法不变", BarLensPolicy.DROPLET, BarLensPolicy.droplet(0f))
        for (step in 0..10) {
            val stretch = step / 10f
            assertTrue("没按住时，滑过去也不出胶囊", BarLensPolicy.tall(0f, stretch) <= 1f)
            val tall = BarLensPolicy.tall(1f, stretch)
            assertTrue("涨大 $tall 倍", tall in 1.18f..1.25f)
            assertTrue("上下各鼓出来 2dp 以上", DROPLET_HEIGHT * tall >= FloatingBarGeometry.BAR_HEIGHT_DP + 4f)
            assertTrue("横着也一起涨", BarLensPolicy.wide(1f, stretch) >= 1.18f)
        }
        assertTrue("越涨越鼓", BarLensPolicy.droplet(1f).bend > BarLensPolicy.DROPLET.bend && BarLensPolicy.droplet(1f).band > BarLensPolicy.DROPLET.band)
    }

    /** 果冻回弹会冲过头：冲过头时只是大小跟着弹，磨法停在两头，不会算出反着弯的玻璃。 */
    @Test fun bouncingPastTheEndsKeepsTheGlassSane() {
        assertEquals(BarLensPolicy.droplet(0f), BarLensPolicy.droplet(-.3f))
        assertEquals(BarLensPolicy.droplet(1f), BarLensPolicy.droplet(1.3f))
        assertTrue("落过头时略小一点", BarLensPolicy.tall(-.3f, 0f) in .9f..1f)
        assertTrue(BarLensPolicy.wide(-.3f, 1f) > 0f && BarLensPolicy.tall(-.3f, 1f) > 0f)
    }

    /** 三席收窄以后，每一席还得好点；内容、水滴和左右留白都装得下。 */
    @Test fun theSmallerPillIsStillEasyToHit() {
        val g = FloatingBarGeometry
        assertTrue("一席 ${g.BAR_WIDTH_DP / 3} × ${g.BAR_HEIGHT_DP}", g.BAR_WIDTH_DP / 3 >= 48f && g.BAR_HEIGHT_DP >= 48f)
        assertTrue("最窄的手机上两边也有留白", g.BAR_WIDTH_DP <= 320f - 2 * 16f)
        assertTrue("图标和字上下都在水滴里", ICON_TOP - g.DROPLET_INSET_DP >= 6f && g.BAR_HEIGHT_DP - g.DROPLET_INSET_DP - LABEL_BOTTOM >= 6f)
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

    /** 底栏切页用的那段弹簧，[seconds] 秒时走了全程的几成。 */
    private fun slid(seconds: Float): Float {
        val pull = .76f * sqrt(520f)
        val swing = sqrt(520f * (1f - .76f * .76f))
        return 1f - exp(-pull * seconds) * (cos(swing * seconds) + pull / swing * sin(swing * seconds))
    }

    /** 切过 [slots] 席，每一帧水滴的形变。 */
    private fun wobble(slots: Int, fps: Int, jelly: DropletJelly = DropletJelly()): List<Float> =
        (0..fps * 6 / 5).map { jelly.follow(slid(it / fps.toFloat()) * slots * SLOT, SLOT, 1f / fps) }

    /** 切页：跑起来拉长，停下时挤一下，弹回来就圆了。只晃这几下，不会抖个不停。 */
    @Test fun switchingTabsStretchesSquashesOnceAndSettles() {
        for (slots in 1..2) {
            val jelly = DropletJelly()
            val path = wobble(slots, 120, jelly)
            val peak = path.indices.maxBy { path[it] }
            val dent = path.indices.minBy { path[it] }
            assertTrue("$slots 席：先拉长 ${path[peak]}", peak < dent && path[peak] in .9f..DropletJelly.STRETCHED)
            assertTrue("再挤一下 ${path[dent]}，看得出又不过分", path[dent] in -.5f..-.25f)
            assertTrue("三分之一秒内挤到位", dent <= 42)
            val after = path.drop(dent)
            assertTrue("弹回来时只剩一点点：${after.max()}", after.max() in .03f.. .13f)
            assertTrue("六成秒以后看不出还在动", path.drop(72).all { abs(it) < .03f })
            assertEquals("最后是圆的", 0f, path.last(), 0f)
            assertTrue("圆了就停下，不再一帧帧地算", jelly.still)
        }
        assertTrue("跑得远、跑得快，拉得更长也挤得更重", wobble(2, 120).max() > wobble(1, 120).max() + .1f && wobble(2, 120).min() < wobble(1, 120).min() - .05f)
    }

    /** 挤高的那一下也不顶出胶囊的上下边；宽和高合起来还是那么多水。 */
    @Test fun theSquashStaysInsideTheCapsule() {
        for (shape in wobble(1, 120) + wobble(2, 120) + listOf(DropletJelly.SQUASHED, DropletJelly.STRETCHED)) {
            assertTrue("$shape 时顶出去了", DROPLET_HEIGHT * BarLensPolicy.tall(0f, shape) <= FloatingBarGeometry.BAR_HEIGHT_DP)
            assertEquals(1f, BarLensPolicy.wide(0f, shape) * BarLensPolicy.tall(0f, shape), 1e-5f)
            assertTrue("按住时照样鼓着", DROPLET_HEIGHT * BarLensPolicy.tall(1f, shape) > FloatingBarGeometry.BAR_HEIGHT_DP + 4f)
        }
    }

    @Test fun theWobbleLooksTheSameOnEveryScreen() {
        for (slots in 1..2) {
            val fast = wobble(slots, 120)
            for (fps in listOf(60, 90)) {
                val slow = wobble(slots, fps)
                assertEquals("$slots 席 / $fps 帧拉得一样长", fast.max(), slow.max(), .08f)
                assertEquals("$slots 席 / $fps 帧挤得一样重", fast.min(), slow.min(), .03f)
            }
        }
    }

    /** 慢慢拖几乎不变形，拖快了才拉长；按着不动时是圆的。 */
    @Test fun draggingFasterStretchesMore() {
        fun dragged(slotsPerSecond: Float): DropletJelly = DropletJelly().also { jelly -> repeat(120) { jelly.follow(it * FRAME * slotsPerSecond * SLOT, SLOT, FRAME) } }
        val shapes = listOf(.5f, 2f, 5f).map { speed -> dragged(speed).follow(120 * FRAME * speed * SLOT, SLOT, FRAME) }
        assertTrue("慢 / 中 / 快：$shapes", shapes[0] in 0f.. .1f && shapes[1] in .15f.. .3f && shapes[2] in .45f.. .7f)
        val held = dragged(5f)
        repeat(120) { held.follow(119 * FRAME * 5f * SLOT, SLOT, FRAME) }
        assertTrue("手指停住，一秒内就圆了", held.still)
    }

    /** 卡了一下、尺寸还没量出来，都不会越晃越大，也不会算出一堆 NaN。 */
    @Test fun aHiccupNeverBlowsTheJellyUp() {
        val jelly = DropletJelly()
        jelly.follow(0f, SLOT, FRAME)
        val rough = (1..40).map { jelly.follow(if (it % 2 == 0) 0f else 3 * SLOT, SLOT, if (it % 3 == 0) 2f else FRAME) }
        assertTrue("$rough", rough.all { it in DropletJelly.SQUASHED..DropletJelly.STRETCHED })
        repeat(150) { jelly.follow(0f, SLOT, FRAME) }
        assertTrue(jelly.still)
        assertEquals("没量出来之前是圆的", 0f, DropletJelly().follow(100f, 0f, FRAME), 0f)
        assertEquals(0f, DropletJelly().follow(Float.NaN, SLOT, FRAME), 0f)
    }

    private companion object {
        const val FRAME = 1f / 120
        const val SLOT = 330f
        const val DROPLET_HEIGHT = FloatingBarGeometry.BAR_HEIGHT_DP - 2 * FloatingBarGeometry.DROPLET_INSET_DP
        const val DROPLET_WIDTH = FloatingBarGeometry.BAR_WIDTH_DP / 3 - 2 * FloatingBarGeometry.DROPLET_INSET_DP

        /** 图标 20dp、间隔 2dp、字一行 15dp，在胶囊里上下居中。 */
        const val CONTENT_DP = 20f + 2f + 15f
        const val ICON_TOP = (FloatingBarGeometry.BAR_HEIGHT_DP - CONTENT_DP) / 2
        const val LABEL_BOTTOM = ICON_TOP + CONTENT_DP
    }
}
