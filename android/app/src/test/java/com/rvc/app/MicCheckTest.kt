/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.MicCheck.Fix
import com.rvc.app.MicCheck.Reach
import com.rvc.app.inject.InjectMode
import com.rvc.app.ui.design.WhaleTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 开着变声时对方听不听得见：每一种情形走一遍，重点是绿灯只在真的送到时才亮，接通失败后也不能悄悄只剩本机试听。 */
class MicCheckTest {
    private val fresh = ChannelTrack()
    private val shizukuGone = "Shizuku 没在运行，手机重启后要再启动一次"
    private val wechat = InjectArbiter.Rec(10318, "com.tencent.mm", "MIC", silenced = false)
    private val qq = InjectArbiter.Rec(10320, "com.tencent.mobileqq", "VOICE_COMMUNICATION", silenced = false)
    private val stranger = InjectArbiter.Rec(10400, "some.app", "SOMETHING_NEW", silenced = false)

    /** 按录音源接管（一键变声开的那种）和按应用接管（录音一开始自动接的那种）。 */
    private val bySource = InjectRoute(gen = 7, uids = null, presets = setOf(0, 1, 7))
    private val byWechat = InjectRoute(gen = 7, uids = setOf(wechat.uid), presets = setOf(1))

    private fun ChannelTrack.sending(route: InjectRoute = bySource) = opened(route).delivered(route.gen, Delivery.FRESH)

    private fun judge(
        channel: ChannelTrack, mode: InjectMode = InjectMode.SHIZUKU, onDemand: Boolean = true,
        running: Boolean = true, busy: Boolean = false, mic: MicTrouble? = null, strain: StrainStep? = null,
    ) = MicCheck.judge(MicFacts(running, busy, mode, onDemand, channel, mic, strain))

    @Test fun saysNothingUntilItKnows() {
        val good = fresh.read(listOf(wechat)).sending()
        assertEquals("对照：这一份本来是绿的", Reach.SENDING, judge(good)?.reach)
        assertNull("没开变声", judge(good, running = false))
        assertNull("还在启动或正在打开通道", judge(good, busy = true))
        assertNull("自动接通还没有结果", judge(fresh))
        assertNull("读到过录音情况，但接通还没结果", judge(fresh.read()))
        assertNull("通道关着，又还没确认能按需接管", judge(fresh.settle()))
        assertNull("刚接通，还没读过谁在录音", judge(fresh.sending()))
        assertNull("盖住了，但第一段声音还没写进去", judge(fresh.read(listOf(wechat)).opened(bySource)))
        assertEquals("没查清的时候灯是灰的，不是绿的", WhaleTone.NEUTRAL, MicCheck.lamp(null))
    }

    /** 绿灯只有一种来路：正在录音的应用全被这一代盖住，而且刚写进去过声音。少一样都不行。 */
    @Test fun greenNeedsEveryPieceOfEvidence() {
        val seen = fresh.read(listOf(wechat))
        val table = listOf(
            "全都有" to seen.sending() to Reach.SENDING,
            "按应用接管也一样" to seen.sending(byWechat) to Reach.SENDING,
            "没有应用在录音" to fresh.read().sending() to Reach.WAITING,
            "只是候着，没有通道" to fresh.read().settle() to Reach.WAITING,
            "应用在录，通道没开" to seen.settle() to Reach.MISSED,
            "换了个应用在录，这条通道只认微信" to fresh.read(listOf(qq)).sending(byWechat) to Reach.MISSED,
            "录音源认不出" to fresh.read(listOf(stranger)).sending() to Reach.MISSED,
            "几秒没有声音写进去" to seen.sending().delivered(7, Delivery.STALE) to Reach.WAITING,
            "通道关了" to seen.sending().closed() to Reach.MISSED,
            "通道断了" to seen.sending().failed("helper 已退出") to Reach.BROKEN,
        )
        for ((case, want) in table) {
            val verdict = judge(case.second)
            assertEquals(case.first, want, verdict?.reach)
            assertEquals(case.first, want == Reach.SENDING, MicCheck.lamp(verdict?.reach) == WhaleTone.OK)
            assertTrue("${case.first}：岛上和通知栏也得有一句", verdict!!.brief.isNotBlank() && PlainWords.isPlain(verdict.detail))
        }
    }

    /** 点名只点真的盖住的；没盖住的说清楚录到的是原声。 */
    @Test fun onlyCoveredAppsAreNamedAsSending() {
        val both = judge(fresh.read(listOf(wechat, qq)).sending())!!
        assertEquals("正向微信和QQ送声", both.title)
        assertEquals("正向微信和QQ送声", both.brief)
        val half = judge(fresh.read(listOf(wechat, qq)).sending(byWechat))!!
        assertEquals(Reach.MISSED, half.reach)
        assertEquals("QQ录到的是原声", half.title)
        assertEquals("QQ录到的是原声，微信已接上", half.brief)
        assertEquals("没写进去就谁都不算接上", "QQ录到的是原声", judge(fresh.read(listOf(wechat, qq)).opened(byWechat))?.brief)
        val many = listOf("a", "com.discord", "com.tencent.mm", "b").mapIndexed { at, pkg -> InjectArbiter.Rec(10500 + at, pkg, "MIC", false) }
        assertEquals("叫不出名字的合成一个，太多就数个数", "正向其他应用、Discord等 4 个应用送声", judge(fresh.read(many).sending())?.title)
    }

    private fun log(kind: String, id: Int, src: String, uid: Int = 12_345, pkg: String = "com.tencent.mm") =
        "12-27 08:00:00:000 rec $kind riid:$id uid:$uid session:$id src:$src not silenced pack:$pkg"

    /** 从系统的录音日志一路走到结论：和按需接管每次读录音情况时做的一样。 */
    private fun fromLog(route: InjectRoute, vararg lines: String) =
        judge(fresh.read(InjectArbiter.targets(InjectArbiter.recordings(lines.toList()), 10_344)).sending(route))!!

    /** 同一个应用同时开着两路录音，漏一路就是黄的，和谁先开、谁后开没有关系。 */
    @Test fun oneUncoveredRecordingMakesTheWholeAppAmberInEitherOrder() {
        val root = InjectRoute(gen = 7, uids = null, presets = setOf(1, 6, 7, 9, 5, 10))
        val (default, mic) = log("start", 101, "DEFAULT") to log("start", 102, "MIC")
        for ((case, lines) in listOf("先 DEFAULT 后 MIC" to listOf(default, mic), "先 MIC 后 DEFAULT" to listOf(mic, default))) {
            val both = fromLog(root, *lines.toTypedArray())
            assertEquals(case, Reach.MISSED, both.reach)
            assertEquals("$case：不能又说它已接上", "微信录到的是原声", both.brief)
            assertEquals("$case：停掉没盖住的那路，才是绿的", "正向微信送声", fromLog(root, *lines.toTypedArray(), log("stop", 101, "DEFAULT")).title)
            assertEquals("$case：停掉盖住的那路，还是黄的", Reach.MISSED, fromLog(root, *lines.toTypedArray(), log("stop", 102, "MIC")).reach)
            assertEquals("$case：按应用接管时两路都盖得住", Reach.SENDING, fromLog(root.copy(uids = setOf(12_345)), *lines.toTypedArray()).reach)
            assertEquals("$case：要不要接管仍然一个应用只算一次", setOf(12_345), InjectArbiter.replay(lines).keys)
        }
        val withQq = fromLog(root, default, mic, log("start", 103, "VOICE_COMMUNICATION", uid = 10_320, pkg = "com.tencent.mobileqq"))
        assertEquals("微信录到的是原声，QQ已接上", withQq.brief)
        val twins = fromLog(root, default, log("start", 104, "MIC", uid = 99_912_345))
        assertEquals("双开的两个微信同名，不说成又漏又接上", "微信录到的是原声", twins.brief)
        val hotword = fromLog(root, mic, log("start", 105, "HOTWORD"))
        assertEquals("唤醒词那一路不算数，也不会盖住真的那一路", Reach.SENDING, hotword.reach)
    }

    /** Shizuku 按录音源接管时，系统可能悄悄去掉演出录音：盖没盖住说不准，不亮绿灯，也不一口咬定是原声。 */
    @Test fun aSourceShizukuMayHaveDroppedIsNeverGreen() {
        val asked = VirtualMicEngine.shizukuPresets(VirtualMicEngine.DEFAULT_TARGETS).toSet()
        assertTrue("前提：确实申请了", 10 in asked)
        val route = InjectRoute.shizuku(7, uids = emptySet(), asked = asked)
        val maybe = fromLog(route, log("start", 101, "VOICE_PERFORMANCE"))
        assertEquals(Reach.WAITING, maybe.reach)
        assertTrue(maybe.title, maybe.title.contains("没法确认微信") && PlainWords.isPlain(maybe.detail))
        assertEquals("和普通麦克风一起开着也一样", Reach.WAITING, fromLog(route, log("start", 101, "VOICE_PERFORMANCE"), log("start", 102, "MIC")).reach)
        for (sure in listOf("DEFAULT", "MIC", "CAMCORDER", "VOICE_RECOGNITION", "VOICE_COMMUNICATION", "UNPROCESSED")) {
            assertEquals("备用规则里也有：$sure", Reach.SENDING, fromLog(route, log("start", 101, sure)).reach)
        }
        assertEquals("没申请的就是没盖住", Reach.MISSED, fromLog(InjectRoute.shizuku(7, emptySet(), setOf(0, 1)), log("start", 101, "VOICE_PERFORMANCE")).reach)
        assertEquals("按应用接管不看录音源", Reach.SENDING, fromLog(InjectRoute.shizuku(7, setOf(12_345), asked), log("start", 101, "VOICE_PERFORMANCE")).reach)
    }

    /** 微信正接着，QQ 刚录完又进通话要缓几秒：这几秒 QQ 录到的是原声，不能还亮着绿灯。 */
    @Test fun aTargetHeldBackBreaksTheGreenUntilItIsTakenOver() {
        val hold = InjectTakeoverHold(windowMs = 10_000)
        hold.observe(listOf(wechat, qq), 0)
        hold.observe(listOf(wechat), 1_000)
        hold.observe(listOf(wechat, qq), 2_000)
        assertTrue("前提：QQ 确实在冷却里", hold.remainingMs(setOf(wechat.uid, qq.uid), inCall = true, nowMs = 2_000) > 0)

        val before = fresh.read(listOf(wechat)).sending(byWechat)
        assertEquals(Reach.SENDING, judge(before)?.reach)
        val waiting = before.read(listOf(wechat, qq), held = setOf(qq.uid))
        assertEquals(listOf(wechat), waiting.covered)
        val verdict = judge(waiting)!!
        assertEquals(Reach.MISSED, verdict.reach)
        assertTrue(verdict.detail, verdict.title.startsWith("QQ") && verdict.detail.contains("等几秒"))
        assertEquals("正缓着的，就算录音源碰巧对得上也不算接上", Reach.MISSED, judge(waiting.copy(route = bySource))?.reach)

        val next = InjectRoute(8, setOf(wechat.uid, qq.uid), setOf(1, 7))
        val taken = waiting.closed().opened(next)
        assertNull("刚重建好，等第一段声音", judge(taken))
        assertEquals("正向微信和QQ送声", judge(taken.delivered(8, Delivery.FRESH))?.title)
    }

    /** 候着的时候切到别的应用，本机试听会被停掉：那一刻之前绝不能说对方听得到。 */
    @Test fun theLightIsNeverGreenWhenLeavingTheAppWouldStopTheVoice() {
        val tracks = listOf(
            fresh, fresh.settle(), fresh.read().settle(), fresh.read(listOf(wechat)).settle(), fresh.read(listOf(wechat)).sending(),
            fresh.read(listOf(wechat)).sending().closed(), fresh.read(listOf(wechat)).sending().died(7, null), fresh.read().sending(byWechat),
        )
        for (track in tracks) for (onDemand in listOf(true, false)) {
            val away = BackgroundMicPolicy.decide(engineRunning = true, injectRunning = track.route != null, injectOpening = false)
            val green = judge(track, onDemand = onDemand)?.reach == Reach.SENDING
            assertFalse("$track", green && away != BackgroundMicPolicy.Action.KEEP_ALIVE_FOR_INJECTION)
        }
        val waiting = judge(fresh.read().settle())!!
        assertEquals(BackgroundMicPolicy.Action.RELEASE_LOCAL_PREVIEW, BackgroundMicPolicy.decide(true, injectRunning = false, injectOpening = false))
        assertTrue("说清有原声的风险，也说清先做什么", waiting.detail.contains("原声") && waiting.detail.contains("先接通再切应用"))
        assertEquals(listOf(Fix.CONNECT), waiting.fixes)
    }

    /** 当前这一代断了，绿灯当场撤掉；上一代迟到的消息动不了这一代。 */
    @Test fun onlyTheCurrentGenerationCanChangeTheLight() {
        val now = fresh.read(listOf(wechat)).sending(bySource.copy(gen = 8))
        assertEquals("上一代的死讯", now, now.died(7, "helper 已退出"))
        assertEquals("上一代写成功了没有", now, now.delivered(7, Delivery.STALE))
        val dead = now.died(8, "Shizuku binder died")
        assertEquals(Reach.BROKEN, judge(dead)?.reach)
        assertNull(dead.route)
        assertEquals("断了以后，迟到的写成功也救不回来", Reach.BROKEN, judge(dead.delivered(8, Delivery.FRESH))?.reach)
        assertEquals("重新接通是新的一代", Reach.SENDING, judge(dead.sending(bySource.copy(gen = 9)))?.reach)
    }

    /** 写成功过也会过期：从没写过、刚写过、很久没写。 */
    @Test fun deliveryEvidenceGoesStale() {
        val opened = 5_000_000_000L
        val edge = Delivery.FRESH_NS
        for ((now, last, want) in listOf(
            Triple(opened + 1, Delivery.NEVER, Delivery.PENDING),
            Triple(opened + edge + 1, Delivery.NEVER, Delivery.STALE),
            Triple(opened + 60 * edge, opened + 60 * edge - 1, Delivery.FRESH),
            Triple(opened + 60 * edge, opened + 59 * edge, Delivery.FRESH),
            Triple(opened + 60 * edge, opened + 59 * edge - 1, Delivery.STALE),
        )) assertEquals("$now $last", want, Delivery.of(opened, last, now))
        assertEquals("时钟起点可以是负数", Delivery.FRESH, Delivery.of(-10, -5, -1))
    }

    /** 通道开着时读不到谁在录音：不算断，但也不能接着亮绿灯。 */
    @Test fun losingSightOfRecordersTakesTheGreenAwayWithoutCallingItBroken() {
        var track = fresh.read(listOf(wechat)).sending()
        repeat(ChannelTrack.MISSES - 1) {
            track = track.unread(shizukuGone)
            assertEquals("偶尔读不到只是手机忙", Reach.SENDING, judge(track)?.reach)
        }
        track = track.unread(shizukuGone)
        assertEquals(Reach.WAITING, judge(track)?.reach)
        assertTrue("之前看到的不作数了", track.observed.isEmpty())
        assertEquals("通道随后也关了，那就是断了", Reach.BROKEN, judge(track.closed().unread(shizukuGone))?.reach)
        assertEquals("又读得到了，自己恢复", Reach.SENDING, judge(track.read(listOf(wechat)))?.reach)
        assertEquals("关了按需接管就看不到谁在录音", Reach.WAITING, judge(fresh.read(listOf(wechat)).sending().unseen(), onDemand = false)?.reach)
    }

    /** 从没设置过 Shizuku 的人点了一键变声：不是坏了，但必须说对方听到的是原声。 */
    @Test fun aPhoneThatWasNeverSetUpIsListenOnly() {
        val verdict = judge(fresh.notReady(shizukuGone, worked = false))!!
        assertEquals(Reach.LISTEN_ONLY, verdict.reach)
        assertTrue(verdict.detail, verdict.detail.contains("对方听到的还是你的原声"))
        assertEquals(listOf(Fix.SETUP), verdict.fixes)
        assertTrue("在别的应用里也看得到", verdict.brief!!.contains("原声"))
    }

    /** 以前能用、手机重启后 Shizuku 没起来：这是断了，要给重连。 */
    @Test fun aPhoneThatWorkedBeforeIsBroken() {
        val verdict = judge(fresh.notReady(shizukuGone, worked = true))!!
        assertEquals(Reach.BROKEN, verdict.reach)
        assertEquals("$shizukuGone。对方听到的还是你的原声。", verdict.detail)
        assertEquals(listOf(Fix.SHIZUKU), verdict.fixes)
    }

    @Test fun aFailedStartNeverLooksLikeAWorkingOne() {
        for (raw in listOf("Shizuku binder died", "helper 已退出", "请先打开 Shizuku，并允许鲸变使用", null, "")) {
            val verdict = judge(fresh.failed(raw).settle())!!
            assertEquals("$raw", Reach.BROKEN, verdict.reach)
            assertTrue("说的是人话：${verdict.detail}", PlainWords.isPlain(verdict.detail))
            assertTrue("$raw", verdict.detail.contains("对方听到的还是你的原声") && verdict.fixes.isNotEmpty())
        }
        assertEquals("Root 那条路不叫人去重连 Shizuku", listOf(Fix.CHANNEL), judge(fresh.failed("helper 已退出"), mode = InjectMode.ROOT)?.fixes)
    }

    @Test fun choosingToOnlyListenIsNotAFault() {
        assertEquals(Reach.LISTEN_ONLY, judge(fresh.settle(), mode = InjectMode.NORMAL)?.reach)
        assertEquals("上一条路留下的失败与它无关", Reach.LISTEN_ONLY, judge(fresh.failed("helper 已退出"), mode = InjectMode.NORMAL)?.reach)
        assertEquals("关了按需接管，又把通道关上", Reach.LISTEN_ONLY, judge(fresh.read().opened(bySource).closed().unseen(), onDemand = false)?.reach)
    }

    /** 对方录完、通道自己收起来是正常的：不算断，但下次开口前还没接上，也不能说已经好了。 */
    @Test fun aChannelThatClosedBetweenMessagesIsWaitingNotBroken() {
        val verdict = judge(fresh.read().opened(byWechat).closed())!!
        assertEquals(Reach.WAITING, verdict.reach)
        assertTrue(verdict.brief, verdict.brief.contains("原声"))
    }

    /** 通道收着的时候 Shizuku 死了，没有别的东西会发现：靠读不到录音情况认出来。 */
    @Test fun losingShizukuWhileWaitingIsNoticed() {
        var track = fresh.read().opened(byWechat).closed()
        repeat(ChannelTrack.MISSES - 1) {
            track = track.unread(shizukuGone)
            assertEquals("偶尔读不到只是手机忙", Reach.WAITING, judge(track)?.reach)
        }
        track = track.unread(shizukuGone)
        assertEquals(Reach.BROKEN, judge(track)?.reach)
        assertEquals("又读得到了，自己恢复", Reach.WAITING, judge(track.read())?.reach)
        val hiccups = fresh.settle().unread("").read().unread("").unread("")
        assertNull("中间读到过就重新数", hiccups.loss)
    }

    @Test fun onlyARealConnectionClearsAFailedOne() {
        val failed = fresh.failed("Shizuku binder died")
        assertEquals("读得到录音情况不等于接得上", Reach.BROKEN, judge(failed.read())?.reach)
        assertEquals("读不到也不盖掉更具体的原因", failed.loss, failed.unread("a").unread("b").unread("c").loss)
        assertNull(failed.opened(bySource).loss)
        assertEquals("刚授权好，不用重开变声", Reach.WAITING, judge(fresh.notReady(shizukuGone, worked = false).read())?.reach)
    }

    @Test fun aSilentMicrophoneOutranksAnOpenChannel() {
        val blocked = judge(fresh.read(listOf(wechat)).sending(), mic = MicTrouble.BLUETOOTH)!!
        assertEquals(Reach.BROKEN, blocked.reach)
        assertEquals(listOf(Fix.BLUETOOTH, Fix.RESTART), blocked.fixes)
        assertTrue(blocked.detail, blocked.detail.contains("对方现在听不到你"))
        assertEquals("没有蓝牙就不叫人去查蓝牙", listOf(Fix.RESTART), judge(fresh.settle(), mode = InjectMode.NORMAL, mic = MicTrouble.SILENT)?.fixes)
    }

    /** T-187：引擎停着时通道是通的，但送出去的只有安静：绝不能亮绿灯，也要说清对方听到的不是原声。 */
    @Test fun aPausedVoiceNeverLooksLikeItIsBeingHeard() {
        val sending = fresh.read(listOf(wechat)).sending()
        assertEquals("对照：没停的时候是绿的", Reach.SENDING, judge(sending)?.reach)
        for (step in StrainStep.entries) {
            val said = judge(sending, strain = step)!!
            assertEquals(Reach.WAITING, said.reach)
            assertTrue("${said.detail}：要说清不是原声", "原声" in said.detail && PlainWords.isPlain(said.title + said.detail + said.brief))
            assertFalse("只有自己听时不提对方", "对方" in judge(fresh.settle(), mode = InjectMode.NORMAL, strain = step)!!.detail)
            assertNull("变声都停了就什么也不说", judge(sending, running = false, strain = step))
        }
        assertEquals("正在换：等着就好，不给按钮", emptyList<Fix>(), judge(sending, strain = StrainStep.SWITCHING)!!.fixes)
        assertEquals("停下来了：给两条路", listOf(Fix.OFFLINE, Fix.RESTART), judge(sending, strain = StrainStep.PAUSED)!!.fixes)
    }

    /** 引擎真正会报的那几句话都认得出来，别的话不误认。 */
    @Test fun recognisesWhatTheCaptureThreadReports() {
        assertEquals(MicTrouble.BLUETOOTH, MicTrouble.of(BluetoothMicGuard.STILL_SILENT_TEXT))
        assertEquals(MicTrouble.BLUETOOTH, MicTrouble.of(BluetoothMicGuard.FUSE_REASON))
        assertEquals(MicTrouble.SILENT, MicTrouble.of(InputDeadFuse.INPUT_DEAD_REASON))
        for (other in listOf(BluetoothMicGuard.RETAKE_TEXT, InputDeadFuse.ENGINE_STARVE_REASON, "输出走外放", "")) assertNull(other, MicTrouble.of(other))
        assertFalse(MicTrouble.heard(0f))
        assertTrue(MicTrouble.heard(0.01f))
    }

    /** 主动熔断写下的原因，各自配到对的按钮上。 */
    @Test fun eachFuseReasonOffersItsOwnRepair() {
        fun fixes(raw: String) = judge(fresh.failed(raw))!!.fixes
        assertEquals(listOf(Fix.BLUETOOTH, Fix.CHANNEL), fixes(BluetoothMicGuard.FUSE_REASON))
        assertEquals(listOf(Fix.RESTART), fixes(InputDeadFuse.INPUT_DEAD_REASON))
        assertEquals(listOf(Fix.MODEL), fixes(InputDeadFuse.ENGINE_STARVE_REASON))
    }

    @Test fun aFailedStartOffersARepairOnlyWhenOneFits() {
        fun fix(raw: String) = MicCheck.fixForStart(EngineStartFailure.notice(PlainWords.reason(raw)))
        assertEquals(Fix.MODEL, fix("ORT session failed"))
        assertEquals(Fix.RESTART, fix("AudioRecord init failed"))
        assertEquals(Fix.BLUETOOTH, fix(BluetoothMicGuard.FUSE_REASON))
        assertNull("缺文件要去补齐，重开没有用", fix("缺少 hubert 模型"))
        assertNull(fix("该音色缺少省电档所需的生成器"))
    }
}
