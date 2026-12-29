/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 试听播放器的先后与代次：主线程只发话，开关都排在后台；换了一段或停掉以后，旧的一声不吭。 */
class ClipPlayerTest {
    private val lane = ArrayDeque<() -> Unit>()
    private val main = ArrayDeque<() -> Unit>()
    private val log = ArrayList<String>()
    private val signals = HashMap<String, ClipPlayer.Signals>()

    private val player = ClipPlayer<String>(
        lane = { lane += it },
        main = { main += it },
        open = { source, back ->
            log += "打开 $source"
            if (source == "坏文件") error("读不了")
            signals[source] = back
            object : ClipPlayer.Device {
                override fun start(): Int {
                    if (source == "放不出") error("解码失败")
                    log += "开始 $source"
                    return 1_200
                }

                override fun close() { log += "释放 $source" }
            }
        },
    )

    private fun listen(name: String) = object : ClipPlayer.Listener {
        override fun onStarted(durationMs: Int) { log += "$name 响了 $durationMs" }
        override fun onFinished() { log += "$name 放完" }
        override fun onFailed(why: Throwable?) { log += "$name 失败 ${why?.message}" }
    }

    private fun play(name: String) = player.play(name, listen(name))

    private fun drain(queue: ArrayDeque<() -> Unit>) { while (queue.isNotEmpty()) queue.removeFirst()() }

    /** 后台做完，再轮到主线程。 */
    private fun settle() { while (lane.isNotEmpty() || main.isNotEmpty()) { drain(lane); drain(main) } }

    private fun take(): List<String> = log.toList().also { log.clear() }

    @Test fun theCallerOnlyAsksAndTheLaneDoesTheRest() {
        play("甲")
        assertEquals("发完话就返回，播放器还没建", emptyList<String>(), take())
        settle()
        signals.getValue("甲").ready()
        assertEquals("准备好了也不在回报的那个线程上开始", listOf("打开 甲"), take())
        settle()
        assertEquals(listOf("开始 甲", "甲 响了 1200"), take())
        signals.getValue("甲").finished()
        settle()
        assertEquals("先释放，再告诉界面", listOf("释放 甲", "甲 放完"), take())
        player.stop()
        settle()
        assertEquals("放完再停，不会释放两次", emptyList<String>(), take())
    }

    @Test fun switchingClosesTheOldOneBeforeOpeningTheNew() {
        play("甲")
        settle()
        signals.getValue("甲").ready()
        settle()
        take()
        play("乙")
        val late = signals.getValue("甲")
        late.finished()
        late.failed(null)
        late.ready()
        settle()
        assertEquals("甲只释放一次，它迟到的回报没人理", listOf("释放 甲", "打开 乙"), take())
        signals.getValue("乙").ready()
        settle()
        assertEquals(listOf("开始 乙", "乙 响了 1200"), take())
    }

    /** 音频服务卡着，人已经点了好几下：等它好了只开最后那一段。 */
    @Test fun tapsMadeWhileTheServiceIsStuckOpenOnlyTheLast() {
        for (name in listOf("甲", "乙", "丙")) play(name)
        settle()
        assertEquals(listOf("打开 丙"), take())
        play("丁")
        player.stop()
        settle()
        assertEquals("最后是停，就一段都不开", listOf("释放 丙"), take())
    }

    /** 出声前要先向系统打招呼。打招呼的这会儿人点了停，答应了也不出声；没答应，更不出声。 */
    @Test fun aStopWhileAskingForTheFloorWins() {
        var asking: () -> Unit = {}
        val polite = ClipPlayer<String>(
            lane = { lane += it }, main = { main += it },
            open = { source, back ->
                signals[source] = back
                object : ClipPlayer.Device {
                    override fun clear() {
                        log += "请让一让"
                        asking()
                    }

                    override fun start(): Int = 5.also { log += "开始" }
                    override fun close() { log += "释放" }
                }
            },
        )
        fun begin() {
            polite.play("甲", listen("甲"))
            settle()
            signals.getValue("甲").ready()
            settle()
        }
        begin()
        assertEquals(listOf("请让一让", "开始", "甲 响了 5"), take())
        asking = { polite.stop() }
        begin()
        assertEquals(listOf("释放", "请让一让", "释放"), take())
        asking = { error("不让") }
        begin()
        assertEquals(listOf("请让一让", "释放", "甲 失败 不让"), take())
    }

    @Test fun whoeverStopsItCanWaitUntilItIsReallyReleased() {
        play("甲")
        settle()
        player.stop { log += "放开了" }
        assertEquals("话是发了，还没放开", listOf("打开 甲"), take())
        settle()
        assertEquals(listOf("释放 甲", "放开了"), take())
        player.stop { log += "放开了" }
        settle()
        assertEquals("本来就没在放，也有回话", listOf("放开了"), take())
    }

    @Test fun stoppingBeforeItIsReadyNeverMakesASound() {
        play("甲")
        settle()
        player.stop()
        signals.getValue("甲").ready()
        settle()
        assertEquals(listOf("打开 甲", "释放 甲"), take())
    }

    @Test fun failuresAreReportedOnceAndLeaveNothingOpen() {
        play("坏文件")
        settle()
        assertEquals(listOf("打开 坏文件", "坏文件 失败 读不了"), take())
        play("放不出")
        settle()
        signals.getValue("放不出").ready()
        settle()
        assertEquals(listOf("打开 放不出", "释放 放不出", "放不出 失败 解码失败"), take())
        play("甲")
        settle()
        repeat(2) { signals.getValue("甲").failed(null) }
        settle()
        assertEquals("播放器报两次错，界面只听到一次", listOf("打开 甲", "释放 甲", "甲 失败 null"), take())
    }

    /** 刚放完，回报还在去主线程的路上，人点了停：界面不该再收到「放完」。 */
    @Test fun aReportAlreadyOnItsWayIsDroppedAfterStop() {
        play("甲")
        settle()
        signals.getValue("甲").finished()
        drain(lane)
        assertTrue(main.isNotEmpty())
        player.stop()
        settle()
        assertEquals(listOf("打开 甲", "释放 甲"), take())
    }
}
