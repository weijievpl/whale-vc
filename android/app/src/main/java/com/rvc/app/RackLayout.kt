package com.rvc.app

import kotlin.math.roundToInt

/**
 * 机架页布局几何（纯 JVM，可单测）。
 *
 * 阶段 2-3（第 2 页）：留白、卡片间距、卡片内边距与触控尺寸全部派生自模型库 / 总线首页，
 * 三页共享同一套节奏，改一处即同步。
 */
object RackGeometry {
    const val PAGE_SIDE_PADDING_DP = ModelLibraryGeometry.PAGE_SIDE_PADDING_DP
    const val SECTION_SPACING_DP = ModelLibraryGeometry.GRID_SPACING_DP
    const val CARD_PADDING_DP = BusHomeGeometry.CARD_PADDING_DP
    /** 模块标题行的纵向内边距（行高仍 ≥ 触控目标，由开关的 48dp 撑起）。 */
    const val MODULE_HEADER_V_PADDING_DP = 12f
    const val MODULE_ICON_GAP_DP = 12f
    const val TOUCH_TARGET_DP = ModelLibraryGeometry.TOUCH_TARGET_DP
    /** 场景预设卡里插画的高度：两行四张加上标题，仍能和总开关卡一起露在 360×800 的首屏里。 */
    const val SCENE_ART_HEIGHT_DP = 96f
    /** 滑杆可触控高度：画布本身就是 48dp 触控区（原 32dp 低于最小触控目标）。 */
    const val SLIDER_HEIGHT_DP = TOUCH_TARGET_DP
    /** 滑杆两端留给拇指的内边距。 */
    const val SLIDER_THUMB_PAD_DP = 10f
}

/** 机架滑杆的纯数学（触摸位置 ↔ 数值 ↔ 步进），供 Canvas 绘制、手势与读屏 setProgress 共用。 */
object RackSliderMath {
    /** 数值在量程中的比例（0..1）。 */
    fun fraction(value: Float, min: Float, max: Float): Float {
        if (max <= min) return 0f
        return ((value - min) / (max - min)).coerceIn(0f, 1f)
    }

    /** 触摸横坐标 → 数值（两端各留 [padPx] 给拇指，越界钳位）。宽度未知时返回 null。 */
    fun valueAt(x: Float, widthPx: Float, padPx: Float, min: Float, max: Float): Float? {
        if (widthPx <= 0f || max <= min) return null
        val usable = (widthPx - padPx * 2f).coerceAtLeast(1f)
        val pct = ((x - padPx) / usable).coerceIn(0f, 1f)
        return min + (max - min) * pct
    }

    /** 吸附到步进并钳位到量程。 */
    fun snap(value: Float, min: Float, max: Float, step: Float): Float {
        if (step <= 0f) return value.coerceIn(min, max)
        return (min + kotlin.math.round((value - min) / step) * step).coerceIn(min, max)
    }

    /** 读屏 ProgressBarRangeInfo 的中间刻度数（不含两端）。 */
    fun steps(min: Float, max: Float, step: Float): Int {
        if (step <= 0f || max <= min) return 0
        return (((max - min) / step).roundToInt() - 1).coerceAtLeast(0)
    }

    /** 数值显示文本（读屏 stateDescription 与界面共用同一份格式）。 */
    fun format(value: Float, dec: Int, unit: String, showPlus: Boolean): String =
        (if (showPlus && value > 0f) "+" else "") + ("%." + dec.coerceIn(0, 3) + "f").format(value) + unit
}

/**
 * 【第三波 R】机架页两段拆分（纯 JVM，可单测）：一页里挤着效果机架、降噪、声纹标定、音效板、伴奏、
 * 系统播放器，信息过载。拆成「人声处理 | 音效与伴奏」两段，每段只渲染自己的卡片。
 */
object RackSegments {
    enum class Segment(val label: String) { VOICE("人声处理"), MEDIA("音效与伴奏") }

    /** 只有「人声处理」段显示预设、总开关、效果链与专业参数等机架模块。 */
    fun showsRackModules(segment: Segment): Boolean = segment == Segment.VOICE

    /** 音频面板子卡按段分配；两段互不重叠、合起来正好是全部六张。 */
    internal fun panelCards(segment: Segment): Set<AudioCardKey> = when (segment) {
        Segment.VOICE -> setOf(AudioCardKey.DENOISE, AudioCardKey.GTCRN, AudioCardKey.CALIBRATION)
        Segment.MEDIA -> setOf(AudioCardKey.SOUNDBOARD, AudioCardKey.VINYL, AudioCardKey.SYSTEM_PLAYER)
    }
}

/**
 * 【第三波 R】黑胶转盘的运动口径（纯 JVM，可单测）。
 *
 * 旧版每 100ms 把播放位置写进面板级 state：整个音频面板（六张卡）每秒重组 10 次，切到别的 Tab
 * 也不停，转盘还按 10fps 一跳一跳地转。现在角度只在 graphicsLayer 里读（播放且页面可见时逐帧，
 * 不重组），已播放秒数只在秒数变化时刷新那一行文字。
 */
object VinylMotion {
    /** 33⅓ 转 / 分 ≈ 200°/秒，沿用旧版 198°/秒的视觉速度。 */
    const val DEGREES_PER_SECOND = 198.0
    /** 暂停时的位置轮询间隔（也是已播放秒数的刷新间隔）。 */
    const val IDLE_POLL_MS = 250L

    fun angleDegrees(consumedSamples: Long, sampleRate: Int): Float {
        if (consumedSamples <= 0L || sampleRate <= 0) return 0f
        return ((consumedSamples.toDouble() / sampleRate * DEGREES_PER_SECOND) % 360.0).toFloat()
    }

    fun playedSeconds(consumedSamples: Long, sampleRate: Int): Int =
        if (consumedSamples <= 0L || sampleRate <= 0) 0 else (consumedSamples / sampleRate).toInt()

    /** 只有真在播放（淡入目标 > 0）才逐帧转动；暂停 / 减弱动效时不请求帧。 */
    fun spins(fadeTarget: Float, reduceMotion: Boolean): Boolean = !reduceMotion && fadeTarget > 0f
}
