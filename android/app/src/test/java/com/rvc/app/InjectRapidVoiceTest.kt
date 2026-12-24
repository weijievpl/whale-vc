/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-130：连发语音时，按需注入不能打断目标 App 正在进行的录音。 */
class InjectRapidVoiceTest {
    private val self = 10_344
    private val qq = 10_327

    private fun line(kind: String, riid: Int, src: String, uid: Int = qq, session: Int = riid * 8 + 1) =
        "12-24 10:00:00:000 rec $kind riid:$riid uid:$uid session:$session src:$src not silenced pack:com.tencent.mobileqq"

    /** QQ 连发三条：第一条普通录音；第二条起进了通话模式、换了录音源；第三条先开，第二条才停。 */
    private val series = listOf(
        1_000L to line("start", 11, "MIC"),
        4_000L to line("stop", 11, "MIC"),
        6_000L to line("start", 12, "VOICE_COMMUNICATION"),
        9_000L to line("start", 13, "VOICE_COMMUNICATION"),
        9_030L to line("stop", 12, "VOICE_COMMUNICATION"),
        14_000L to line("stop", 13, "VOICE_COMMUNICATION"),
    )
    private val callFromSecondMessage: (Long) -> Boolean = { it >= 5_900L }

    private class Outcome {
        val opened = mutableListOf<Long>()
        val rebuilt = mutableListOf<Long>()
        val closed = mutableListOf<Long>()
        val held = mutableListOf<Long>()
    }

    /** 改之前的记账：按 App 记，任何一条停了就当它不录了。 */
    private fun formerReplay(lines: List<String>): Map<Int, InjectArbiter.Rec> {
        val live = LinkedHashMap<Int, InjectArbiter.Rec>()
        for (l in lines) {
            val ev = InjectArbiter.parse(l) ?: continue
            if (ev.kind == InjectArbiter.Event.Kind.STOP) live.remove(ev.rec.uid) else live[ev.rec.uid] = ev.rec
        }
        return live
    }

    /** 走一遍仲裁循环的步骤：录音一有变化，去抖后读一次 → 决策 → 开 / 重建 / 关 / 先缓着。 */
    private fun play(
        events: List<Pair<Long, String>>,
        untilMs: Long,
        byUid: Boolean,
        inCall: (Long) -> Boolean,
        former: Boolean = false,
    ): Outcome {
        val out = Outcome()
        val hold = InjectTakeoverHold()
        val graceMs = if (former) 3_000L else InjectArbiter.DEFAULT_GRACE_MS
        val log = mutableListOf<String>()
        val pending = events.toMutableList()
        var pacer = InjectArbiterPacer.start(0L).copy(eventDriven = true)
        var open = false
        var presets = emptySet<Int>()
        var uids = emptySet<Int>()
        var lastActive = 0L
        var had = false
        var now = 0L
        while (true) {
            val due = InjectArbiterPacer.dueAtMs(pacer)
            val next = pending.firstOrNull()
            if (next != null && next.first <= due) {
                pending.removeAt(0)
                now = maxOf(now, next.first)
                log += next.second
                pacer = InjectArbiterPacer.onEvent(pacer, now)
                continue
            }
            now = maxOf(now, due)
            if (now >= untilMs) break
            val active = if (former) formerReplay(log) else InjectArbiter.replay(log)
            val targets = InjectArbiter.targets(active, self)
            lastActive = InjectArbiterPacer.lastActiveAfterRead(true, had, targets.isNotEmpty(), lastActive, now)
            had = targets.isNotEmpty()
            hold.observe(targets, now)
            val action = InjectArbiter.decide(
                active = active, selfUid = self, enabled = true, open = open, openPresets = presets,
                nowMs = now, lastActiveMs = lastActive, graceMs = graceMs, openUids = uids,
                routedByUid = byUid && !former,
            )
            var again = InjectArbiterPacer.NO_CLOSE_DUE
            when (action) {
                is InjectArbiter.Action.Open -> {
                    val wait = if (former) 0L else hold.remainingMs(action.targetUids, inCall(now), now)
                    if (wait > 0L) {
                        out.held += now
                        again = minOf(wait, InjectTakeoverHold.RECHECK_MS)
                    } else {
                        if (open) out.rebuilt += now else out.opened += now
                        open = true
                        presets = action.presets
                        uids = action.targetUids
                    }
                }
                is InjectArbiter.Action.Close -> {
                    out.closed += now
                    open = false
                }
                is InjectArbiter.Action.Keep -> Unit
            }
            if (again < 0L && targets.isEmpty() && open) again = (lastActive + graceMs - now).coerceAtLeast(0L)
            pacer = InjectArbiterPacer.afterRead(pacer, now, again)
        }
        return out
    }

    @Test
    fun theFormerRulesCutIntoTheSecondAndThirdMessage() {
        val old = play(series, 40_000L, byUid = true, inCall = callFromSecondMessage, former = true)
        assertEquals(listOf(1_150L), old.opened)
        assertEquals("第二条刚录 0.15 秒，注入就被拆掉重建", listOf(6_150L), old.rebuilt)
        assertEquals("第三条还在录（9～14 秒），注入却被关掉", listOf(12_150L), old.closed)
    }

    @Test
    fun aSeriesOfMessagesIsNeverTouchedOnTheUidRoute() {
        val run = play(series, 40_000L, byUid = true, inCall = callFromSecondMessage)
        assertEquals("只在第一条接管一次", listOf(1_150L), run.opened)
        assertEquals("换了录音源也不重建", emptyList<Long>(), run.rebuilt)
        assertEquals("根本不用缓", emptyList<Long>(), run.held)
        assertEquals("最后一条停下 10 秒后才收回", listOf(24_150L), run.closed)
    }

    @Test
    fun theNextMessageWithinTenSecondsIsAlreadyCovered() {
        val events = listOf(
            1_000L to line("start", 11, "MIC"), 4_000L to line("stop", 11, "MIC"),
            12_000L to line("start", 12, "MIC"), 15_000L to line("stop", 12, "MIC"),
        )
        val old = play(events, 40_000L, byUid = true, inCall = { false }, former = true)
        assertEquals("以前隔 8 秒就要在第二条录音里重新接管", listOf(1_150L, 12_150L), old.opened)
        val run = play(events, 40_000L, byUid = true, inCall = { false })
        assertEquals(listOf(1_150L), run.opened)
        assertEquals(listOf(25_150L), run.closed)
    }

    @Test
    fun rootRouteWaitsWhileMessagesKeepComing() {
        val run = play(series, 40_000L, byUid = false, inCall = callFromSecondMessage)
        assertEquals(listOf(1_150L), run.opened)
        assertEquals("录音源没盖到，但连发期间一次都不拆", emptyList<Long>(), run.rebuilt)
        assertEquals("缓着的时候每秒看一次", (6_150L..13_150L step 1_000L).toList(), run.held)
        assertEquals(listOf(24_150L), run.closed)
    }

    @Test
    fun aRealCallIsTakenOverOnceTheWaitIsOver() {
        val call = listOf(
            1_000L to line("start", 11, "MIC"), 4_000L to line("stop", 11, "MIC"),
            6_000L to line("start", 12, "VOICE_COMMUNICATION"), 70_000L to line("stop", 12, "VOICE_COMMUNICATION"),
        )
        val root = play(call, 90_000L, byUid = false, inCall = callFromSecondMessage)
        assertEquals("离上一条停下满 10 秒还在录，就是真的在通话", listOf(14_150L), root.rebuilt)
        val modeEnded = play(call, 90_000L, byUid = false, inCall = { it in 5_900L..7_999L })
        assertEquals("通话模式一退出就接管，不用等满", listOf(8_150L), modeEnded.rebuilt)
        val noCall = play(call, 90_000L, byUid = false, inCall = { false })
        assertEquals("不在通话模式照旧立刻接管", listOf(6_150L), noCall.rebuilt)
        assertEquals(emptyList<Long>(), noCall.held)
        val shizuku = play(call, 90_000L, byUid = true, inCall = callFromSecondMessage)
        assertEquals("按 App 接管时一直盖得住", emptyList<Long>(), shizuku.rebuilt + shizuku.held)
    }

    @Test
    fun overlappingRecordingsOfOneAppAreToldApart() {
        val live = InjectArbiter.replay(series.map { it.second }.take(5))
        assertEquals("第二条后停，第三条还在录", setOf(qq), live.keys)
        assertEquals("riid:13", live.getValue(qq).recorder)
        assertTrue(InjectArbiter.replay(series.map { it.second }).isEmpty())
        // 走原生接口的录音没有自己的编号（riid:-1），靠会话号区分。
        val native = listOf(line("start", -1, "MIC", session = 5), line("start", -1, "MIC", session = 6), line("stop", -1, "MIC", session = 5))
        assertEquals("session:6", InjectArbiter.replay(native).getValue(qq).recorder)
        // 没停就释放（录着音的 App 被杀掉）：系统记的是 release。
        assertTrue(InjectArbiter.replay(listOf(line("start", 7, "MIC"), line("release", 7, "MIC"))).isEmpty())
        // 日志里没有编号时退回按 App 记。
        val bare = listOf("x rec start uid:$qq src:MIC", "x rec stop uid:$qq src:MIC")
        assertTrue(InjectArbiter.replay(bare).isEmpty())
        assertEquals(1, InjectArbiter.replay(bare.take(1)).size)
    }

    @Test
    fun onlyTheUidRouteMayIgnoreTheRecordingSource() {
        val active = InjectArbiter.replay(listOf(line("start", 12, "VOICE_COMMUNICATION")))
        fun decide(byUid: Boolean, uids: Set<Int>) = InjectArbiter.decide(
            active = active, selfUid = self, enabled = true, open = true, openPresets = setOf(1),
            nowMs = 0L, lastActiveMs = 0L, openUids = uids, routedByUid = byUid,
        )
        assertTrue(decide(byUid = true, uids = setOf(qq)) is InjectArbiter.Action.Keep)
        val rebuild = decide(byUid = false, uids = setOf(qq))
        assertTrue("按录音源接管时没盖到就得重建", rebuild is InjectArbiter.Action.Open)
        assertEquals("原来盖着的也带上，来回换只重建一次", setOf(1, 7), (rebuild as InjectArbiter.Action.Open).presets)
        assertTrue("新来的 App 两条路都要重建", decide(byUid = true, uids = setOf(10_318)) is InjectArbiter.Action.Open)
    }

    @Test
    fun theWaitCoversOnlyTheAppThatJustStoppedAndOnlyInCallMode() {
        val rec = InjectArbiter.Rec(qq, "com.tencent.mobileqq", "MIC", silenced = false, recorder = "riid:1")
        val hold = InjectTakeoverHold()
        hold.observe(listOf(rec), 1_000L)
        assertEquals("一直在录，没停过", 0L, hold.remainingMs(setOf(qq), inCall = true, nowMs = 2_000L))
        hold.observe(emptyList(), 3_000L)
        assertEquals(6_000L, hold.remainingMs(setOf(qq), inCall = true, nowMs = 7_000L))
        assertEquals("不在通话", 0L, hold.remainingMs(setOf(qq), inCall = false, nowMs = 7_000L))
        assertEquals("别的 App", 0L, hold.remainingMs(setOf(10_318), inCall = true, nowMs = 7_000L))
        assertEquals("满 10 秒", 0L, hold.remainingMs(setOf(qq), inCall = true, nowMs = 13_000L))
        // 两次读之间停了又开：编号变了，同样算刚停过。
        hold.observe(listOf(rec.copy(recorder = "riid:2")), 20_000L)
        hold.observe(listOf(rec.copy(recorder = "riid:3")), 25_000L)
        assertEquals(9_000L, hold.remainingMs(setOf(qq), inCall = true, nowMs = 26_000L))
        assertEquals("冷却和连发窗口一样长", InjectTakeoverHold.WINDOW_MS, InjectArbiter.DEFAULT_GRACE_MS)
        assertEquals(listOf(false, false, true, true, true), listOf(0, 1, 2, 3, 6).map(CallMode::isCall))
        assertEquals("会发出原声，得用醒目的提示", NoticeTone.WARN, NoticePolicy.classify(InjectTakeoverHold.NOTICE))
    }

    @Test
    fun theLoopWaitsBeforeTearingAnythingDown() {
        val vm = File("src/main/java/com/rvc/app/RvcViewModel.kt").readText().replace("\r\n", "\n")
        val tick = vm.substringAfter("private suspend fun tickArbiter()").substringBefore("/** 仲裁器最近一次")
        assertTrue(tick.contains("routedByUid = VirtualMicEngine.currentMode == InjectMode.SHIZUKU,"))
        val observe = tick.indexOf("takeoverHold.observe(targets, uptimeMs)")
        val wait = tick.indexOf("takeoverHold.remainingMs(action.targetUids, phoneInCallMode(), uptimeMs)")
        val back = tick.indexOf("return@withContext minOf(holdMs, InjectTakeoverHold.RECHECK_MS)")
        val teardown = tick.indexOf("setInjectRunning(false)")
        assertTrue(observe in 0 until wait)
        assertTrue("先看要不要缓，再动注入", wait < back && back < teardown)
        // 规则的前提：按 uid 接管时，注入服务只按 uid 匹配。
        val service = File("src/main/java/com/rvc/app/inject/WhaleInjectorService.kt").readText().replace("\r\n", "\n")
        val rule = service.substringAfter("if (!newScopeAll) {").substringBefore("} else {")
        assertTrue(rule.contains("for (u in uids)") && rule.contains("ruleUid") && !rule.contains("presets"))
    }
}
