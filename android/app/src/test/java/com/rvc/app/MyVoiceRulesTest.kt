/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ui.design.WhaleSegmentPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-224「我的声音」：什么时候露「测一下」、按钮为什么灰、选回来的文件写给谁、分段名字放不放得下。 */
class MyVoiceRulesTest {

    @Test fun theMeasureRowComesForwardOnlyWhileTheVoiceStillLacksAReference() {
        assertTrue("还缺：就在第一张卡里", MyVoiceRules.referenceUpFront(pitched = true, referenceHz = null))
        assertFalse("有了：收进「更多」", MyVoiceRules.referenceUpFront(pitched = true, referenceHz = 206f))
        assertTrue("不能移调的音色要在第一张卡里说明白", MyVoiceRules.referenceUpFront(pitched = false, referenceHz = 206f))
    }

    @Test fun aGreyButtonAlwaysSaysWhy() {
        fun why(live: Boolean = false, chosen: Boolean = true, recorded: Boolean = true, pitched: Boolean = true, hz: Float? = 206f) =
            MyVoiceRules.blocked(live, chosen, recorded, pitched, hz)
        assertNull("都齐了就不啰嗦", why())
        assertEquals("正在变声，停止后才能录", why(live = true, recorded = false, hz = null))
        assertNull("还没录过：主按钮就是「开始录制」，不用再说一遍", why(recorded = false, hz = null))
        assertEquals("先选一个音色，才能算建议", why(chosen = false, hz = null))
        assertTrue("三条路都说到", why(hz = null).orEmpty().let { "测一下" in it && "目标音高" in it && "参考音" in it && "更多" in it })
        assertNull("不能移调：参考音高那一行已经说了", why(pitched = false, hz = null))
    }

    /** 选文件要离开应用：回来时音色可能已经被悬浮岛或音量键换掉，也可能应用刚被重新拉起、列表还没读出来。 */
    @Test fun aPickedFileNeverLandsOnAnotherVoice() {
        assertEquals("还是它", "/voices/a", MyVoiceRules.importsTo("/voices/a", "/voices/a"))
        assertNull("换过了：谁都不写", MyVoiceRules.importsTo("/voices/a", "/voices/b"))
        assertEquals("应用刚被拉起来：按点的时候那个写", "/voices/a", MyVoiceRules.importsTo("/voices/a", null))
        assertNull("没有记下来是替谁选的，不猜", MyVoiceRules.importsTo(null, "/voices/b"))
        assertNull(MyVoiceRules.importsTo(null, null))
    }

    /** 360dp 宽的手机，三段每段能写字的地方是 (360 − 两侧留白) / 3 − 16。 */
    @Test fun segmentNamesAreNeverCutAtLargeText() {
        val names = RackSegments.Segment.entries.map { it.label }
        val room = (360f - 2 * RackGeometry.PAGE_SIDE_PADDING_DP) / 3f - 16f
        assertSame("平常大小：一行写完，原样不动", names, WhaleSegmentPolicy.folded(names, room, 14f))
        // 系统字号最大两倍时，14sp 的字约 26dp 宽。
        for (char in listOf(18f, 22f, 26f)) {
            val shown = WhaleSegmentPolicy.folded(names, room, char)
            for ((name, two) in names.zip(shown)) {
                assertEquals("折行不丢字", name, two.replace("\n", ""))
                assertTrue("「$name」在 $char dp 的字下每一行都放得下", two.split("\n").all { it.length * char <= room })
            }
        }
        assertEquals(listOf("人声\n处理", "我的\n声音", "音效与\n伴奏"), WhaleSegmentPolicy.folded(names, room, 26f))
        assertEquals("两个字的不折", listOf("关闭", "飒爽\n御姐", "活力\n少女"), WhaleSegmentPolicy.folded(listOf("关闭", "飒爽御姐", "活力少女"), 82f, 22f))
    }
}
