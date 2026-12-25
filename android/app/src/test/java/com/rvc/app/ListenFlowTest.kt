/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.HoldToTalk.Act
import com.rvc.app.nativeengine.NativeBaseModels.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「听自己的变声」：先录、再补齐、最后对比；按住说话的手势；下载进度只报真实字节。 */
class ListenFlowTest {
    private val mb = 1024L * 1024L

    @Test fun recordingComesBeforeAnyDownload() {
        assertEquals("一个文件都没有也先让人开口", ListenStep.RECORD, ListenFlow.step(live = false, sampled = false, lacking = 2, voices = 0))
        assertEquals(ListenStep.RECORD, ListenFlow.step(live = false, sampled = false, lacking = 0, voices = 5))
    }

    @Test fun whateverIsMissingIsFetchedAfterTheTake() {
        assertEquals("差文件", ListenStep.PREPARE, ListenFlow.step(live = false, sampled = true, lacking = 1, voices = 5))
        assertEquals("差音色", ListenStep.PREPARE, ListenFlow.step(live = false, sampled = true, lacking = 0, voices = 0))
        assertEquals("补齐了就对比", ListenStep.COMPARE, ListenFlow.step(live = false, sampled = true, lacking = 0, voices = 1))
        assertEquals("还没数完有几个音色，不误报没有", ListenStep.COMPARE, ListenFlow.step(live = false, sampled = true, lacking = 0, voices = null))
    }

    @Test fun aRunningVoiceChangeAlwaysComesFirst() {
        for (sampled in listOf(false, true)) for (lacking in 0..2) {
            assertEquals(ListenStep.BUSY, ListenFlow.step(live = true, sampled = sampled, lacking = lacking, voices = 3))
        }
    }

    @Test fun theEngineIsOnlyAskedForWhenItCanStart() {
        assertNull("缺文件时开引擎必然失败，先只录音", ListenFlow.voiceAfterRecording(lacking = 1, worn = "a", opening = "b"))
        assertEquals("重录沿用刚才那个音色", "a", ListenFlow.voiceAfterRecording(lacking = 0, worn = "a", opening = "b"))
        assertEquals("b", ListenFlow.voiceAfterRecording(lacking = 0, worn = null, opening = "b"))
        assertNull(ListenFlow.voiceAfterRecording(lacking = 0, worn = null, opening = null))
    }

    @Test fun onlyANewVoiceIsTriedOnByItself() {
        assertTrue(ListenFlow.opensAfterPicking(live = false, used = false))
        assertFalse("用过的不再打扰", ListenFlow.opensAfterPicking(live = false, used = true))
        assertFalse("正在变声，一开口就听到了", ListenFlow.opensAfterPicking(live = true, used = false))
    }

    @Test fun lettingGoEndsTheTake() {
        val press = HoldToTalk()
        assertEquals(Act.START, press.down(1_000, recording = false))
        assertEquals(Act.FINISH, press.up(6_000))
    }

    @Test fun aTapStartsAndTheNextTapEnds() {
        val press = HoldToTalk()
        assertEquals(Act.START, press.down(1_000, recording = false))
        assertEquals("轻点一下，接着录", Act.NONE, press.up(1_100))
        assertEquals("再按下去就停", Act.FINISH, press.down(5_000, recording = true))
        assertEquals("这一下按得再久，松手也不重复停", Act.NONE, press.up(9_000))
        assertEquals("下一次照常开始", Act.START, press.down(10_000, recording = false))
    }

    @Test fun aReleaseWithoutAPressDoesNothing() {
        val press = HoldToTalk()
        assertEquals(Act.NONE, press.up(5_000))
        press.down(6_000, recording = false)
        press.up(7_000)
        assertEquals("系统补发的第二次松手不算", Act.NONE, press.up(8_000))
    }

    @Test fun progressCountsBytesNotFiles() {
        // 一大一小：按文件数算会在大文件下完时跳到 50%，按字节是 90%。
        val tally = DownloadTally(listOf(90 * mb, 10 * mb))
        assertEquals(0, tally.percent(0, 0))
        assertEquals(45, tally.percent(0, 45 * mb))
        assertEquals(90, tally.percent(1, 0))
        assertEquals(100, tally.percent(1, 10 * mb))
        assertEquals("已下载 45 MB，共 100 MB", tally.text(0, 45 * mb))
        assertEquals("已下载 95 MB，共 100 MB", tally.text(1, 5 * mb))
    }

    @Test fun progressNeverClaimsMoreThanItHas() {
        val tally = DownloadTally(listOf(10 * mb, 10 * mb + 1))
        assertEquals("差一个字节也不说下完了", "已下载 20 MB，共 21 MB", tally.text(1, 10 * mb))
        assertEquals(99, tally.percent(1, 10 * mb))
        assertEquals("已下载 21 MB，共 21 MB", tally.text(1, 10 * mb + 1))
        assertEquals("断了重下，数字跟着退回去", "已下载 10 MB，共 21 MB", tally.text(1, 0))
        assertEquals("服务器多给了也不超过总数", 100, tally.percent(1, 99 * mb))
        assertEquals("什么都不缺", 100, DownloadTally(emptyList()).percent(0, 0))
    }

    @Test fun theSizeAskedForIsTheSizeShownWhileDownloading() {
        for (lacking in listOf(listOf(Kind.HUBERT), listOf(Kind.RMVPE), listOf(Kind.HUBERT, Kind.RMVPE))) {
            val tally = DownloadTally(lacking.map { it.size })
            assertTrue("$lacking", tally.text(0, 0).endsWith("共 ${MissingModels.megabytes(lacking)} MB"))
        }
    }
}
