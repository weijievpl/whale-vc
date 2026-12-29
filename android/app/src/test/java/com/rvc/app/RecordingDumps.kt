/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/** 两代系统的 `dumpsys audio`。前后别的段落只摆个样子，用来看截得准不准。 */
internal object RecordingDumps {
    /** Android 12–16 的写法。事件照 2026-11-10 的实机记录写，当时没记全的编号是补的。 */
    val OLD = """
        |MediaFocusControl dump time: 08:24:30
        |Audio Focus stack entries (last is top of stack):
        |
        |RecordActivityMonitor dump time: 08:24:30
        |
        |
        |Events log: recording activity received by AudioService
        |11-10 08:23:17:086 rec update riid:2713367 uid:10318 session:2713601 src:MIC not silenced pack:com.tencent.mm
        |11-10 08:22:26:412 rec start riid:2713239 uid:10344 session:2713473 src:VOICE_RECOGNITION not silenced pack:com.rvc.app
        |11-10 08:23:19:285 rec stop riid:2713239 uid:10344 session:2713473 src:VOICE_RECOGNITION not silenced pack:com.rvc.app
        |
        |AudioDeviceBroker:
        |  BT SCO state
        |  12-29 00:00:00:000 rec start riid:9 uid:10999 session:9 src:MIC not silenced pack:after.the.end
    """.trimMargin()

    /** Android 17（API 37）：录音记录这一段是小米 15 Pro 在 2026-12-29 的实机原文，标题全改成了 Markdown。 */
    val ANDROID_17 = """
        |## PlaybackActivityMonitor
        |### Playback Activity
        |12-29 12:54:57:100 new player piid:1015 uid/pid:10766/4242 type:android.media.AudioTrack
        |
        |## RecordActivityMonitor
        |
        |
        |### Recording Activity
        |12-29 12:54:57:311 rec update riid:10829927 uid:10766 session:10836049 src:MIC not silenced pack:com.whalevc.design
        |12-29 12:54:58:073 rec start riid:10829951 uid:2000 session:10836073 src:VOICE_RECOGNITION not silenced pack:com.android.shell
        |12-29 12:54:58:166 rec stop riid:10829927 uid:10766 session:10836049 src:MIC not silenced pack:com.whalevc.design
        |
        |## Hardening enforcement
        |
        |## MediaFocusControl
        |
        |## AudioDeviceBroker
        |  BT SCO state
        |  12-29 00:00:00:000 rec start riid:9 uid:10999 session:9 src:MIC not silenced pack:after.the.end
    """.trimMargin()

    const val DESIGN_UID = 10_766

    /** 在录音记录的最后接上几行，跟真的多了几条事件一样。 */
    fun String.recording(vararg events: String): String {
        val lines = lines()
        val last = lines.indexOfLast { " rec " in it && "after.the.end" !in it }
        return (lines.take(last + 1) + events + lines.drop(last + 1)).joinToString("\n")
    }

    /** 用真的 `sed` 走一遍 App 发出去的那条命令，后面接的是假的 `dumpsys`。 */
    fun cut(dump: String): String {
        val process = ProcessBuilder("sh", "-c", InjectRecordCommandPolicy.CUT).redirectErrorStream(true).start()
        process.outputStream.use { it.write(dump.toByteArray()) }
        val text = process.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        check(process.waitFor() == 0) { text }
        return text
    }
}
