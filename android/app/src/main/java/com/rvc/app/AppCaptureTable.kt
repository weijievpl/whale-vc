/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.RomAdaptationHelper.Family
import java.util.Locale

/** 和别的应用共用麦克风时要等多久，都在这里改；用到的地方只引用，不另写数字。 */
internal object MicTiming {
    /** 对方停录之后，通道还留多久。连发语音两条之间常隔好几秒，留着，下一条从第一个字起就是变声。 */
    const val KEEP_MS = 10_000L
    /** 语音聊天里开麦关麦很随意，隔几十秒再开是常事，多留一会儿。留着只占系统里的一个位子，不多算什么。 */
    const val KEEP_TALK_MS = 60_000L
    /** 刚停录又在通话模式里开录：满这么久才动手接管，免得打断它（[InjectTakeoverHold]）。 */
    const val CALL_HOLD_MS = 10_000L
    /** 等的时候多久再看一次。 */
    const val CALL_RECHECK_MS = 1_000L

    /** 蓝牙占住手机麦克风（[BluetoothMicGuard]）：一直没声音多久去看一眼；刚才还有声音的停久一点再看。 */
    const val BT_FIRST_LOOK_MS = 600
    const val BT_AFTER_SOUND_MS = 2_000
    /** 重新打开之后先给它启动时间，再隔这么久看一次。 */
    const val BT_AFTER_RETAKE_MS = 1_200
    const val BT_LOOK_AGAIN_MS = 1_000
    /** 刚才还有声音、突然全零这么久又没有别的解释，才算蓝牙占的。 */
    const val BT_UNEXPLAINED_MS = 3_000
    /** 一次最多重开几回；连上蓝牙之后总共最多几回。 */
    const val BT_RETAKES = 2
    const val BT_RETAKES_PER_CONNECT = 6
}

/** 一个应用平时怎么用麦克风。 */
internal enum class MicHabit(val words: String, val keepMs: Long) {
    MESSAGES("一条一条发语音", MicTiming.KEEP_MS),
    TALK("语音聊天，随时开麦关麦", MicTiming.KEEP_TALK_MS),
    FILMING("拍视频、直播", MicTiming.KEEP_MS),
    UNLISTED("没专门记录，按默认", MicTiming.KEEP_MS),
}

/** 凭什么这么写。诊断报告照实带上，别把推断当成量过的。 */
internal enum class MicEvidence(val words: String) {
    PHONE_LOG("真机日志"),
    FEEDBACK("真机反馈"),
    PUBLISHED("公开资料推断，没在真机上核对"),
    OTHER_BRAND("只在小米上见过，这个品牌没核对"),
    NONE("没有依据"),
}

/**
 * 常见应用怎么用麦克风（T-142，纯 JVM，可单测）。以前这些经验散在各处的注释和常数里，加一个应用要翻好几个文件。
 *
 * 规矩：
 *  - 包名必须一字不差，不按前缀猜；没列出的应用一律按默认，和以前一样。
 *  - 只有真机日志、真机反馈或公开资料撑得住的，才能和默认不同。
 *  - 这里只管「等多久」。要不要接管由 [InjectArbiter] 决定，怎么接管是注入服务的事，声道数也由它按系统给的格式自动选。
 */
internal object AppCaptureTable {
    /** [seen] = 在哪些品牌的手机上见过、凭什么；空着就用 [published]。 */
    class Row(
        val name: String,
        val habit: MicHabit,
        val packages: Set<String>,
        val seen: Map<Family, MicEvidence> = emptyMap(),
        val published: Boolean = false,
    ) {
        fun evidence(brand: Family): MicEvidence = seen[brand] ?: when {
            published -> MicEvidence.PUBLISHED
            seen.isNotEmpty() -> MicEvidence.OTHER_BRAND
            else -> MicEvidence.NONE
        }
    }

    val rows: List<Row> = listOf(
        // 2026-11-10 小米真机 dumpsys audio：src:MIC pack:com.tencent.mm。
        Row("微信", MicHabit.MESSAGES, setOf("com.tencent.mm"), seen = mapOf(Family.XIAOMI to MicEvidence.PHONE_LOG)),
        // T-130：连发语音第二条起会切进通话模式，这时动通道它就报「音频被禁止」。
        Row("QQ", MicHabit.MESSAGES, setOf("com.tencent.mobileqq", "com.tencent.tim"), seen = mapOf(Family.XIAOMI to MicEvidence.FEEDBACK)),
        Row("抖音", MicHabit.FILMING, setOf("com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite"), seen = mapOf(Family.XIAOMI to MicEvidence.FEEDBACK)),
        // 腾讯云游戏语音文档：开麦走通话音量、关麦回到媒体音量，也就是每开关一次麦就进出一次通话。
        // https://cloud.tencent.com/document/product/607/15228
        Row("王者荣耀", MicHabit.TALK, setOf("com.tencent.tmgp.sgame"), published = true),
        Row("和平精英", MicHabit.TALK, setOf("com.tencent.tmgp.pubgmhd"), published = true),
        // WebRTC 默认用通话录音源。
        // https://webrtc.googlesource.com/src/+/HEAD/modules/audio_device/g3doc/audio_device_module.md
        Row("Discord", MicHabit.TALK, setOf("com.discord"), published = true),
    )

    private val byPackage: Map<String, Row> = rows.flatMap { row -> row.packages.map { it to row } }.toMap()

    fun row(pkg: String): Row? = byPackage[pkg]
    fun habit(pkg: String): MicHabit = row(pkg)?.habit ?: MicHabit.UNLISTED

    /** 这几个应用都停录之后，通道再留多久：谁要留得久听谁的。 */
    fun keepMs(packages: Collection<String>): Long = packages.maxOfOrNull { habit(it).keepMs } ?: MicTiming.KEEP_MS
}

/**
 * 这次打开应用以来，别的应用实际是怎么录音的，写进诊断报告：表里没核对过的几条，靠它来核对。
 * 没列在表里的应用不写包名，只合在一起计数。
 */
internal class MicSightings {
    private class Seen {
        val sources = LinkedHashSet<String>()
        var recordings = 0
        var inCall = false
        var takeovers = 0
        var lastStopMs = -1L
        var shortestGapMs = -1L
    }

    private val seen = LinkedHashMap<String, Seen>()
    /** 上次看到时在录的：哪个应用的哪一条。 */
    private var live: Map<String, String> = emptyMap()

    private fun nameOf(rec: InjectArbiter.Rec) = AppCaptureTable.row(rec.pkg)?.name ?: OTHERS
    private fun at(name: String) = seen.getOrPut(name, ::Seen)

    /** 每读一次录音活动报一次。[nowMs] 用单调时钟。 */
    @Synchronized
    fun observe(targets: List<InjectArbiter.Rec>, inCall: Boolean, nowMs: Long) {
        val now = targets.associate { "${it.uid} ${it.recorder}" to nameOf(it) }
        for ((which, name) in live) if (which !in now) at(name).lastStopMs = nowMs
        for (rec in targets) {
            val s = at(nameOf(rec))
            s.sources += rec.src
            s.inCall = s.inCall || inCall
            if ("${rec.uid} ${rec.recorder}" in live) continue
            s.recordings++
            if (s.lastStopMs >= 0L) {
                val gap = nowMs - s.lastStopMs
                if (s.shortestGapMs < 0L || gap < s.shortestGapMs) s.shortestGapMs = gap
            }
        }
        live = now
    }

    /** 按需接管动手了一次（新开或重建）。 */
    @Synchronized
    fun onTakeover(targets: List<InjectArbiter.Rec>) {
        for (name in targets.map(::nameOf).toSet()) at(name).takeovers++
    }

    @Synchronized
    fun describe(brand: Family): String = if (seen.isEmpty()) "这次打开后还没看到" else seen.entries.joinToString("；") { (name, s) ->
        val row = AppCaptureTable.rows.firstOrNull { it.name == name }
        val habit = row?.habit ?: MicHabit.UNLISTED
        buildString {
            append(name).append("（").append(habit.words).append("，停录后留 ").append(habit.keepMs / 1_000).append(" 秒")
            if (row != null) append("，依据：").append(row.evidence(brand).words)
            append("）录了 ").append(s.recordings).append(" 次，录音源 ").append(s.sources.joinToString("/"))
            if (s.shortestGapMs >= 0L) append("，最短隔 ").append(String.format(Locale.US, "%.1f", s.shortestGapMs / 1_000f)).append(" 秒")
            append(if (s.inCall) "，进过通话模式" else "，没进通话模式").append("，接管 ").append(s.takeovers).append(" 次")
        }
    }

    private companion object {
        const val OTHERS = "其他应用"
    }
}
