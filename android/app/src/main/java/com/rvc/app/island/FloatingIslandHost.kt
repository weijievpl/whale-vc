/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Insets
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.DisplayCutout
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.rvc.app.AppPrefs
import com.rvc.app.LocalGlassReduceMotion
import com.rvc.app.PrefStore
import com.rvc.app.REDUCE_MOTION_KEY
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * WindowManager bridge (T-120). All LayoutParams x/y values are screen-pixel left/top offsets under
 * TOP|START gravity.
 *
 * 胶囊和控制台各用一扇窗口，大小在动画里从不改变：外形由界面层按进度裁出来，宿主只跟着同一个进度挪窗口。
 * 换形态一律先挂新窗口、等它画出第一帧再拆旧的，中间不出现空白帧。
 *
 * 胶囊停稳后，宿主趁空把下一次要用的控制台先排好、藏着待命（T-129，见 [IslandPrewarmPolicy]）：点开时直接亮出来。
 */
internal class FloatingIslandHost(
    private val context: Context,
    /** 挂不上窗口（权限被收回、系统拒绝）：由服务关掉开关并说明原因。 */
    private val onUnavailable: () -> Unit,
) {
    /** 屏幕上的一扇窗口，连同它自己的动画与位置。 */
    private class IslandWindow(
        val kind: IslandPresence,
        val mode: IslandTriggerMode,
        val params: WindowManager.LayoutParams,
        val motion: IslandMotion,
        /** 按什么环境排的版。 */
        val key: IslandPrewarmPolicy.Key,
        /** 贴着挖孔那一端的胶囊（屏幕坐标）：从它长出来，也缩回它。 */
        var capsule: CutoutAnchorCalculator.RectPx,
        var track: IslandTrack,
        seed: IslandSeed,
    ) {
        /** 只在图层与绘制阶段读。 */
        var seed by mutableStateOf(seed)
        val owner = IslandLifecycleHost()
        lateinit var view: IslandWindowView
        /** 控制台里垫着的那份胶囊量出来的真实大小。 */
        var face: IntSize? = null

        var leaving = false
        /** 第几次缩回去：迟到的兜底定时器只认自己那一次。 */
        var turn = 0
        /** 用户拖过它。 */
        var moved = false
    }

    private val wm = context.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = AppPrefs.of(context, PrefStore.ISLAND)
    private val density: Float get() = context.resources.displayMetrics.density

    private var wanted = IslandPresence.HIDDEN
    private var current: IslandWindow? = null
    /** 已被新窗口盖住、等交接完再拆的旧窗口（hide() 时一并立即回收）。 */
    private val retired = mutableListOf<IslandWindow>()
    /** 排好了藏着待命的控制台。只在屏幕上是胶囊时才有，而且一定比那枚胶囊挂得晚，亮出来就盖在它上面。 */
    private var spare: IslandWindow? = null
    private val prewarm = Runnable { prepareSpare() }

    private var anchorWasPersisted = false
    /** 上次排版时的物理屏尺寸：小窗 / 分屏只改进程配置，物理屏不变就不重算锚点。 */
    private var laidOutDisplay: IslandLayoutStabilityPolicy.DisplaySizePx? = null
    private var cutout: DisplayCutout? = null
    /** 【第三波 6b】收起态胶囊中间的挖孔留空（dp），随物理挖孔重算；胶囊宽度由 IslandCapsuleLayout 唯一决定。 */
    private var capsuleGapDp = IslandCapsuleLayout.MIN_GAP_DP
    private var capsuleSideDp = IslandCapsuleLayout.SIDE_MIN_DP
    /** 控制台自动停放的范围，以及手指能把它拖到多远。边衬要跨进程问系统，所以只在挂窗口前量一次，拖动时不再问。 */
    private var safeArea = IslandPlacementPolicy.AreaPx(0, 0, 0, 0)
    private var reach = IslandPlacementPolicy.ReachPx(0, 0, 0, 0, 0)

    /** 让屏幕上变成 [target] 的样子。可以反复调用：已经是了就什么也不做，正往回缩就掉头。 */
    fun present(target: IslandPresence) {
        wanted = target
        val window = current
        when (IslandStagePolicy.step(window?.kind, target)) {
            IslandStagePolicy.Step.NOTHING -> Unit
            IslandStagePolicy.Step.ATTACH -> attach(target, window)
            IslandStagePolicy.Step.LEAVE -> window?.let(::leave)
            IslandStagePolicy.Step.STAY -> window?.let(::stay)
        }
    }

    /** 立刻收掉一切窗口（关掉开关、服务停止、权限没了）：不留残窗，排队中的动作也全部作废。 */
    fun hide() {
        wanted = IslandPresence.HIDDEN
        handler.removeCallbacksAndMessages(null)
        disposeRetired()
        dropSpare()
        val window = current ?: return
        current = null
        dispose(window)
    }

    fun onConfigurationChanged() {
        // 主界面进小米小窗 / 分屏时，本进程配置跟着小窗变，但物理屏没变：灵动岛原地不动，
        // 绝不按小窗宽度重算居中锚点。只有旋转 / 折叠 / 分辨率变化才重新放置。
        val display = physicalDisplaySize()
        if (!IslandLayoutStabilityPolicy.displayChanged(laidOutDisplay, display)) return
        laidOutDisplay = display
        // 只重排已显示的岛：用户关掉悬浮后，配置变化不得把它重新弹出来。
        val window = current ?: return
        if (window.leaving) finishLeaving(window) else attach(window.kind, window, recenter = true)
    }

    /** 忘掉胶囊被拖到的位置，回到挖孔正中。 */
    fun resetToSafeAnchor() {
        forgetAnchor()
        val window = current ?: return
        if (window.kind == IslandPresence.CAPSULE && !window.leaving) moveTo(window, initialAnchor(capsuleWidthPx(window)))
    }

    fun updatePosition(x: Int, y: Int) {
        val window = current ?: return
        if (window.kind != IslandPresence.CAPSULE || window.leaving) return
        val anchor = clampCapsule(window, x, y)
        moveTo(window, anchor)
        persistAnchor(anchor)
    }

    // ---------------------------------------------------------------- 上场

    /**
     * 挂一扇新窗口。[previous] 是此刻屏幕上的那一扇：新窗口从它的位置接手，画出第一帧后才拆掉它。
     * [recenter] = true（旋转 / 折叠之后）：旧位置已经没有意义，直接在新位置停稳。
     */
    private fun attach(kind: IslandPresence, previous: IslandWindow?, recenter: Boolean = false) {
        if (!Settings.canDrawOverlays(context)) {
            hide()
            onUnavailable()
            return
        }
        val ready = if (kind == IslandPresence.PANEL && !recenter) takeSpare() else null
        if (ready != null) {
            reveal(ready, previous)
            return
        }
        dropSpare()
        measureDisplay()
        val window = build(kind, previous, recenter)
        window.view = createView(window)
        afterFirstFrame(window, if (previous == null) 0L else IslandMotionPolicy.HANDOFF_MS)
        try {
            wm.addView(window.view, window.params)
        } catch (_: RuntimeException) {
            window.owner.close()
            hide()
            onUnavailable()
            return
        }
        current = window
        if (previous != null) retired += previous
    }

    /** 算好一扇窗口有多大、从哪里长出来、停在哪里；还没有挂上去。 */
    private fun build(kind: IslandPresence, previous: IslandWindow?, recenter: Boolean): IslandWindow {
        val mode = IslandStateBus.snapshot.value.triggerMode
        val panel = kind == IslandPresence.PANEL
        val reduced = reduceMotion()
        val capsule = capsuleRect(mode, previous, recenter)

        val width = if (panel) IslandPlacementPolicy.panelWidthPx(displayWidthPx(), density) else WindowManager.LayoutParams.WRAP_CONTENT
        val track = if (panel) {
            val guess = (IslandPlacementPolicy.PANEL_HEIGHT_GUESS_DP * density).roundToInt()
            IslandTrack(
                IslandPlacementPolicy.dock(capsule, width, displayWidthPx()),
                IslandPlacementPolicy.home(capsule, width, guess, safeArea),
            )
        } else IslandPlacementPolicy.PointPx(capsule.left, capsule.top).let { IslandTrack(it, it) }

        // 从胶囊换成胶囊（换了触发模式）、或控制台缩成了胶囊：两边此刻一模一样，直接停稳。
        // 减弱动效时控制台是原地淡出的，胶囊要自己淡入。
        val seamless = !panel && previous != null && (previous.kind == kind || !reduced)
        val motion = IslandMotion(reduced = reduced, arrived = recenter || seamless, fades = previous == null)
        val window = IslandWindow(
            kind = kind,
            mode = mode,
            params = layoutParams(panel, mode, width),
            motion = motion,
            key = layoutKey(laidOutDisplay ?: physicalDisplaySize()),
            capsule = capsule,
            track = track,
            seed = if (panel) panelSeed(capsule, track.dockX, face = null) else holeSeed(capsule),
        )
        window.params.x = track.x(motion.form).roundToInt()
        window.params.y = track.y(motion.form).roundToInt()
        window.owner.create()
        return window
    }

    // ---------------------------------------------------------------- 备好的控制台

    /** 排版时记的是当时量过的那块屏幕，取用时拿此刻的屏幕来对。 */
    private fun layoutKey(display: IslandLayoutStabilityPolicy.DisplaySizePx) = IslandPrewarmPolicy.Key(
        display = display,
        density = density,
        fontScale = context.resources.configuration.fontScale,
        reduced = reduceMotion(),
        mode = IslandStateBus.snapshot.value.triggerMode,
    )

    private fun schedulePrewarm() {
        handler.removeCallbacks(prewarm)
        handler.postDelayed(prewarm, IslandPrewarmPolicy.DELAY_MS)
    }

    /**
     * 胶囊停稳了：把下一次要用的控制台排好挂上，但不显示，所以没有画面，也接不到触摸。
     * 用 INVISIBLE 而不是 GONE：前者系统照常给窗口排尺寸，后者连它要多大都不记，亮出来时还得重排一遍。
     */
    private fun prepareSpare() {
        val shown = current ?: return
        when (IslandPrewarmPolicy.next(shown.kind, shown.leaving, dragging = shown.view.onFingerMove != null, ready = spare != null)) {
            IslandPrewarmPolicy.Step.SKIP -> return
            IslandPrewarmPolicy.Step.LATER -> return schedulePrewarm()
            IslandPrewarmPolicy.Step.PREPARE -> Unit
        }
        val window = build(IslandPresence.PANEL, shown, recenter = false)
        window.view = createView(window)
        window.view.visibility = View.INVISIBLE
        try {
            wm.addView(window.view, window.params)
        } catch (_: RuntimeException) {
            // 备不成不要紧：点开时照常现建，真有问题那时再说。
            window.owner.close()
            return
        }
        spare = window
    }

    /** 备好的那一扇还对得上此刻的屏幕和设置就交出来；对不上的当场拆掉。 */
    private fun takeSpare(): IslandWindow? {
        val window = spare?.takeIf { it.key == layoutKey(physicalDisplaySize()) }
        if (window == null) dropSpare() else spare = null
        return window
    }

    private fun dropSpare() {
        val window = spare ?: return
        spare = null
        dispose(window)
    }

    /** 备好的控制台亮出来：先摆到胶囊此刻的位置上再显示，第一帧就与胶囊重合；界面早就排好了，点下去几乎立刻就动。 */
    private fun reveal(window: IslandWindow, previous: IslandWindow?) {
        val capsule = capsuleRect(window.mode, previous, recenter = false)
        val dock = IslandPlacementPolicy.dock(capsule, window.params.width, displayWidthPx())
        window.capsule = capsule
        window.track = IslandTrack(dock, panelHome(window))
        window.seed = panelSeed(capsule, dock.x.toFloat(), window.face)
        window.motion.fades = previous == null
        afterFirstFrame(window, if (previous == null) 0L else IslandMotionPolicy.HANDOFF_MS)
        current = window
        if (previous != null) retired += previous
        place(window)
        window.view.visibility = View.VISIBLE
    }

    private fun createView(window: IslandWindow): IslandWindowView {
        val grip = Grip(window)
        val gap = capsuleGapDp
        val side = capsuleSideDp
        val view = IslandWindowView(context, onOutsideTouch = { onOutsideTouch(window) }) {
            IslandWindowScope(window.motion) {
                if (window.kind == IslandPresence.PANEL) IslandConsole(
                    motion = window.motion,
                    seed = { window.seed },
                    panelWidthPx = window.params.width,
                    grip = grip,
                    onMoveTo = { spot -> movePanelTo(window, spot) },
                    onCapsuleMeasured = { size -> onCapsuleMeasured(window, size) },
                    holeGapDp = gap,
                    sideColumnDp = side,
                ) else IslandCollapsedCapsule(
                    motion = window.motion,
                    seed = { window.seed },
                    grip = grip,
                    microDot = IslandTriggerPolicy.isMicroDot(window.mode),
                    holeGapDp = gap,
                    sideColumnDp = side,
                )
            }
        }
        view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        view.setViewTreeLifecycleOwner(window.owner)
        view.setViewTreeSavedStateRegistryOwner(window.owner)
        view.setViewTreeViewModelStoreOwner(window.owner)
        view.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            // 每次挪窗口都会回到这里：大小没变就不理，否则会形成「重排 → 回调 → 重排」的自激抖动。
            if (right - left == oldRight - oldLeft && bottom - top == oldBottom - oldTop) return@addOnLayoutChangeListener
            onMeasured(window, right - left, bottom - top)
        }
        return view
    }

    /** 界面层的公共环境：减弱动效与字号上限跟主界面一致，动画用界面自己的作用域跑。 */
    @Composable
    private fun IslandWindowScope(motion: IslandMotion, content: @Composable () -> Unit) {
        val density = LocalDensity.current
        val scope = rememberCoroutineScope()
        DisposableEffect(motion) {
            motion.start(scope)
            onDispose { }
        }
        CompositionLocalProvider(
            LocalGlassReduceMotion provides motion.reduced,
            LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(MAX_FONT_SCALE)),
            content = content,
        )
    }

    private fun layoutParams(panel: Boolean, mode: IslandTriggerMode, width: Int) = WindowManager.LayoutParams(
        width,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        IslandWindowPolicy.islandFlags(expanded = panel, mode = mode),
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
        // 位置由我们逐帧给出：系统自带的移动动画会让窗口总是慢半拍，拖动时追不上手指。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) setCanPlayMoveAnimation(false)
    }

    /**
     * 新窗口画出第一帧后就开始动（它盖在旧窗口上面，不必等旧的让开），再过 [handoffMs] 确定已经上屏，才让旧窗口退下。
     * 迟迟不画（灭屏、系统正忙）也有兜底。
     */
    private fun afterFirstFrame(window: IslandWindow, handoffMs: Long) {
        val start = Runnable { enter(window) }
        val relieve = Runnable { handOver(window) }
        window.view.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                window.view.viewTreeObserver.removeOnPreDrawListener(this)
                handler.removeCallbacks(start)
                handler.removeCallbacks(relieve)
                handler.postDelayed(start, minOf(handoffMs, IslandMotionPolicy.START_MS))
                handler.postDelayed(relieve, handoffMs)
                return true
            }
        })
        handler.postDelayed(start, IslandMotionPolicy.FIRST_FRAME_TIMEOUT_MS)
        handler.postDelayed(relieve, IslandMotionPolicy.FIRST_FRAME_TIMEOUT_MS)
    }

    private fun enter(window: IslandWindow) {
        if (current !== window) return
        if (!window.leaving && !window.motion.arrived) go(window, 1f)
        if (window.kind == IslandPresence.CAPSULE) schedulePrewarm()
    }

    /** 旧窗口退下。动画正跑着就只是隐去，拆窗口这种重活等停稳了再做，免得正好掉一帧。 */
    private fun handOver(window: IslandWindow) {
        if (current !== window) return
        if (window.motion.arrived) disposeRetired() else retired.forEach { it.view.veil() }
    }

    // ---------------------------------------------------------------- 退场

    private fun leave(window: IslandWindow) {
        // 什么也不留时靠近挖孔顺便淡掉；要留下胶囊时外形必须一直实着，才接得上。
        window.motion.fades = wanted == IslandPresence.HIDDEN
        if (window.leaving) return
        window.leaving = true
        window.view.acceptsTouch = false
        if (window.kind == IslandPresence.PANEL) {
            // 收起必回顶部正中：不管控制台被拖到哪里、胶囊之前停在哪里。
            forgetAnchor()
            val capsule = capsuleRect(IslandStateBus.snapshot.value.triggerMode, previous = null, recenter = true)
            val dock = IslandPlacementPolicy.dock(capsule, window.params.width, displayWidthPx())
            window.capsule = capsule
            window.track = window.track.headingToDock(window.motion.form, dock)
            window.seed = panelSeed(capsule, dock.x.toFloat(), window.face)
        }
        go(window, 0f)
        val turn = ++window.turn
        handler.postDelayed({ if (window.turn == turn) finishLeaving(window) }, IslandMotionPolicy.LEAVE_TIMEOUT_MS)
    }

    /** 缩到一半又要它了：掉头，窗口不重建。 */
    private fun stay(window: IslandWindow) {
        if (window.kind == IslandPresence.CAPSULE && window.mode != IslandStateBus.snapshot.value.triggerMode) {
            attach(IslandPresence.CAPSULE, window)
            return
        }
        if (!window.leaving) return
        window.leaving = false
        window.view.acceptsTouch = true
        if (window.kind == IslandPresence.CAPSULE) schedulePrewarm()
        if (window.kind == IslandPresence.PANEL) {
            window.moved = false
            window.track = window.track.headingToRest(window.motion.form, panelHome(window))
        }
        go(window, 1f)
    }

    private fun finishLeaving(window: IslandWindow) {
        if (current !== window || !window.leaving) return
        if (IslandStagePolicy.afterLeaving(window.kind, wanted) == IslandPresence.CAPSULE) {
            attach(IslandPresence.CAPSULE, window)
            return
        }
        current = null
        // 刚挂上就被收走时，被它盖住的旧窗口还没来得及拆。
        disposeRetired()
        dropSpare()
        dispose(window)
    }

    private fun disposeRetired() {
        retired.forEach(::dispose)
        retired.clear()
    }

    private fun dispose(window: IslandWindow) {
        runCatching { window.view.disposeComposition() }
        runCatching { wm.removeViewImmediate(window.view) }
        window.owner.close()
    }

    // ---------------------------------------------------------------- 位置

    private fun go(window: IslandWindow, target: Float) {
        val travel = hypot(window.track.restX - window.track.dockX, window.track.restY - window.track.dockY)
        window.motion.go(
            target = target,
            travelPx = maxOf(travel, window.view.width.toFloat(), window.view.height.toFloat()),
            onFrame = { place(window) },
            onArrived = { if (target == 0f) finishLeaving(window) else if (current === window) disposeRetired() },
        )
    }

    /** 按当前进度摆窗口；位置没变就不打扰系统。 */
    private fun place(window: IslandWindow) {
        if (current !== window) return
        val progress = window.motion.form.coerceAtLeast(0f)
        val x = window.track.x(progress).roundToInt()
        val y = window.track.y(progress).roundToInt()
        val params = window.params
        if (params.x == x && params.y == y) return
        params.x = x
        params.y = y
        runCatching { wm.updateViewLayout(window.view, params) }
    }

    /** 直接停到这里，不管动画走到哪一步。 */
    private fun moveTo(window: IslandWindow, point: IslandPlacementPolicy.PointPx) {
        window.track = IslandTrack(point, point)
        place(window)
    }

    private fun moveTo(window: IslandWindow, anchor: CutoutAnchorCalculator.AnchorPx) =
        moveTo(window, IslandPlacementPolicy.PointPx(anchor.x, anchor.y))

    /** 窗口第一次量出大小，或内容变了高度（音色列表载入、音效增减）。 */
    private fun onMeasured(window: IslandWindow, width: Int, height: Int) {
        if (current !== window || window.leaving || width <= 0 || height <= 0) return
        val here = IslandPlacementPolicy.PointPx(window.track.restX.roundToInt(), window.track.restY.roundToInt())
        val target = when {
            window.kind == IslandPresence.PANEL && window.moved -> IslandPlacementPolicy.roam(here.x, here.y, width, height, reach, density)
            window.kind == IslandPresence.PANEL -> panelHome(window)
            // 胶囊只为首次放置按真实宽度居中一次；用户拖过、存过的位置一律不动。
            IslandLayoutStabilityPolicy.canAutoRecenter(anchorWasPersisted, window.moved, collapsed = true) ->
                initialAnchor(width).let { IslandPlacementPolicy.PointPx(it.x, it.y) }
            else -> return
        }
        if (!IslandLayoutStabilityPolicy.movedBeyondTolerance(here.x, here.y, target.x, target.y)) return
        window.track = if (window.kind == IslandPresence.PANEL) window.track.headingToRest(window.motion.form, target) else IslandTrack(target, target)
        place(window)
    }

    private fun onCapsuleMeasured(window: IslandWindow, size: IntSize) {
        if (size.width <= 0 || size.height <= 0) return
        window.face = size
        window.seed = window.seed.copy(width = size.width.toFloat(), height = size.height.toFloat())
    }

    private fun onOutsideTouch(window: IslandWindow) {
        // 拖走了就是要一边用别的应用一边看着它，点窗口外面不收；没拖过的照旧点外面就收起。
        if (current !== window || window.kind != IslandPresence.PANEL || window.leaving || window.moved) return
        IslandStateBus.command(IslandCommand.SetExpanded(false))
    }

    private fun movePanelTo(window: IslandWindow, spot: IslandPlacementPolicy.Spot) {
        if (current !== window || window.leaving) return
        window.moved = true
        moveTo(window, IslandPlacementPolicy.spot(spot, window.params.width, window.view.height, safeArea))
    }

    /** 手指拖着窗口走：位移按手指的屏幕坐标算，与窗口自己挪到哪里无关。 */
    private inner class Grip(private val window: IslandWindow) : IslandGrip {
        private var dragging = false
        private var fingerX = 0f
        private var fingerY = 0f
        private var originX = 0
        private var originY = 0

        override fun press() = window.view.finger.hold()

        override fun drag() {
            if (current !== window || window.leaving) return
            dragging = true
            window.moved = true
            fingerX = window.view.finger.x
            fingerY = window.view.finger.y
            originX = window.params.x
            originY = window.params.y
            moveTo(window, IslandPlacementPolicy.PointPx(originX, originY))
            window.view.onFingerMove = ::follow
        }

        private fun follow() {
            if (current !== window || window.leaving) return
            val x = originX + (window.view.finger.x - fingerX).roundToInt()
            val y = originY + (window.view.finger.y - fingerY).roundToInt()
            if (window.kind == IslandPresence.PANEL) {
                moveTo(window, IslandPlacementPolicy.roam(x, y, window.params.width, window.view.height, reach, density))
            } else moveTo(window, clampCapsule(window, x, y))
        }

        override fun release() {
            window.view.onFingerMove = null
            window.view.finger.release()
            if (!dragging) return
            dragging = false
            if (window.kind == IslandPresence.CAPSULE && current === window && !window.leaving) dropCapsule(window)
        }
    }

    /** 松手：靠近顶部就吸回挖孔正中，其余地方原地停下并记住。 */
    private fun dropCapsule(window: IslandWindow) {
        val here = CutoutAnchorCalculator.AnchorPx(window.params.x, window.params.y)
        val anchor = enforceSafeTouchAnchor(
            CutoutAnchorCalculator.magnetToTopCutout(
                here,
                displayWidthPx(),
                capsuleWidthPx(window),
                cutout?.safeInsetTop ?: 0,
                cutoutRects(),
                magnetBandPx = (48f * density).toInt(),
                minimumTopPx = capsuleMinTopPx(),
            ),
        )
        moveTo(window, anchor)
        persistAnchor(anchor)
    }

    private fun clampCapsule(window: IslandWindow, x: Int, y: Int): CutoutAnchorCalculator.AnchorPx {
        val height = window.view.height.takeIf { it > 0 } ?: estimatedPillHeightPx()
        return enforceSafeTouchAnchor(
            CutoutAnchorCalculator.clampCollapsedAnchor(x, y, displayWidthPx(), displayHeightPx(), capsuleWidthPx(window), height),
        )
    }

    /** 正显示着的胶囊有多宽；还没量出来就按分栏算。 */
    private fun capsuleWidthPx(window: IslandWindow): Int = window.view.width.takeIf { it > 0 } ?: collapsedWidthPx(window.mode)

    /** 展开后默认停的地方。 */
    private fun panelHome(window: IslandWindow): IslandPlacementPolicy.PointPx {
        val height = window.view.height.takeIf { it > 0 } ?: (IslandPlacementPolicy.PANEL_HEIGHT_GUESS_DP * density).roundToInt()
        return IslandPlacementPolicy.home(window.capsule, window.params.width, height, safeArea)
    }

    /** 控制台缩回去时要重合的那枚胶囊，坐标换到控制台窗口里；大小以里面那份胶囊实际量到的 [face] 为准。 */
    private fun panelSeed(capsule: CutoutAnchorCalculator.RectPx, dockX: Float, face: IntSize?) =
        IslandSeed((face?.width ?: capsule.width).toFloat(), (face?.height ?: capsule.height).toFloat(), capsule.centerX - dockX)

    /** 胶囊缩没的地方：挖孔那么大的一个圆；没有挖孔就缩成一个小点。 */
    private fun holeSeed(capsule: CutoutAnchorCalculator.RectPx): IslandSeed {
        val size = (topCutoutWidthPx() ?: (IslandCapsuleLayout.MICRO_DOT_DP * density).toInt()).coerceIn(1, capsule.height.coerceAtLeast(1))
        return IslandSeed(size.toFloat(), size.toFloat())
    }

    /** 胶囊在屏幕上的位置：正显示着就用它真实的位置与大小，否则用记住的锚点，再不然就是挖孔正中。 */
    private fun capsuleRect(mode: IslandTriggerMode, previous: IslandWindow?, recenter: Boolean): CutoutAnchorCalculator.RectPx {
        val shown = previous?.takeIf { it.kind == IslandPresence.CAPSULE && it.mode == mode && it.view.width > 0 && !recenter }
        if (shown != null) {
            val params = shown.params
            return CutoutAnchorCalculator.RectPx(params.x, params.y, params.x + shown.view.width, params.y + shown.view.height)
        }
        val width = collapsedWidthPx(mode)
        val height = if (IslandTriggerPolicy.isMicroDot(mode)) width else estimatedPillHeightPx()
        val saved = if (recenter) null else readAnchor()
        anchorWasPersisted = saved != null
        val anchor = if (saved == null) initialAnchor(width) else enforceSafeTouchAnchor(
            CutoutAnchorCalculator.clampCollapsedAnchor(saved.x, saved.y, displayWidthPx(), displayHeightPx(), width, height),
        )
        return CutoutAnchorCalculator.RectPx(anchor.x, anchor.y, anchor.x + width, anchor.y + height)
    }

    private fun initialAnchor(pillWidthPx: Int): CutoutAnchorCalculator.AnchorPx =
        // 灵动岛回归原生顶部挖孔正中位置（约 6dp 贴合挖孔），不压进页面内容区。
        enforceSafeTouchAnchor(
            CutoutAnchorCalculator.initialCollapsedAnchor(
                // 两栏等宽：胶囊自身中心即留空区中心，直接以胶囊中心对准挖孔中心（不再传非对称偏移）。
                displayWidthPx(), pillWidthPx, cutout?.safeInsetTop ?: 0, cutoutRects(), fallbackTopPx = capsuleMinTopPx(),
            ),
        )

    private fun enforceSafeTouchAnchor(anchor: CutoutAnchorCalculator.AnchorPx): CutoutAnchorCalculator.AnchorPx {
        val maxY = (displayHeightPx() - estimatedPillHeightPx()).coerceAtLeast(0)
        return anchor.copy(y = anchor.y.coerceIn(0, maxY))
    }

    /** 胶囊离屏幕上边至少留这么多。 */
    private fun capsuleMinTopPx(): Int {
        val minTop = (6f * context.resources.displayMetrics.density).toInt()
        return minTop
    }

    // ---------------------------------------------------------------- 屏幕

    /** 挂窗口前重新量一次屏幕：物理屏尺寸、挖孔、系统栏，以及由它们决定的胶囊分栏和控制台活动范围。 */
    private fun measureDisplay() {
        laidOutDisplay = physicalDisplaySize()
        val insets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wm.maximumWindowMetrics.windowInsets }.getOrNull()
        } else null
        // 悬浮窗服务拿到的窗口边衬在部分系统上是空的，所以挖孔再向屏幕本身问一次。
        cutout = insets?.displayCutout ?: runCatching {
            context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.cutout
        }.getOrNull()
        capsuleGapDp = IslandCapsuleLayout.gapDp(topCutoutWidthPx(), context.resources.displayMetrics.density)
        capsuleSideDp = capsuleSideColumnDp()
        measureSafeArea(insets)
    }

    /**
     * 自动停放的范围：状态栏以下、导航条以上，横屏时两侧再让开挖孔。
     * 手指能拖到的范围宽得多，只避开系统会先拿走触摸的地方（竖屏的状态栏、两侧返回手势、底部手势条）。
     */
    private fun measureSafeArea(insets: WindowInsets?) {
        var statusTop = 0
        var sideGesture = 0
        var navigation: Insets = Insets.of(0, 0, 0, if (insets == null) dimenPx("navigation_bar_height") else 0)
        if (insets != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            statusTop = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
            navigation = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
            sideGesture = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemGestures()).let { maxOf(it.left, it.right) }
        }
        val cutoutTop = cutout?.safeInsetTop ?: 0
        val statusDimen = dimenPx("status_bar_height")
        val width = displayWidthPx()
        val height = displayHeightPx()
        safeArea = IslandPlacementPolicy.safeArea(
            displayWidthPx = width,
            displayHeightPx = height,
            safeTopPx = IslandWindowPolicy.panelTopPx(
                landscape = width > height,
                expandedSafeTopPx = IslandWindowPolicy.expandedSafeTopPx(cutoutTop, statusTop, statusDimen, density),
                density = density,
            ),
            insetLeftPx = maxOf(cutout?.safeInsetLeft ?: 0, navigation.left),
            insetRightPx = maxOf(cutout?.safeInsetRight ?: 0, navigation.right),
            insetBottomPx = maxOf(cutout?.safeInsetBottom ?: 0, navigation.bottom),
            density = density,
        )
        reach = IslandPlacementPolicy.reach(
            displayWidthPx = width,
            displayHeightPx = height,
            statusBarPx = IslandWindowPolicy.statusBarPx(cutoutTop, statusTop, statusDimen, density),
            sideGesturePx = sideGesture,
            bottomInsetPx = navigation.bottom,
            density = density,
        )
    }

    private fun dimenPx(name: String): Int {
        val id = context.resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) context.resources.getDimensionPixelSize(id) else 0
    }

    /**
     * 物理屏尺寸。不能用 currentWindowMetrics / displayMetrics：主界面进小窗后，本进程（含悬浮岛服务）
     * 的配置会跟着小窗变成小窗尺寸，按它居中灵动岛就会跳到小窗中间。
     */
    private fun physicalDisplaySize(): IslandLayoutStabilityPolicy.DisplaySizePx =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            IslandLayoutStabilityPolicy.DisplaySizePx(bounds.width(), bounds.height())
        } else {
            val real = android.graphics.Point()
            @Suppress("DEPRECATION")
            val display = wm.defaultDisplay
            display.getRealSize(real)
            IslandLayoutStabilityPolicy.DisplaySizePx(real.x, real.y)
        }

    private fun displayWidthPx(): Int = (laidOutDisplay ?: physicalDisplaySize()).width

    private fun displayHeightPx(): Int = (laidOutDisplay ?: physicalDisplaySize()).height

    /** 【第三波 6b】胶囊宽度与 Compose 布局同源（两栏 + 挖孔留空），居中 / 磁吸不再按 128dp 估算。 */
    private fun collapsedWidthPx(mode: IslandTriggerMode): Int {
        val widthDp = if (IslandTriggerPolicy.isMicroDot(mode)) IslandCapsuleLayout.MICRO_DOT_DP else IslandCapsuleLayout.widthDp(capsuleGapDp, capsuleSideDp)
        return (widthDp * context.resources.displayMetrics.density).toInt()
    }

    private fun estimatedPillHeightPx() = (40f * context.resources.displayMetrics.density).toInt()

    /** 两栏共同宽度：按物理屏宽与顶部挖孔中心反推（不随小窗 / 分屏的应用窗口变化）。 */
    private fun capsuleSideColumnDp(): Float {
        val density = context.resources.displayMetrics.density.takeIf { it > 0f } ?: return IslandCapsuleLayout.SIDE_MIN_DP
        return IslandCapsuleLayout.sideDp(displayWidthPx() / density, topCutoutRect()?.exactCenterX()?.div(density), capsuleGapDp)
    }

    private fun cutoutRects(): List<CutoutAnchorCalculator.RectPx> =
        cutout?.boundingRects.orEmpty().map { CutoutAnchorCalculator.RectPx(it.left, it.top, it.right, it.bottom) }

    /** 顶部挖孔中最靠近屏幕中线的那一个的物理宽度（像素）；没有顶部挖孔返回 null。 */
    private fun topCutoutWidthPx(): Int? = topCutoutRect()?.width()

    private fun topCutoutRect(): android.graphics.Rect? {
        val cutout = cutout ?: return null
        val center = displayWidthPx() / 2f
        return cutout.boundingRects
            .filter { it.width() > 0 && it.top <= cutout.safeInsetTop }
            .minByOrNull { kotlin.math.abs(it.exactCenterX() - center) }
    }

    /** 应用里的「减弱动效」与系统的「移除动画」任一打开都算。 */
    private fun reduceMotion(): Boolean =
        AppPrefs.main(context).getBoolean(REDUCE_MOTION_KEY, false) || !ValueAnimator.areAnimatorsEnabled()

    // ---------------------------------------------------------------- 记住的位置

    private fun readAnchor(): CutoutAnchorCalculator.AnchorPx? {
        val hasX = prefs.contains(KEY_X_V7)
        val hasY = prefs.contains(KEY_Y_V7)
        val hasLegacy = LEGACY_KEYS.any(prefs::contains)
        if (!CutoutAnchorCalculator.shouldResetLegacyAnchor(hasX, hasY, hasLegacy, hasLegacy)) {
            return CutoutAnchorCalculator.AnchorPx(prefs.getInt(KEY_X_V7, 0), prefs.getInt(KEY_Y_V7, 0))
        }
        if (hasX || hasY || hasLegacy) forgetAnchor()
        return null
    }

    private fun persistAnchor(anchor: CutoutAnchorCalculator.AnchorPx) {
        anchorWasPersisted = true
        prefs.edit().putInt(KEY_X_V7, anchor.x).putInt(KEY_Y_V7, anchor.y).apply {
            LEGACY_KEYS.forEach(::remove)
        }.apply()
    }

    private fun forgetAnchor() {
        anchorWasPersisted = false
        prefs.edit().remove(KEY_X_V7).remove(KEY_Y_V7).apply {
            LEGACY_KEYS.forEach(::remove)
        }.apply()
    }

    private companion object {
        /** 与主界面同一个上限：字再大，胶囊和控制台的一行也放不下。 */
        const val MAX_FONT_SCALE = 1.15f

        const val KEY_X_V2 = "collapsed_x_px_v2"
        const val KEY_Y_V2 = "collapsed_y_px_v2"
        const val KEY_X_V3 = "collapsed_x_px_v3"
        const val KEY_Y_V3 = "collapsed_y_px_v3"
        const val KEY_X_V4 = "collapsed_x_px_v4"
        const val KEY_Y_V4 = "collapsed_y_px_v4"
        const val KEY_X_V5 = "collapsed_x_px_v5"
        const val KEY_Y_V5 = "collapsed_y_px_v5"
        // 【去 AI 味 I1】非对称分栏后旧的居中锚点会让留空偏离摄像头：升级到 v6，v5 一并按旧键清理并重新居中。
        const val KEY_X_V6 = "collapsed_x_px_v6"
        const val KEY_Y_V6 = "collapsed_y_px_v6"
        // 【真机验收】改回左右对称后 v6 的锚点是按留空区偏移存的：升级到 v7，v6 一并按旧键清理并重新居中一次。
        const val KEY_X_V7 = "collapsed_x_px_v7"
        const val KEY_Y_V7 = "collapsed_y_px_v7"
        val LEGACY_KEYS = listOf("collapsed_x_px", "collapsed_y_px", "x", "y", KEY_X_V2, KEY_Y_V2, KEY_X_V3, KEY_Y_V3, KEY_X_V4, KEY_Y_V4, KEY_X_V5, KEY_Y_V5, KEY_X_V6, KEY_Y_V6)
    }
}
