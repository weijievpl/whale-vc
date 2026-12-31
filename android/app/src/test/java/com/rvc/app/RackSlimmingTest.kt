/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-120 PR 2：机架两段瘦身——一张降噪卡、2×2 声垫、一行播控，页面上不再有一墙灰胶囊。 */
class RackSlimmingTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")
    private fun String.occurrences(part: String): Int = split(part).size - 1
    private val panel by lazy { src("AudioExperiencePanel.kt") }
    private fun card(name: String) = panel.substringAfter("private fun $name(").substringBefore("\n}\n")

    // ---------- 音效板 ----------

    @Test fun fourPadsFitTwoByTwoWithoutScrolling() {
        val board = card("SoundboardCard")
        assertTrue(board.contains("(0 until SoundboardDecoder.MAX_SLOTS).chunked(RackGeometry.SOUND_PAD_COLUMNS).forEach { row ->"))
        assertTrue("一行两格等分", board.contains("modifier = Modifier.weight(1f),"))
        assertFalse("四格一次全看见，不横滑", panel.contains("horizontalScroll"))
        assertTrue(RackGeometry.SOUND_PAD_HEIGHT_DP >= RackGeometry.TOUCH_TARGET_DP)
        assertEquals("「停止全部」只有卡片右上角这一颗", 1, panel.occurrences("\"停止全部\""))
        assertTrue(board.indexOf("\"停止全部\"") in board.indexOf("action = {") until board.indexOf("chunked("))
        val ops = board.substringAfter("if (slots.getOrNull(chosen) != null) {")
        for (label in listOf("\"叠加\"", "\"压麦\"", "\"替换\"", "\"清空\"")) {
            assertTrue("$label 只在选中一格装好的声垫时出现", ops.contains(label) && !board.substringBefore("if (slots.getOrNull(chosen) != null) {").contains(label))
        }
    }

    @Test fun padsPlayLocallyAndYieldToTheLiveVoice() {
        val player = src("soundboard/SoundPadPlayer.kt")
        val stream = player.substringAfter("private suspend fun stream(").substringBefore("\n    }\n}")
        assertTrue("变声一开就让位", stream.contains("if (AppAudioPreview.isRunning()) return"))
        assertTrue("播放器总会释放", stream.contains("} finally {") && stream.substringAfter("} finally {").contains("track.release()"))
        assertFalse("不碰混音器与实时线程", player.contains("AudioMixBus") || player.contains("SoundboardMixer("))
        assertTrue("等上一格释放完再建新的", player.contains("withContext(NonCancellable) { previous?.join() }"))
        val board = card("SoundboardCard")
        assertTrue("离开本页就停", board.contains("StopOnLeave { SoundPadPlayer.stop() }"))
        assertTrue("导入失败要说一声，不再悄悄没反应", board.contains("onMessage(\"音效导入失败："))
    }

    // ---------- 降噪与环境音 ----------

    /** T-130：开关换成三档。没有模型时选了 AI 才出现「下载」，在那之前如实写着先用轻度（文案见 DenoiseLevelTest）。 */
    @Test fun denoiseIsOneCardAndOffersTheDownloadOnlyWhileTheModelIsMissing() {
        val denoise = card("DenoiseCard")
        assertEquals("只有一条档位", 1, denoise.occurrences("WhaleSegmentedControl("))
        assertTrue("说明写的是真正在跑的那一档", denoise.contains("PanelLabel(\"降噪档位\", state.note(gaveUp), Modifier.weight(1f))"))
        val missing = denoise.substringAfter("if (state.offersDownload) {").substringBefore("WhaleSegmentedControl(")
        assertTrue("缺模型时只给「下载」", missing.contains("control.download {") && !missing.contains("PanelSwitchRow("))
        assertTrue("下载中不能再点", missing.contains("enabled = state.percent == null,"))
        assertEquals("平时只有三档，其余收在「更多」里", 0, denoise.occurrences("PanelSwitchRow(") + denoise.occurrences("WhaleSlider("))
        assertTrue("收着也写明里面开了什么", denoise.contains("PanelFoldRow(\"更多\", state.folded(), moreOpen)") && denoise.contains("if (moreOpen) DenoiseMore(state, control)"))
        val more = card("DenoiseMore")
        assertEquals("尾音收口与人声检测各一个开关", 2, more.occurrences("PanelSwitchRow("))
        assertEquals("环境音只有一根滑杆，拉到 0 就是关", 1, more.occurrences("WhaleSlider("))
        assertTrue("关掉降噪就没有环境音可留", more.contains("enabled = usable,"))
        assertTrue("下载归 ViewModel 管，切段、换页都不中断", src("RvcViewModel.kt").contains("val denoise = DenoiseControl(viewModelScope, core)"))
        assertTrue(panel.contains("DenoiseCard(it.denoise, denoiseMore, notify)"))
    }

    // ---------- 伴奏 ----------

    @Test fun backingTrackNeverPretendsToPlay() {
        fun view(hasTrack: Boolean = true, armed: Boolean = true, live: Boolean = true, ended: Boolean = false, played: Long = 0L) =
            BackingTrackPolicy.view(hasTrack, armed, live, ended, played * 48_000L, 200_400L, 48_000)
        val none = view(hasTrack = false)
        assertEquals("选一首本地音乐当伴奏", BackingTrackPolicy.status(none))
        assertFalse("没选曲子时播放键置灰", BackingTrackPolicy.playable(none))
        val waiting = view(live = false)
        assertEquals("没开变声时只是准备好，不写「正在播放」", "已就绪，开启变声后开始播放", BackingTrackPolicy.status(waiting))
        assertTrue("再点一下可以取消", BackingTrackPolicy.showsPause(waiting))
        val playing = view(played = 65L)
        assertEquals("已播放 65s / 200s", BackingTrackPolicy.status(playing))
        assertTrue(BackingTrackPolicy.showsPause(playing))
        val paused = view(armed = false, played = 65L)
        assertEquals("已暂停 · 65s / 200s", BackingTrackPolicy.status(paused))
        assertFalse(BackingTrackPolicy.showsPause(paused))
        val ended = view(ended = true, played = 200L)
        assertEquals("已放完，再点播放从头开始", BackingTrackPolicy.status(ended))
        assertTrue("放完了还能重放", BackingTrackPolicy.playable(ended) && !BackingTrackPolicy.showsPause(ended))
        val broken = view(ended = true)
        assertEquals("一个样本都没出来就到头：文件解不开", "这个文件放不了，换一首试试", BackingTrackPolicy.status(broken))
        assertFalse(BackingTrackPolicy.playable(broken))
        assertEquals("时长未知写 --", "已播放 3s / --", BackingTrackPolicy.status(BackingTrackPolicy.view(true, true, true, false, 144_000L, 0L, 48_000)))
    }

    @Test fun replayAndLoopReallyRestartTheDecoder() {
        val streamer = src("vinyl/LocalTrackStreamer.kt")
        assertTrue("循环开关播放途中打开也算数", streamer.contains("if(!finished||!loop||stopRequested)break"))
        assertTrue("放完后重放要重新解码", streamer.contains("fun replay() { currentUri?.let { loadTrack(it, loop) } }"))
        assertTrue("正在换歌时不误报放完", streamer.contains("get() = !loading && currentUri!=null && decoderThread?.isAlive!=true && ring.bufferedSamples()==0"))
        val card = card("BackingTrackCard")
        assertTrue("重放在 IO 线程里做，不卡界面", card.contains("vinyl.ended -> scope.launch(Dispatchers.IO) { runCatching { vinyl.replay() } }"))
        assertTrue("换一首时保留循环设置", card.contains("vinyl.loadTrack(uri, vinyl.loop)"))
    }

    // ---------- 系统播放器 ----------

    @Test fun systemPlayerIsOneButtonUntilAccessIsGranted() {
        val card = card("SystemPlayerCard")
        val locked = card.substringAfter("if (!granted) {").substringBefore("        return\n")
        assertEquals("未授权时只有一颗按钮", 1, locked.occurrences("WhaleButton("))
        assertTrue(locked.contains("\"开启联动\"") && locked.contains("Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        assertFalse("切歌键不提前摆出来", locked.contains("WhaleIconButton("))
        val open = card.substringAfter("        return\n")
        assertEquals("授权后三枚图标", 3, open.occurrences("WhaleIconButton("))
        assertEquals("没有正在播放的应用时都置灰", 3, open.occurrences("enabled = track != null"))
        assertTrue("封面只在换歌时取", card.contains("else if (!next.sameTrack(now)) cover ="))
        assertTrue("跨进程查询不在主线程", card.contains("withContext(Dispatchers.IO) { bridge.nowPlaying() }"))
    }

    // ---------- 效果链与图标按钮 ----------

    @Test fun effectChainShowsEveryNameInFull() {
        val rack = src("GlassRackScreen.kt")
        val chain = rack.substringAfter("private fun RackChain(").substringBefore("\n}\n")
        assertFalse("不横滑，末尾不会被裁掉", rack.contains("horizontalScroll"))
        assertTrue("每格一样宽", chain.contains("modifier = Modifier.weight(1f),") && chain.contains("textAlign = TextAlign.Center,"))
        assertFalse("名字写全，不省略", chain.contains("TextOverflow.Ellipsis"))
        val cell = (360f - 2 * RackGeometry.PAGE_SIDE_PADDING_DP - 2 * RackGeometry.CARD_PADDING_DP) / RackWords.chain(EchidnaRack.Params()).size
        assertTrue("三个字在 360dp 屏上一行放得下，字号调大 1.3 倍也行；再大就换行，不省略", 3 * 12f * 1.3f <= cell && chain.contains("maxLines = 2,"))
        assertTrue("不只靠颜色：在工作的是实心点，没在工作的是空心圈", chain.contains("if (active) drawCircle(on, radius, node(i)) else drawCircle(off,"))
    }

    @Test fun iconButtonsAreNamedAndLargeEnough() {
        val button = src("WhaleIconButton.kt").substringAfter("internal fun WhaleIconButton(")
        assertTrue("热区 48dp", button.contains(".size(WhaleDialogPolicy.MIN_TOUCH_DP.dp)"))
        assertTrue("读屏念动作本身", button.contains("contentDescription = label") && button.contains("role = Role.Button"))
        for (label in listOf("\"暂停伴奏\" else \"播放伴奏\"", "\"选择本地伴奏\"", "\"上一曲\"", "\"暂停音乐\" else \"播放音乐\"", "\"下一曲\"")) {
            assertTrue("缺少 $label", panel.contains(label))
        }
    }
}
