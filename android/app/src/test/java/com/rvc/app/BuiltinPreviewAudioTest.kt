/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 内置音色「下载前试听」：格式嗅探、缓存、切换规则，以及与实时变声互斥、离开即释放的接线。 */
class BuiltinPreviewAudioTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun onlyMp3AndM4aPassTheMagicNumberCheck() {
        assertEquals("mp3", PreviewAudioPolicy.sniffFormat(bytes(0x49, 0x44, 0x33, 0x04)))
        assertEquals("MPEG 帧同步", "mp3", PreviewAudioPolicy.sniffFormat(bytes(0xFF, 0xFB, 0x90, 0x00)))
        assertEquals("m4a", PreviewAudioPolicy.sniffFormat(bytes(0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70, 0x4D, 0x34, 0x41, 0x20)))
        assertNull("PNG", PreviewAudioPolicy.sniffFormat(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)))
        assertNull("JPEG 不是帧同步", PreviewAudioPolicy.sniffFormat(bytes(0xFF, 0xD8, 0xFF, 0xE0)))
        assertNull("HTML 错误页", PreviewAudioPolicy.sniffFormat("<html>".toByteArray()))
        assertNull("太短", PreviewAudioPolicy.sniffFormat(bytes(0x49, 0x44), 2))
        assertEquals("单文件上限 1 MiB", 1_048_576L, PreviewAudioPolicy.MAX_BYTES)
    }

    @Test
    fun theCacheIsNamedByHashAndEvictsOldestFirst() {
        val name = PreviewAudioPolicy.cacheFileName("https://example.com/a.m4a")
        assertTrue(PreviewAudioPolicy.isCacheFileName(name))
        assertFalse("封面缓存不归它管", PreviewAudioPolicy.isCacheFileName(name.removeSuffix(".aud") + ".img"))
        val files = listOf(
            CoverImagePolicy.CachedFile("a".repeat(64) + ".aud", 600, lastUsedMs = 1),
            CoverImagePolicy.CachedFile("b".repeat(64) + ".aud", 600, lastUsedMs = 3),
            CoverImagePolicy.CachedFile("c".repeat(64) + ".aud", 600, lastUsedMs = 2),
            CoverImagePolicy.CachedFile("keep.txt", 9_999, lastUsedMs = 0),
        )
        assertEquals(listOf("a".repeat(64) + ".aud", "c".repeat(64) + ".aud"), PreviewAudioPolicy.evictions(files, budgetBytes = 700))
        assertTrue(PreviewAudioPolicy.evictions(files, budgetBytes = 2_000).isEmpty())
    }

    @Test
    fun tappingTheSameCardStopsAndAnotherCardSwitches() {
        assertEquals(PreviewAudioPolicy.Action.START, PreviewAudioPolicy.decide(null, "maobailing"))
        assertEquals(PreviewAudioPolicy.Action.STOP, PreviewAudioPolicy.decide("maobailing", "maobailing"))
        assertEquals(PreviewAudioPolicy.Action.START, PreviewAudioPolicy.decide("maobailing", "rio"))
        assertEquals(0.5f, PreviewAudioPolicy.progress(2_500, 5_000), 0f)
        assertEquals(0f, PreviewAudioPolicy.progress(100, 0), 0f)
        assertEquals(1f, PreviewAudioPolicy.progress(6_000, 5_000), 0f)
    }

    @Test
    fun playbackIsSafeExclusiveAndReleasedOnExit() {
        val loader = src("PreviewAudioLoader.kt")
        assertTrue("重定向逐跳复核", loader.contains("current = PreviewAudioPolicy.validateUrl(URL(URL(current), location).toString()) ?: return false"))
        assertTrue(loader.contains("instanceFollowRedirects = false"))
        assertTrue(loader.contains("if (conn.contentLengthLong > PreviewAudioPolicy.MAX_BYTES) return false"))
        assertTrue(loader.contains("if (total > PreviewAudioPolicy.MAX_BYTES) return false"))
        assertTrue("落盘前魔数嗅探", loader.contains("sniff(tmp) == null"))
        val player = src("BuiltinPreviewPlayer.kt")
        assertTrue("标准 MediaPlayer", player.contains("val mp = MediaPlayer()") && player.contains("AudioAttributes.USAGE_MEDIA"))
        assertTrue("实时变声中拒绝开始", player.contains("if (AppAudioPreview.isRunning()) {"))
        val stop = player.substringAfter("fun stop() {").substringBefore("\n    }\n")
        assertTrue("停止即释放", stop.contains("p.release()") && stop.contains("player = null") && stop.contains("loadJob?.cancel()"))
        val screen = src("GlassRealModelScreen.kt")
        assertTrue("实时变声开启即停", screen.contains("LaunchedEffect(halActive) { if (halActive) BuiltinPreviewPlayer.stop() }"))
        assertTrue("切到后台即停", screen.contains("if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) BuiltinPreviewPlayer.stop()"))
        assertTrue("离开音色库即停", screen.contains("lifecycleOwner.lifecycle.removeObserver(observer)\n            BuiltinPreviewPlayer.stop()"))
        assertTrue("只给未下载的卡", screen.contains("audition = entry.previewAudioUrl?.takeIf { installedRole == null && entryProgress == null }?.let { url ->"))
        val library = src("GlassModelLibrary.kt")
        assertTrue("试听在左下、下载在右下",
            library.contains("CoverAuditionChip(audition, Modifier.align(Alignment.BottomStart))") &&
                library.contains("modifier = Modifier.align(Alignment.BottomEnd),"))
        val chip = library.substringAfter("private fun CoverAuditionChip(").substringBefore("\n}\n")
        assertTrue("48dp 热区", chip.contains("heightIn(min = G.TOUCH_TARGET_DP.dp).widthIn(min = G.TOUCH_TARGET_DP.dp)"))
        assertTrue("进度定时去取，不是每帧都跨进程问播放器；界面看不见时跟着帧时钟停",
            chip.contains("withFrameNanos { percent.intValue = (button.progress() * 100f).toInt() }") && chip.contains("delay(AUDITION_POLL_MS)"))
        assertTrue("取到的进度只在绘制阶段读", chip.contains(".progressRing(percent, track, playingInk, 2.dp)") && !chip.contains("percent.value"))
        val gradle = File("build.gradle.kts").readText()
        for (lib in listOf("exoplayer", "media3", "vlc", "ijkplayer")) assertFalse("不引入第三方播放器 $lib", gradle.contains(lib, ignoreCase = true))
    }
}
