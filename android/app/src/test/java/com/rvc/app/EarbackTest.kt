/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-196：没戴耳机时耳返先关着。怎么算戴着、插拔时怎么变、用户非要开怎么办。 */
class EarbackTest {
    /** 手机自己的听筒和喇叭永远在系统的名单里，不能因为它们在就说是外放。 */
    private val phone = listOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)

    /** T-215：只有确定是有线时才收小声卡的缓冲。 */
    @Test fun onlyACertainWireCountsAsWired() {
        for (type in listOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE)) {
            assertTrue("$type", HearingRoute.wired(phone + type))
            assertFalse("蓝牙也接着，分不清走哪个", HearingRoute.wired(phone + type + AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        }
        assertFalse(HearingRoute.wired(phone))
        assertFalse(HearingRoute.wired(phone + AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertFalse(HearingRoute.wired(emptyList()))
    }

    @Test fun everyKindOfHeadphoneIsRecognised() {
        assertEquals(HearingRoute.SPEAKER, HearingRoute.of(phone))
        val worn = mapOf(
            "圆孔耳机" to AudioDeviceInfo.TYPE_WIRED_HEADPHONES, "带麦的有线耳机" to AudioDeviceInfo.TYPE_WIRED_HEADSET,
            "USB 耳机" to AudioDeviceInfo.TYPE_USB_HEADSET, "USB 转接的小尾巴" to AudioDeviceInfo.TYPE_USB_DEVICE,
            "蓝牙听歌" to AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "蓝牙通话" to AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            "低功耗蓝牙" to AudioDeviceInfo.TYPE_BLE_HEADSET, "助听器" to AudioDeviceInfo.TYPE_HEARING_AID,
        )
        for ((name, type) in worn) {
            assertEquals(name, HearingRoute.HEADPHONES, HearingRoute.of(phone + type))
            assertEquals("$name，系统只报它一个", HearingRoute.HEADPHONES, HearingRoute.of(listOf(type)))
        }
        for (loud in listOf(AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_LINE_ANALOG)) {
            assertEquals("$loud 也是放出来的", HearingRoute.SPEAKER, HearingRoute.of(phone + loud))
        }
        assertEquals("系统什么都没说", HearingRoute.UNKNOWN, HearingRoute.of(emptyList()))
    }

    @Test fun onTheSpeakerItStaysOffUntilHeadphonesComeOrTheUserInsists() {
        val fresh = EarbackState()
        assertTrue("没问到的时候照用户存着的来", fresh.on)
        val loud = fresh.routed(HearingRoute.SPEAKER)
        assertFalse("外放默认不开", loud.on)
        assertTrue("记得他本来想听", loud.held && loud.wanted)
        assertTrue("接上耳机自己打开", loud.routed(HearingRoute.HEADPHONES).on)

        assertNull("第一次点：先提醒，什么都不改", loud.asked(enable = true, confirmed = false))
        val forced = loud.asked(enable = true, confirmed = true)!!
        assertTrue("看过提醒还要开，就开", forced.on)
        assertTrue("再问一遍还是外放，不许又替他关掉", forced.routed(HearingRoute.SPEAKER).on)
        assertTrue("一时没问到也不关", forced.routed(HearingRoute.UNKNOWN).routed(HearingRoute.SPEAKER).on)
        val unplugged = forced.routed(HearingRoute.HEADPHONES).routed(HearingRoute.SPEAKER)
        assertFalse("戴过耳机又拔下来，重新先关着", unplugged.on)
    }

    @Test fun theUsersOwnChoiceSurvivesPlugging() {
        val off = EarbackState(route = HearingRoute.HEADPHONES).asked(enable = false, confirmed = false)!!
        assertFalse(off.on)
        for (route in listOf(HearingRoute.SPEAKER, HearingRoute.HEADPHONES, HearingRoute.UNKNOWN)) {
            assertFalse("自己关的，换到${route.label}也不替他打开", off.routed(route).on)
            assertFalse("自己关的，不说成是因为外放", off.routed(route).held)
        }
        assertTrue("戴着耳机打开不用问", off.asked(enable = true, confirmed = false)!!.on)
        val forced = EarbackState(route = HearingRoute.SPEAKER).asked(enable = true, confirmed = true)!!
        assertFalse(forced.asked(enable = false, confirmed = false)!!.on)
        assertNull("关掉以后再开，还要再提醒", forced.asked(enable = false, confirmed = false)!!.asked(enable = true, confirmed = false))
    }

    @Test fun theIslandNeedsASecondTapSoonAfter() {
        val tap = SecondTap()
        assertFalse(tap.confirms(1_000))
        assertTrue(tap.confirms(3_000))
        assertFalse("确认过就用掉了", tap.confirms(3_500))
        assertFalse("隔太久，算重新点", tap.confirms(3_500 + SecondTap.WINDOW_MS + 1))
        assertTrue(tap.confirms(3_500 + 2 * SecondTap.WINDOW_MS))
    }

    @Test fun theWordsMatchWhatIsHeard() {
        val loud = EarbackState(route = HearingRoute.SPEAKER)
        val forced = loud.asked(enable = true, confirmed = true)!!
        val worn = EarbackState(route = HearingRoute.HEADPHONES)
        assertEquals(3, listOf(loud, forced, worn).map(EarbackCopy::note).toSet().size)
        assertTrue("耳机" in EarbackCopy.note(loud) && "回声" in EarbackCopy.note(forced))
        assertTrue("指的就是下面那一行", "回听刚才 10 秒" in EarbackCopy.ASK && "蓝牙" in EarbackCopy.ASK && "有线" in EarbackCopy.ASK)
        for (line in listOf(loud, forced, worn).map(EarbackCopy::note) + EarbackCopy.ASK + EarbackCopy.ASK_TITLE + EarbackCopy.ISLAND) {
            assertTrue(line, PlainWords.isPlain(line))
        }
    }
}
