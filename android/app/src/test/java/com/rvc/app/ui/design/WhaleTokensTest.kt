package com.rvc.app.ui.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WhaleTokensTest {
    @Test fun spacingAndCornersUseStableScale() {
        assertEquals(4f, WhaleTokens.Spacing.xs, 0f)
        assertEquals(20f, WhaleTokens.Spacing.xl, 0f)
        assertEquals(8f, WhaleTokens.CornerRadius.xs, 0f)
        assertTrue(WhaleTokens.CornerRadius.pill > WhaleTokens.CornerRadius.lg)
    }

    @Test fun lightOutlineMatchesFoundationContract() {
        assertEquals(0.08f, WhaleTokens.LightOutline.outerDarkAlpha, 0f)
        assertEquals(0.85f, WhaleTokens.LightOutline.innerHighlightAlpha, 0f)
    }

    @Test fun windowLevelUsesMaterialWidthBreakpoints() {
        assertEquals(WhaleTokens.WindowLevel.Compact, WhaleTokens.windowLevel(599))
        assertEquals(WhaleTokens.WindowLevel.Medium, WhaleTokens.windowLevel(600))
        assertEquals(WhaleTokens.WindowLevel.Medium, WhaleTokens.windowLevel(839))
        assertEquals(WhaleTokens.WindowLevel.Expanded, WhaleTokens.windowLevel(840))
    }
}
