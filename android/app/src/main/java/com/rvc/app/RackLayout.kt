package com.rvc.app

import com.rvc.app.ui.design.WhaleTokens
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
    /** 模块标题行的纵向内边距：右边那颗开关单独可点，自己占 48dp，上下只再垫 4dp。 */
    const val MODULE_HEADER_V_PADDING_DP = WhaleTokens.Spacing.xs
    const val MODULE_ICON_GAP_DP = WhaleTokens.Spacing.md
    const val TOUCH_TARGET_DP = ModelLibraryGeometry.TOUCH_TARGET_DP
    /** 人声预设一格的最小高度：名字加一句给谁用。 */
    const val PRESET_TILE_HEIGHT_DP = 56f
    /** 滑杆在排版里占的高度；热区照样补到 48dp，见 [WhaleDialogPolicy.SLOT_DP]。 */
    const val SLIDER_HEIGHT_DP = WhaleDialogPolicy.SLOT_DP
    /** 滑杆两端留给圆钮的内边距，也就是圆钮半径：滑到头时圆钮边缘正好与卡片文字对齐。 */
    const val SLIDER_THUMB_PAD_DP = 8f
    /** 音效板一格的最小高度：两行字加一枚图标，2×2 四格一次全看得见。 */
    const val SOUND_PAD_HEIGHT_DP = 64f
    const val SOUND_PAD_COLUMNS = 2
}

/** 【T-225】开关的几何（纯 JVM，可单测）：44×26 的轨道、20dp 的圆钮，四周各留 3dp。全 App 只有这一种开关。 */
object SwitchGeometry {
    const val TRACK_WIDTH_DP = 44f
    const val TRACK_HEIGHT_DP = 26f
    const val THUMB_DP = 20f
    const val INSET_DP = (TRACK_HEIGHT_DP - THUMB_DP) / 2f

    /** 圆钮左缘停在哪。 */
    fun restDp(on: Boolean): Float = if (on) TRACK_WIDTH_DP - THUMB_DP - INSET_DP else INSET_DP

    /** 轨道上那枚「开 / 关」记号离边多远：正好在圆钮让出来的那一段中间。 */
    const val MARK_INSET_DP = (TRACK_WIDTH_DP - THUMB_DP - INSET_DP) / 2f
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

    /** 读屏上下划一次调一格；格子太细（超过 [MAX_SPOKEN_STEPS]）就报成连续量，由系统按 5% 一档走，不用划上百次。 */
    fun spokenSteps(min: Float, max: Float, step: Float): Int = steps(min, max, step).let { if (it > MAX_SPOKEN_STEPS) 0 else it }
    const val MAX_SPOKEN_STEPS = 60

    /** 彩色一段从哪里画起（0..1）：量程跨过 0 就从 0 往两边，否则从最左边。 */
    fun origin(min: Float, max: Float): Float = if (min < 0f && max > 0f) fraction(0f, min, max) else 0f

    /** 数值显示文本（读屏 stateDescription 与界面共用同一份格式）。 */
    fun format(value: Float, dec: Int, unit: String, showPlus: Boolean): String =
        (if (showPlus && value > 0f) "+" else "") + ("%." + dec.coerceIn(0, 3) + "f").format(value) + unit
}

/**
 * 机架页分三段（纯 JVM，可单测），每段只渲染自己的卡片：
 * 「人声处理」加工声音，「我的声音」放跟你这个人有关的（音高、免夹嗓、防串麦，T-224 从人声处理里拆出来），「音效与伴奏」放别的声音。
 */
object RackSegments {
    enum class Segment(val label: String) { VOICE("人声处理"), MINE("我的声音"), MEDIA("音效与伴奏") }

    /** 只有「人声处理」段显示预设、总开关、效果链与专业参数等机架模块。 */
    fun showsRackModules(segment: Segment): Boolean = segment == Segment.VOICE

    /** 音频面板子卡按段分配；三段互不重叠，合起来正好是全部。 */
    internal fun panelCards(segment: Segment): Set<AudioCardKey> = when (segment) {
        Segment.VOICE -> setOf(AudioCardKey.DENOISE)
        Segment.MINE -> setOf(AudioCardKey.MY_PITCH, AudioCardKey.VITALITY, AudioCardKey.OWNER_GATE, AudioCardKey.MINE_MORE)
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

    /** 只有真在播放（淡入目标 > 0，且变声在跑、有人取数据）才逐帧转动；暂停 / 没开变声 / 减弱动效时不请求帧。 */
    fun spins(fadeTarget: Float, reduceMotion: Boolean, live: Boolean = true): Boolean = !reduceMotion && live && fadeTarget > 0f
}

/** T-120 伴奏卡此刻的状态（纯 JVM，可单测）：标题下那一行怎么写、主按钮是播放还是暂停。 */
internal object BackingTrackPolicy {
    enum class Kind { NONE, WAITING, PLAYING, PAUSED, ENDED, BROKEN }

    data class View(val kind: Kind, val playedSeconds: Int = 0, val totalSeconds: Int = 0)

    /**
     * 伴奏由变声的播放线程取走，没开变声时按下播放只是「准备好」，要如实写明，不装作正在放。
     * [ended] = 解码收工且缓冲取空；一个样本都没放出来就到头，说明这个文件解不开。
     */
    fun view(
        hasTrack: Boolean, armed: Boolean, live: Boolean, ended: Boolean,
        consumedSamples: Long, durationMs: Long, sampleRate: Int,
    ): View = View(
        kind = when {
            !hasTrack -> Kind.NONE
            ended -> if (consumedSamples > 0L) Kind.ENDED else Kind.BROKEN
            !armed -> Kind.PAUSED
            live -> Kind.PLAYING
            else -> Kind.WAITING
        },
        playedSeconds = VinylMotion.playedSeconds(consumedSamples, sampleRate),
        totalSeconds = (durationMs.coerceAtLeast(0L) / 1_000L).toInt(),
    )

    /** 主按钮此刻是「暂停」（再点一下就停），否则是「播放」。 */
    fun showsPause(view: View): Boolean = view.kind == Kind.PLAYING || view.kind == Kind.WAITING

    /** 没选曲子、或文件解不开时播放键置灰，不留一颗点了没反应的按钮。 */
    fun playable(view: View): Boolean = view.kind != Kind.NONE && view.kind != Kind.BROKEN

    fun status(view: View): String {
        val clock = "${view.playedSeconds}s / ${if (view.totalSeconds > 0) "${view.totalSeconds}s" else "--"}"
        return when (view.kind) {
            Kind.NONE -> "选一首本地音乐当伴奏"
            Kind.WAITING -> "已就绪，开启变声后开始播放"
            Kind.PLAYING -> "已播放 $clock"
            Kind.PAUSED -> "已暂停 · $clock"
            Kind.ENDED -> "已放完，再点播放从头开始"
            Kind.BROKEN -> "这个文件放不了，换一首试试"
        }
    }
}
