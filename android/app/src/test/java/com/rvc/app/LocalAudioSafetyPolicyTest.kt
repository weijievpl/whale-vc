package com.rvc.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAudioSafetyPolicyTest {
    @Test fun focusLossMutesAndFocusGainRestoresUnlessRouteWasRemoved() {
        val policy = LocalAudioSafetyPolicy()
        assertTrue(policy.on(LocalAudioSafetyPolicy.Event.FOCUS_LOSS))
        assertFalse(policy.on(LocalAudioSafetyPolicy.Event.FOCUS_GAIN))
        assertTrue(policy.on(LocalAudioSafetyPolicy.Event.ROUTE_BECOMING_NOISY))
        assertTrue(policy.on(LocalAudioSafetyPolicy.Event.FOCUS_GAIN))
    }

    /** T-196：以前拔一次耳机，这次变声里就再也听不到了，插回去也没用。 */
    @Test fun plugReturnsTheSoundButNotBeforeTheRouteHasSettled() {
        val policy = LocalAudioSafetyPolicy()
        assertTrue(policy.on(LocalAudioSafetyPolicy.Event.ROUTE_BECOMING_NOISY, nowMs = 10_000))
        assertTrue("刚拔下，系统还在报旧的耳机：不信", policy.routeChecked(audible = true, nowMs = 10_200))
        assertTrue("外放，先关着", policy.routeChecked(audible = false, nowMs = 12_000))
        assertFalse("插回来了", policy.routeChecked(audible = true, nowMs = 60_000))
        policy.on(LocalAudioSafetyPolicy.Event.FOCUS_LOSS)
        assertTrue("别的应用占着声音时，插耳机不抢", policy.routeChecked(audible = true, nowMs = 61_000))
        assertFalse(policy.on(LocalAudioSafetyPolicy.Event.FOCUS_GAIN))
    }
}
