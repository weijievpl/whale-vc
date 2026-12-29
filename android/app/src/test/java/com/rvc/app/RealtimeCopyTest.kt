/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.nativeengine.NativeEngineConfig.Tier
import com.rvc.app.nativeengine.Relief
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-187：跟不上时说的话。量出来多少说多少；跟得上就一个字都不说。 */
class RealtimeCopyTest {
    @Test fun onlyAPhoneThatCannotFinishIsTold() {
        assertNull(RealtimeCopy.hint(120L, 300, Tier.STANDARD))
        assertNull("吃紧但算得完，不拿它吓人", RealtimeCopy.hint(290L, 300, Tier.STANDARD))
        val said = RealtimeCopy.hint(720L, 300, Tier.STANDARD)!!
        assertTrue(said.detail, "0.3 秒的声音要算 0.7 秒" in said.detail)
        assertTrue("还有一档可以退，就说会退", "省电档" in said.detail)
        assertFalse("已经在省电档了，不许诺换不到的", "省电档" in RealtimeCopy.hint(720L, 500, Tier.POWER_SAVE)!!.detail)
        assertTrue(PlainWords.isPlain(said.title) && PlainWords.isPlain(said.detail))
    }

    @Test fun everyStepHasItsOwnSentence() {
        val lines = Relief.entries.map { RealtimeCopy.eased(it, connected = true) } + RealtimeCopy.switched(true) + RealtimeCopy.switched(false)
        assertEquals(lines.size, lines.distinct().size)
        for (line in lines) assertTrue(line, PlainWords.isPlain(line))
        assertTrue("送往别的应用时要说清对方听到什么", "不是你的原声" in RealtimeCopy.eased(Relief.PAUSE, connected = true))
        assertFalse("只有自己听，就不提对方", "对方" in RealtimeCopy.eased(Relief.PAUSE, connected = false))
        for (line in listOf(RealtimeCopy.stuck(true), RealtimeCopy.stuck(false))) {
            assertTrue(line, PlainWords.isPlain(line) && "停止变声" in line)
            assertEquals("要用户动手的，不能一闪而过", NoticeTone.ERROR, NoticePolicy.classify(line))
        }
        assertEquals("没换成不能报喜", false, NoticePolicy.classify(RealtimeCopy.switched(false)) == NoticeTone.SUCCESS)
    }
}
