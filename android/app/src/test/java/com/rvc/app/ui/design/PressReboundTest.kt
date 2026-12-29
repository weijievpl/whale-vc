/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ui.design

import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.Modifier
import com.rvc.app.GlassMotion
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-129 触感与按压回弹：手感由同一套弹簧和同一个触感出口给出，核心控件一个不落。 */
class PressReboundTest {
    private val root = File("src/main/java/com/rvc/app")
    private fun src(rel: String): String = File(root, rel).readText().replace("\r\n", "\n")
    private fun sources(): Map<String, String> = root.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText().replace("\r\n", "\n") }

    private fun spring(from: Float, to: Float): (Long) -> Float {
        val motion = TargetBasedAnimation(GlassMotion.press<Float>(reduceMotion = false), Float.VectorConverter, from, to)
        return { ms -> motion.getValueFromNanos(ms * 1_000_000L) }
    }

    @Test fun aQuickTapIsStillVisible() {
        assertEquals("刚按下就松手", PressRebound.MIN_HOLD_MS, PressRebound.holdLeftMs(pressedAtMs = 1_000L, nowMs = 1_000L))
        assertEquals(PressRebound.MIN_HOLD_MS - 50L, PressRebound.holdLeftMs(1_000L, 1_050L))
        assertEquals("按得够久就马上弹回", 0L, PressRebound.holdLeftMs(1_000L, 1_500L))
        assertEquals("时钟倒退也不会多等", PressRebound.MIN_HOLD_MS, PressRebound.holdLeftMs(1_000L, 900L))
        val dip = 1f - spring(1f, PressRebound.BUTTON)(PressRebound.MIN_HOLD_MS)
        assertTrue("等的这一会儿已经缩了大半：$dip", dip > (1f - PressRebound.BUTTON) * .6f)
    }

    @Test fun biggerThingsShrinkLess() {
        assertTrue(1f > PressRebound.CARD && PressRebound.CARD > PressRebound.BUTTON && PressRebound.BUTTON > PressRebound.SMALL)
        assertTrue("只是微微一缩", PressRebound.SMALL >= .9f)
        val source = MutableInteractionSource()
        assertEquals("重组时沿用同一个节点", Modifier.pressRebound(source, PressRebound.CARD), Modifier.pressRebound(source, PressRebound.CARD))
        assertNotEquals(Modifier.pressRebound(source, PressRebound.CARD), Modifier.pressRebound(MutableInteractionSource(), PressRebound.CARD))
    }

    /** 开关滑块：两头真的会多冲一点再弹回来，又不会冲出 48dp 的轨道（滑块 22dp，停在 3dp 与 23dp）。 */
    @Test fun theSwitchThumbReboundsInsideItsTrack() {
        val on = spring(3f, 23f)
        val far = (0L..800L).maxOf { on(it) }
        assertTrue("看得见的回弹：$far", far > 23.5f && far < 48f - 22f)
        val off = spring(23f, 3f)
        val near = (0L..800L).minOf { off(it) }
        assertTrue("$near", near < 2.5f && near > 0f)
        assertEquals("最后停准", 23f, on(800L), .05f)
        val switch = src("GlassRackScreen.kt").substringAfter("fun GlassSwitch(").substringBefore("\n}\n")
        assertTrue(switch.contains("targetValue = if (on) 23.dp else 3.dp,") && switch.substringAfter("val thumbX = ").substringBefore("label =").contains("GlassMotion.press(reduceMotion)"))
        assertTrue(switch.contains(".width(48.dp)") && switch.contains(".size(22.dp)"))
    }

    /** 按下多少次都不重组：全站只有这一个按压缩放，数值只在图层里读；减弱动效时不动。 */
    @Test fun pressScalingHasOneExit() {
        assertEquals("不再各写各的", emptySet<String>(), sources().filterValues { it.contains("collectIsPressedAsState") }.keys)
        val node = src("ui/design/PressRebound.kt").substringAfter("private class PressReboundNode(")
        assertEquals(1, node.split("scale.value").size - 1)
        assertTrue(node.substringAfter("private val layer: GraphicsLayerScope.() -> Unit = {").substringBefore("\n    }\n").contains("scale.value"))
        assertTrue("回收再用时不带着没弹回去的大小", node.substringAfter("override fun onDetach() {").substringBefore("\n    }\n").contains("scale = Animatable(1f)"))
        assertTrue(node.contains("val still = currentValueOf(LocalGlassReduceMotion)") && node.contains("if (!still) launch { scale.animateTo(to, "))
        val users = sources().filterValues { it.contains(".pressRebound(") }.keys
        val core = setOf("GlassBusScreen.kt", "GlassRackScreen.kt", "GlassSettingsScreen.kt", "ThemeSceneCards.kt", "WhaleDialog.kt", "WhaleIconButton.kt", "CalibrationRecorderSheet.kt")
        assertTrue("核心按钮、开关与卡片都有：${core - users}", users.containsAll(core))
    }

    @Test fun hapticsHaveOneExit() {
        val raw = Regex("performHapticFeedback\\(|HapticFeedbackType|LocalHapticFeedback")
        assertEquals("旧写法用的那个常量在安卓里默认不震", setOf("ui/design/WhaleHaptics.kt"), sources().filterValues { raw.containsMatchIn(it) }.keys)
    }

    /** 每一个拨动型控件都给开 / 关两种手感；整行能点的，行和里面的开关各管各的，不会震两下。 */
    @Test fun everySwitchTellsOnFromOff() {
        val calls = sources().flatMap { (file, text) -> Regex("\\.toggleable\\(").findAll(text).map { file to text.substring(it.range.first, minOf(text.length, it.range.first + 420)) } }
        assertEquals("开关行三种，耳返一行，灵动岛圆钮一个，筛选面板一行，收藏的星一颗", 7, calls.size)
        for ((file, call) in calls) if (file != "island/IslandConsole.kt") assertTrue("$file：$call", Regex("haptics\\.toggled\\(\\w+\\)").containsMatchIn(call))
        val island = src("island/IslandConsole.kt")
        assertTrue(island.contains("haptics.toggled(!state.earbackEnabled)\n                        onCommand(IslandCommand.SetEarbackEnabled(!state.earbackEnabled))"))
        assertTrue(src("GlassRackScreen.kt").substringAfter("fun GlassSwitch(").substringBefore("\n}\n").contains("haptics.toggled(!on)\n                onChange(!on)"))
        val bus = src("GlassBusScreen.kt")
        assertTrue("开关自己会震，这里不再震一次", bus.contains("val toggleEarback = { vm.setEarbackEnabled(!earbackEnabled) }\n"))
        val haptics = src("ui/design/WhaleHaptics.kt")
        assertTrue(haptics.contains("fun toggled(on: Boolean) = perform(if (on) WhaleHaptic.ON else WhaleHaptic.OFF)"))
        assertTrue("点正在用的那一项不震", haptics.contains("if (!already) perform(WhaleHaptic.PICK)"))
    }

    /** 单选与胶囊切页：换到另一项才震；拖着底栏胶囊走，每跨一席震一下，松手不再补。 */
    @Test fun choicesAndPagesTickOnlyWhenTheyChange() {
        val picks = mapOf(
            "ui/design/WhaleSegmentedControl.kt" to 1, "GlassVmicScreen.kt" to 1, "AudioExperiencePanel.kt" to 1, "ThemeSceneCards.kt" to 1,
            "GlassRackScreen.kt" to 2, "GlassSettingsScreen.kt" to 2, "GlassBusScreen.kt" to 1, "island/IslandConsole.kt" to 1, "ui/liquid/WhaleSlidingBottomBar.kt" to 1,
            "CalibrationRecorderSheet.kt" to 1, "FittingRoomSheet.kt" to 1, "BusHomeCards.kt" to 1,
        )
        assertEquals(picks, sources().mapValues { (_, text) -> text.split("haptics.picked(").size - 1 }.filterValues { it > 0 })
        val bar = src("ui/liquid/WhaleSlidingBottomBar.kt")
        assertTrue(bar.contains("previousSlot = slot\n                            haptics.perform(WhaleHaptic.PICK)"))
        val tap = bar.indexOf("if (!dragging) haptics.picked(already = committed == settled)")
        assertTrue("要赶在记下新席位之前比", tap in 0 until bar.indexOf("settled = committed"))
    }
}
