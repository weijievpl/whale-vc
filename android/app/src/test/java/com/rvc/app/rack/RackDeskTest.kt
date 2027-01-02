/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.rack

import com.rvc.app.EchidnaRack
import com.rvc.app.RoleTags
import com.rvc.app.audio.RackMove
import com.rvc.app.audio.Tuning
import com.rvc.app.audio.TuningLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-205 R08：每个音色记着自己的机架，换来换去、重启、删了重装都不串。 */
class RackDeskTest {
    /** 升级前大家共用的那台。 */
    private val legacy = EchidnaRack.Params(masterEnabled = true, eqOn = true, eqGains = listOf(1f, 0f, -1f, 0f, 2f), highpassHz = 90f)
    private val a = RackVoice("a", setOf("a0"))
    private val b = RackVoice("b", setOf("b0", "b1"))
    private val sweet = RackVoice("c", setOf("c0"), setOf(RoleTags.FEMALE, "甜美"))

    /** 一次打开应用：偏好和存着的音色机架跨次留着。 */
    private class Phone(var saved: Map<String, RackNote> = emptyMap(), val prefs: MemoryPrefs = MemoryPrefs(), var writes: Boolean = true) {
        fun desk(last: String? = null, read: Boolean = true) = RackDesk(prefs, last) { notes, done ->
            if (writes) saved = notes
            done(writes)
        }.also { if (read) it.load(saved) }
    }

    private fun phone() = Phone().also { p -> p.prefs.edit().also { EchidnaRack.write(it, legacy) }.apply() }

    private fun RackDesk.heardOn(v: RackVoice): EchidnaRack.Params {
        open(v)
        return rack
    }

    private fun EchidnaRack.Params.bass(db: Float) = copy(eqOn = true, eqGains = listOf(db) + eqGains.drop(1))

    /** T-235：参数记上了、机架还没存上就被关掉：没选中它的时候算出来的，和选中它以后补上的是同一台。只看，不领走。 */
    @Test fun anUnfinishedMoveIsWhatTheVoiceWillWear() {
        val phone = phone()
        val desk = phone.desk()
        desk.open(a)
        desk.edit { it.bass(4f) }
        val mine = desk.rack
        val t = Tuning(0, 0.3f, 0.33f, 1f, 0f, RackPreset.RADIO.on(mine))
        val before = TuningLedger(phone.prefs)
        before.adopt("a", t, lasting = true)
        phone.prefs.edit().also { before.save(it, "a", t, RackMove.Wear(t.rack)) }.apply()
        assertNull("这次开着时记的，机架那头自己知道", before.due("a"))

        desk.open(b)
        val heard = desk.rack
        val ledger = TuningLedger(phone.prefs)
        val told = desk.rackOf(a, ledger.due("a"))
        assertEquals("看几遍都在", told, desk.rackOf(a, ledger.due("a")))
        assertEquals("没算上那一笔就还是旧的", mine, desk.rackOf(a))
        assertEquals("现在听到的不变", heard, desk.rack)
        val plain = desk.rackOf(a, RackMove.Follow)
        desk.open(a)
        desk.wear((ledger.unfinished("a") as RackMove.Wear).rack)
        assertEquals(desk.rack, told)
        assertEquals(RackPreset.RADIO, RackPreset.matching(told))
        desk.follow()
        assertEquals(desk.rack, plain)
        assertNull("领走了就没有了", ledger.due("a"))
    }

    @Test fun everyVoiceKeepsItsOwnRackThroughSwitchesAndRestarts() {
        val phone = phone()
        val desk = phone.desk()
        assertEquals("升级上来先听到的就是原来那台", legacy.split(), desk.heardOn(a))
        desk.edit { it.bass(4f) }
        desk.edit { it.copy(compOn = true, compRatio = 2.5f) }
        val mine = desk.rack
        desk.open(b)
        desk.pick(RackPreset.RADIO)
        val radio = desk.rack
        desk.open(sweet)
        assertEquals("没调过的还是原来那台", legacy.split(), desk.rack)
        desk.setAuto(true)
        assertEquals("女声、甜美：贴耳", RackPreset.NEAR, RackPreset.matching(desk.rack))

        fun check(desk: RackDesk) {
            for (round in 1..3) {
                assertEquals(mine, desk.heardOn(a))
                assertTrue(desk.view.value.own)
                assertEquals(radio, desk.heardOn(b))
                assertEquals(RackPreset.NEAR, RackPreset.matching(desk.heardOn(sweet)))
                assertFalse("自动配的不算它自己的", desk.view.value.own)
            }
        }
        check(desk)
        assertEquals("只有自己动过手的才存", setOf("a", "b"), phone.saved.keys)
        val again = phone.desk(last = "a")
        check(again)
        assertEquals("再重启一次也一样", mine, phone.desk(last = "b").heardOn(a))
        assertEquals("偏好里始终是正在用的那份", mine, again.also { it.open(a) }.let { EchidnaRack.fromPreferences(phone.prefs) })
    }

    /** T-236：AI 加的那几样也跟着音色走；去掉以后 5 秒内能要回来。 */
    @Test fun whatAiAddedStaysWithItsVoice() {
        val phone = phone()
        val desk = phone.desk()
        desk.open(a)
        val pro = ProRack(listOf(Band(90f, 3f, 0.7f, BandShape.LOW_SHELF), Band(5_000f, -9f, 5f)), Exciter(4_000f, 20f, 15f), 3f)
        desk.edit { it.copy(eqOn = true, pro = pro) }
        desk.open(b)
        assertNull("别的音色没有", desk.rack.pro)
        desk.open(a)
        assertEquals(pro, desk.rack.pro)
        assertEquals("重开应用还在", pro, phone.desk("a").also { it.open(a) }.rack.pro)
        assertEquals("开始变声时从偏好里读到的也是它", pro, EchidnaRack.fromPreferences(phone.prefs).pro)
        desk.editUndoable(RackSpot.PRO, "去掉") { it.copy(pro = null) }
        assertEquals("原来的五段回来了", legacy.eqGains to null, desk.rack.eqGains to desk.rack.pro)
        desk.undo()
        assertEquals(pro, desk.rack.pro)
    }

    @Test fun anotherModelUnderTheSameIdStartsClean() {
        val phone = phone()
        val desk = phone.desk()
        desk.open(b)
        desk.pick(RackPreset.GAME)
        val game = desk.rack
        assertEquals("补出来一档，还是它", game, desk.heardOn(b.copy(weights = setOf("b0", "b1", "b2"))))
        assertEquals("换了模型就不套旧的", legacy.split(), desk.heardOn(b.copy(weights = setOf("x"))))
        assertFalse(desk.view.value.own)
        desk.forget("b")
        assertEquals("删了再装回来，从头开始", legacy.split(), desk.heardOn(b))
        assertFalse("b" in phone.saved)
    }

    @Test fun notRememberingLastsOnlyUntilTheAppCloses() {
        val phone = phone()
        val desk = phone.desk()
        desk.open(a)
        desk.edit { it.bass(3f) }
        val kept = desk.rack
        desk.setRemember(false)
        desk.edit { it.bass(-5f) }
        val passing = desk.rack
        desk.open(b)
        assertEquals("这次里换回来还在", passing, desk.heardOn(a))
        assertFalse(desk.view.value.remember)
        assertEquals("存着的那份没动", kept, phone.saved.getValue("a").rack)
        assertEquals("重启就回到存着的", kept, phone.desk().heardOn(a))
        desk.setRemember(true)
        assertEquals("又要记了：现在的样子存下来", passing, phone.saved.getValue("a").rack)
        assertEquals(passing, phone.desk().heardOn(a))
    }

    @Test fun aVoiceWithoutDigestsIsNeverSaved() {
        val phone = phone()
        val desk = phone.desk()
        val old = RackVoice("disk:旧", emptySet())
        desk.open(old)
        assertFalse(desk.view.value.known)
        desk.pick(RackPreset.LIVE)
        val live = desk.rack
        desk.setRemember(false)
        desk.setRemember(true)
        desk.open(a)
        assertTrue(desk.view.value.known)
        assertEquals("这次里还在", live, desk.heardOn(old))
        assertEquals(emptySet<String>(), phone.saved.keys)
    }

    /** 刚打开应用、音色列表还没读出来就动了手：等认出是谁再记，不会丢，也不会被存着的旧的盖回去。 */
    @Test fun earlyChangesWaitUntilTheVoiceIsKnown() {
        val phone = phone()
        phone.desk().run {
            open(a)
            pick(RackPreset.RADIO)
        }
        val desk = phone.desk(last = "a", read = false)
        desk.edit { it.bass(5f) }
        val early = desk.rack
        assertEquals(RackPreset.RADIO, RackPreset.matching(phone.saved.getValue("a").rack))
        desk.load(phone.saved)
        assertEquals(early, desk.heardOn(a))
        assertEquals(early, phone.saved.getValue("a").rack)
        assertEquals("别人的不受影响", legacy.split(), desk.heardOn(b))
    }

    // ---- 拖到一半

    @Test fun aDragCountsOnlyWhenItIsLetGo() {
        val phone = phone()
        val desk = phone.desk()
        desk.open(a)
        val before = desk.rack
        for (db in 1..5) desk.preview(before.bass(db.toFloat()))
        assertEquals("拖着就听得到", 5f, desk.rack.eqGains[0], 0f)
        assertEquals("但还不算数", before, desk.view.value.settled)
        assertEquals(before, EchidnaRack.fromPreferences(phone.prefs).split())
        desk.cancel()
        assertEquals(before, desk.rack)
        assertFalse("a" in phone.saved)
        desk.preview(before.bass(6f))
        desk.commit()
        assertEquals(6f, phone.saved.getValue("a").rack.eqGains[0], 0f)
        assertEquals(desk.rack, desk.view.value.settled)
    }

    @Test fun switchingVoicesMidDragDropsTheDrag() {
        val phone = phone()
        val desk = phone.desk()
        desk.open(a)
        val before = desk.rack
        val hand = RackHand(desk, "a")
        hand.preview { it.bass(6f) }
        desk.open(b)
        assertEquals("没松手的那一下不算", before, desk.rack)
        hand.preview { it.bass(6f) }
        hand.commit()
        hand.edit { it.bass(6f) }
        hand.editUndoable(RackSpot.TONE, "x") { it.bass(6f) }
        hand.pick(RackPreset.HALL)
        assertEquals("手还按着旧音色的滑杆，拨不动新音色", before, desk.rack)
        assertEquals(before, desk.heardOn(a))
        assertEquals(emptySet<String>(), phone.saved.keys)
    }

    /** 麦克风那一头跟着手机和房间走：在哪个音色上改的都一样，也不算给这个音色调过。 */
    @Test fun theMicSideBelongsToEveryone() {
        val phone = phone()
        val desk = phone.desk()
        desk.open(b)
        desk.pick(RackPreset.HALL)
        desk.open(a)
        desk.edit { it.copy(gateOn = true, gateThresholdDb = -42f) }
        desk.edit { RackKnobs.micLowCut(it, false) }
        assertFalse(desk.view.value.own)
        val hall = desk.heardOn(b)
        assertEquals(RackPreset.HALL, RackPreset.matching(hall))
        assertEquals(Triple(true, -42f, 0f), Triple(hall.gateOn, hall.gateThresholdDb, hall.captureHz))
    }

    // ---- 自动、去闷、还原

    @Test fun autoNeverOverridesWhatYouChose() {
        val desk = phone().desk()
        desk.open(sweet)
        desk.edit { it.copy(masterEnabled = false) }
        desk.setAuto(true)
        assertFalse("自己关掉的，不会又给打开", desk.rack.masterEnabled)
        desk.restore()
        assertEquals("还原默认以后才跟着标签走", RackPreset.NEAR, RackPreset.matching(desk.rack))
        desk.setAuto(false)
        assertEquals(legacy.split(), desk.rack)
    }

    @Test fun onlyClearTagsPickAPreset() {
        fun pick(vararg tags: String) = RackMatch.pick(tags.toSet())
        assertEquals(RackPreset.NEAR, pick(RoleTags.FEMALE, "少御"))
        assertEquals(RackPreset.RADIO, pick(RoleTags.MALE, "低沉"))
        assertEquals(RackPreset.RADIO, pick(RoleTags.MALE, "磁性男声"))
        for (unsure in listOf(emptyArray<String>(), arrayOf(RoleTags.FEMALE), arrayOf(RoleTags.MALE), arrayOf("甜美"), arrayOf(RoleTags.MALE, "甜美"), arrayOf(RoleTags.FEMALE, "低沉"),
            arrayOf(RoleTags.FEMALE, RoleTags.MALE, "甜美"), arrayOf(RoleTags.FEMALE, "甜美", "低沉"), arrayOf("游戏"), arrayOf("直播", "唱歌"))) {
            assertEquals(unsure.joinToString(), RackPreset.CLEAR, pick(*unsure))
        }
    }

    @Test fun clearOnAndOffReturnsToWhatWasThere() {
        val phone = phone()
        val desk = phone.desk()
        desk.open(a)
        desk.clear(true)
        assertTrue(RackDesk.clearOn(desk.rack))
        desk.clear(false)
        assertEquals("本来跟着默认的，关掉还跟着默认", legacy.split(), desk.rack)
        assertFalse(desk.view.value.own)

        desk.edit { it.bass(-4f) }
        val mine = desk.rack
        desk.clear(true)
        desk.clear(true)
        val later = phone.desk()
        assertTrue(RackDesk.clearOn(later.heardOn(a)))
        later.clear(false)
        assertEquals("重启以后再关，也还原得回来", mine, later.rack)
        later.clear(true)
        later.pick(RackPreset.HALL)
        later.pick(RackPreset.CLEAR)
        later.clear(false)
        assertEquals("中间换过别的预设，回到最近的那套", RackPreset.HALL, RackPreset.matching(later.rack))
    }

    @Test fun restoreTouchesOnlyThisVoiceAndCanBeTakenBack() {
        val phone = phone()
        val desk = phone.desk()
        desk.open(b)
        desk.pick(RackPreset.LIVE)
        desk.open(a)
        desk.pick(RackPreset.GAME)
        val game = desk.rack
        desk.restore()
        assertEquals(legacy.split(), desk.rack)
        assertEquals(RackSpot.VOICE, desk.view.value.undo?.spot)
        assertEquals("撤销按钮就在「还原默认」那一行，「专业参数」收着也不用另摆", listOf(RackSpot.VOICE), RackSpot.entries.filterNot { it.inExpert })
        assertEquals(setOf("b"), phone.saved.keys)
        desk.undo()
        assertEquals(game, desk.rack)
        assertEquals(game, phone.saved.getValue("a").rack)
        assertNull(desk.view.value.undo)

        desk.restore()
        val first = desk.view.value.undo!!.id
        desk.undo()
        desk.restore()
        desk.expire(first)
        assertNotNull("上一次的到点，不收走这一次的撤销", desk.view.value.undo)
        desk.expire(desk.view.value.undo!!.id)
        desk.undo()
        assertEquals("过了时候就撤不回了", legacy.split(), desk.rack)
        assertEquals(RackPreset.LIVE, RackPreset.matching(desk.heardOn(b)))
    }

    @Test fun undoNeverCrossesVoicesOrLaterChanges() {
        val desk = phone().desk()
        desk.open(a)
        desk.edit { it.bass(5f) }
        desk.editUndoable(RackSpot.TONE, "均衡已复位", RackKnobs::plainTone)
        assertEquals("均衡已复位", desk.view.value.undo?.text)
        assertEquals(List(5) { 0f }, desk.rack.eqGains)
        desk.undo()
        assertEquals(5f, desk.rack.eqGains[0], 0f)
        desk.editUndoable(RackSpot.TONE, "均衡已复位", RackKnobs::plainTone)
        desk.edit { it.bass(2f) }
        assertNull("又动过手，前面那一下就撤不了了", desk.view.value.undo)
        desk.undo()
        assertEquals(2f, desk.rack.eqGains[0], 0f)
        desk.editUndoable(RackSpot.TONE, "均衡已复位", RackKnobs::plainTone)
        desk.open(b)
        val other = desk.rack
        desk.undo()
        assertEquals(other, desk.rack)
        desk.editUndoable(RackSpot.ROOM, "x") { it }
        assertNull("什么都没变就不给撤销", desk.view.value.undo)
    }

    // ---- 存不进去、别的地方来问

    @Test fun aFailedSaveStillSoundsRightAndCanBeRetried() {
        val phone = phone()
        val desk = phone.desk()
        desk.open(a)
        phone.writes = false
        desk.pick(RackPreset.RADIO)
        assertEquals(RackPreset.RADIO, RackPreset.matching(desk.rack))
        assertTrue(desk.view.value.unsaved)
        assertEquals(emptySet<String>(), phone.saved.keys)
        phone.writes = true
        desk.retry()
        assertFalse(desk.view.value.unsaved)
        assertEquals(RackPreset.RADIO, RackPreset.matching(phone.saved.getValue("a").rack))
    }

    @Test fun askingAboutAnotherVoiceChangesNothing() {
        val desk = phone().desk()
        desk.open(b)
        desk.pick(RackPreset.HALL)
        desk.open(a)
        desk.edit { it.copy(gateOn = true) }
        val now = desk.view.value
        val other = desk.rackOf(b)
        assertEquals("试衣间、离线转换问的是那个音色自己的", RackPreset.HALL, RackPreset.matching(other))
        assertTrue("收麦那一头照现在的", other.gateOn)
        assertEquals(legacy.split().copy(gateOn = true), desk.rackOf(sweet))
        assertEquals(now, desk.view.value)
    }

    @Test fun withoutAVoiceTheSharedOneIsEdited() {
        val phone = phone()
        val desk = phone.desk()
        desk.pick(RackPreset.LIVE)
        assertEquals("还没选音色时改的就是大家共用的", RackPreset.LIVE, RackPreset.matching(desk.heardOn(a)))
        assertEquals(emptySet<String>(), phone.saved.keys)
        assertEquals(RackPreset.LIVE, RackPreset.matching(phone.desk().heardOn(b)))
    }
}
