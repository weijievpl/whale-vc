/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.snapshots.Snapshot
import com.rvc.app.theme.AccentHue
import com.rvc.app.ui.design.WhaleDynamicPalettePolicy
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-173 换强调色：颜色自己流过去，不盖旧画面、不往回跳；跟着手指变时换得再勤也不拖慢圆钮。 */
class AccentTideTest {
    private fun accent(argb: Int?, skin: String = "frost", mode: String = "light") = ThemeAccentResolver.resolve(ThemeAccentInputs(skin, mode, argb, null))
    private val coral = accent(null)
    private fun at(place: Float) = accent(AccentHue.argbAt(place))

    private fun ThemeAccentTokens.parts() = listOf(16, 8, 0).map { (primary ushr it) and 0xFF }
    private fun ThemeAccentTokens.light() = parts().let { (r, g, b) -> .2126 * AccentHue.linear(r) + .7152 * AccentHue.linear(g) + .0722 * AccentHue.linear(b) }
    private fun apart(a: ThemeAccentTokens, b: ThemeAccentTokens) = a.parts().zip(b.parts()) { x, y -> abs(x - y) }.max()

    /** 跑在真实帧时钟上的一次换色。[slow] 是换完颜色那一帧要画多久。 */
    private inner class Rig(start: ThemeAccentTokens, private val slow: Long = FRAME) : AutoCloseable {
        private val clock = BroadcastFrameClock()
        val scope = CoroutineScope(Dispatchers.Unconfined + Job() + clock)
        private var running: Job? = null
        var now = 0L
            private set
        var worn = start
            private set
        val painted = ArrayList<ThemeAccentTokens>()
        val tide = AccentTide(painted = { worn }, paint = { worn = it; painted += it })

        fun flow(to: ThemeAccentTokens, calm: Boolean = false) {
            running?.cancel()
            running = scope.launch { tide.flow(to, calm) }
        }

        fun frames(count: Int, each: () -> Unit = {}) = repeat(count) {
            val before = painted.size
            clock.sendFrame(now)
            now += if (painted.size > before) slow else FRAME
            each()
        }

        override fun close() = scope.cancel()
    }

    @Test fun theColourFlowsStraightThereAndLandsExactly() {
        for ((from, to) in listOf(coral to at(.6f), at(.05f) to at(.95f), at(.2f) to coral, accent(0xFF000000.toInt()) to accent(0xFFFFFFFF.toInt()))) Rig(from).use { rig ->
            rig.flow(to)
            rig.frames(FULL)
            val path = listOf(from) + rig.painted
            assertEquals("一分不差地落在选的颜色上", to, rig.worn)
            assertTrue("真的有过渡，又不拖沓：${rig.painted.size} 次", rig.painted.size in 8..40)
            assertTrue("越走越近，不回头", path.zipWithNext().all { (a, b) -> apart(b, to) <= apart(a, to) })
            val (dim, bright) = listOf(from.light(), to.light()).sorted()
            assertTrue("途中不会忽明忽暗", path.all { it.light() in dim - .006..bright + .006 })
            assertTrue("压在上面的字一直看得清", path.all { WhaleDynamicPalettePolicy.contrastRatio(it.onPrimary, it.primary) >= WhaleDynamicPalettePolicy.LARGE_TEXT_CONTRAST })
            val count = rig.painted.size
            rig.frames(30)
            assertEquals("到了就停，不再重画", count, rig.painted.size)
        }
    }

    /** 拖动时一帧一个新目标：颜色跟得上，换手指方向也是从眼前的颜色接着走。 */
    @Test fun followingAFingerNeverJumpsBack() = Rig(coral).use { rig ->
        var finger = .1f
        repeat(120) { frame ->
            finger += if (frame < 80) .008f else -.006f
            rig.flow(at(finger))
            rig.frames(1)
        }
        assertTrue("一秒换六十次上下：${rig.painted.size}", rig.painted.size in 50..61)
        val steps = (listOf(coral) + rig.painted).zipWithNext { a, b -> apart(a, b) }
        assertTrue("没有一步是跳过去的：${steps.max()}", steps.max() < 64)
        assertTrue("跟在手指后面不远", apart(rig.worn, at(finger)) < 60)
        rig.frames(FULL)
        assertEquals("停手后正好是手指底下那个", at(finger), rig.worn)
    }

    @Test fun reducedMotionGoesStraightThere() = Rig(coral).use { rig ->
        rig.flow(at(.6f), calm = true)
        rig.frames(FULL)
        assertEquals(listOf(at(.6f)), rig.painted)
        rig.flow(at(.6f), calm = true)
        rig.frames(10)
        assertEquals("已经是这个颜色了，什么都不做", 1, rig.painted.size)
    }

    /** 换一次要重排五十毫秒的手机：换得稀一点，大半的时间留给圆钮；最后的颜色照样落准。 */
    @Test fun aSlowPhoneRepaintsLessSoTheKnobStaysSmooth() = Rig(coral, slow = 50_000_000L).use { rig ->
        var finger = 0f
        var smooth = 0
        while (rig.now < 2_000_000_000L) {
            finger = (finger + .004f) % 1f
            rig.flow(at(finger))
            val before = rig.painted.size
            rig.frames(1) { if (rig.painted.size == before) smooth++ }
        }
        assertTrue("两秒只换了 ${rig.painted.size} 次", rig.painted.size in 12..20)
        assertTrue("不卡的帧占了 ${smooth * FRAME / 1_000_000} 毫秒", smooth * FRAME > 1_100_000_000L)
        rig.frames(FULL)
        assertEquals(at(finger), rig.worn)
    }

    @Test fun theTimeInBetweenIsNotMistakenForASlowFrame() {
        val pace = AccentPace()
        var now = 0L
        fun turn(): Float? = pace.turn(now).also { now += FRAME }
        assertEquals("第一下按一帧算", .0167f, turn() ?: -1f, 1e-4f)
        assertEquals("120Hz 隔一帧换一次", listOf(null, 2 * FRAME / 1e9f, null, 2 * FRAME / 1e9f), List(4) { turn() })
        pace.look(now)
        pace.rest()
        now += 60_000_000_000L
        val again = turn()
        assertTrue("过了一分钟再来，也只走一帧的份：$again", again != null && again < .02f)
        now += 1_000_000_000L
        assertTrue("半路卡了一秒，不会一步迈到头", (turn() ?: 1f) < .02f)
    }

    // ---------------------------------------------------------------- 换外观时用哪一种

    private val material = MaterialDecision(MaterialTier.BALANCED, MaterialTierReason.DEVICE)
    private fun look(accent: ThemeAccentTokens, skin: String = "frost") = WhaleLook(skin, "light", accent, material)

    /** 老板看到的抽搐：换强调色时盖上来的旧画面里，圆钮还在老地方。现在只差强调色时一张照片都不拍。 */
    @Test fun anAccentChangeNeverCoversTheScreenWithAnOldPicture() {
        for (smooth in listOf(true, false)) Rig(coral).use { rig ->
            val fader = LookFader<WhaleLook, String>(look(coral))
            var shots = 0
            val shown = LinkedHashSet<WhaleLook>()
            rig.scope.launch { fader.wear(look(at(.6f)), smooth, rig.tide, shoot = { shots++; "旧画面" }, fade = { _, each -> each(1f) }) }
            rig.frames(FULL) {
                assertNull(fader.old)
                shown += fader.shown
            }
            assertEquals(0, shots)
            assertEquals("外壳只在颜色到位以后知道一次", listOf(look(coral), look(at(.6f))).takeLast(shown.size), shown.toList())
            assertEquals(look(at(.6f)), fader.shown)
            assertEquals(at(.6f), rig.worn)
            assertEquals(if (smooth) "流过去" else "直接到", !smooth, rig.painted.size == 1)
        }
    }

    @Test fun aNewMaterialStillFadesAsAWhole() = Rig(coral).use { rig ->
        val fader = LookFader<WhaleLook, String>(look(coral))
        val shots = ArrayList<String>()
        fun wear(to: WhaleLook, hang: Boolean) = rig.scope.launch {
            fader.wear(to, smooth = true, tide = rig.tide, shoot = { "第 ${shots.size + 1} 张".also { shots += it } }, fade = { _, each -> each(.4f); if (hang) awaitCancellation() })
        }
        val half = wear(look(at(.6f), skin = "clay"), hang = true)
        assertEquals("材质也变了：整个换，盖着旧画面淡", listOf("第 1 张"), shots)
        assertEquals("第 1 张", fader.old)
        half.cancel()
        wear(look(at(.3f), skin = "clay"), hang = false)
        assertEquals("旧画面还没淡完就又换颜色：连它一起拍下来接着淡，不会忽然没了", 2, shots.size)
        assertEquals(look(at(.3f), skin = "clay"), fader.shown)
        assertNull(fader.old)
        assertTrue("整个换的不走颜色过渡", rig.painted.isEmpty())
    }

    // ---------------------------------------------------------------- 色板

    private val readings = GlassPalette::class.java.methods.filter { it.parameterCount == 0 && it.name.startsWith("get") && (it.returnType == java.lang.Long.TYPE || it.returnType == java.lang.Float.TYPE) }
    private fun colours(): Map<String, Any?> = readings.associate { it.name to it.invoke(GlassPalette) }
    private fun wear(accent: ThemeAccentTokens, skin: String, mode: String) = GlassPalette.applyTheme(skin, mode, accent, material)

    @After fun backToDefault() {
        GlassPalette.applyBackdrop(null)
        wear(accent(null, mode = "dark"), "frost", "dark")
    }

    /** 一秒几十次的那条近路，结果必须和整套重换一模一样：六套外观、有没有照片、浅的深的颜色都一样。 */
    @Test fun tintingGivesExactlyTheSamePaletteAsDressingAgain() {
        assertTrue("读得到色板里的颜色：${readings.size}", readings.size >= 20 && readings.any { it.name.startsWith("getPrimaryInk") })
        val photo = PhotoTones(0xFF1B2A44.toInt(), 0xFFE9D9B4.toInt())
        for (skin in listOf("frost", "clay", "eng")) for (mode in listOf("light", "dark")) for (tones in listOf(null, photo)) {
            for (argb in listOf(AccentHue.argbAt(.2f), AccentHue.argbAt(.6f), 0xFFFFF4C2.toInt(), 0xFF101820.toInt())) {
                val next = accent(argb, skin, mode)
                GlassPalette.applyBackdrop(null)
                wear(next, skin, mode)
                GlassPalette.applyBackdrop(tones)
                val whole = colours()
                wear(accent(AccentHue.argbAt(.9f), skin, mode), skin, mode)
                GlassPalette.tint(next)
                assertEquals("$skin / $mode / 照片 ${tones != null}", whole, colours())
            }
        }
    }

    /** 跟着手指变时，只有用到强调色的地方要重排。 */
    @Test fun tintingTouchesOnlyWhatComesFromTheAccent() {
        wear(coral, "frost", "light")
        Snapshot.sendApplyNotifications()
        val before = colours()
        val written = HashSet<Any>()
        val watch = Snapshot.registerApplyObserver { changed, _ -> written.addAll(changed) }
        try {
            GlassPalette.tint(at(.6f))
            Snapshot.sendApplyNotifications()
            assertTrue("写了 ${written.size} 样", written.size in 2..5)
            val changed = colours().filter { (name, value) -> before[name] != value }.keys
            assertTrue("$changed", changed.all { name -> listOf("getPrimary", "getOnPrimary", "getBarInk", "getIslandAccentInk").any(name::startsWith) })
            written.clear()
            GlassPalette.tint(at(.6f))
            wear(at(.6f), "frost", "light")
            Snapshot.sendApplyNotifications()
            assertTrue("颜色到位以后外壳再报一次，一处都不用重排", written.isEmpty())
        } finally {
            watch.dispose()
        }
    }

    private companion object {
        const val FRAME = 8_333_333L

        /** 一秒多一点：不管多远都该到了。 */
        const val FULL = 130
    }
}
