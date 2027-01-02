/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.animation.core.spring
import androidx.compose.runtime.BroadcastFrameClock
import com.rvc.app.audio.ModelVoiceCard
import com.rvc.app.nativeengine.LiveVoiceParams
import com.rvc.app.nativeengine.VoiceParamDefaults
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-120：全站只有一种滑杆——跟随强调色的细槽，不再混进系统默认的粗蓝条。 */
class WhaleSliderTest {

    private val root = File("src/main/java/com/rvc/app")
    private fun src(rel: String) = File(root, rel).readText().replace("\r\n", "\n")
    private fun String.occurrences(part: String): Int = split(part).size - 1
    private fun sources(): Map<String, String> = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText().replace("\r\n", "\n") }

    @Test fun oneSliderForTheWholeApp() {
        val all = sources()
        val foreign = all.filterValues { Regex("import [\\w.]+\\.Slider\\b").containsMatchIn(it) || Regex("(?<!\\w)Slider\\(").containsMatchIn(it) }.keys
        assertTrue("组件库自带的滑杆不跟随强调色：$foreign", foreign.isEmpty())
        val uses = all.mapValues { (_, text) -> text.occurrences("WhaleSlider(") }.filterValues { it > 0 }
        assertEquals(
            "环境音 / 伴奏音量、活力强度、耳返音量、试衣间、音色参数五根、机架模块、照片淡化、防串麦的敏感度、调色盘的比例都是同一根",
            mapOf("AudioExperiencePanel.kt" to 3, "BlendSheet.kt" to 1, "BusHomeCards.kt" to 1, "FittingRoomSheet.kt" to 1, "GlassModelLibrary.kt" to 5, "GlassRackScreen.kt" to 1, "GlassSettingsScreen.kt" to 1, "OwnerGateSheet.kt" to 1, "WhaleSlider.kt" to 1),
            uses,
        )
        val bars = all.mapValues { (_, text) -> text.occurrences("SlideBar(") }.filterValues { it > 0 }
        assertEquals("强调色渐变条与滑杆共用一套手势", mapOf("AccentBar.kt" to 1, "WhaleSlider.kt" to 2), bars)
        // 自己画的左右拖的控件只剩这一根与总线首页的三联滑杆；调色盘的圆盘是四面八方拖的，不在这里。
        assertEquals(setOf("BusHomeCards.kt", "WhaleSlider.kt"), all.filterValues { it.contains("detectHorizontalDragGestures(") }.keys)
        assertEquals("两处的空槽同一个颜色", setOf("BusHomeCards.kt", "GlassPalette.kt", "GlassRackScreen.kt", "WhaleSlider.kt"), all.filterValues { it.contains("sliderGroove()") }.keys)
    }

    @Test fun sliderFollowsTheAccentAndNeverStealsTheScroll() {
        val slider = src("WhaleSlider.kt").substringAfter("internal fun WhaleSlider(").substringBefore("\n}\n")
        assertTrue("填充与圆钮的环都是当前强调色", slider.contains("val mark = if (enabled) GlassPalette.Primary else GlassPalette.Ink3"))
        assertFalse("不写死颜色", slider.contains("Color("))
        assertTrue("4dp 圆头细槽", slider.contains("val line = 4.dp.toPx()") && slider.contains("StrokeCap.Round"))
        val bar = src("WhaleSlider.kt").substringAfter("internal fun SlideBar(").substringBefore("\n}\n")
        assertTrue("只认左右拖动，竖着滑仍是滚动页面", bar.contains("detectHorizontalDragGestures(") && !bar.contains("detectDragGestures("))
        assertTrue("同一格不重复写", bar.contains("if (next == sent) return"))
        assertTrue("量程或步进变了就换新的手势，不拿旧量程算数", bar.occurrences(".pointerInput(min, max, step, rtl)") == 2)
        assertTrue("圆钮的位置与缩放只在绘制阶段读，拖动时不重组", bar.occurrences("grow.value") == 1 &&
            bar.contains("    ) {\n        paint(thumb.position(resting = RackSliderMath.fraction(shown, min, max)), grow.value)\n    }"))
        assertTrue("按下松手带一点回弹；减弱动效时直接到位", bar.contains("animationSpec = GlassMotion.press(LocalGlassReduceMotion.current),"))
        assertTrue("每跨过一个刻度震一下，点一下也震", bar.contains("WhaleHapticPolicy.whileSliding(sent, next, min, max, step)?.let(haptics::perform)") &&
            bar.contains("haptics.perform(WhaleHaptic.PICK)"))
    }

    @Test fun fillStartsAtZeroOnlyWhenTheRangeCrossesIt() {
        assertEquals("均衡 ±12 dB 从正中往两边", .5f, RackSliderMath.origin(-12f, 12f), 1e-6f)
        assertEquals(.25f, RackSliderMath.origin(-5f, 15f), 1e-6f)
        for ((min, max) in listOf(0f to 1f, 20f to 300f, -60f to 0f, -50f to -10f)) {
            assertEquals("$min..$max 从最左边画起", 0f, RackSliderMath.origin(min, max), 0f)
        }
    }

    @Test fun screenReaderCanCrossEveryRangeInAFewSwipes() {
        assertEquals("音调一次一个半音", 23, RackSliderMath.spokenSteps(-12f, 12f, 1f))
        assertEquals("压缩比一次 0.5", 17, RackSliderMath.spokenSteps(1f, 10f, .5f))
        assertEquals("环境音一次 1%", 24, RackSliderMath.spokenSteps(0f, .25f, .01f))
        assertEquals("音量 1% 一格要划一百次，改由系统按 5% 一档走", 0, RackSliderMath.spokenSteps(0f, 1f, .01f))
        assertEquals(0, RackSliderMath.spokenSteps(0f, 1f, 0f))
        // 圆钮滑到两头时边缘正好对齐卡片文字，中间每一格都能点到。
        val pad = RackGeometry.SLIDER_THUMB_PAD_DP
        assertEquals(0f, RackSliderMath.valueAt(pad, 296f, pad, 0f, 1f) ?: -1f, 1e-6f)
        assertEquals(1f, RackSliderMath.valueAt(296f - pad, 296f, pad, 0f, 1f) ?: -1f, 1e-6f)
        assertEquals(26, (0..296).map { RackSliderMath.snap(RackSliderMath.valueAt(it.toFloat(), 296f, pad, 0f, .25f) ?: -1f, 0f, .25f, .01f) }.toSet().size)
    }

    /** 98 Hz 的男声对准 210 Hz 的女声要 +13：读数写着 +13、圆钮却停在 +12，一碰就再也回不去。 */
    @Test fun everyPitchTheAppCanPickIsOnTheSlider() {
        val limit = VoiceParamDefaults.PITCH_LIMIT
        assertEquals(13, ModelVoiceCard.pitchTo(98f, 210f))
        val picked = listOf(50f to 1_000f, 98f to 210f, 400f to 50f).mapNotNull { (from, to) -> ModelVoiceCard.pitchTo(from, to) } +
            listOfNotNull(RackGuidePolicy.pitchToward(50f, 1_000f), RackGuidePolicy.pitchToward(400f, 50f))
        assertEquals(5, picked.size)
        for (key in picked) {
            assertEquals("滑杆停得到 $key", key.toFloat(), RackSliderMath.snap(key.toFloat(), -limit, limit, 1f), 0f)
            assertEquals("引擎也照 $key 唱", key.toFloat(), LiveVoiceParams.clamped(key.toFloat(), 0f, 1f, .33f).pitchShift, 0f)
        }
        assertEquals("读屏仍是一次一个半音", 47, RackSliderMath.spokenSteps(-limit, limit, 1f))
        assertTrue(src("GlassModelLibrary.kt").contains("半音\", -pitchLimit..pitchLimit, { vm.setDebugKey("))
        assertTrue(src("FittingRoomSheet.kt").contains("look.pitch.toFloat(), -reach..reach, 1f,"))
    }

    // ---------------------------------------------------------------- 圆钮

    /** 跑在真实帧时钟上的一颗圆钮。 */
    private class Rig : AutoCloseable {
        private val clock = BroadcastFrameClock()
        private val scope = CoroutineScope(Dispatchers.Unconfined + Job() + clock)
        private var now = 0L
        val thumb = SliderThumb(scope)

        /** 走 [ms] 毫秒，返回每一帧圆钮画在哪里；[resting] 是数值此刻的位置。 */
        fun run(ms: Long, resting: Float): List<Float> = (0 until ms / FRAME_MS).map {
            now += FRAME_MS * 1_000_000L
            clock.sendFrame(now)
            thumb.position(resting)
        }

        override fun close() = scope.cancel()
    }

    @Test fun theThumbStaysUnderTheFingerBetweenSteps() = Rig().use { rig ->
        assertEquals("没人碰：跟着数值走", .25f, rig.thumb.position(.25f), 0f)
        for (finger in listOf(.31f, .334f, .38f, .02f)) {
            rig.thumb.follow(finger)
            assertEquals("数值还停在上一格，圆钮已经跟着手指", finger, rig.thumb.position(.25f), 0f)
        }
        rig.thumb.release()
        assertEquals("手势被收走：立刻交还给数值", .25f, rig.thumb.position(.25f), 0f)
    }

    /** 松手后从手指的位置滑到吸附好的那一格；新数值晚几帧才回来，途中不会闪回旧位置。 */
    @Test fun lettingGoGlidesToTheStepWithoutFlashingBack() = Rig().use { rig ->
        rig.thumb.follow(.43f)
        rig.thumb.settle(resting = .5f, to = .5f, calm = false)
        val path = rig.run(SliderThumb.SETTLE_MS + 2 * FRAME_MS, resting = 0f)
        val glide = path.takeWhile { it != 0f }
        assertTrue("一路往前，不回头也不越过：$glide", glide.zipWithNext().all { (a, b) -> b >= a } && glide.first() >= .43f && glide.last() <= .5f + 1e-4f)
        assertTrue("真的有过渡", glide.count { it > .431f && it < .499f } >= 3)
        assertEquals("走完就交还给数值", 0f, path.last(), 0f)
        assertEquals(.9f, rig.thumb.position(.9f), 0f)
    }

    @Test fun aTapGlidesFromWhereTheThumbWas() = Rig().use { rig ->
        rig.thumb.settle(resting = .2f, to = .8f, calm = false)
        assertEquals("数值先变了，圆钮从原位出发", .2f, rig.thumb.position(.8f), 0f)
        val path = rig.run(SliderThumb.SETTLE_MS + 2 * FRAME_MS, resting = .8f)
        assertTrue(path.zipWithNext().all { (a, b) -> b >= a - 1e-4f } && path.any { it > .3f && it < .7f })
        assertEquals(.8f, path.last(), 1e-4f)
    }

    /** 还在滑的时候又按住：马上跟手，上一段过渡不再插手。 */
    @Test fun grabbingAgainStopsTheGlide() = Rig().use { rig ->
        rig.thumb.settle(resting = .2f, to = .8f, calm = false)
        rig.run(4 * FRAME_MS, resting = .8f)
        rig.thumb.follow(.1f)
        assertEquals(setOf(.1f), rig.run(SliderThumb.SETTLE_MS + 4 * FRAME_MS, resting = .8f).toSet())
    }

    @Test fun reducedMotionGoesStraightToTheStep() = Rig().use { rig ->
        rig.thumb.follow(.43f)
        rig.thumb.settle(resting = .5f, to = .5f, calm = true)
        assertEquals("不过渡，但在新数值回来之前守住位置", .5f, rig.thumb.position(.4f), 0f)
        assertEquals(setOf(.5f), rig.run(SliderThumb.SETTLE_MS - 2 * FRAME_MS, resting = .4f).toSet())
        assertEquals(.4f, rig.run(6 * FRAME_MS, resting = .4f).last(), 0f)
        rig.thumb.settle(resting = .5f, to = Float.NaN, calm = false)
        assertEquals("量程算不出位置就不动", .4f, rig.thumb.position(.4f), 0f)
    }

    /** T-173：老板抓到的抽搐——圆钮滑到了，新数值还没回来，就先弹回旧位置，再跳过去。 */
    @Test fun theThumbWaitsForTheNewValueInsteadOfFlashingBack() = Rig().use { rig ->
        for (glide in listOf(null, bouncy)) {
            rig.thumb.tell(.2f)
            rig.thumb.settle(resting = .2f, to = .8f, calm = false, glide = glide)
            val path = rig.run(SliderThumb.HOLD_MS, resting = .2f)
            val there = path.indexOfFirst { it >= .8f - 1e-3f }
            assertTrue("三分之一秒内滑到", there in 3..40)
            assertTrue("到了就守在那里，不退回去：$path", path.drop(there).all { it >= .78f })
            assertTrue("去的路上不回头", path.take(there + 1).zipWithNext().all { (a, b) -> b >= a })
            rig.thumb.tell(.8f)
            val rest = rig.run(500, resting = .8f)
            assertTrue("交还给新数值时也不跳", rest.all { it in .78f.. .83f })
            assertEquals(.8f, rest.last(), 0f)
        }
    }

    /** 写出去的数值没被收下（引擎把它改小了）：等一小会儿，再滑回真正的位置，不能永远停在假的地方。 */
    @Test fun aValueThatIsNotTakenSendsTheThumbBack() = Rig().use { rig ->
        rig.thumb.tell(.2f)
        rig.thumb.settle(resting = .2f, to = .8f, calm = false)
        val path = rig.run(SliderThumb.SETTLE_MS + SliderThumb.HOLD_MS + SliderThumb.SETTLE_MS + 20 * FRAME_MS, resting = .2f)
        assertEquals("最后停在真正的数值上", .2f, path.last(), 0f)
        assertTrue("回去也是滑的，不跳", path.zipWithNext().all { (a, b) -> kotlin.math.abs(a - b) < .15f })
        rig.thumb.settle(resting = .2f, to = .8f, calm = false)
        rig.run(48, resting = .2f)
        rig.thumb.tell(.5f)
        assertEquals("改成了别的，就停到别的上", .5f, rig.run(400, resting = .5f).last(), 0f)
    }

    /** 恢复默认这样从别处改了数值：给了手感的滑过去，没给的照旧直接到位；手指按着时谁也不插手。 */
    @Test fun aChangeFromOutsideGlidesOnlyWhenAsked() = Rig().use { rig ->
        rig.thumb.tell(.3f, bouncy)
        assertEquals("第一次出现就在自己的位置上，不从别处飞过来", .3f, rig.thumb.position(.3f), 0f)
        rig.thumb.tell(.7f, bouncy)
        assertEquals("从原来的位置出发", .3f, rig.thumb.position(.7f), 0f)
        val path = rig.run(700, resting = .7f)
        assertTrue("过一点头就回来：${path.max()}", path.max() in .701f..<.74f)
        assertEquals(.7f, path.last(), 0f)
        rig.thumb.tell(.1f)
        assertEquals("别的滑杆还是直接到位", .1f, rig.thumb.position(.1f), 0f)
        rig.thumb.follow(.45f)
        rig.thumb.tell(.9f, bouncy)
        assertEquals("手指还按着", setOf(.45f), rig.run(200, resting = .9f).toSet())
    }

    /** 点着玩一样连点：每次都从眼前的位置接着走，没有一帧跳开。 */
    @Test fun tappingAgainAndAgainNeverJumps() = Rig().use { rig ->
        rig.thumb.tell(.1f, bouncy)
        var told = .1f
        val path = ArrayList<Float>()
        for (to in listOf(.9f, .2f, .6f, .05f, .95f)) {
            rig.thumb.settle(resting = told, to = to, calm = false, glide = bouncy)
            path += rig.run(5 * FRAME_MS, resting = told)
            rig.thumb.tell(to, bouncy)
            told = to
            path += rig.run(12 * FRAME_MS, resting = told)
        }
        assertTrue("最大的一步 ${path.zipWithNext { a, b -> kotlin.math.abs(a - b) }.max()}", path.zipWithNext().all { (a, b) -> kotlin.math.abs(a - b) < .12f })
        assertEquals(.95f, rig.run(900, resting = told).last(), 0f)
    }

    private val bouncy = spring<Float>(dampingRatio = .7f, stiffness = 280f, visibilityThreshold = .0005f)

    private companion object {
        const val FRAME_MS = 8L
    }
}
