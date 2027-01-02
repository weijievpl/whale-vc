/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.audio

import com.rvc.app.EchidnaRack
import com.rvc.app.rack.AirTouch
import com.rvc.app.rack.MemoryPrefs
import com.rvc.app.rack.PostRack
import com.rvc.app.rack.RackDesk
import com.rvc.app.rack.RackNote
import com.rvc.app.rack.RackPreset
import com.rvc.app.rack.RackVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-219 / W1：分享、粘贴、对照、一下换整套、一下撤回。机架和账本都用真的，中途换音色、改设置、被杀都不会只换一半。 */
class RecipeDeskTest {
    private val a = RackVoice("a", setOf("a0"))
    private val b = RackVoice("b", setOf("b0"))

    /** +12、共振峰 +0.85、50%、0.33、40%、活力 80%、甜美贴耳 + 轻柔气声。 */
    private val girl = "WV1.AAxVADIhKFABAgIJ0N4A"

    private class Phone {
        /** 机架总开关开着；收麦时默认滤低频。 */
        val prefs = MemoryPrefs().also { it.edit().putBoolean("rack_enabled", true).apply() }
        var racks: Map<String, RackNote> = emptyMap()

        /** 音调、音色度、辅音保护、音量比，按音色存着的。 */
        val params = HashMap<String, Tuning>()

        /** false = 写机架文件之前应用就没了。 */
        var rackWrites = true
        fun app(voice: RackVoice) = App(this).also { it.open(voice) }
    }

    /** 开一次应用，次序和视图模型一样。 */
    private class App(private val phone: Phone) : VitalityDesk.Body, RecipeDesk.Phone {
        val ledger = TuningLedger(phone.prefs)
        val rack = RackDesk(phone.prefs, null) { notes, done ->
            val upTo = ledger.revision
            val ok = ledger.before { phone.rackWrites.also { if (it) phone.racks = notes } }
            if (ok) ledger.landed(upTo)
            done(ok)
        }.also { it.load(phone.racks) }
        val vitality = VitalityDesk(ledger, this)
        val desk = RecipeDesk(ledger, this, this)
        val look get() = desk.look.value
        override var voice: RackVoice? = null
        override var reach = RecipeReach()
        override var picked = false
        private var held = START

        /** 交给引擎几次。 */
        var published = 0

        override fun now() = held.copy(rack = rack.view.value.settled)
        override val own get() = rack.own?.let { OwnRack(it.before) }
        override val lasting get() = rack.view.value.let { it.remember && it.known }

        override fun wear(t: Tuning, rack: RackMove) {
            held = t
            save(if (lasting) rack else RackMove.Keep)
            published++
            move(rack)
        }

        override fun save(rack: RackMove) {
            val id = voice!!.id
            if (ledger.trial(id) == null) phone.params[id] = held
            phone.prefs.edit().also { ledger.save(it, id, now(), rack) }.apply()
        }

        fun open(next: RackVoice) {
            voice = next
            rack.open(next)
            val kept = ledger.load(next.id, next.weights)
            held = (ledger.trial(next.id) ?: phone.params[next.id] ?: START).copy(formant = kept.formant, formantExact = kept.exact, vitality = kept.vitality)
            ledger.unfinished(next.id)?.let(::move)
            desk.turned()
        }

        /** 用户自己动了旋钮。 */
        fun turn(change: (Tuning) -> Tuning) {
            held = change(held)
            save(RackMove.Keep)
        }

        private fun move(move: RackMove) = when (move) {
            RackMove.Keep -> Unit
            RackMove.Follow -> rack.follow()
            is RackMove.Wear -> rack.wear(move.rack, move.before)
        }
    }

    private fun App.use(code: String) {
        desk.paste()
        desk.check(code)
        desk.apply()
    }

    private fun App.wearsGirl() {
        val now = now()
        assertEquals(listOf<Any?>(12, 0.5f, 0.33f, 0.4f, 0.85f, true, 80), listOf(now.pitch, now.index, now.protect, now.rms, now.formant, now.formantExact, now.vitality))
        assertEquals(PostRack.of(AirTouch.SOFT.on(RackPreset.NEAR.on(EchidnaRack.Params()))), PostRack.of(now.rack))
    }

    private fun App.row(name: String) = look.rows.single { it.name == name }

    @Test fun aSharedTuningArrivesWholeAndLeavesTheMicrophoneAlone() {
        val from = Phone().app(a)
        from.vitality.pick(VitalityPreset.GIRL)
        from.turn { it.copy(pitch = 12, index = 0.5f, protect = 0.33f, rms = 0.4f) }
        from.rack.edit { it.copy(gateOn = true, gateThresholdDb = -33f) }
        from.desk.share()
        assertEquals("和对拍的那一条一样，噪声门不在里面", girl, from.look.code)
        assertEquals(listOf("音调", "共振峰", "音色度", "辅音保护", "音量比", "语调活力", "变声后的机架"), from.look.rows.map { it.name })
        assertEquals("甜美贴耳 + 轻柔气声", from.row("变声后的机架").wanted)

        val phone = Phone()
        val to = phone.app(b)
        to.rack.edit { it.copy(masterEnabled = true, gateOn = true, gateThresholdDb = -41f, captureHighpassHz = 70f) }
        val before = to.now()
        to.desk.paste()
        to.desk.check(" $girl\n")
        assertEquals(RecipeLook.Page.CHECK, to.look.page)
        assertFalse(to.look.partial)
        assertEquals(listOf("0", "+12", "+12"), to.row("音调").let { listOf(it.now, it.wanted, it.next) })
        assertEquals("只看不换", before, to.now())
        assertEquals(0, to.published)
        to.desk.apply()
        to.wearsGirl()
        assertEquals("引擎只收到一次", 1, to.published)
        assertEquals("麦克风那一头还是自己的", listOf<Any>(true, -41f, 70f), to.now().rack.let { listOf(it.gateOn, it.gateThresholdDb, it.captureHz) })
        assertTrue("以后换参考音高，不再替他移调", to.picked)
        assertEquals(RecipeLook.Page.CLOSED, to.look.page)
        phone.app(b).wearsGirl()

        to.desk.undo()
        assertEquals(before, to.now())
        assertFalse(to.picked)
        assertNull(to.look.undo)
        to.desk.undo()
        assertEquals("撤过就没有了", 2, to.published)
        assertEquals(before, phone.app(b).now())
    }

    @Test fun textThatIsNotARecipeChangesNothing() {
        val app = Phone().app(a)
        val before = app.now()
        val revision = app.ledger.revision
        for (text in listOf("", "你好", girl.dropLast(1), girl.replace('A', 'B'), "WV9.AAAA", girl + girl)) {
            app.use(text)
            assertEquals(RecipeLook.Page.PASTE, app.look.page)
            assertNotNull(text, app.look.said)
        }
        assertEquals(before, app.now())
        assertEquals(revision, app.ledger.revision)
        assertEquals(0, app.published)
        assertNull(app.look.undo)
    }

    @Test fun whatThisVoiceCannotUseIsNamedAndSkipped() {
        val app = Phone().app(a)
        app.reach = RecipeReach(pitched = false, indexed = false, profiled = false)
        val before = app.now()
        app.desk.check(girl)
        assertTrue(app.look.partial)
        assertEquals(setOf("音调", "音色度", "语调活力"), app.look.rows.filter { it.note != null && it.name != "变声后的机架" }.map { it.name }.toSet())
        for (name in listOf("音调", "音色度", "语调活力")) assertFalse(name, app.row(name).changes)
        app.desk.apply()
        assertEquals(listOf<Any?>(before.pitch, before.index, before.vitality), app.now().let { listOf(it.pitch, it.index, it.vitality) })
        assertEquals(0.85f, app.now().formant, 1e-6f)
        assertEquals("已用上配方里能用的几项", app.look.undo?.text)

        // 只缺声纹：音调照用，活力不用。
        val half = Phone().app(a)
        half.reach = RecipeReach(profiled = false)
        half.use(girl)
        assertEquals(listOf<Any?>(12, 0), half.now().let { listOf(it.pitch, it.vitality) })
        // 配方里没有活力，缺声纹也不耽误。
        half.desk.check("WV1.AP3n_wAyZAABAABZpAGP")
        assertFalse(half.look.partial)
    }

    /** 总开关会连噪声门一起打开：不替用户开，先存好。麦克风那一头本来就没东西，才顺手打开。 */
    @Test fun theMasterSwitchOpensOnlyWhenNothingElseComesWithIt() {
        val app = Phone().app(a)
        app.rack.edit { it.copy(masterEnabled = false, gateOn = true) }
        app.desk.check(girl)
        assertNotNull(app.row("变声后的机架").note)
        app.desk.apply()
        val waiting = app.now().rack
        assertFalse(waiting.masterEnabled)
        app.rack.edit { it.copy(masterEnabled = true) }
        app.wearsGirl()

        val clean = Phone().app(a)
        clean.rack.edit { it.copy(masterEnabled = false, gateOn = false, captureHighpassHz = 0f, highpassOn = false) }
        clean.use(girl)
        clean.wearsGirl()
    }

    @Test fun aStaleTableIsShownAgainInsteadOfApplied() {
        val app = Phone().app(a)
        app.desk.check(girl)
        app.turn { it.copy(formant = 0.3f) }
        app.desk.apply()
        assertEquals(0.3f, app.now().formant, 0f)
        assertEquals(RecipeLook.Page.CHECK, app.look.page)
        assertNotNull(app.look.said)
        assertEquals("+0.30", app.row("共振峰").now)
        app.desk.apply()
        app.wearsGirl()
    }

    @Test fun changingVoicesNeverWritesTheOldOne() {
        val phone = Phone()
        val app = phone.app(a)
        val before = app.now()
        app.desk.check(girl)
        app.open(b)
        assertEquals("对照表换成新音色的", RecipeLook.Page.CHECK, app.look.page)
        app.desk.apply()
        app.wearsGirl()
        app.open(a)
        assertEquals(before, app.now())
        assertNull("换过音色就撤不了了", app.look.undo)
        app.desk.undo()
        app.open(b)
        app.wearsGirl()
    }

    @Test fun withRememberOffItLastsUntilTheAppCloses() {
        val phone = Phone()
        val app = phone.app(a)
        app.rack.setRemember(false)
        val before = app.now()
        app.use(girl)
        app.wearsGirl()
        assertFalse(app.picked)
        app.open(b)
        app.open(a)
        app.wearsGirl()
        assertEquals("手机里一项都没动", before, phone.app(a).now())
        app.use("WV1.AP3n_wAyZAABAABZpAGP")
        app.desk.undo()
        app.wearsGirl()
    }

    /** 用上以后才拨「记住」，再撤：手机里的参数和机架要么都是原来的，要么都是配方的。 */
    @Test fun undoAfterFlippingRememberKeepsThePhoneInOnePiece() {
        val phone = Phone()
        val app = phone.app(a)
        val before = app.now()
        app.use(girl)
        app.rack.setRemember(false)
        app.desk.undo()
        assertEquals("眼前的撤回来了", before, app.now())
        app.open(b)
        app.rack.edit { it.copy(reverbOn = true, reverbWetPercent = 9f) }
        app.open(a)
        assertEquals(before, app.now())
        phone.app(a).wearsGirl()

        val other = Phone()
        val back = other.app(a)
        back.rack.setRemember(false)
        back.vitality.pick(VitalityPreset.SASSY)
        val sassy = back.now()
        back.use(girl)
        back.vitality.keep()
        back.rack.setRemember(true)
        other.app(a).wearsGirl()
        back.desk.undo()
        assertEquals(sassy, back.now())
        val again = other.app(a)
        assertEquals("开着「记住」，撤回来的也记下了", sassy, again.now())
        assertEquals(VitalityPreset.SASSY, again.vitality.preset("a", again.now().vitality ?: 0))
    }

    /** 换之前、换之后都叫「自定义」，也看得出要变，变在哪儿。 */
    @Test fun twoCustomRacksAreToldApart() {
        val from = Phone().app(a)
        from.rack.edit { it.copy(reverbOn = true, reverbWetPercent = 2f, eqOn = true, eqGains = listOf(1f, 0f, 0f, 0f, 0f)) }
        from.desk.share()
        val to = Phone().app(b)
        to.rack.edit { it.copy(reverbOn = true, reverbWetPercent = 1f, eqOn = true, eqGains = listOf(1f, 0f, 0f, 0f, 0f)) }
        to.desk.check(from.look.code!!)
        val row = to.row("变声后的机架")
        assertEquals(listOf("自定义", "自定义", "自定义"), listOf(row.now, row.wanted, row.next))
        assertTrue(row.changes)
        assertEquals("混响 1% → 2%", row.detail)
        to.desk.apply()
        to.desk.check(from.look.code!!)
        assertFalse(to.row("变声后的机架").changes)
        assertNull(to.row("变声后的机架").detail)
    }

    @Test fun aKillHalfwayIsFinishedNextTime() {
        val phone = Phone()
        val app = phone.app(a)
        phone.rackWrites = false
        app.use(girl)
        phone.rackWrites = true
        assertTrue("机架文件没写成", phone.racks.isEmpty())
        phone.app(a).wearsGirl()
        phone.app(a).wearsGirl()
    }

    @Test fun pastingTheSameOneAgainDoesNothing() {
        val app = Phone().app(a)
        val before = app.now()
        app.use(girl)
        val undo = app.look.undo
        app.use(girl)
        assertEquals(1, app.published)
        assertEquals("现在用的就是这一套", app.look.said)
        assertEquals("头一次的撤销还在", undo, app.look.undo)
        app.desk.heard()
        assertNull(app.look.said)
        app.desk.undo()
        assertEquals(before, app.now())
    }

    /** 用了配方，每一项都算自己定的：再关活力，只关活力。撤销的话，连原来套着的那一档也回来。 */
    @Test fun aRecipeTakesOverFromThePresetAndUndoGivesItBack() {
        val app = Phone().app(a)
        app.turn { it.copy(formant = 0.2f) }
        val bare = app.now()
        app.vitality.pick(VitalityPreset.SASSY)
        app.use(girl)
        app.vitality.close()
        assertEquals(listOf<Any?>(0, 0.85f), app.now().let { listOf(it.vitality, it.formant) })
        assertEquals("甜美贴耳 + 轻柔气声", RecipeFit.rackName(app.now().rack))

        val back = Phone().app(a)
        back.turn { it.copy(formant = 0.2f) }
        back.vitality.pick(VitalityPreset.SASSY)
        back.use(girl)
        back.desk.undo()
        assertEquals(VitalityPreset.SASSY, back.vitality.preset("a", back.now().vitality ?: 0))
        back.vitality.close()
        assertEquals(bare, back.now())
    }

    /** 开着自动补偿时，写出去的是真正听到的共振峰，用的人不会再叠一次。 */
    @Test fun automaticFormantIsWrittenAsHeard() {
        val app = Phone().app(a)
        app.reach = RecipeReach(autoFormant = true)
        app.turn { it.copy(pitch = 12, formant = 0.1f) }
        app.desk.share()
        assertNull("加起来 +3.1，配方只写得到 ±2：不悄悄收回来", app.look.code)
        assertTrue(app.look.said!!, "自动补偿" in app.look.said!!)
        app.turn { it.copy(pitch = 5) }
        val heard = 0.1f + FormantShifter.autoShiftSt(5f)
        assertEquals(1.6f, heard, 1e-6f)
        app.desk.share()
        val code = app.look.code!!
        val to = Phone().app(b)
        to.reach = RecipeReach(autoFormant = true)
        to.desk.check(code)
        assertEquals("说明不再叠加", 2, to.look.notes.size)
        to.desk.apply()
        assertEquals(heard, to.now().formant, 0.005f)
        assertEquals(heard, RecipeFit.heardFormant(to.now(), auto = true), 0.005f)
    }

    @Test fun whatCannotBeWrittenIsSaidNotTrimmed() {
        val app = Phone().app(a)
        app.rack.edit { it.copy(masterEnabled = true, reverbOn = true, reverbWetPercent = 35f) }
        app.desk.share()
        assertNull(app.look.code)
        assertTrue(app.look.said!!, "混响" in app.look.said!!)
        app.desk.close()
        val none = App(Phone())
        none.desk.share()
        assertNull(none.look.code)
        none.desk.check(girl)
        assertEquals("先选一个音色", none.look.said)
    }

    /** T-236：配方里没有 AI 细调这几样：分享时说写不下，用别人的配方时说会去掉，撤得回来。 */
    @Test fun whatAiAddedIsNotLostQuietly() {
        val app = Phone().app(a)
        val pro = VoicePro(cents = 20, prosody = Prosody(tailLift = 1f))
        app.turn { it.copy(pro = pro) }
        app.desk.share()
        assertNull(app.look.code)
        assertTrue(app.look.said!!, "写不下" in app.look.said!! && "句尾" in app.look.said!!)
        app.desk.close()
        app.desk.paste()
        app.desk.check(girl)
        assertEquals(listOf(pro.say(), "没有", "没有"), app.row("AI 细调").let { listOf(it.now, it.wanted, it.next) })
        app.desk.apply()
        app.wearsGirl()
        assertEquals(VoicePro.NONE, app.now().pro)
        app.desk.undo()
        assertEquals(pro, app.now().pro)
    }

    @Test fun theUndoExpiresOnlyForItsOwnTurn() {
        val app = Phone().app(a)
        app.use(girl)
        val first = app.look.undo!!.id
        app.use("WV1.AP3n_wAyZAABAABZpAGP")
        app.desk.expire(first)
        assertNotNull("第二次的还在", app.look.undo)
        app.desk.expire(app.look.undo!!.id)
        assertNull(app.look.undo)
    }

    private companion object {
        val START = Tuning(0, 0.3f, 0.33f, 1f, 0f, EchidnaRack.Params(), vitality = 0)
    }
}
