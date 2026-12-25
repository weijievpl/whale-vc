/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.MicCheck.Fix
import com.rvc.app.MicCheck.Reach
import com.rvc.app.inject.InjectMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 开着变声时对方听不听得见：每一种情形走一遍，重点是接通失败后不能悄悄只剩本机试听。 */
class MicCheckTest {
    private val fresh = ChannelTrack()
    private val shizukuGone = "Shizuku 没在运行，手机重启后要再启动一次"

    private fun judge(
        channel: ChannelTrack, injecting: Boolean = false, mode: InjectMode = InjectMode.SHIZUKU, onDemand: Boolean = true,
        running: Boolean = true, busy: Boolean = false, mic: MicTrouble? = null, live: List<String> = emptyList(),
    ) = MicCheck.judge(MicFacts(running, busy, mode, injecting, onDemand, channel, mic, live))

    @Test fun saysNothingUntilItKnows() {
        assertNull("没开变声", judge(fresh.opened(), injecting = true, running = false))
        assertNull("还在启动或正在打开通道", judge(fresh.opened(), busy = true))
        assertNull("自动接通还没有结果", judge(fresh))
        assertNull("读到过录音情况，但接通还没结果", judge(fresh.read()))
        assertNull("通道关着，又还没确认能按需接管，不先报喜", judge(fresh.settle()))
    }

    @Test fun anOpenChannelIsReadyAndNamesWhoIsUsingIt() {
        assertEquals(Reach.READY, judge(fresh.opened(), injecting = true)?.reach)
        val inUse = judge(fresh.opened(), injecting = true, live = listOf("com.tencent.mm", "some.app", "other.app"))!!
        assertTrue(inUse.detail, inUse.detail.startsWith("微信、其他应用正在用"))
        assertNull("一切正常时灵动岛和通知栏照旧", inUse.brief)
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
        assertEquals("关了按需接管，又把通道关上", Reach.LISTEN_ONLY, judge(fresh.read().opened().closed(), onDemand = false)?.reach)
    }

    /** 对方录完、通道自己收起来是正常的：下次一录音又会接上。 */
    @Test fun aChannelThatClosedBetweenMessagesIsStillReady() {
        assertEquals(Reach.READY, judge(fresh.read().opened().closed())?.reach)
    }

    /** 通道收着的时候 Shizuku 死了，没有别的东西会发现：靠读不到录音情况认出来。 */
    @Test fun losingShizukuWhileWaitingIsNoticed() {
        var track = fresh.read().opened().closed()
        repeat(ChannelTrack.MISSES - 1) {
            track = track.unread(shizukuGone)
            assertEquals("偶尔读不到只是手机忙", Reach.READY, judge(track)?.reach)
        }
        track = track.unread(shizukuGone)
        assertEquals(Reach.BROKEN, judge(track)?.reach)
        assertEquals("又读得到了，自己恢复", Reach.READY, judge(track.read())?.reach)
        val hiccups = fresh.settle().unread("").read().unread("").unread("")
        assertNull("中间读到过就重新数", hiccups.loss)
    }

    @Test fun onlyARealConnectionClearsAFailedOne() {
        val failed = fresh.failed("Shizuku binder died")
        assertEquals("读得到录音情况不等于接得上", Reach.BROKEN, judge(failed.read())?.reach)
        assertEquals("读不到也不盖掉更具体的原因", failed.loss, failed.unread("a").unread("b").unread("c").loss)
        assertNull(failed.opened().loss)
        assertEquals("刚授权好，不用重开变声", Reach.READY, judge(fresh.notReady(shizukuGone, worked = false).read())?.reach)
    }

    @Test fun aSilentMicrophoneOutranksAnOpenChannel() {
        val blocked = judge(fresh.opened(), injecting = true, mic = MicTrouble.BLUETOOTH)!!
        assertEquals(Reach.BROKEN, blocked.reach)
        assertEquals(listOf(Fix.BLUETOOTH, Fix.RESTART), blocked.fixes)
        assertTrue(blocked.detail, blocked.detail.contains("对方现在听不到你"))
        assertEquals("没有蓝牙就不叫人去查蓝牙", listOf(Fix.RESTART), judge(fresh.settle(), mode = InjectMode.NORMAL, mic = MicTrouble.SILENT)?.fixes)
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
