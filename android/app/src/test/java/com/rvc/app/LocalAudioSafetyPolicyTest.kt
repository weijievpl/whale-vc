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
}
