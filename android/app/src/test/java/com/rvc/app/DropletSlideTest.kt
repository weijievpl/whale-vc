/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.BroadcastFrameClock
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertTrue
import org.junit.Test

/** 页面换好以后，底栏的胶囊自己滑过去的那一段：跑在真的帧时钟上。 */
class DropletSlideTest {
    /** 每一帧还差多少。[took] 是第几帧要多久。 */
    private fun path(from: Float, velocity: Float = 0f, took: (Int) -> Long = { FRAME }): List<Float> {
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(Dispatchers.Unconfined + Job() + clock)
        val seen = ArrayList<Float>()
        val job = scope.launch { slideHome(from, velocity) { seen += it } }
        var now = 0L
        var frame = 0
        while (job.isActive && frame < 1_000) {
            clock.sendFrame(now)
            now += took(frame++)
        }
        assertTrue("停得下来", job.isCompleted)
        scope.cancel()
        return listOf(from) + seen
    }

    @Test fun itGoesStraightHomeWithoutOvershooting() {
        for ((from, velocity) in listOf(-2f to 0f, 2f to 0f, .4f to 0f, -1f to 6f, .3f to -9f, -.5f to 60f)) {
            val path = path(from, velocity)
            val case = "差 $from 席，手上每秒 $velocity 席：$path"
            assertTrue(case, path.zipWithNext().all { (was, now) -> abs(now) < abs(was) && was * now > 0f })
            assertTrue("半秒以内到：$case", path.size <= 60)
        }
        assertTrue("甩得快，到得早", path(-1f, 12f).size < path(-1f).size)
    }

    /** 换页那一帧卡了一下：胶囊晚一点到，不会突然蹿过去一截。 */
    @Test fun aSlowFrameDoesNotMakeItLeap() {
        val stuck = path(-2f, took = { if (it == 0) 120_000_000L else FRAME })
        assertTrue("$stuck", stuck[1] < -1.85f)
        val leaps = { path: List<Float> -> path.zipWithNext { was, now -> abs(now - was) }.max() }
        assertTrue(leaps(stuck) < leaps(path(-2f)) * 1.1f)
        assertTrue("别的帧照常", stuck.size <= 60)
    }

    private companion object {
        const val FRAME = 8_333_333L
    }
}
