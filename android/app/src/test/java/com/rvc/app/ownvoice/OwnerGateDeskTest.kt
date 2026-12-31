/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import com.rvc.app.SameMic
import com.rvc.app.ownvoice.GateKit.FRAME
import com.rvc.app.rack.MemoryPrefs
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-220 G1 / G5：同意、开关、录、删，还有旁路线程的起停。线程是真的，锁是真的，只有模型和麦克风是假的。 */
class OwnerGateDeskTest {
    @get:Rule val tmp = TemporaryFolder()
    private val prefs = MemoryPrefs()
    private val seal = GateKit.RealSeal()
    private val vault by lazy { OwnerVault({ File(tmp.root, "owner") }, seal) }
    private var modelFile: File? = File("模型")
    private val alive = AtomicInteger()
    private val most = AtomicInteger()
    private val nets = java.util.concurrent.CopyOnWriteArrayList<GateKit.Net>()
    /** 录的时候是 1：存下来的就是第一个方向，之后说多像就是多像。 */
    @Volatile private var likeness = 1f
    @Volatile private var openFails = false

    private fun desk(centre: Float = 0.32f) = OwnerGateDesk(
        prefs, vault, { modelFile },
        open = {
            check(!openFails) { "打不开" }
            GateKit.Net(alive) { _, e -> GateKit.like(likeness, e) }.also { net ->
                nets += net
                most.accumulateAndGet(alive.get()) { a, b -> maxOf(a, b) }
            }
        },
        launch = { body -> thread(isDaemon = true) { body() } },
        rest = { Thread.sleep(1) },
        centre = centre,
    )

    private class Mic(val room: FloatArray = GateKit.room(60), val talk: FloatArray = GateKit.talk(350), val during: () -> Unit = {}) : OwnerGateDesk.Recorder {
        var used = 0
        override fun room() = room.also { used++ }
        override fun talk() = talk.also { used++; during() }
    }

    private fun until(why: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!done()) {
            assertTrue(why, System.nanoTime() < deadline)
            Thread.sleep(2)
        }
    }

    /** 同意过、录好了、模型也有。 */
    private fun ready() = desk().also {
        it.agree()
        it.refresh()
        assertSame(OwnerGateDesk.Saved, it.enroll(Mic()) { false })
    }

    @Test fun itIsOffUntilEverythingIsInPlace() {
        val desk = desk()
        assertFalse(desk.view.value.on)
        assertEquals("默认在正中间", 50, desk.view.value.sensitivity)
        assertEquals(OwnerGateDesk.Look.OFF, desk.look())
        desk.refresh()
        assertFalse("没同意", desk.turn(true))
        desk.agree()
        assertFalse("没录过", desk.turn(true))
        assertSame(OwnerGateDesk.Saved, desk.enroll(Mic()) { false })
        assertTrue(desk.turn(true))
        assertEquals(OwnerGateDesk.Look.IDLE, desk.look())
        val reopened = desk()
        assertTrue("关掉应用再开，还记得", reopened.view.value.on && reopened.view.value.agreed)
        modelFile = null
        reopened.refresh()
        assertFalse("比对文件没了就关上，不假装在过滤", reopened.view.value.on)
        modelFile = File("模型")
        val unset = desk(centre = Float.NaN)
        unset.refresh()
        assertTrue(unset.view.value.ready)
        assertFalse("没有标定过的门槛，开不了", unset.turn(true))
    }

    @Test fun withoutConsentOrTheModelTheMicrophoneIsNeverTouched() {
        val desk = desk()
        val mic = Mic()
        assertTrue((desk.enroll(mic) { false } as OwnerGateDesk.Again).why.contains("同意"))
        desk.agree()
        modelFile = null
        assertTrue((desk.enroll(mic) { false } as OwnerGateDesk.Again).why.contains("先下载"))
        modelFile = File("模型")
        openFails = true
        assertTrue(runCatching { desk.enroll(mic) { false } }.isFailure)
        assertEquals(0, mic.used)
    }

    @Test fun recordingsAreWipedWhateverHappens() {
        val desk = desk().also { it.agree() }
        val good = Mic()
        assertSame(OwnerGateDesk.Saved, desk.enroll(good) { false })
        val refused = Mic(talk = GateKit.room(350))
        assertTrue(desk.enroll(refused) { false } is OwnerGateDesk.Again)
        val interrupted = Mic(during = { error("换了麦克风") })
        assertTrue(runCatching { desk.enroll(interrupted) { false } }.isFailure)
        for (mic in listOf(good, refused)) assertTrue(mic.room.all { it == 0f } && mic.talk.all { it == 0f })
        assertTrue("中途出错，已经录到的房间也擦掉", interrupted.room.all { it == 0f })
        assertTrue("声谱也擦掉", nets.mapNotNull { it.features }.all { f -> f.all { it == 0f } })
        assertEquals("模型都关了", 0, alive.get())
    }

    @Test fun stoppingBeforeTheEndSavesNothing() {
        val desk = desk().also { it.agree() }
        val stop = AtomicBoolean()
        assertSame(OwnerGateDesk.Cancelled, desk.enroll(Mic(during = { stop.set(true) }), stop::get))
        assertFalse(vault.exists())
        assertEquals(OwnerGateDesk.Enrolled.NONE, desk.view.value.enrolled)
    }

    /** 正在算的时候点了删除：算完的那份不许再存进来。 */
    @Test fun deletingWhileRecordingWins() {
        val desk = ready()
        lateinit var mic: Mic
        var clean = false
        var empty = false
        var deleting: Thread? = null
        mic = Mic(during = {
            deleting = thread {
                clean = desk.forget()
                empty = mic.room.all { it == 0f } && mic.talk.all { it == 0f }
            }
            until("开始删") { !desk.view.value.agreed }
            assertTrue("同一时间只录一份", desk.also { it.agree() }.enroll(Mic()) { false } is OwnerGateDesk.Again)
        })
        assertSame(OwnerGateDesk.Cancelled, desk.enroll(mic) { false })
        deleting!!.join(10_000)
        assertTrue(clean)
        assertTrue("说删完的时候，录音已经擦掉了", empty)
        assertFalse(vault.exists())
        assertNull(seal.key)
    }

    /** 模型还在打开就点了停：麦克风一下都不碰。 */
    @Test fun stoppingWhileTheModelOpensNeverTouchesTheMicrophone() {
        val desk = desk().also { it.agree() }
        val mic = Mic()
        assertSame(OwnerGateDesk.Cancelled, desk.enroll(mic) { nets.isNotEmpty() })
        assertEquals("模型是开过的", 1, nets.size)
        assertEquals(0, mic.used)
        assertEquals(0, alive.get())
    }

    /** 听房间用的耳机、说话时拔了：两段也算换过。系统说不出是哪个麦克风时不冤枉。 */
    @Test fun theSameMicrophoneMustLastThroughBothRecordings() {
        val mic = SameMic()
        assertTrue(mic.still(null) && mic.still(7) && mic.still(null) && mic.still(7))
        assertFalse(mic.still(9))
        assertTrue(SameMic().still(9))
    }

    /** 重录没成：旧的那份还能用。 */
    @Test fun aFailedRetakeKeepsTheOldPrint() {
        val desk = ready()
        assertTrue(desk.enroll(Mic(talk = GateKit.room(350))) { false } is OwnerGateDesk.Again)
        assertTrue(vault.load() is OwnerVault.Ready)
        assertTrue(desk.turn(true))
    }

    @Test fun aSessionGetsALineOnlyWhileItIsOn() {
        val desk = ready()
        val seat = GateSeat()
        desk.attach(seat)
        Thread.sleep(30)
        assertNull("没开：采集线程看不到旁路，一个样本都不抄", seat.line)
        assertEquals("模型也不开", 1, nets.size)
        assertTrue(desk.turn(true))
        until("旁路起来") { seat.line != null }
        assertTrue("正在变声不能录", desk.enroll(Mic()) { false } is OwnerGateDesk.Again)
        val line = seat.line!!
        likeness = 0.05f
        val mic = GateKit.Mic(line.tap)
        val voice = GateKit.talk(1_200)
        var said = 0
        until("旁人") {
            mic.say(voice.copyOfRange(said * FRAME, (said + 1) * FRAME))
            said = (said + 1) % 1_200
            desk.look() == OwnerGateDesk.Look.OTHER
        }
        assertEquals(VerdictBoard.PRESS, line.board.look(mic.end))
        desk.detach(seat)
        assertNull("当场就摘掉", seat.line)
        until("线程收工、模型关掉") { alive.get() == 0 }
        assertEquals(OwnerGateDesk.Look.IDLE, desk.look())
    }

    /** 连着开关二十次：同一时间最多一个模型开着，最后停在哪边就是哪边。 */
    @Test fun twentyQuickSwitchesNeverRunTwoAtOnce() {
        val desk = ready()
        val seat = GateSeat()
        desk.attach(seat)
        repeat(20) { desk.turn(it % 2 == 0); if (it % 5 == 0) Thread.sleep(5) }
        until("都收工") { alive.get() == 0 && seat.line == null }
        assertTrue(desk.turn(true))
        until("最后开着") { seat.line != null }
        assertEquals(1, alive.get())
        assertEquals(1, most.get())
        desk.detach(seat)
        until("收工") { alive.get() == 0 }
    }

    /** 上一次变声收尾晚了：不能把下一次的旁路摘掉。 */
    @Test fun aLateGoodbyeDoesNotTouchTheNextSession() {
        val desk = ready()
        desk.turn(true)
        val first = GateSeat()
        val second = GateSeat()
        desk.attach(first)
        until("第一次") { first.line != null }
        desk.attach(second)
        until("第二次") { second.line != null }
        assertNull(first.line)
        desk.detach(first)
        assertNotNull(second.line)
        assertEquals(1, most.get())
        desk.detach(second)
    }

    @Test fun deletingWhileLiveStopsItAndTakesEverything() {
        val desk = ready()
        desk.turn(true)
        val seat = GateSeat()
        desk.attach(seat)
        until("开着") { seat.line != null }
        assertTrue(desk.forget())
        assertNull(seat.line)
        assertEquals("等旁路擦干净才算删完", 0, alive.get())
        assertFalse(vault.exists())
        assertNull(seal.key)
        val view = desk.view.value
        assertEquals(OwnerGateDesk.Enrolled.NONE, view.enrolled)
        assertFalse("同意也收回，下次重新问", view.on || view.agreed)
        assertFalse(desk.turn(true))
        assertFalse(desk().view.value.agreed)
    }

    @Test fun aPrintThatNoLongerOpensTurnsItselfOffAndAsksForARetake() {
        val desk = ready()
        desk.turn(true)
        seal.key = null
        val seat = GateSeat()
        desk.attach(seat)
        until("关上") { !desk.view.value.on }
        assertEquals(OwnerGateDesk.Enrolled.BROKEN, desk.view.value.enrolled)
        assertNull(seat.line)
        assertFalse("没录之前打不开", desk.turn(true))
        desk.detach(seat)
        assertSame(OwnerGateDesk.Saved, desk.enroll(Mic()) { false })
        assertTrue(desk.turn(true))
    }

    /** 模型打不开、手机太热：只是这一次不过滤，开关还开着，下一次变声再试。 */
    @Test fun troubleEndsOnlyThisSession() {
        val desk = ready()
        desk.turn(true)
        openFails = true
        val seat = GateSeat()
        desk.attach(seat)
        until("说出来") { desk.look() == OwnerGateDesk.Look.CANNOT }
        assertTrue(desk.view.value.on)
        openFails = false
        val hot = GateSeat()
        desk.attach(hot)
        until("起来") { hot.line != null }
        hot.thermal = 3
        until("太热") { desk.look() == OwnerGateDesk.Look.TOO_HOT }
        until("收工") { alive.get() == 0 && hot.line == null }
        val next = GateSeat()
        desk.attach(next)
        until("下一次照常") { next.line != null }
        desk.detach(next)
    }

    /** 旁路卡死在模型里：采集那一头照样一拍一拍往前走，播放那一头照样有声音，压着的也会自己放开。 */
    @Test fun aStuckListenerNeverHoldsUpTheVoice() {
        val stuck = CountDownLatch(1)
        val inside = CountDownLatch(1)
        val desk = OwnerGateDesk(
            prefs, vault.also { it.save(GateKit.owner()) }, { modelFile },
            open = { GateKit.Net { _, _ -> inside.countDown(); stuck.await() } },
            launch = { body -> thread(isDaemon = true) { body() } },
            rest = { Thread.sleep(1) },
            centre = 0.32f,
        )
        desk.agree()
        desk.refresh()
        assertTrue(desk.turn(true))
        val seat = GateSeat()
        desk.attach(seat)
        until("起来") { seat.line != null }
        val line = seat.line!!
        val mic = GateKit.Mic(line.tap)
        mic.say(GateKit.talk(85)) { Thread.sleep(1) }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        val from = mic.end
        line.board.hold(from, from + OwnerJudge.KEEP_SAMPLES)
        val gain = OwnerGain(seat)
        var pressed = 0
        var last = 0f
        val began = System.nanoTime()
        for (f in 0 until 1_000) {
            mic.say(GateKit.talk(1, seed = f.toLong()))
            val block = FloatArray(FRAME) { 1f }
            gain.process(block, FRAME, 1, mic.end - FRAME)
            last = block.last()
            if (last < 0.5f) pressed++
        }
        assertTrue("二十秒的声音走完，用了 ${(System.nanoTime() - began) / 1_000_000} ms", System.nanoTime() - began < 5_000_000_000L)
        assertTrue("旧判断最多管 1.2 秒：$pressed 拍", pressed in 58..63)
        assertEquals(1f, last, 0f)
        assertTrue("多出来的当场丢掉，不攒着", line.tap.overrunCount() >= 800)
        desk.detach(seat)
        assertNull("摘掉也不用等它", seat.line)
        stuck.countDown()
    }

    /** 旧的那条卡在模型里时关了又开：它后来报的错不能算到接替它的那条头上。 */
    @Test fun aReplacedListenerCannotEndTheNewOne() {
        val inside = CountDownLatch(1)
        val hold = CountDownLatch(1)
        val opened = AtomicInteger()
        vault.save(GateKit.owner())
        val desk = OwnerGateDesk(
            prefs, vault, { modelFile },
            open = {
                if (opened.getAndIncrement() > 0) GateKit.Net(alive) { _, e -> GateKit.like(1f, e) }
                else GateKit.Net(alive) { n, _ -> if (n == 2) { inside.countDown(); hold.await() }; error("第三次算不动，就该收工了") }
            },
            launch = { body -> thread(isDaemon = true) { body() } },
            rest = { Thread.sleep(1) },
            centre = 0.32f,
        )
        desk.agree()
        desk.refresh()
        assertTrue(desk.turn(true))
        val seat = GateSeat()
        desk.attach(seat)
        until("起来") { seat.line != null }
        val old = seat.line!!
        val mic = GateKit.Mic(old.tap)
        val voice = GateKit.talk(1_200)
        var said = 0
        until("第三次") {
            mic.say(voice.copyOfRange(said * FRAME, (said + 1) * FRAME))
            said = (said + 1) % 1_200
            inside.count == 0L
        }
        desk.turn(false)
        desk.turn(true)
        hold.countDown()
        until("新的起来") { seat.line != null && seat.line !== old }
        assertNull(seat.ended)
        assertEquals(OwnerGateDesk.Look.WATCHING, desk.look())
        desk.detach(seat)
    }

    @Test fun theSliderTakesEffectWithoutRestarting() {
        val desk = ready()
        desk.turn(true)
        val seat = GateSeat()
        desk.attach(seat)
        until("起来") { seat.line != null }
        val line = seat.line
        desk.lean(130)
        assertEquals(100, desk.view.value.sensitivity)
        assertEquals(100, desk().view.value.sensitivity)
        assertSame(line, seat.line)
        desk.detach(seat)
    }
}
