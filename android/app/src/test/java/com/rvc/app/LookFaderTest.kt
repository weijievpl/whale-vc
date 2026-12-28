/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-129 换外观的过渡：盖上旧画面、底下一次换齐、再把旧画面淡掉；哪一步做不到都直接换，不会卡在旧外观上。 */
class LookFaderTest {
    private val log = mutableListOf<String>()
    private val fader = LookFader<String, String>("浅色")

    private fun screen(): String = "${fader.shown}+${fader.old}@${fader.progress}"

    /** 假的动画：起点、中间、终点各记一次屏幕上的样子。 */
    private suspend fun fade(from: Float, each: (Float) -> Unit) {
        for (at in listOf(from, (from + 1f) / 2f, 1f)) {
            each(at)
            log += screen()
        }
    }

    private suspend fun change(to: String, smooth: Boolean = true, picture: String? = "照片") = fader.show(
        to = to,
        smooth = smooth,
        shoot = {
            log += "拍 " + screen()
            picture
        },
        fade = { from, each -> fade(from, each) },
    )

    /** 换到 [to] 的过渡走到四成时被打断。 */
    private suspend fun interruptedAt40(to: String, picture: String) = coroutineScope {
        val half = CompletableDeferred<Unit>()
        val running = launch {
            fader.show(to, smooth = true, shoot = { picture }, fade = { _, each ->
                each(.4f)
                half.complete(Unit)
                awaitCancellation()
            })
        }
        half.await()
        running.cancelAndJoin()
    }

    @Test fun theOldPictureCoversTheSwapAndThenFades() = runBlocking<Unit> {
        change("深色")
        assertEquals(listOf("拍 浅色+null@1.0", "深色+照片@0.0", "深色+照片@0.5", "深色+照片@1.0"), log)
        assertEquals("深色", fader.shown)
        assertNull("淡完就撤掉，不留一层透明的东西在上面", fader.old)
    }

    @Test fun withoutAPictureOrWithReducedMotionItSwapsAtOnce() = runBlocking<Unit> {
        change("深色", picture = null)
        assertEquals("拍不到就直接换，不淡空气", listOf("拍 浅色+null@1.0"), log)
        assertEquals("深色", fader.shown)
        log.clear()
        change("哑光", smooth = false)
        assertEquals("减弱动效：不拍也不淡", emptyList<String>(), log)
        assertEquals("哑光", fader.shown)
        change("哑光")
        assertEquals("外观没变就什么都不做", emptyList<String>(), log)
        assertNull(fader.old)
    }

    @Test fun aSecondChangeStartsFromWhatIsOnTheScreen() = runBlocking<Unit> {
        interruptedAt40("深色", "浅色照片")
        assertEquals("打断时旧画面停在原处，不闪没", "深色+浅色照片@0.4", screen())
        change("哑光", picture = "叠着的照片")
        assertEquals("拍的是当时叠在一起的样子，新照片从最浓开始淡", listOf("拍 深色+浅色照片@0.4", "哑光+叠着的照片@0.0"), log.take(2))
        assertNull(fader.old)
    }

    @Test fun changingBackOnlyFinishesTheFadeThatWasLeft() = runBlocking<Unit> {
        interruptedAt40("深色", "浅色照片")
        change("深色")
        assertEquals("外观已经对了：不再拍，从四成接着淡", "深色+浅色照片@0.4", log.first())
        assertNull(fader.old)
        log.clear()
        interruptedAt40("哑光", "深色照片")
        change("哑光", smooth = false)
        assertEquals("过渡中途打开减弱动效：马上结束", emptyList<String>(), log)
        assertNull(fader.old)
    }

    @Test fun theFadeIsShortAndEndsClear() {
        assertTrue("260–320 ms", LookFadePolicy.DURATION_MS in 260..320)
        assertTrue("等照片的上限比一次过渡短", LookFadePolicy.CAPTURE_LIMIT_MS < LookFadePolicy.DURATION_MS)
        assertEquals(1f, LookFadePolicy.oldAlpha(0f), 0f)
        assertEquals(0f, LookFadePolicy.oldAlpha(1f), 0f)
        assertEquals("动画过冲也不会变成负的", 0f, LookFadePolicy.oldAlpha(1.2f), 0f)
        assertEquals(LookFadePolicy.DURATION_MS, LookFadePolicy.leftMs(0f))
        assertEquals("被打断过的只走剩下那一段", LookFadePolicy.DURATION_MS / 2, LookFadePolicy.leftMs(.5f))
        assertEquals(0, LookFadePolicy.leftMs(1f))
    }

    // ---------------------------------------------------------------- 接线

    private fun src(rel: String): String = File("src/main/java/com/rvc/app", rel).readText().replace("\r\n", "\n")

    @Test fun theSwapIsOneFrameAndThePictureNeverBlocksTheScreen() {
        val text = src("LookFade.kt")
        val swap = text.substringAfter("val picture = if (smooth) shoot() else null\n").substringBefore("\n        }\n")
        assertEquals("盖上旧画面到换新之间没有别的语句，也就不会挂起", listOf("progress = 0f", "old = picture", "shown = to"),
            swap.lines().map { it.trim() }.filterNot { it.startsWith("//") })
        val shoot = text.substringAfter("private suspend fun View.picture(): ImageBitmap? {").substringBefore("\n}\n")
        assertTrue("等刚点中的那一帧画完再拍", shoot.indexOf("withFrameNanos { }") in 0 until shoot.indexOf("withTimeoutOrNull(LookFadePolicy.CAPTURE_LIMIT_MS)"))
        assertTrue("一整屏像素的申请和上传都在后台", shoot.contains("withContext(Dispatchers.Default) { Bitmap.createBitmap(") && shoot.contains("withContext(Dispatchers.Default) { soft.copy(Bitmap.Config.HARDWARE, false)"))
        for (trouble in listOf("IllegalArgumentException", "OutOfMemoryError")) assertTrue("$trouble 时直接换", shoot.contains("catch (_: $trouble) {\n        null"))
        assertTrue("新外观第一次排版画完才开始淡", text.contains("repeat(LookFadePolicy.SETTLE_FRAMES) { withFrameNanos { } }\n    animate(from, 1f, 0f, tween(LookFadePolicy.leftMs(from)"))
        assertTrue("减弱动效听设置的", text.contains("smooth = !reduceMotion,"))
    }

    /** 材质、深浅、强调色、材质档四样一起算；跟随系统切深浅时页面不重建，走的是同一段过渡。只差强调色的见 [AccentTideTest]。 */
    @Test fun everyKindOfLookChangeGoesThroughTheFade() {
        val shell = src("GlassAppShell.kt")
        assertTrue(shell.contains("return WhaleLook(skin, resolvedThemeMode, themeAccent, material)\n"))
        assertTrue(shell.contains("rememberLookFader(wantedLook(vm, themeContext, themeStore, themeVersion, reduceMotion), reduceMotion)"))
        val drawn = shell.substringAfter("val looks = rememberLookFader(")
        for (early in listOf("vm.glassSkin", "vm.glassThemeMode", "isSystemInDarkTheme()")) {
            assertFalse("外壳只认正画着的外观，不抢在过渡前面用 $early", drawn.contains(early))
        }
        val manifest = File("src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        val activity = manifest.substringAfter("android:name=\".RvcComposeActivity\"").substringBefore(">")
        assertTrue("系统切深浅时由界面自己换", activity.contains("android:configChanges=\"uiMode\""))
    }
}
