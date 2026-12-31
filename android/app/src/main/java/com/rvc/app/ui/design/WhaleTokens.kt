package com.rvc.app.ui.design

/**
 * Platform-neutral design tokens for the v1.0 UI foundation.
 *
 * Values are expressed in dp-like units and alpha fractions rather than
 * Compose types so the contract can be checked by JVM tests without Android.
 * Existing screens do not consume these tokens in this foundation branch.
 */
object WhaleTokens {
    /**
     * 留白 5 档（dp）。【T-225】大的三档各收一级（12 / 16 / 24 → 10 / 14 / 20），小的两档不动：
     * 行内上下 [md]，卡片内边距与页边 [lg]，卡片之间 [md]。
     */
    object Spacing {
        const val xs: Float = 4f
        const val sm: Float = 8f
        const val md: Float = 10f
        const val lg: Float = 14f
        const val xl: Float = 20f
    }

    object CornerRadius {
        const val xs: Float = 8f
        const val sm: Float = 12f
        const val md: Float = 16f
        const val lg: Float = 20f
        const val pill: Float = 999f
    }

    /**
     * 【第四波 8a】字号 7 级（sp）：大数字 36 / 页标题 24 / 卡片与弹窗标题 16 / 正文 14 /
     * 次正文 13 / 说明 12 / 角标 11。新代码只用这 7 级，不再写 .5sp 半档。
     * 【T-225】只收标题那三级；正文和小字已经是看得清的下限，不再往下压。
     */
    object Type {
        const val display: Float = 36f
        const val title: Float = 24f
        const val headline: Float = 16f
        const val body: Float = 14f
        const val callout: Float = 13f
        const val caption: Float = 12f
        const val micro: Float = 11f
        val SCALE: List<Float> = listOf(display, title, headline, body, callout, caption, micro)

        /**
         * 【T-111】等宽数字的 OpenType 特性名。会跳动的 dB / Hz / ms / 百分比 / 时长一律启用：
         * 0–9 占同样的宽度，数值变化时后面的内容不再左右抖动。只改数字，不换字体，中文与单位不变形。
         */
        const val tabularFigures: String = "tnum"

        /** 把旧字号就近收敛到 7 级；等距时取较大一级，保证可读。 */
        fun snap(sp: Float): Float = SCALE.minWith(compareBy<Float> { kotlin.math.abs(it - sp) }.thenByDescending { it })
    }

    /** 【第四波 8a】圆角 4 级（dp）：小件 8 / 卡片内件 12 / 卡片 20 / 胶囊。卡片与内件差 8dp，配 8dp 内边距正好同心。 */
    object Radius {
        const val small: Float = 8f
        const val medium: Float = 12f
        const val large: Float = 20f
        const val pill: Float = 999f
        val SCALE: List<Float> = listOf(small, medium, large, pill)
    }

    object LightOutline {
        /** Outer dark stroke: 8% opacity. */
        const val outerDarkAlpha: Float = 0.08f
        /** Inner white highlight: 85% opacity. */
        const val innerHighlightAlpha: Float = 0.85f
    }

    enum class WindowLevel { Compact, Medium, Expanded }

    /** Material 3-style width breakpoints, kept as a stable pure-Kotlin contract. */
    fun windowLevel(widthDp: Int): WindowLevel = when {
        widthDp < 600 -> WindowLevel.Compact
        widthDp < 840 -> WindowLevel.Medium
        else -> WindowLevel.Expanded
    }
}
