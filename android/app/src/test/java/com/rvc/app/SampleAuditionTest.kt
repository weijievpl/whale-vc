/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.SampleAudition.Stage
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 听样音的先后：同一时刻最多一个播放器；不管停在哪一步，播放器、连接、借来的声音、等着读的人，一个都不剩。
 * 网站和播放器是假的，线程、等待、断开都是真的。
 */
class SampleAuditionTest {
    private val lane: ExecutorService = Executors.newSingleThreadExecutor()
    private val main: ExecutorService = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob())

    // ---- 假的播放器 ----
    private val live = AtomicInteger()
    private val most = AtomicInteger()
    private val floor = AtomicInteger()
    private val readers = AtomicInteger()
    private val heard: MutableList<Int> = Collections.synchronizedList(ArrayList())
    private val signals: MutableList<ClipPlayer.Signals> = Collections.synchronizedList(ArrayList())
    private var clear: () -> Unit = {}
    private var closing: () -> Unit = {}

    private inner class Phone(private val tank: SampleTank, private val back: ClipPlayer.Signals) : ClipPlayer.Device {
        private var held = false
        private val reader = thread {
            readers.incrementAndGet()
            runCatching {
                val into = ByteArray(4_096)
                var at = tank.read(0L, into, 0, into.size).toLong()
                if (at > 0) back.ready()
                while (at in 1L..<tank.size) at += tank.read(at, into, 0, into.size).also { if (it < 0) return@runCatching }
            }
            readers.decrementAndGet()
        }

        init {
            most.accumulateAndGet(live.incrementAndGet(), ::maxOf)
        }

        override fun clear() {
            clear.invoke()
            held = true
            floor.incrementAndGet()
        }

        override fun start(): Int {
            heard += tank.size
            return 1_200
        }

        override fun close() {
            closing()
            tank.close()
            reader.join(10_000)
            if (held) floor.decrementAndGet()
            live.decrementAndGet()
        }
    }

    // ---- 假的网站：每个音色的样音长度不一样，听到的是谁一看便知 ----
    private val asked: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val lines = AtomicInteger()
    private val hushed = AtomicInteger()
    private var page: suspend (String) -> String = { id -> pageOf(id, "female" to 0, "female" to 12, "male" to 0) }

    /** 走到这一步时叫一下，想卡住就在里面等。 */
    private var gate: (Wire, String) -> Unit = { _, _ -> }

    private fun pageOf(id: String, vararg rows: Pair<String, Int>) = "const samples = [" + rows.joinToString(",") { (base, pitch) ->
        """{"sample_id":"s$base$pitch","pitch":$pitch,"base":"$base","kind":"speaking","audio_url":"https://s3.us-west-000.backblazeb2.com/bbvoe3/$base/$id.p$pitch.mp3"}"""
    } + "];"

    private fun sizeOf(url: String): Int = 20_000 + url.substringAfterLast('/').sumOf { it.code } + if ("/male/" in url) 5_000 else 0

    /** 一条连接：断开以后，正在等的读立刻报错。 */
    private inner class Wire(val url: String, val range: String?) {
        private val cut = CountDownLatch(1)
        private var open = true

        init {
            lines.incrementAndGet()
        }

        fun hangUp() = synchronized(this) {
            if (open) lines.decrementAndGet()
            open = false
            cut.countDown()
        }

        /** 等到有人断开。 */
        fun hold() {
            assertTrue("没有人来断开", cut.await(10, TimeUnit.SECONDS))
            throw IOException("Socket closed")
        }

        fun reply(): SampleReply {
            val size = sizeOf(url)
            val body = object : InputStream() {
                var at = 0
                override fun read(): Int = if (at++ == 0) 'I'.code else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (at > 0) gate(this@Wire, "正文")
                    if (at >= size) return -1
                    val count = minOf(len, 6_000, size - at)
                    for (i in 0 until count) b[off + i] = HEAD.getOrElse(at + i) { 0 }
                    at += count
                    return count
                }
            }
            return if (range != null) SampleReply(206, "audio/mpeg", null, "bytes 0-0/$size", 1L, { body }, ::hangUp) else SampleReply(200, "audio/mpeg", null, null, size.toLong(), { body }, ::hangUp)
        }
    }

    private val audition = SampleAudition(
        scope, Dispatchers.IO,
        page = { id ->
            asked += "网页 $id"
            page(id)
        },
        fetch = SampleFetch { url, range, cord ->
            asked += "${if (range == null) "整段" else "开头"} ${url.substringAfter("/bbvoe3/")}"
            val wire = Wire(url, range)
            cord.hold(wire::hangUp)
            try {
                gate(wire, if (range == null) "整段" else "开头")
                wire.reply()
            } catch (t: Throwable) {
                wire.hangUp()
                throw t
            }
        },
        clips = ClipPlayer(lane = { lane.execute(it) }, main = { main.execute(it) }, open = { tank, back -> signals += back; Phone(tank, back) }),
        hushOthers = { hushed.incrementAndGet() },
    )
    @After fun cleanUp() {
        scope.cancel()
        lane.shutdownNow()
        main.shutdownNow()
    }

    private fun card(id: String) = ModelScopeCatalog.ModelCard(
        "voice-models/$id", id, "voice-models", null, null, null, null, emptyList(), null,
        modelUrl = "https://voice-models.com/model/$id", source = CommunitySource.VOICE_MODELS,
    )

    private fun urlOf(id: String, base: String = "female", pitch: Int = 0) = "https://s3.us-west-000.backblazeb2.com/bbvoe3/$base/$id.p$pitch.mp3"
    private fun until(what: String, check: (SampleAudition.View) -> Boolean): SampleAudition.View = runBlocking {
        try {
            withTimeout(10_000) { audition.view.first(check) }
        } catch (e: Exception) {
            throw AssertionError("一直没有$what：${audition.view.value}", e)
        }
    }

    private fun playing(id: String) = until("放 $id") { it.card == card(id).key && it.stage == Stage.PLAYING }

    /** 停下以后什么都不剩。 */
    private fun assertNothingLeft(why: String) {
        until("停下来") { it.stage == Stage.IDLE }
        val end = System.nanoTime() + 10_000_000_000L
        while (listOf(live, floor, readers, lines).any { it.get() != 0 } && System.nanoTime() < end) Thread.sleep(2)
        assertEquals("$why：播放器、声音、等着的、连接", listOf(0, 0, 0, 0), listOf(live, floor, readers, lines).map { it.get() })
    }

    @Test fun nothingIsFetchedUntilAsked() {
        val seen = Collections.synchronizedList(ArrayList<Stage>())
        val watch = thread { runBlocking { runCatching { audition.view.first { if (seen.lastOrNull() != it.stage) seen += it.stage; it.stage == Stage.PLAYING } } } }
        Thread.sleep(50)
        assertEquals("只是看着，不联网", emptyList<String>(), asked)
        audition.toggle(card("a"))
        val view = playing("a")
        watch.join(10_000)
        assertEquals(SampleCell(SampleVoice.FEMALE_SPEAKING, SamplePitch.SAME), view.cell)
        assertEquals(listOf("网页 a", "开头 female/a.p0.mp3", "整段 female/a.p0.mp3"), asked)
        assertEquals("别的试听先停", 1, hushed.get())
        assertEquals("一步步往前走，不倒退", seen.sorted(), seen.toList())
        assertEquals(1, floor.get())
        signals.last().finished()
        assertNothingLeft("放完了")
        assertEquals(listOf(sizeOf(urlOf("a"))), heard)
        assertEquals(null, audition.view.value.note)
    }

    /** 走到哪一步都能停，停了就干净。 */
    @Test fun stoppingAtAnyStepLeavesNothingBehind() {
        for (step in listOf("网页", "开头", "整段", "正文", "放着")) {
            val there = CountDownLatch(1)
            page = { id ->
                if (step == "网页") {
                    there.countDown()
                    CompletableDeferred<Unit>().await()
                }
                pageOf(id, "female" to 0)
            }
            gate = { wire, at -> if (at == step) { there.countDown(); wire.hold() } }
            val name = "stop${step.hashCode().toUInt()}"
            val before = heard.size
            audition.toggle(card(name))
            if (step == "放着") playing(name) else assertTrue(step, there.await(10, TimeUnit.SECONDS))
            if (step == "正文") until("开始收") { it.stage >= Stage.BUFFERING }
            audition.toggle(card(name))
            assertFalse("再点一下就是停", audition.view.value.busy)
            assertNothingLeft(step)
            assertEquals("自己停的，不算没听成", null, audition.view.value.note)
            if (step != "放着" && step != "正文") assertEquals(before, heard.size)
        }
    }

    @Test fun quickSwitchingPlaysOnlyTheLastOne() {
        repeat(20) { round ->
            for (id in listOf("a$round", "b$round", "a$round")) audition.toggle(card(id))
            playing("a$round")
            assertTrue("同时最多一个", most.get() <= 1)
            assertEquals(sizeOf(urlOf("a$round")), heard.last())
        }
        audition.stop()
        audition.stop()
        assertNothingLeft("来回点")
    }

    /** 系统迟迟才答应让出声音，而人已经走了：不能突然响起来。 */
    @Test fun aLateYesDoesNotStartTheSound() {
        val asking = CountDownLatch(1)
        val yes = CountDownLatch(1)
        clear = { asking.countDown(); yes.await(10, TimeUnit.SECONDS) }
        audition.toggle(card("a"))
        assertTrue(asking.await(10, TimeUnit.SECONDS))
        audition.stop()
        yes.countDown()
        assertNothingLeft("迟到的答应")
        assertEquals(emptyList<Int>(), heard)
    }

    @Test fun ifOthersKeepTheFloorItSaysSo() {
        clear = { throw SampleAudition.NoFloor() }
        audition.toggle(card("a"))
        assertTrue(until("说明") { it.note != null }.note.orEmpty().contains("别的应用"))
        assertNothingLeft("没让")
        assertEquals(emptyList<Int>(), heard)
    }

    /** 别的应用要回声音、耳机拔了，都是播放器那头说停。旧的那一头再说什么，都不影响后来的。 */
    @Test fun anOldPlayerCannotStopTheNewOne() {
        audition.toggle(card("a"))
        playing("a")
        val old = signals.last()
        audition.toggle(card("b"))
        playing("b")
        old.finished()
        old.failed(IOException("迟到"))
        old.ready()
        lane.submit(Runnable {}).get(10, TimeUnit.SECONDS)
        main.submit(Runnable {}).get(10, TimeUnit.SECONDS)
        assertEquals(Stage.PLAYING, audition.view.value.stage)
        assertEquals(1, live.get())
        signals.last().finished()
        assertNothingLeft("新的放完")
    }

    @Test fun choosingAnotherSampleStopsAndWaitsForAPress() {
        audition.toggle(card("a"))
        playing("a")
        audition.choose(SampleVoice.MALE_SPEAKING, SamplePitch.UP)
        assertNothingLeft("换了一段")
        assertEquals("男声没有高八度，落在原调", SampleCell(SampleVoice.MALE_SPEAKING, SamplePitch.SAME), audition.view.value.cell)
        assertEquals("选了不等于放", 1, heard.size)
        asked.clear()
        audition.toggle(card("a"))
        playing("a")
        assertEquals("网页问过就不再问", listOf("开头 male/a.p0.mp3", "整段 male/a.p0.mp3"), asked)
        assertEquals(sizeOf(urlOf("a", "male")), heard.last())
        audition.choose(SampleVoice.FEMALE_SINGING, SamplePitch.SAME)
        assertEquals("没有的选不了，正在放的也不打断", Stage.PLAYING, audition.view.value.stage)
        audition.stop()
        assertNothingLeft("停")
    }

    @Test fun aPageWithoutSamplesSaysSo() {
        page = { "" }
        audition.toggle(card("a"))
        assertEquals(SampleAudition.NONE, until("说明") { it.note != null }.note)
        page = { throw IOException(VoiceModelsDesk.TOO_OFTEN) }
        audition.toggle(card("b"))
        assertEquals("对方嫌太勤，原话告诉人", VoiceModelsDesk.TOO_OFTEN, until("说明") { it.note != null && it.card == card("b").key }.note)
        assertNothingLeft("没有样音")
        assertTrue("没有就到此为止", asked.none { it.startsWith("开头") })
    }

    @Test fun aLineThatBreaksWhilePlayingStopsAtOnce() {
        val broken = CountDownLatch(1)
        gate = { _, at -> if (at == "正文") { broken.await(10, TimeUnit.SECONDS); throw IOException("Connection reset") } }
        audition.toggle(card("a"))
        playing("a")
        broken.countDown()
        assertEquals(SampleFetch.CUT, until("说明") { it.note != null }.note)
        assertNothingLeft("断了")
    }

    /** 播放器先收了场，后面的还在路上：说播放器的原因，不能说成网络不好。 */
    @Test fun whatThePlayerSaysIsNotBlamedOnTheNetwork() {
        val ends = listOf<Triple<String, String?, (ClipPlayer.Signals) -> Unit>>(
            Triple("a", null) { it.finished() },
            Triple("b", SampleFetch.UNFIT) { it.failed(null) },
            Triple("c", SampleFetch.UNFIT) { it.failed(null) },
        )
        for ((id, why, say) in ends) {
            val rest = CountDownLatch(1)
            gate = { _, at ->
                if (at == "正文") {
                    rest.await(10, TimeUnit.SECONDS)
                    if (id == "c") throw IOException("Connection reset")
                }
            }
            audition.toggle(card(id))
            playing(id)
            // 播放器的回报还排在主线程后面，剩下的字节这时候到。
            val busy = CountDownLatch(1)
            main.execute { busy.await(10, TimeUnit.SECONDS) }
            say(signals.last())
            lane.submit(Runnable {}).get(10, TimeUnit.SECONDS)
            rest.countDown()
            val end = System.nanoTime() + 10_000_000_000L
            while (lines.get() != 0 && System.nanoTime() < end) Thread.sleep(2)
            Thread.sleep(30)
            busy.countDown()
            assertNothingLeft(id)
            assertEquals(id, why, audition.view.value.note)
        }
    }

    /** 系统的报错里常带着完整地址，那是临时的，不能给人看，也不能记下来。 */
    @Test fun addressesNeverReachTheScreen() {
        gate = { wire, _ -> throw FileNotFoundException(wire.url) }
        audition.toggle(card("a"))
        assertEquals(SampleFetch.CUT, until("说明") { it.note != null }.note)
        assertNothingLeft("报错")
    }

    /** 开始变声之前要等这一声：返回的时候，喇叭真的空出来了。 */
    @Test fun quietReturnsOnlyAfterThePlayerLetGo() {
        audition.toggle(card("a"))
        playing("a")
        closing = { Thread.sleep(150) }
        runBlocking { audition.quiet() }
        assertEquals(0, live.get())
        assertEquals(0, floor.get())
        assertNothingLeft("让出来")
        runBlocking { audition.quiet() }
    }

    @Test fun whileTheVoiceIsOnItOnlyExplains() {
        audition.toggle(card("a"), refusal = "正在变声")
        assertEquals("正在变声", audition.view.value.note)
        assertNothingLeft("不能放")
        assertEquals(emptyList<String>(), asked)
        audition.toggle(card("a"))
        assertEquals("说明不会一直挂着", null, playing("a").note)
        audition.toggle(card("b"), refusal = "正在变声")
        assertNothingLeft("别的也停")
    }

    private companion object {
        val HEAD = byteArrayOf(0x49, 0x44, 0x33, 4, 0, 0, 0, 0, 0, 0x23)
    }
}
