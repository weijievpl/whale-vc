/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.QuickPitch.Speaker
import com.rvc.app.QuickPitch.Voice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-196：「男生原声 / 女生原声」两颗胶囊。 */
class QuickPitchTest {
    @Test fun theTwoCapsulesSayWhatTheyWillDo() {
        assertEquals("男生原声（+12）", QuickPitch.text(Speaker.MAN, Voice.FEMALE))
        assertEquals("女生原声（0）", QuickPitch.text(Speaker.WOMAN, Voice.FEMALE))
        assertEquals("认不出来的也按女声给", listOf(12, 0), Speaker.entries.map { QuickPitch.shift(it, Voice.UNSURE) })
        assertEquals("男声音色反过来：男生不用动，女生往下", listOf(0, -12), Speaker.entries.map { QuickPitch.shift(it, Voice.MALE) })
        for (voice in Voice.entries) for (speaker in Speaker.entries) {
            val shift = QuickPitch.shift(speaker, voice).toFloat()
            assertTrue("滑杆上到得了", shift in VoiceDial.PITCH.min..VoiceDial.PITCH.max)
            assertEquals("写进设置再读回来是同一个数", shift.toInt(), VoiceParamText.parseKey(VoiceParamText.format(shift, 0)))
        }
    }

    @Test fun tagsThenNameThenReferenceDecideWhoseVoiceItIs() {
        val table = listOf(
            Triple(setOf("女声"), "Rio_男声", 90f) to Voice.FEMALE,
            Triple(setOf("male"), "温柔女声", 230f) to Voice.MALE,
            Triple(setOf("角色"), "温柔女声", 90f) to Voice.FEMALE,
            Triple(emptySet<String>(), "磁性男声中音", null) to Voice.MALE,
            Triple(emptySet<String>(), "voice_07", 221f) to Voice.FEMALE,
            Triple(emptySet<String>(), "voice_07", 98f) to Voice.MALE,
            Triple(emptySet<String>(), "voice_07", 155f) to Voice.UNSURE,
            Triple(emptySet<String>(), "voice_07", null) to Voice.UNSURE,
            Triple(setOf("女声", "全音域"), "温柔女声", 230f) to Voice.UNSURE,
            Triple(setOf("男声", "女声"), "voice_07", 230f) to Voice.UNSURE,
        )
        for ((given, expected) in table) assertEquals("$given", expected, QuickPitch.voice(given.first, given.second, given.third))
    }

    /** 只在「女声、还是 0、从来没定过」时提醒。自己定过的，哪怕定的就是 0，也不再说。 */
    @Test fun theHintNeverArguesWithAChoice() {
        val hint = QuickPitch.hint(Voice.FEMALE, key = 0, picked = false)
        assertNotNull(hint)
        assertTrue(hint, "男生原声" in hint!! && "12" in hint && PlainWords.isPlain(hint))
        assertNull("亲手定过 0", QuickPitch.hint(Voice.FEMALE, key = 0, picked = true))
        assertNull("已经调过", QuickPitch.hint(Voice.FEMALE, key = 5, picked = false))
        assertNull("男声音色", QuickPitch.hint(Voice.MALE, key = 0, picked = false))
        assertNull("认不出来就不乱说", QuickPitch.hint(Voice.UNSURE, key = 0, picked = false))
    }
}
