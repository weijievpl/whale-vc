/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.EchidnaRack
import com.rvc.app.PreviewSession
import com.rvc.app.audio.OwnRack
import com.rvc.app.audio.Prosody
import com.rvc.app.audio.RackMove
import com.rvc.app.audio.Tuning
import com.rvc.app.audio.TuningLedger
import com.rvc.app.audio.VitalityDesk
import com.rvc.app.audio.VitalityPreset
import com.rvc.app.audio.calm
import com.rvc.app.nativeengine.PitchBy
import com.rvc.app.rack.MemoryPrefs
import com.rvc.app.rack.Band
import com.rvc.app.rack.BandShape
import com.rvc.app.rack.Exciter
import com.rvc.app.rack.RackPreset
import com.rvc.app.rack.RackVoice
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** T-235：存一段干声、照要的参数变一遍、看指标，手机上的设置一样都不动；和变声抢不到同一条路。 */
class McpTrialTest {
    private var desk = FakeDesk()
    private val phone get() = desk.phone
    private var grant = McpGrant(open = true, epoch = "e1", scopes = McpScope.entries.toSet())
    private val hum = SoundKit.wav(SoundKit.hum(220.0, 1.0, 16_000), 16_000)

    @Before fun fresh() = PreviewSession.resetForTest()

    @After fun tidy() {
        phone.hold = false
        desk.room.bench.drop()
        PreviewSession.resetForTest()
    }

    private fun call(name: String, args: String = "{}"): Map<*, *> {
        val tool = checkNotNull(McpTools.named(name))
        val done = tool.run(McpCall(desk, McpArgs(McpJson.read(args) as Map<*, *>), grant) { grant })
        val data = McpJson.read(McpJson.write(done.data)) as Map<*, *>
        assertEquals("回答和自己写的表对不上", emptyList<String>(), SchemaCheck.wrong(tool.card(grant.scopes)["outputSchema"] as Map<*, *>, data))
        return data
    }

    private fun refused(name: String, args: String = "{}"): McpNo = assertThrows(McpNo::class.java) { call(name, args) }
    private fun Map<*, *>.at(vararg path: Any): Any? = path.fold(this as Any?) { now, step -> if (step is Int) (now as List<*>)[step] else (now as Map<*, *>)[step] }
    private fun Any?.number() = (this as Number).toDouble()
    private fun upload(bytes: ByteArray = hum): String =
        call("wv_clip", """{"action":"upload","name":"干声","wavBase64":"${Base64.getEncoder().encodeToString(bytes)}"}""").at("clip", "clipId") as String
    private fun convert(more: String = "", clip: String = upload()) = call("wv_offline_convert", """{"clipId":"$clip"$more}""")

    /** 等到 [ready]，最多五秒。 */
    private fun until(what: String, ready: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!ready() && System.nanoTime() < end) Thread.sleep(2)
        assertTrue(what, ready())
    }

    /** 问的时候还空着，轮到它时用户刚点了开始变声：让给用户，一点都不做。 */
    @Test fun aStartPressedInBetweenGoesFirst() {
        val clip = upload()
        desk.before = { phone.starting = true }
        val no = refused("wv_offline_convert", """{"clipId":"$clip"}""")
        assertEquals(McpNo.BUSY, no.code)
        assertEquals(PhoneBusy.LIVE, no.more["holder"])
        assertEquals(0, phone.orders.size)
        desk.before = {}
        phone.starting = false
        assertEquals("用户停了以后照常", "done", convert(clip = clip)["state"])
    }

    /** 叫停了不等于停下了：用引擎的那一段真的过去，才轮到用户。 */
    @Test fun theBenchIsQuietOnlyAfterTheEngineIsDone() {
        val bench = McpBench()
        val engine = CountDownLatch(1)
        val rest = CountDownLatch(1)
        assertTrue(bench.quiet())
        val job = bench.start("小鲸") {
            engine.await()
            it.quiet = true
            rest.await()
            emptyMap()
        }
        bench.drop()
        assertTrue(job.cancel.get())
        assertFalse(bench.quiet())
        engine.countDown()
        until("剩下的只是量一量，不用等") { bench.quiet() }
        assertNull(job.await(0))
        rest.countDown()
        assertNotNull(job.await(5_000))
    }

    /** 最短的那一种换过采样率会少一个点，不能转完了又嫌它短。 */
    @Test fun theShortestClipSurvivesResampling() {
        phone.short = 1
        assertEquals("done", convert(clip = upload(SoundKit.wav(SoundKit.hum(220.0, 0.5, 16_000), 16_000)))["state"])
    }

    @Test fun aTrialIsMeasuredAndThePhoneStaysAsItWas() {
        val was = phone.tuning
        val clip = upload()
        val more = ""","tuningOverride":{"pitch":12,"formant":0.5},"rackOverride":{"preset":"near","master":true}"""
        val said = convert(more, clip)
        assertEquals("done", said["state"])
        assertEquals(was, phone.tuning)
        assertEquals(emptyList<String>(), phone.did)
        val order = phone.orders.single()
        assertEquals(listOf(12f, 0.5f, 0.3f), listOf(order.voice.pitchShift, order.voice.formantShift, order.voice.indexRate))
        assertEquals(RackPreset.NEAR.on(EchidnaRack.Params()).copy(masterEnabled = true), order.rack)
        assertEquals(12L, said.at("used", "tuning", "pitch"))
        assertEquals("假手机的「变声」是音量减半", -6.02, said.at("metrics", "rmsDbfs").number() - said.at("source", "rmsDbfs").number(), 0.03)
        assertEquals(220.0, said.at("metrics", "f0MedianHz").number(), 1.5)
        assertEquals(McpFiles.OUTPUTS + said["outputId"], said["download"])
        val made = desk.room.sandbox.outputFile(said["outputId"] as String)
        assertEquals(16_000, WavFacts.of(made).rate)
        assertEquals("搬走以后不留第二份", 0, desk.room.sandbox.workDir().list().orEmpty().size)
        assertNull("租约还回去了", PreviewSession.exclusiveHolder())
        assertEquals("同一段、同一套参数，再来一遍指标一样", said["metrics"], convert(more, clip)["metrics"])
    }

    /** T-236：十段均衡和激励也走离线这条路，手机上正用着的那台不动。 */
    @Test fun aProfessionalRackIsTriedWithoutPuttingItOn() {
        val was = phone.tuning
        val said = convert(""","rackOverride":{"master":true,"eq":{"on":true,"bands":[{"hz":100,"gainDb":2,"type":"lowshelf"},{"hz":7000,"gainDb":9}]},"exciter":{"drive":50}}""")
        val rack = phone.orders.single().rack
        assertEquals(listOf(Band(100f, 2f, 0.9f, BandShape.LOW_SHELF), Band(7_000f, 9f, 0.9f)) to Exciter(drive = 50f), rack.proBands to rack.pro?.exciter)
        assertEquals("没写就是峰", "peak", said.at("used", "rack", "eq", "bands", 1, "type"))
        assertEquals(was, phone.tuning)
    }

    /** T-236：微调、音高算法、韵律都进得了试变声，手机上一样不动。 */
    @Test fun theFinerTuningIsTriedToo() {
        call("wv_tuning_set", """{"pitchFine":3.15,"prosodyPro":{"tailLift":0.5}}""")
        val was = phone.tuning
        val said = convert(""","tuningOverride":{"pitchFine":11.35,"f0Method":"fcpe","prosodyPro":{"rangeScale":1.2,"targetRefHz":240}}""")
        val used = phone.orders.single().voice
        assertEquals(11.35f, used.pitchShift, 1e-5f)
        assertEquals(PitchBy.FCPE, used.pitchBy)
        assertEquals("没点名的用它自己记着的", Prosody(1.2f, 0.5f, 240f), used.prosody)
        assertEquals(11.35, said.at("used", "tuning", "pitchFine").number(), 0.0)
        val notes = (said["notes"] as List<*>).map { it as String }
        assertTrue("没录过音高、目标没收拢，都说一声：$notes", notes.any { "录过自己的音高" in it } && notes.any { "compressRatio 是 0" in it })
        assertEquals(was, phone.tuning)
    }

    @Test fun anotherVoiceIsTriedWithoutPuttingItOn() {
        phone.others["b"] = phone.tuning.copy(index = 0.9f, rack = EchidnaRack.Params().copy(masterEnabled = false))
        val said = convert(""","roleId":"b","tuningOverride":{"pitch":5}""")
        assertEquals("b", said.at("used", "voice", "roleId"))
        assertEquals("用的是它自己记着的那套", 0.9f, phone.orders.single().voice.indexRate, 0f)
        assertEquals("a", phone.voice?.id)
        val notes = (said["notes"] as List<*>).map { it as String }
        assertTrue(notes.any { "不能移调" in it } && notes.any { "机架总开关关着" in it })
        assertEquals(McpNo.MISSING, refused("wv_offline_convert", """{"clipId":"${upload()}","roleId":"没有"}""").code)
    }

    @Test fun aRecipeComesFirstThenTheNamedNumbers() {
        call("wv_tuning_set", """{"pitch":7,"indexRate":0.5}""")
        val code = call("wv_recipe", """{"action":"export"}""")["code"]
        call("wv_tuning_set", """{"pitch":0,"indexRate":0.1}""")
        convert(""","recipeCode":"$code","tuningOverride":{"indexRate":0.8}""")
        val used = phone.orders.single().voice
        assertEquals(listOf(7f, 0.8f), listOf(used.pitchShift, used.indexRate))
        assertEquals(0, phone.tuning.pitch)
        for (bad in listOf(""","recipeCode":"WV1.坏的"""", ""","rackOverride":{"scene":"m2f"}""", ""","tuningOverride":{}""", ""","tuningOverride":{"pich":3}""", ""","路径":"/sdcard"""")) {
            assertEquals(bad, McpNo.ARGUMENT, refused("wv_offline_convert", """{"clipId":"${desk.room.sandbox.clips()[0].id}"$bad}""").code)
        }
        assertEquals("看不懂的一次都没跑", 1, phone.orders.size)
    }

    /** 声音这条路同一时刻只给一家，用的是应用里那一份真的租约。 */
    @Test fun whoeverHoldsTheVoicePathIsNotPushedAside() {
        val clip = upload()
        fun holder() = refused("wv_offline_convert", """{"clipId":"$clip"}""").also { assertEquals(McpNo.BUSY, it.code) }.more["holder"]
        checkNotNull(PreviewSession.acquireExclusiveLease(PreviewSession.OFFLINE_HOLDER)).use { assertEquals("convert", holder()) }
        checkNotNull(PreviewSession.acquireExclusiveLease(PreviewSession.FITTING_HOLDER)).use { assertEquals("fitting", holder()) }
        val live = PreviewSession.begin()
        assertEquals("live", holder())
        assertTrue("变声还在继续", PreviewSession.isOwner(live))
        PreviewSession.endIfOwner(live) {}
        assertEquals(0, phone.orders.size)
        assertEquals("done", convert(clip = clip)["state"])
    }

    @Test fun aSlowTrialAnswersWithItsNumberAndHoldsThePath() {
        desk = FakeDesk(patienceMs = 20)
        phone.hold = true
        val clip = upload()
        val begun = convert(clip = clip)
        assertEquals("running", begun["state"])
        assertNull(begun["outputId"])
        until("跑起来了") { phone.orders.size == 1 }
        assertEquals("trial", refused("wv_offline_convert", """{"clipId":"$clip"}""").more["holder"])
        assertNull("这时候开不了变声", PreviewSession.beginIfNoDiag())
        phone.hold = false
        val job = begun["jobId"]
        until("做完了") { call("wv_offline_convert", """{"jobId":"$job"}""")["state"] == "done" }
        val said = call("wv_offline_convert", """{"jobId":"$job"}""")
        assertEquals("再问一遍还是那一份，不重跑", said, call("wv_offline_convert", """{"jobId":"$job"}"""))
        assertEquals(1, phone.orders.size)
        assertNotNull(desk.room.sandbox.outputFile(said["outputId"] as String))
        assertNotNull(PreviewSession.beginIfNoDiag())
        assertEquals(McpNo.MISSING, refused("wv_offline_convert", """{"jobId":"j_没有这个"}""").code)
    }

    /** 急停、自己取消、用户要开始变声，走的都是同一个「停下」：路让出来，也不留结果。 */
    @Test fun aTrialStepsAsideWhenTold() {
        desk = FakeDesk(patienceMs = 20)
        val clip = upload()
        val ways: List<(Any?) -> Unit> = listOf({ call(McpTools.STOP) }, { desk.room.bench.drop() }, { job -> runCatching { call("wv_offline_convert", """{"jobId":"$job","cancel":true}""") } })
        for (stop in ways) {
            phone.hold = true
            val job = convert(clip = clip)["jobId"]
            until("占上了") { PreviewSession.exclusiveHolder() == PreviewSession.AI_HOLDER }
            stop(job)
            until("让出来了") { PreviewSession.exclusiveHolder() == null }
            until("说得出是停下的") { runCatching { call("wv_offline_convert", """{"jobId":"$job"}""") }.exceptionOrNull().let { it is McpNo && it.code == McpNo.CLOSED } }
        }
        assertEquals("没有结果留下来", 0, java.io.File(desk.home, "mcp_sandbox/outputs").list().orEmpty().size)
    }

    @Test fun nothingWithoutItsPermission() {
        val clip = upload()
        grant = grant.copy(scopes = McpScope.FIRST)
        for (name in listOf("wv_clip", "wv_offline_convert", "wv_profile")) assertFalse(name, checkNotNull(McpTools.named(name)).seenWith(grant.scopes))
        grant = grant.copy(scopes = setOf(McpScope.PROFILE_WRITE))
        assertEquals(McpNo.DENIED, refused("wv_offline_convert", """{"clipId":"$clip"}""").code)
        assertEquals(0, phone.orders.size)
    }

    @Test fun clipsThatMakeNoSenseAreRefused() {
        for (bad in listOf(
            """{"action":"upload"}""", """{"action":"upload","wavBase64":"不是"}""", """{"action":"upload","wavBase64":""}""", """{"action":"upload","wavBase64":"UklGRg=="}""",
            """{"action":"delete"}""", """{"action":"wipe"}""", "{}",
        )) assertEquals(bad, McpNo.ARGUMENT, refused("wv_clip", bad).code)
        for (id in listOf("../../../databases/x", "c_0000000000000000")) {
            assertEquals(McpNo.MISSING, refused("wv_clip", """{"action":"delete","clipId":"$id"}""").code)
            assertEquals(McpNo.MISSING, refused("wv_offline_convert", """{"clipId":"$id"}""").code)
        }
        assertEquals(emptyList<Any?>(), call("wv_clip", """{"action":"list"}""")["clips"])
        val id = upload()
        assertEquals(id, call("wv_clip", """{"action":"delete","clipId":"$id"}""").at("clip", "clipId"))
    }

    /** 收到一半用户按了断开：这一段不留。 */
    @Test fun aClipThatArrivesTooLateIsDropped() {
        val old = grant
        val tool = checkNotNull(McpTools.named("wv_clip"))
        val args = McpArgs(mapOf("action" to "upload", "wavBase64" to Base64.getEncoder().encodeToString(hum)))
        grant = grant.copy(epoch = "e2")
        assertEquals(McpNo.CLOSED, assertThrows(McpNo::class.java) { tool.run(McpCall(desk, args, old) { grant }) }.code)
        assertEquals(0, desk.room.sandbox.clips().size)
    }

    /** 试听里算出来的那一套，和在手机上真的换档得到的要一样；换档用的是应用里那一份真的台账。 */
    @Test fun whatATrialWearsIsWhatThePhoneWouldWear() {
        val ledger = TuningLedger(MemoryPrefs())
        val body = object : VitalityDesk.Body {
            var held = Tuning(5, 0.3f, 0.33f, 1f, 0.4f, RackPreset.NEAR.on(EchidnaRack.Params()).copy(masterEnabled = true), vitality = 0)
            override val voice = RackVoice("a", setOf("a0"))
            override val own: OwnRack? = null
            override val lasting = false
            override fun now() = held
            override fun save(rack: RackMove) = Unit
            override fun wear(t: Tuning, rack: RackMove) {
                held = t
            }
        }
        val real = VitalityDesk(ledger, body)
        val fake = FakePhone()
        val live = object : McpPhone by fake {
            override fun now() = fake.now().copy(tuning = body.held)
            override fun tune(next: Tuning, pitchPicked: Boolean) {
                body.held = next
            }

            override fun vitality(preset: VitalityPreset?) = if (preset == null) real.close() else real.pick(preset)
            override fun vitality(strength: Int) {
                real.drag(strength)
                real.settle()
            }
        }
        for (asked in listOf(
            """{"pitch":7}""", """{"vitality":{"preset":"girl"}}""", """{"vitality":{"strength":45}}""", """{"vitality":{"preset":"sassy","strength":30},"formant":0.3,"pitch":9}""",
            """{"vitality":{"preset":"girl"},"indexRate":0.7}""", """{"vitality":{"strength":0}}""", """{"vitality":{"preset":"sassy"}}""", """{"vitality":{"preset":"off"},"protect":0.1}""", """{"vitality":{"preset":"off"}}""",
        )) {
            val ask = TuningAsk.of(McpArgs(McpJson.read(asked) as Map<*, *>))
            val bare = (ledger.worn("a")?.without(body.held, null)?.tuning ?: body.held).calm()
            val expected = ask.over(body.held, bare)
            ask.on(live)
            assertEquals(asked, expected, body.held)
        }
    }
}
