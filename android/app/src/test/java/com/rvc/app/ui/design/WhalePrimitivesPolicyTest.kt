package com.rvc.app.ui.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhalePrimitivesPolicyTest {
    @Test fun statusHealthMapsToStableSemanticColors() {
        assertEquals(0xFF36C982, WhaleStatusPillPolicy.color(WhaleStatusPillPolicy.Health.Normal))
        assertEquals(0xFFFFB547, WhaleStatusPillPolicy.color(WhaleStatusPillPolicy.Health.Warn))
        assertEquals(0xFFE85D67, WhaleStatusPillPolicy.color(WhaleStatusPillPolicy.Health.Danger))
        assertEquals(0xFF8B93A6, WhaleStatusPillPolicy.color(WhaleStatusPillPolicy.Health.Idle))
    }

    @Test fun tiltClampKeepsAnglesWithinDesignBounds() {
        assertEquals(-12f, WhaleTitaniumEasterEggPolicy.clampTilt(-90f), 0f)
        assertEquals(12f, WhaleTitaniumEasterEggPolicy.clampTilt(90f), 0f)
        assertEquals(4f, WhaleTitaniumEasterEggPolicy.clampTilt(4f), 0f)
    }
}
