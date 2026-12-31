/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.audio.TuningAdvisor
import com.rvc.app.rack.RackPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-224：「快速润色」上下两栏各管到哪里，说的和真会动的一致；名字也不再互相撞。 */
class RackScenesTest {
    @Test fun everySceneSitsUnderWhatItReallyChanges() {
        val whole = RackScenes.of(RackScenes.Reach.WHOLE)
        val rack = RackScenes.of(RackScenes.Reach.RACK)
        assertEquals("一款不少，也不重复摆", RackScenes.all.toSet(), (whole + rack).toSet())
        assertEquals(RackScenes.all.size, whole.size + rack.size)
        assertTrue("带推荐音色参数的才叫整套换", whole.all { it.voice != null } && rack.all { it.voice == null })
        assertEquals("段内还是常用的在前", RackScenes.all.filter { it.voice != null }, whole)
        assertEquals("${whole.size} 套整套换，另有 ${rack.size} 套只换机架", RackScenes.entry())
    }

    @Test fun aSceneThatKeepsThePitchSaysSo() {
        for (scene in RackScenes.of(RackScenes.Reach.WHOLE)) {
            val moves = scene.voice!!.let { it.pitchMin != 0 || it.pitchMax != 0 }
            assertEquals(scene.title, !moves, RackScenes.line(scene).endsWith("音调不动"))
        }
        for (scene in RackScenes.of(RackScenes.Reach.RACK)) assertEquals("整段抬头已经写了", scene.subtitle, RackScenes.line(scene))
    }

    @Test fun noTwoSetsShareANameOrItsKeyWord() {
        val titles = RackPreset.entries.map { it.title } + RackScenes.all.map { it.title } + TuningAdvisor.Flavor.entries.map { it.title }
        assertEquals(titles.size, titles.toSet().size)
        for (word in listOf("清亮", "磁性", "电竞", "游戏", "贴耳", "通透", "播音")) {
            assertTrue("「$word」只能指一套：${titles.filter { word in it }}", titles.count { word in it } <= 1)
        }
    }
}
