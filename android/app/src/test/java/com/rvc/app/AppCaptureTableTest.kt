/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.RomAdaptationHelper.Family
import com.rvc.app.inject.ShellConcurrentCapturePolicy
import com.rvc.app.nativeengine.HostNativeBuild
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-142：常见应用怎么用麦克风，都记在一张表里；查不到依据的和默认一样，不许凭感觉改。 */
class AppCaptureTableTest {
    private fun src(path: String) = File("src/main/java/com/rvc/app/$path").readText().replace("\r\n", "\n")
    private fun rec(uid: Int, pkg: String, src: String = "MIC", riid: Int = 1) =
        InjectArbiter.Rec(uid, pkg, src, silenced = false, recorder = "riid:$riid")

    /** 每个包名 × 每个品牌，一格一格对。 */
    @Test
    fun everyAppOnEveryBrand() {
        val expected = mapOf(
            "com.tencent.mm" to Triple("微信", MicHabit.MESSAGES, 10L),
            "com.tencent.mobileqq" to Triple("QQ", MicHabit.MESSAGES, 10L),
            "com.tencent.tim" to Triple("QQ", MicHabit.MESSAGES, 10L),
            "com.ss.android.ugc.aweme" to Triple("抖音", MicHabit.FILMING, 10L),
            "com.ss.android.ugc.aweme.lite" to Triple("抖音", MicHabit.FILMING, 10L),
            "com.tencent.tmgp.sgame" to Triple("王者荣耀", MicHabit.TALK, 60L),
            "com.tencent.tmgp.pubgmhd" to Triple("和平精英", MicHabit.TALK, 60L),
            "com.discord" to Triple("Discord", MicHabit.TALK, 60L),
        )
        assertEquals("表里有的都要在这儿对一遍", expected.keys, AppCaptureTable.rows.flatMap { it.packages }.toSet())
        var cells = 0
        for ((pkg, want) in expected) for (brand in Family.values()) {
            val row = checkNotNull(AppCaptureTable.row(pkg))
            assertEquals(want, Triple(row.name, row.habit, AppCaptureTable.keepMs(listOf(pkg)) / 1_000))
            val evidence = row.evidence(brand)
            when {
                row.habit == MicHabit.TALK -> assertEquals("$pkg $brand", MicEvidence.PUBLISHED, evidence)
                brand == Family.XIAOMI -> assertTrue("$pkg", evidence == MicEvidence.PHONE_LOG || evidence == MicEvidence.FEEDBACK)
                else -> assertEquals("在小米上见过的，不能说别的品牌也见过", MicEvidence.OTHER_BRAND, evidence)
            }
            cells++
        }
        assertEquals(expected.size * Family.values().size, cells)
    }

    @Test
    fun anythingNotListedBehavesAsBefore() {
        for (pkg in listOf("", "com.tencent.mm.fake", "com.tencent.mobileqqi", "com.discord.beta", "COM.DISCORD", "com.example.recorder")) {
            assertNull("不按前缀、不分大小写地猜：$pkg", AppCaptureTable.row(pkg))
            assertEquals(MicHabit.UNLISTED, AppCaptureTable.habit(pkg))
            assertEquals(InjectArbiter.DEFAULT_GRACE_MS, AppCaptureTable.keepMs(listOf(pkg)))
        }
        assertEquals(InjectArbiter.DEFAULT_GRACE_MS, AppCaptureTable.keepMs(emptyList()))
        assertEquals("几个一起录，谁要留得久听谁的", MicTiming.KEEP_TALK_MS, AppCaptureTable.keepMs(listOf("com.tencent.mm", "com.discord", "x")))
    }

    @Test
    fun aRowNeedsEvidenceBeforeItMayDiffer() {
        val names = AppCaptureTable.rows.map { it.name }
        assertEquals("名字不重复", names.size, names.toSet().size)
        val packages = AppCaptureTable.rows.flatMap { it.packages }
        assertEquals("一个包名只归一行", packages.size, packages.toSet().size)
        assertTrue(packages.all { Regex("[a-z]+(\\.[a-z0-9_]+)+").matches(it) })
        for (row in AppCaptureTable.rows) {
            assertTrue("${row.name} 没写依据", row.published || row.seen.isNotEmpty())
            assertTrue(row.habit != MicHabit.UNLISTED && row.habit.keepMs in MicTiming.KEEP_MS..60_000L)
            assertFalse("见过的只能是真机日志或反馈", row.seen.values.any { it != MicEvidence.PHONE_LOG && it != MicEvidence.FEEDBACK })
        }
        assertEquals(MicEvidence.NONE, AppCaptureTable.Row("x", MicHabit.MESSAGES, setOf("a.b")).evidence(Family.XIAOMI))
    }

    private class Run(val takeovers: Int, val rawMs: Long, val closedAtMs: Long)

    /** 对方按 [opens]（开麦、关麦的时刻）录音，走一遍仲裁：动了几次手，有多久发出去的是原声。动手到生效按 0.4 秒算。 */
    private fun play(pkg: String, opens: List<Pair<Long, Long>>, keep: (List<String>) -> Long): Run {
        val events: List<Pair<Long, InjectArbiter.Rec?>> = opens.flatMapIndexed { i, (on, off) ->
            listOf(Pair(on, rec(10_400, pkg, "VOICE_COMMUNICATION", i)), Pair(off, null))
        }
        var pacer = InjectArbiterPacer.start(0L).copy(eventDriven = true)
        val pending = events.toMutableList()
        var live: InjectArbiter.Rec? = null
        var open = false
        var readyAt = Long.MAX_VALUE
        var keepMs = InjectArbiter.DEFAULT_GRACE_MS
        var lastActive = 0L
        var had = false
        var takeovers = 0
        var raw = 0L
        var closedAt = -1L
        val ready = ArrayList<Pair<Long, Long>>()
        var now = 0L
        while (true) {
            val due = InjectArbiterPacer.dueAtMs(pacer)
            val next = pending.firstOrNull()
            if (next != null && next.first <= due) {
                pending.removeAt(0)
                now = maxOf(now, next.first)
                live = next.second
                pacer = InjectArbiterPacer.onEvent(pacer, now)
                continue
            }
            now = maxOf(now, due)
            if (now >= opens.last().second + 120_000L) break
            val active = live?.let { mapOf(it.uid to it) } ?: emptyMap()
            val targets = InjectArbiter.targets(active, 10_344)
            lastActive = InjectArbiterPacer.lastActiveAfterRead(true, had, targets.isNotEmpty(), lastActive, now)
            had = targets.isNotEmpty()
            if (had) keepMs = keep(targets.map { it.pkg })
            val action = InjectArbiter.decide(
                active = active, selfUid = 10_344, enabled = true, open = open, openPresets = setOf(7), nowMs = now,
                lastActiveMs = lastActive, graceMs = keepMs, openUids = setOf(10_400), routedByUid = true,
            )
            if (action is InjectArbiter.Action.Open) {
                takeovers++
                open = true
                readyAt = now + 400L
            } else if (action is InjectArbiter.Action.Close) {
                open = false
                closedAt = now
                ready += readyAt to now
            }
            val again = if (!had && open) (lastActive + keepMs - now).coerceAtLeast(0L) else InjectArbiterPacer.NO_CLOSE_DUE
            pacer = InjectArbiterPacer.afterRead(pacer, now, again)
        }
        for ((on, off) in opens) raw += (off - on) - ready.sumOf { (a, b) -> (minOf(off, b) - maxOf(on, a)).coerceAtLeast(0L) }
        return Run(takeovers, raw, closedAt)
    }

    /** 一局里开关麦的节奏是造的：说几秒、关几秒到几十秒。 */
    @Test
    fun aMatchWithTheMicGoingOnAndOffIsTakenOverOnce() {
        val gaps = listOf(4, 18, 35, 9, 52, 14, 27, 41, 6, 22, 58, 12)
        val opens = ArrayList<Pair<Long, Long>>()
        var at = 5_000L
        for (gap in gaps) {
            opens += at to at + 6_000L
            at += 6_000L + gap * 1_000L
        }
        val before = play("com.tencent.tmgp.sgame", opens) { InjectArbiter.DEFAULT_GRACE_MS }
        val after = play("com.tencent.tmgp.sgame", opens, AppCaptureTable::keepMs)
        HostNativeBuild.note(
            "[T-142 应用录音表] 一局开麦 ${opens.size} 次（节奏是造的）：动手接管 ${before.takeovers} → ${after.takeovers} 次，" +
                "发出去的原声 ${before.rawMs} → ${after.rawMs} ms",
        )
        assertTrue("以前隔十几秒再开麦，每次开头都是原声：${before.takeovers}", before.takeovers >= 8)
        assertEquals("现在一局只在第一次开麦时接管", 1, after.takeovers)
        assertTrue("${before.rawMs} → ${after.rawMs}", after.rawMs < 1_000L && before.rawMs >= after.rawMs * 8)
        assertTrue("最后一次关麦一分钟后还是会收回", after.closedAtMs - opens.last().second in 60_000L..61_000L)
        val message = play("com.tencent.mm", opens, AppCaptureTable::keepMs)
        assertEquals("微信照旧 10 秒收回", before.takeovers, message.takeovers)
        assertTrue(message.closedAtMs - opens.last().second in 10_000L..11_000L)
    }

    @Test
    fun theReportShowsWhatAppsReallyDid() {
        val s = MicSightings()
        assertEquals("这次打开后还没看到", s.describe(Family.XIAOMI))
        val game = "com.tencent.tmgp.sgame"
        s.observe(listOf(rec(1, game, "VOICE_COMMUNICATION", 1)), inCall = true, nowMs = 1_000L)
        s.onTakeover(listOf(rec(1, game, "VOICE_COMMUNICATION", 1)))
        s.observe(listOf(rec(1, game, "VOICE_COMMUNICATION", 1)), inCall = true, nowMs = 2_000L)
        s.observe(emptyList(), inCall = false, nowMs = 5_000L)
        s.observe(listOf(rec(1, game, "MIC", 2)), inCall = false, nowMs = 12_500L)
        s.observe(listOf(rec(2, "com.example.secret", "MIC", 9), rec(3, "org.example.other", "CAMCORDER", 9)), inCall = false, nowMs = 14_000L)
        val text = s.describe(Family.XIAOMI)
        assertTrue(text, text.startsWith("王者荣耀（语音聊天，随时开麦关麦，停录后留 60 秒，依据：公开资料推断，没在真机上核对）录了 2 次，录音源 VOICE_COMMUNICATION/MIC，最短隔 7.5 秒，进过通话模式，接管 1 次；"))
        assertTrue(text, text.endsWith("其他应用（没专门记录，按默认，停录后留 10 秒）录了 2 次，录音源 MIC/CAMCORDER，没进通话模式，接管 0 次"))
        assertFalse("没列在表里的不写包名", text.contains("example"))
        val wechat = MicSightings().apply { observe(listOf(rec(1, "com.tencent.mm")), inCall = false, nowMs = 0L) }
        assertTrue(wechat.describe(Family.XIAOMI).contains("依据：真机日志"))
        assertTrue(wechat.describe(Family.VIVO).contains("依据：只在小米上见过，这个品牌没核对"))
    }

    /** 等多久只在一处写数字；注入核心自己的品牌判断和这边认得一样。 */
    @Test
    fun theNumbersLiveInOnePlace() {
        assertEquals(listOf(10_000L, 10_000L, 1_000L), listOf(InjectArbiter.DEFAULT_GRACE_MS, InjectTakeoverHold.WINDOW_MS, InjectTakeoverHold.RECHECK_MS))
        assertEquals(
            "蓝牙重试的节奏没变（换算成采样数）", listOf(28_800, 96_000, 57_600, 48_000, 144_000, 2, 6),
            listOf(
                BluetoothMicGuard.FIRST_LOOK, BluetoothMicGuard.AFTER_SOUND, BluetoothMicGuard.AFTER_RETAKE, BluetoothMicGuard.LOOK_AGAIN,
                BluetoothMicGuard.UNEXPLAINED, BluetoothMicGuard.MAX_RETAKES, BluetoothMicGuard.MAX_RETAKES_PER_CONNECT,
            ),
        )
        for ((file, name) in listOf("InjectTakeoverHold.kt" to "WINDOW_MS", "InjectTakeoverHold.kt" to "RECHECK_MS", "InjectArbiter.kt" to "DEFAULT_GRACE_MS", "BluetoothMicGuard.kt" to "FIRST_LOOK", "BluetoothMicGuard.kt" to "AFTER_RETAKE", "BluetoothMicGuard.kt" to "MAX_RETAKES")) {
            assertTrue("$file $name", src(file).contains("const val $name = MicTiming."))
        }
        val tick = src("RvcViewModel.kt").substringAfter("private suspend fun tickArbiter()").substringBefore("/** 仲裁器最近一次")
        assertTrue(tick.contains("if (targets.isNotEmpty()) arbiterKeepMs = AppCaptureTable.keepMs(targets.map { it.pkg })"))
        assertTrue("决定要不要收回、和算什么时候再看，用同一个数", tick.contains("graceMs = arbiterKeepMs,") && tick.contains("(lastActiveMs + arbiterKeepMs - System.currentTimeMillis())"))
        assertFalse(tick.contains("DEFAULT_GRACE_MS"))
        for ((maker, brand) in listOf("Xiaomi" to "Redmi", "vivo" to "vivo", "vivo" to "iQOO", "OPPO" to "realme", "HONOR" to "HONOR", "samsung" to "samsung", "Google" to "google")) {
            assertEquals("$maker $brand", ShellConcurrentCapturePolicy.isVivoFamily(maker, brand), RomAdaptationHelper.classify(maker, brand) == Family.VIVO)
        }
    }
}
