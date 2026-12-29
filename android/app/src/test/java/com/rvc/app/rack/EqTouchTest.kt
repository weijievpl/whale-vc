/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import kotlin.math.abs
import kotlin.math.log10
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-205 R06：画布上的坐标、能调到哪里，和一根手指怎么算数。 */
class EqTouchTest {
    private val w = 960f
    private val h = 600f
    private val p = EchidnaRack.Params(eqOn = true, eqGains = listOf(0f, -2.5f, 0f, 1.5f, 2.5f))

    private fun touch() = EqTouch(slopPx = 8f, reachPx = 72f, doubleTapMs = 300L)
    private fun x(hz: Float) = EqAxis.x(hz, w)
    private fun y(db: Float) = EqTouch.pointY(db, h)

    @Test fun theAxesAreLogarithmicAndReversible() {
        assertEquals(0f, x(20f), 0f)
        assertEquals(w, x(20_000f), 0.001f)
        assertEquals("每十倍一样宽", x(200f) - x(20f), x(20_000f) - x(2_000f), 0.01f)
        assertEquals(Triple(0f, h / 2, h), Triple(EqAxis.y(12f, h), EqAxis.y(0f, h), EqAxis.y(-12f, h)))
        var hz = 20f
        while (hz <= 20_000f) {
            assertEquals(hz, EqAxis.hz(x(hz), w), maxOf(0.02f, hz * 1e-5f))
            hz *= 1.07f
        }
        for (tenth in -120..120) assertEquals(tenth / 10f, EqAxis.db(EqAxis.y(tenth / 10f, h), h), 0.001f)
        assertEquals(listOf("50", "100", "200", "500", "1k", "2k", "5k", "10k", "16k"), EqAxis.MARKS_HZ.map(EqAxis::mark))
    }

    @Test fun onlyTouchesOnAPointBelongToTheCanvas() {
        val touch = touch()
        for (band in p.eqHz.indices) {
            assertEquals(band, touch.down(x(p.eqHz[band]) + 20, y(p.eqGains[band]) - 20, w, h, p, selected = 0))
            assertTrue(EqTouch.NONE != touch.band)
            touch.cancel()
        }
        assertEquals("空白处留给页面", EqTouch.NONE, touch.down(x(120f), y(11f), w, h, p, selected = 0))
        assertNull(touch.move(500f, 300f, w, h))
        assertFalse(touch.cancel())
    }

    @Test fun overlappingPointsGoToTheNearestThenTheSelectedThenTheFirst() {
        val close = p.copy(eqHz = listOf(120f, 600f, 672f, 3_000f, 8_000f), eqGains = List(5) { 0f })
        val middle = (x(600f) + x(672f)) / 2
        assertEquals("离哪个近算哪个", 1, touch().down(middle - 3, y(0f), w, h, close, selected = 2))
        assertEquals(2, touch().down(middle + 3, y(0f), w, h, close, selected = 1))
        assertEquals("一样近，取正选着的", 2, touch().down(middle, y(0f), w, h, close, selected = 2))
        assertEquals("都没选着，取靠前的", 1, touch().down(middle, y(0f), w, h, close, selected = 4))
    }

    @Test fun aDragMovesByWhatTheFingerMoved() {
        val touch = touch()
        val fromX = x(400f) + 30
        val fromY = y(-2.5f) + 25
        assertEquals(1, touch.down(fromX, fromY, w, h, p, selected = 0))
        assertNull("还没挪过门槛", touch.move(fromX + 5, fromY + 5, w, h))
        assertFalse(touch.moving)
        val side = touch.move(fromX + x(500f) - x(400f), fromY, w, h)!!
        assertEquals("按偏了也不会跳过来", 500f, side.eqHz[1], 1f)
        assertEquals("只横着挪，增益不变", -2.5f, side.eqGains[1], 0f)
        val up = touch.move(fromX, fromY - h / 24 * 3, w, h)!!
        assertEquals(400f, up.eqHz[1], 1f)
        assertEquals(0.5f, up.eqGains[1], 0.05f)
        for (i in listOf(0, 2, 3, 4)) assertEquals("别的段一点不动", p.eqHz[i] to p.eqGains[i], up.eqHz[i] to up.eqGains[i])
        assertEquals(EqTouch.Lift.DROP, touch.lift(1_000L))
    }

    @Test fun noPointLeavesItsRangeOrPassesItsNeighbour() {
        for (band in p.eqHz.indices) for ((dx, dy) in listOf(-w to 0f, w to 0f, 0f to -h, 0f to h, -w to h, w to -h)) {
            val touch = touch()
            touch.down(x(p.eqHz[band]), y(p.eqGains[band]), w, h, p, band)
            val q = touch.move(x(p.eqHz[band]) + dx, y(p.eqGains[band]) + dy, w, h)!!
            assertTrue("第 $band 段 ${q.eqHz[band]} Hz", q.eqHz[band] in EqLimits.HZ[band])
            assertTrue(abs(q.eqGains[band]) <= EqLimits.GAIN_DB)
            assertTrue("相邻两段至少差 1.12 倍：${q.eqHz}", q.eqHz.zipWithNext().all { (low, high) -> high / low >= EqLimits.APART - 1e-3f })
        }
        val tight = p.copy(eqHz = listOf(200f, 230f, 700f, 1_650f, 8_000f))
        assertEquals("往左被前一段挡住", 224f, EqLimits.hzFor(tight, 1, 100f), 1f)
        assertEquals("往右被后一段挡住，停在够得着的最后一格", 1_470f, EqLimits.hzFor(tight, 2, 1_800f), 0.01f)
    }

    @Test fun oldExtremeGainsAreNotPulledInBySidewaysMoves() {
        val old = p.copy(eqGains = listOf(10f, 0f, 0f, 0f, -12f))
        assertEquals("只改频率，10 dB 还是 10 dB", 10f, EqLimits.set(old, 0, hz = 150f).eqGains[0], 0f)
        val touch = touch()
        touch.down(x(120f), y(10f), w, h, old, 0)
        assertEquals("能往回收，不能再往外", 10f, touch.move(x(120f), 0f, w, h)!!.eqGains[0], 0f)
        assertEquals(4f, EqLimits.set(old, 0, gainDb = 4f).eqGains[0], 0f)
    }

    @Test fun aLostGestureTakesTheDragBack() {
        val touch = touch()
        touch.down(x(400f), y(-2.5f), w, h, p, 1)
        assertNotNull(touch.move(x(400f) + 50, y(-2.5f), w, h))
        assertTrue("拖动过：要退回去", touch.cancel())
        assertFalse("只退一次", touch.cancel())
        assertNull(touch.move(x(400f) + 90, y(-2.5f), w, h))
        touch.down(x(400f), y(-2.5f), w, h, p, 1)
        assertFalse("没动过：没什么可退", touch.cancel())
    }

    @Test fun twoQuickTapsOnTheSamePointResetIt() {
        val touch = touch()
        fun tap(band: Int, at: Long): EqTouch.Lift {
            assertEquals(band, touch.down(x(p.eqHz[band]), y(p.eqGains[band]), w, h, p, 0))
            return touch.lift(at)
        }
        assertEquals(EqTouch.Lift.TAP, tap(1, 1_000))
        assertEquals(EqTouch.Lift.DOUBLE_TAP, tap(1, 1_200))
        assertEquals("第三下重新数", EqTouch.Lift.TAP, tap(1, 1_300))
        assertEquals("换了一个点", EqTouch.Lift.TAP, tap(3, 1_400))
        assertEquals("隔太久", EqTouch.Lift.TAP, tap(3, 2_000))
        touch.down(x(p.eqHz[3]), y(p.eqGains[3]), w, h, p, 0)
        touch.move(x(p.eqHz[3]) + 60, y(p.eqGains[3]), w, h)
        assertEquals("拖动不算点", EqTouch.Lift.DROP, touch.lift(2_050))
        assertEquals(EqTouch.Lift.TAP, tap(3, 2_100))

        val reset = EqLimits.reset(p, 1)
        assertEquals(Triple(400f, 0f, 0.9f), Triple(reset.eqHz[1], reset.eqGains[1], reset.eqQ[1]))
        assertEquals(p.eqGains[3], reset.eqGains[3], 0f)
    }

    // ---------- 频响曲线

    /** 拿教科书公式直接在复平面上算一遍，和画布预存正弦余弦的那一套比。 */
    @Test fun theCurveIsTheRealFilterResponse() {
        val racks = RackPreset.entries.map { it.on(p) } + p.copy(eqHz = listOf(50f, 650f, 1_800f, 5_000f, 14_000f), eqQ = listOf(0.4f, 3f, 1f, 3f, 0.4f), eqGains = listOf(6f, -6f, 6f, -6f, 6f))
        for (rack in racks) {
            val shown = EqResponse().apply { update(rack) }
            for (i in 0 until EqResponse.POINTS) assertEquals("${EqResponse.hzAt(i)} Hz", reference(rack, EqResponse.hzAt(i).toDouble()), shown.total[i].toDouble(), 0.02)
        }
        assertEquals("两端正好是 20 Hz 和 20 kHz", 20f to 20_000f, EqResponse.hzAt(0) to Math.round(EqResponse.hzAt(EqResponse.POINTS - 1)).toFloat())
    }

    private fun reference(p: EchidnaRack.Params, hz: Double): Double {
        val z = -2 * Math.PI * hz / 48_000
        fun section(b: DoubleArray, a: DoubleArray): Double {
            fun size(c: DoubleArray): Double {
                val re = c[0] + c[1] * Math.cos(z) + c[2] * Math.cos(2 * z)
                val im = c[1] * Math.sin(z) + c[2] * Math.sin(2 * z)
                return re * re + im * im
            }
            return 10 * log10(size(b) / size(a))
        }
        var db = 0.0
        if (p.postHz > 0f) {
            val w0 = 2 * Math.PI * p.postHz / 48_000
            val alpha = Math.sin(w0) / (2 * Math.sqrt(0.5))
            val c = Math.cos(w0)
            db += section(doubleArrayOf((1 + c) / 2, -(1 + c), (1 + c) / 2), doubleArrayOf(1 + alpha, -2 * c, 1 - alpha))
        }
        if (p.eqOn) for (i in p.eqHz.indices) {
            val w0 = 2 * Math.PI * p.eqHz[i] / 48_000
            val alpha = Math.sin(w0) / (2 * p.eqQ[i])
            val level = Math.pow(10.0, p.eqGains[i] / 40.0)
            val c = Math.cos(w0)
            db += section(doubleArrayOf(1 + alpha * level, -2 * c, 1 - alpha * level), doubleArrayOf(1 + alpha / level, -2 * c, 1 - alpha / level))
        }
        return db
    }

    @Test fun onlyRealChangesRedrawTheCurve() {
        val response = EqResponse()
        assertTrue(response.update(p))
        assertFalse(response.update(p))
        assertFalse("去齿音、压缩不在这条线上", response.update(p.copy(deesserOn = true, compOn = true, compRatio = 4f)))
        assertTrue(response.update(EqLimits.set(p, 2, gainDb = 3f)))
        val single = response.single(2).clone()
        assertTrue("均衡关掉，总的那条变平", response.update(EqLimits.set(p, 2, gainDb = 3f).copy(eqOn = false)))
        assertEquals("选中那一段的虚线还算得出来", single.toList(), response.single(2).toList())
        assertTrue(p.postHz > 0f && abs(response.total.last()) < 0.01f)
    }
}
