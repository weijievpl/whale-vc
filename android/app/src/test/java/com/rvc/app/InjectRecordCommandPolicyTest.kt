/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.InjectRecordReadPolicy.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 读录音记录：两代系统的标题都认得；认不出、没读完就说没读成，不当成「没有应用在录音」。 */
class InjectRecordCommandPolicyTest {
    private val generations = listOf("Android 12–16" to RecordingDumps.OLD, "Android 17" to RecordingDumps.ANDROID_17)

    private fun lines(result: Result): List<String> = (result as Result.Success).lines

    /** 真的 sed 截一遍，再解析：Shizuku 那条路和 Root 那条路，读到的是同样三行。 */
    @Test fun bothGenerationsReadTheSameWayThroughEitherRoute() {
        for ((name, dump) in generations) {
            val cut = RecordingDumps.cut(dump)
            assertTrue("$name：从标题截起，前面的不要", cut.lines().first().let { "ecord" in it && "ctivity" in it } && "Playback" !in cut && "Focus stack" !in cut)
            val root = lines(InjectRecordCommandPolicy.parse(0, cut))
            assertEquals(name, 3, root.size)
            assertTrue(name, root.all { InjectArbiter.parse(it) != null })
            assertFalse("$name：后面段落里的不算", root.any { "after.the.end" in it })
            assertEquals("$name：Shizuku 的输出两头去过空白、最后一行是退出码", root, lines(InjectRecordCommandPolicy.parse("$cut\n__WVC_RC__=0".trim())))
        }
    }

    /** 只剩大标题、小标题又换了说法：事件还在这一段里，照样读得到。 */
    @Test fun theBiggerHeadingAloneIsEnough() {
        val renamed = RecordingDumps.ANDROID_17.replace("### Recording Activity", "### Recorders")
        assertEquals(3, lines(InjectRecordCommandPolicy.parse(0, RecordingDumps.cut(renamed))).size)
    }

    @Test fun nobodyRecordingIsNotTheSameAsUnreadable() {
        for ((name, dump) in generations) {
            val quiet = dump.lines().filterNot { " rec " in it }.joinToString("\n")
            assertEquals(name, Result.Success(emptyList()), InjectRecordCommandPolicy.parse(0, RecordingDumps.cut(quiet)))
            val half = RecordingDumps.cut(dump.substringBefore("AudioDeviceBroker"))
            assertEquals("$name：读到一半被截断", Result.Unavailable, InjectRecordCommandPolicy.parse(0, half))
            assertEquals("$name：命令报错", Result.Unavailable, InjectRecordCommandPolicy.parse(1, RecordingDumps.cut(dump)))
        }
        val unknown = RecordingDumps.ANDROID_17.replace("### Recording Activity", "### Recorders").replace("## RecordActivityMonitor", "## Recorders")
        assertEquals("以后又换了说法，要说读不到", Result.Unavailable, InjectRecordCommandPolicy.parse(0, RecordingDumps.cut(unknown)))
        assertEquals("没有权限", Result.Unavailable, InjectRecordCommandPolicy.parse(0, ""))
    }

    /** 退出码那一行是手机的 shell 填的，不是照抄出来的字。 */
    @Test fun theCommandTellsItsOwnStatus() {
        val stub = InjectRecordCommandPolicy.COMMAND_TELLING_STATUS.replace("timeout 3 dumpsys audio 2>/dev/null", "printf '### Recording Activity\\nAudioDeviceBroker\\n'")
        val process = ProcessBuilder("sh", "-c", stub).redirectErrorStream(true).start()
        val said = process.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        assertTrue(said, said.trim().endsWith("__WVC_RC__=0"))
        assertEquals(Result.Success(emptyList()), InjectRecordCommandPolicy.parse(said.trim()))
    }
}
