/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.EchidnaRack
import com.rvc.app.nativeengine.PitchBy
import com.rvc.app.VoiceParamText
import com.rvc.app.rack.MemoryPrefs
import com.rvc.app.rack.AirTouch
import com.rvc.app.rack.RackDesk
import com.rvc.app.rack.RackNote
import com.rvc.app.rack.RackPreset
import com.rvc.app.rack.RackVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-217：三档连同共振峰、机架一起换，一起撤；换音色、重启、写到一半被杀都不串。机架用真的那一台。 */
class VitalityDeskTest {
    private val a = RackVoice("a", setOf("a0"))
    private val b = RackVoice("b", setOf("b0"))

    /** 手机：偏好和机架文件跨次留着。 */
    private class Phone {
        val prefs = MemoryPrefs()
        var racks: Map<String, RackNote> = emptyMap()

        /** false = 写机架文件之前应用就没了。 */
        var rackWrites = true

        /** 不是 null：机架文件排着队写，一次写一个。 */
        var queue: MutableList<() -> Unit>? = null
        fun app(voice: RackVoice) = App(this).also { it.open(voice) }
    }

    /** 开一次应用。和视图模型同一个次序：先存参数，再换机架，机架存上了才销账。 */
    private class App(private val phone: Phone) : VitalityDesk.Body {
        val ledger = TuningLedger(phone.prefs)
        val rack = RackDesk(phone.prefs, null) { notes, done ->
            val upTo = ledger.revision
            val write = {
                val ok = ledger.before { phone.rackWrites.also { if (it) phone.racks = notes } }
                if (ok) ledger.landed(upTo)
                done(ok)
            }
            phone.queue?.add(write) ?: write()
        }.also { it.load(phone.racks) }
        val desk = VitalityDesk(ledger, this)
        override var voice: RackVoice? = null
        private var held = Tuning(12, 0.3f, 0.33f, 1f, 0f, EchidnaRack.Params(), vitality = 0)

        /** 交给引擎几次。 */
        var published = 0

        override fun now() = held.copy(rack = rack.view.value.settled)
        override val own get() = rack.own?.let { OwnRack(it.before) }
        override val lasting get() = rack.view.value.remember

        override fun wear(t: Tuning, rack: RackMove) {
            held = t
            save(rack)
            published++
            move(rack)
        }

        fun open(next: RackVoice) {
            voice = next
            rack.open(next)
            val kept = ledger.load(next.id, next.weights)
            held = held.copy(formant = kept.formant, formantExact = kept.exact, vitality = kept.vitality, pro = kept.pro)
            ledger.unfinished(next.id)?.let(::move)
        }

        fun formant(st: Float) {
            held = held.copy(formant = st)
            save(RackMove.Keep)
        }

        /** 「为此音色记住」。 */
        fun remember(on: Boolean) {
            if (on) desk.keep()
            rack.setRemember(on)
        }

        override fun save(rack: RackMove) = phone.prefs.edit().also { ledger.save(it, voice!!.id, now(), rack) }.apply()

        private fun move(move: RackMove) = when (move) {
            RackMove.Keep -> Unit
            RackMove.Follow -> rack.follow()
            is RackMove.Wear -> rack.wear(move.rack, move.before)
        }

        val picked: VitalityPreset? get() = desk.preset(voice?.id, now().vitality ?: 0)
    }

    private fun EchidnaRack.Params.bass(db: Float) = copy(eqOn = true, eqGains = listOf(db) + eqGains.drop(1))

    private fun App.wears(preset: VitalityPreset) {
        val now = now()
        assertEquals(preset.formant, now.formant, 1e-6f)
        assertTrue(now.formantExact)
        assertEquals(preset.strength, now.vitality)
        assertEquals(preset, picked)
        val rack = rack.view.value
        assertTrue(rack.own)
        when (preset) {
            VitalityPreset.SASSY -> assertEquals(RackPreset.CLEAR, RackPreset.matching(rack.settled))
            VitalityPreset.GIRL -> assertEquals("贴耳，再加一点气声", AirTouch.SOFT.on(RackPreset.NEAR.on(rack.settled)).split(), rack.settled)
        }
    }

    /** T-236：AI 加的起伏和收拢不会叠在用户点的那一档上；别的细处（微调、音高算法）不归这一档管。 */
    @Test fun aPresetNeverStacksOnWhatAiAdded() {
        val phone = Phone()
        val app = phone.app(a)
        val pro = VoicePro(cents = -35, pitchBy = PitchBy.FCPE, prosody = Prosody(rangeScale = 1.8f, tailLift = 1f))
        app.wear(app.now().copy(pro = pro), RackMove.Keep)
        assertEquals("换了别的音色再回来还在", pro, app.also { it.open(b) }.also { assertEquals(VoicePro.NONE, it.now().pro) }.also { it.open(a) }.now().pro)
        assertEquals("重开应用也在", pro, phone.app(a).now().pro)
        app.desk.pick(VitalityPreset.GIRL)
        app.wears(VitalityPreset.GIRL)
        assertEquals(pro.copy(prosody = Prosody.PLAIN), app.now().pro)
        app.desk.close()
        assertEquals("关掉就是关掉，不把原来的放回来", pro.copy(prosody = Prosody.PLAIN), app.now().pro)

        app.wear(app.now().copy(pro = pro), RackMove.Keep)
        app.desk.close()
        assertEquals("没有套着哪一档，点关闭也清掉", Prosody.PLAIN, app.now().pro.prosody)
    }

    /** 同一个名字换了模型：给原来那个调的细处作废；后来才调的留着。 */
    @Test fun anotherModelUnderTheSameNameDropsWhatCameWithTheSet() {
        for (later in listOf(false, true)) {
            val phone = Phone()
            val app = phone.app(a)
            app.desk.pick(VitalityPreset.SASSY)
            val mine = VoicePro(prosody = Prosody(tailLift = -1f))
            if (later) app.wear(app.now().copy(pro = mine), RackMove.Keep)
            assertEquals(if (later) mine else VoicePro.NONE, phone.app(RackVoice("a", setOf("别的"))).now().pro)
        }
    }

    @Test fun onePressMovesAllThreeAndCloseBringsThemBack() {
        assertEquals(listOf(50 to 0.55f, 80 to 0.85f), VitalityPreset.entries.map { it.strength to it.formant })
        val app = Phone().app(a)
        app.rack.edit { it.bass(4f) }
        app.formant(0.3f)
        val before = app.now()
        val was = app.published
        app.desk.pick(VitalityPreset.SASSY)
        app.wears(VitalityPreset.SASSY)
        assertEquals("引擎只收到一次", was + 1, app.published)
        app.desk.close()
        assertEquals("连补偿方式也还原", before, app.now())
        assertNull(app.picked)
        app.desk.close()
        assertEquals("再点一次关闭什么也不发生", was + 2, app.published)
    }

    @Test fun aHundredSwitchesDoNotDrift() {
        val phone = Phone()
        val app = phone.app(a)
        app.rack.edit { it.bass(-3f).copy(compOn = true, compRatio = 2.2f) }
        app.formant(-0.17f)
        val before = app.now()
        val saved = phone.racks
        repeat(100) { app.desk.pick(VitalityPreset.entries[it % 2]) }
        app.wears(VitalityPreset.GIRL)
        app.desk.close()
        assertEquals(before, app.now())
        assertEquals("记在手机里的机架也一样", saved, phone.racks)
        repeat(50) {
            val next = phone.app(a)
            next.desk.pick(VitalityPreset.entries[it % 2])
            phone.app(a).wears(VitalityPreset.entries[it % 2])
        }
        val last = phone.app(a)
        last.desk.close()
        assertEquals("每次都重启也不漂", before, last.now())
    }

    @Test fun aVoiceWithoutItsOwnRackGoesBackToFollowingTheDefault() {
        val phone = Phone()
        val app = phone.app(a)
        val plain = app.now()
        app.desk.pick(VitalityPreset.SASSY)
        app.desk.pick(VitalityPreset.GIRL)
        app.desk.close()
        assertEquals(plain, app.now())
        assertFalse("没有给它留下一份自己的机架", app.rack.view.value.own)
        assertTrue(phone.racks.isEmpty())
    }

    @Test fun whatYouMovedYourselfStaysYours() {
        val app = Phone().app(a)
        app.rack.edit { it.bass(2f) }
        val rack = app.now().rack
        app.desk.pick(VitalityPreset.SASSY)
        app.formant(0.71f)
        app.desk.close()
        assertEquals("亲手调过的共振峰留着", 0.71f, app.now().formant, 0f)
        assertTrue("听到的就是它，补偿不会突然加回来", app.now().formantExact)
        assertEquals("没动过的机架照样还原", rack, app.now().rack)

        app.desk.pick(VitalityPreset.GIRL)
        assertEquals("再点一档就交回去", 0.85f, app.now().formant, 0f)
        app.rack.edit { it.bass(-6f) }
        val mine = app.now().rack
        app.desk.close()
        assertEquals("这次动的是机架：机架留着", mine, app.now().rack)
        assertEquals("共振峰还原", 0.71f, app.now().formant, 0f)
    }

    /** 噪声门和收麦滤低频跟着房间走：中途调过，撤的时候不倒回去，也不算动过机架。 */
    @Test fun theMicrophoneSideFollowsTheRoom() {
        val app = Phone().app(a)
        val bare = app.now().rack
        app.desk.pick(VitalityPreset.SASSY)
        app.rack.edit { it.copy(gateOn = true, gateThresholdDb = -41f) }
        app.desk.close()
        assertEquals(bare.copy(gateOn = true, gateThresholdDb = -41f), app.now().rack)
    }

    @Test fun draggingMovesOnlyTheStrength() {
        val app = Phone().app(a)
        app.desk.pick(VitalityPreset.SASSY)
        val worn = app.now()
        app.desk.drag(63)
        app.desk.settle()
        assertEquals(worn.copy(vitality = 63), app.now())
        assertNull("不在档位上：自定义", app.picked)
        app.desk.drag(50)
        assertEquals("拖回来又是它", VitalityPreset.SASSY, app.picked)
        app.desk.drag(400)
        assertEquals(100, app.now().vitality)
        app.desk.drag(0)
        assertEquals("没松手先不撤", 0.55f, app.now().formant, 0f)
        app.desk.settle()
        assertEquals("拖到底等于关闭", 0f, app.now().formant, 0f)
        assertFalse(app.rack.view.value.own)

        app.desk.drag(40)
        assertEquals("从关闭拖起：共振峰和机架都不动", 0f, app.now().formant, 0f)
        assertFalse(app.now().formantExact || app.rack.view.value.own)
        app.desk.close()
        assertEquals(0, app.now().vitality)
    }

    @Test fun everyVoiceKeepsItsOwnThroughSwitchesAndRestarts() {
        val phone = Phone()
        val app = phone.app(a)
        app.desk.pick(VitalityPreset.GIRL)
        app.open(b)
        assertEquals("别的音色一样都没动", listOf(0f, 0, false), listOf(app.now().formant, app.now().vitality, app.rack.view.value.own))
        app.desk.pick(VitalityPreset.SASSY)
        repeat(3) {
            app.open(a)
            app.wears(VitalityPreset.GIRL)
            app.open(b)
            app.wears(VitalityPreset.SASSY)
        }
        val again = phone.app(a)
        again.wears(VitalityPreset.GIRL)
        again.desk.close()
        again.open(b)
        again.wears(VitalityPreset.SASSY)
        assertEquals("存的是百分之一半音", "0.55", phone.prefs.getString("rvc_par_b_${VoiceParamText.FORMANT_KEY}", null))
    }

    @Test fun anotherModelUnderTheSameNameIsNotDressed() {
        val phone = Phone()
        phone.app(a).also { it.formant(0.2f) }.desk.pick(VitalityPreset.GIRL)
        val next = phone.app(a.copy(weights = setOf("other")))
        assertEquals("回到套之前", listOf(0.2f, false, 0), next.now().let { listOf(it.formant, it.formantExact, it.vitality) })
        assertNull(next.ledger.worn("a"))
        assertFalse(next.rack.view.value.own)
        phone.app(b).also { it.desk.pick(VitalityPreset.SASSY) }
        phone.app(b.copy(weights = setOf("b0", "b1"))).wears(VitalityPreset.SASSY)
    }

    /** 参数和机架在两个文件里。中间被杀，下次打开要么都是新的，要么都是旧的。 */
    @Test fun dyingBetweenTheTwoFilesIsFinishedNextTime() {
        val phone = Phone()
        phone.app(a).rack.edit { it.bass(5f) }
        val before = phone.app(a).now()
        phone.rackWrites = false
        phone.app(a).desk.pick(VitalityPreset.GIRL)
        assertEquals("前提：机架文件还是旧的", before.rack, phone.racks.getValue("a").rack)
        phone.rackWrites = true
        phone.app(a).wears(VitalityPreset.GIRL)
        phone.app(a).wears(VitalityPreset.GIRL)

        phone.rackWrites = false
        phone.app(a).desk.close()
        phone.rackWrites = true
        assertEquals(before, phone.app(a).now())
        // 补上以后就清账了：再改机架，重启不会被旧账盖掉。
        phone.app(a).rack.edit { it.bass(-2f) }
        assertEquals(-2f, phone.app(a).now().rack.eqGains[0], 0f)

        phone.app(b)
        phone.rackWrites = false
        val app = phone.app(b).also { it.desk.pick(VitalityPreset.SASSY) }
        app.desk.close()
        phone.rackWrites = true
        assertFalse("本来就跟着默认走的，还是跟着默认走", phone.app(b).rack.view.value.own)
    }

    @Test fun withoutRememberingItLastsUntilTheAppCloses() {
        val phone = Phone()
        val app = phone.app(a)
        app.formant(0.4f)
        val before = app.now()
        app.remember(false)
        app.desk.pick(VitalityPreset.GIRL)
        app.open(b)
        app.open(a)
        app.wears(VitalityPreset.GIRL)
        assertEquals("重启就没了", before, phone.app(a).now())
        app.desk.close()
        assertEquals("这次开着时也撤得掉", before, app.now())
        // 没有模型摘要的，认不出换没换过，同样只用到关掉应用。
        val unknown = RackVoice("u", emptySet())
        phone.app(unknown).desk.pick(VitalityPreset.SASSY)
        assertEquals(0, phone.app(unknown).now().vitality)
    }

    /** 关着「记住」撤掉的、换掉的，重启都不算；手机里记着的那一整套还是好好的。 */
    @Test fun notRememberingLeavesTheSavedSetWhole() {
        val phone = Phone()
        val app = phone.app(a)
        app.rack.edit { it.bass(3f) }
        val bare = app.now()
        app.desk.pick(VitalityPreset.GIRL)
        app.remember(false)
        app.desk.close()
        assertEquals("这次里撤干净了", bare, app.now())
        phone.app(a).wears(VitalityPreset.GIRL)
        app.desk.pick(VitalityPreset.SASSY)
        app.rack.edit { it.bass(-6f) }
        app.formant(0.2f)
        app.desk.close()
        assertEquals("亲手动过的两样留着", listOf(0.2f, -6f), listOf(app.now().formant, app.now().rack.eqGains[0]))
        val again = phone.app(a)
        again.wears(VitalityPreset.GIRL)
        again.desk.close()
        assertEquals(bare, again.now())

        // 本来跟着默认走的，关着「记住」也撤得回默认。
        val other = phone.app(b)
        val plain = other.now()
        other.desk.pick(VitalityPreset.GIRL)
        other.remember(false)
        other.desk.close()
        assertEquals(plain, other.now())
        phone.app(b).wears(VitalityPreset.GIRL)
        other.remember(true)
        assertFalse("记的是「跟着默认走」，不是一份一样的", other.rack.view.value.own)
        assertEquals(plain, phone.app(b).now())
        assertFalse(phone.app(b).rack.view.value.own)
    }

    /** 先套上、后打开「记住」：共振峰、活力、机架和退路一起记。 */
    @Test fun turningRememberOnKeepsTheWholeSet() {
        val phone = Phone()
        val app = phone.app(a)
        app.formant(0.3f)
        val bare = app.now()
        app.remember(false)
        app.desk.pick(VitalityPreset.GIRL)
        app.remember(true)
        val again = phone.app(a)
        again.wears(VitalityPreset.GIRL)
        again.desk.close()
        assertEquals(bare, again.now())
        assertFalse(again.rack.view.value.own)
        // 拨来拨去、什么都没套过：什么也不发生。
        again.remember(false)
        again.remember(true)
        assertEquals(bare, phone.app(a).now())
    }

    /** 套之前就开着「去闷」：撤回去以后，关掉它还能回到更早的那一台。 */
    @Test fun theWayOutOfClearSurvivesAPreset() {
        val phone = Phone()
        val app = phone.app(a)
        app.rack.edit { it.bass(5f) }
        val mine = app.now().rack
        app.rack.clear(true)
        val clear = app.now().rack
        app.desk.pick(VitalityPreset.GIRL)
        val again = phone.app(a)
        phone.rackWrites = false
        again.desk.close()
        phone.rackWrites = true
        val last = phone.app(a)
        assertEquals(clear, last.now().rack)
        last.rack.clear(false)
        assertEquals("中间还被杀过一次", mine, last.now().rack)
    }

    /** 两个音色都欠着账，机架文件排着队写：先写完的那一次，只能划掉它自己带着的。 */
    @Test fun oneSaveOnlySettlesWhatItCarried() {
        val phone = Phone()
        phone.rackWrites = false
        phone.app(a).desk.pick(VitalityPreset.GIRL)
        phone.app(b).desk.pick(VitalityPreset.SASSY)
        phone.rackWrites = true
        val queue = ArrayList<() -> Unit>()
        phone.queue = queue
        val app = phone.app(a)
        app.open(b)
        assertEquals("前提：排着两次", 2, queue.size)
        val earliest: () -> Unit = queue[0]
        earliest()
        assertEquals(setOf("a"), phone.racks.keys)
        phone.queue = null
        phone.app(b).wears(VitalityPreset.SASSY)
        phone.app(a).wears(VitalityPreset.GIRL)
    }

    /** 手机存不进偏好了：机架文件也不许先走一步。 */
    @Test fun theRackNeverGetsAheadOfTheRest() {
        val phone = Phone()
        val app = phone.app(a)
        app.rack.edit { it.bass(1f) }
        val saved = phone.racks
        phone.prefs.failWrites = true
        app.desk.pick(VitalityPreset.GIRL)
        assertEquals(saved, phone.racks)
        assertTrue("界面上看得到没存上", app.rack.view.value.unsaved)
        phone.prefs.failWrites = false
        assertNull(phone.app(a).picked)
    }

    @Test fun deletingAVoiceLeavesNothingWorn() {
        val phone = Phone()
        val app = phone.app(a)
        app.desk.pick(VitalityPreset.GIRL)
        app.rack.forget("a")
        app.ledger.forget("a")
        assertTrue(phone.prefs.all.keys.none { it.startsWith("rvc_par_a_") && (it.endsWith("worn") || it.endsWith("rackdue") || it.endsWith("vitality")) })
        assertEquals("装回同名的从头开始", listOf(0f, 0, false), phone.app(a).now().let { listOf(it.formant, it.vitality, it.formantExact) })
    }

    @Test fun aBrokenRecordOnlyLosesTheWayBack() {
        val phone = Phone()
        phone.app(a).desk.pick(VitalityPreset.GIRL)
        phone.prefs.edit().putString("rvc_par_a_worn", "{\"v\":1,\"by\":").apply()
        val app = phone.app(a)
        assertEquals(listOf(0.85f, 80), listOf(app.now().formant, app.now().vitality))
        assertNull(app.picked)
        app.desk.close()
        assertEquals("关闭照样关得掉", 0, app.now().vitality)
    }

    @Test fun theCardSaysWhatIsGoingOn() {
        fun look(strength: Int, preset: VitalityPreset? = null, verdict: VitalityPlan.Verdict = VitalityPlan.Verdict.READY) = VitalityLook(strength, preset, verdict)
        assertEquals(listOf(0, 1, 2, -1), listOf(look(0), look(50, VitalityPreset.SASSY), look(80, VitalityPreset.GIRL), look(63)).map { it.tab })
        assertEquals(listOf("关闭", "飒爽御姐", "活力少女", "自定义"), listOf(look(0), look(50, VitalityPreset.SASSY), look(80, VitalityPreset.GIRL), look(63)).map { it.title })
        assertEquals("80% · 起伏 ×1.45", look(80).value)
        assertTrue("5 秒快标" in look(50, verdict = VitalityPlan.Verdict.NO_PROFILE).note)
        assertTrue("先对准移调" in look(50, verdict = VitalityPlan.Verdict.MISALIGNED).note)
        assertTrue("不能移调" in look(50).copy(pitched = false).note)
    }
}
