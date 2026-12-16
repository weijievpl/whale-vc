/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island


import com.rvc.app.AppPrefs
import com.rvc.app.PrefStore
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.rvc.app.GlassPalette

/**
 * WindowManager bridge. All LayoutParams x/y values are screen-pixel left/top offsets under
 * TOP|START gravity. The collapsed anchor is persisted separately and never overwritten while
 * the expanded full-width panel is displayed.
 */
internal class FloatingIslandHost(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private var owner: IslandLifecycleHost? = null
    private var view: ComposeView? = null
    private var params: WindowManager.LayoutParams? = null
    private var collapsedAnchor = CutoutAnchorCalculator.AnchorPx(0, 0)
    private var anchorWasPersisted = false
    private var originX = 0
    private var originY = 0
    private var userMovedSinceShow = false
    private var initialCutout: android.view.DisplayCutout? = null
    private var laidOutTriggerMode: IslandTriggerMode = IslandTriggerMode.HYBRID
    /** 上次排版时的物理屏尺寸：小窗 / 分屏只改进程配置，物理屏不变就不重算锚点。 */
    private var laidOutDisplay: IslandLayoutStabilityPolicy.DisplaySizePx? = null
    private var attachedExpanded: Boolean? = null
    private val prefs = AppPrefs.of(context, PrefStore.ISLAND)
    /** 【第三波 6a】形态切换时先挂新窗口、交接延时后再拆的旧窗口（hide() 时一并立即回收）。 */
    private val staleWindows = mutableListOf<Pair<ComposeView, IslandLifecycleHost?>>()
    private val handoffHandler = android.os.Handler(android.os.Looper.getMainLooper())
    /** 【第三波 6b】收起态胶囊中间的挖孔留空（dp），随物理挖孔重算；胶囊宽度由 IslandCapsuleLayout 唯一决定。 */
    private var capsuleGapDp = IslandCapsuleLayout.MIN_GAP_DP
    private var capsuleLeftDp = IslandCapsuleLayout.LEFT_MIN_DP

    fun show(expanded: Boolean = IslandStateBus.snapshot.value.expanded): Boolean {
        if (view != null && attachedExpanded == expanded) return true
        // 【第三波 6a】旧窗口不立刻拆：先挂好新窗口（新内容从透明开始做进场动画），交接延时后再拆旧窗口，
        // 两个窗口之间不出现空白帧。仍然每次形态切换都重建 ComposeView（防半截），从不复用旧窗口。
        val previous = view?.let { it to owner }
        val previousCapsuleWidth = if (attachedExpanded == false) view?.width?.takeIf { it > 0 } else null
        if (previous != null) {
            view = null; params = null; attachedExpanded = null; owner = null
        }
        if (!Settings.canDrawOverlays(context)) {
            previous?.let { disposeWindow(it.first, it.second) }
            return false
        }
        laidOutDisplay = physicalDisplaySize()
        initialCutout = displayCutoutBeforeAttach()
        capsuleGapDp = IslandCapsuleLayout.gapDp(topCutoutWidthPx(), context.resources.displayMetrics.density)
        capsuleLeftDp = capsuleLeftColumnDp()
        val hasV2X = prefs.contains(KEY_X_V2)
        val hasV2Y = prefs.contains(KEY_Y_V2)
        if (CutoutAnchorCalculator.shouldResetLegacyAnchor(
                hasV2X, hasV2Y,
                prefs.contains("collapsed_x_px") || prefs.contains("x"),
                prefs.contains("collapsed_y_px") || prefs.contains("y"),
            )) {
            prefs.edit().remove(KEY_X_V2).remove(KEY_Y_V2).also { edit -> LEGACY_KEYS.forEach(edit::remove) }.apply()
        }
        val initialMode = IslandStateBus.snapshot.value.triggerMode
        laidOutTriggerMode = initialMode
        val pillWidth = collapsedWidthPx(initialMode)
        val savedX = readCollapsedX()
        val savedY = readCollapsedY()
        anchorWasPersisted = savedX != null && savedY != null
        collapsedAnchor = if (savedX != null && savedY != null) {
            val clamped = CutoutAnchorCalculator.clampCollapsedAnchor(savedX, savedY, displayWidthPx(), displayHeightPx(), pillWidth, estimatedPillHeightPx())
            enforceSafeTouchAnchor(clamped).also { lifted ->
                if (lifted != clamped) persistCollapsedAnchor(lifted)
            }
        } else initialAnchor(pillWidth)

        val placement = IslandWindowPolicy.forMode(
            expanded, initialMode, collapsedAnchor, displayWidthPx(), context.resources.displayMetrics.density,
        )
        val targetWidth = when (placement.width) {
            IslandWindowPolicy.Width.MATCH_PARENT -> WindowManager.LayoutParams.MATCH_PARENT
            IslandWindowPolicy.Width.WRAP_CONTENT -> WindowManager.LayoutParams.WRAP_CONTENT
            IslandWindowPolicy.Width.FIXED -> placement.explicitWidthPx ?: IslandWindowPolicy.expandedWidthPx(displayWidthPx(), context.resources.displayMetrics.density)
        }
        val targetY = if (expanded) maxOf(placement.y, expandedSafeTopPx()) else placement.y
        val panelWidthPx = if (targetWidth > 0) targetWidth else displayWidthPx()
        val pillWidthPx = (previousCapsuleWidth ?: collapsedWidthPx(initialMode)).toFloat()
        val enterGeometry = IslandTransitionPolicy.enterGeometry(
            capsuleCenterPx = collapsedAnchor.x + pillWidthPx / 2f,
            pillWidthPx = pillWidthPx,
            panelLeftPx = placement.x.toFloat(),
            panelWidthPx = panelWidthPx.toFloat(),
        )

        val currentOwner = IslandLifecycleHost().apply { create() }
        owner = currentOwner
        val lp = WindowManager.LayoutParams(
            targetWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            IslandWindowPolicy.islandFlags(expanded = expanded, mode = initialMode),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
            x = placement.x
            y = targetY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val compose = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setViewTreeLifecycleOwner(currentOwner)
            setViewTreeSavedStateRegistryOwner(currentOwner)
            setViewTreeViewModelStoreOwner(currentOwner)
            setContent {
                val snapshot = IslandStateBus.snapshot.collectAsState().value
                if (expanded) IslandConsole(enter = enterGeometry)
                else IslandCollapsedCapsule(
                    onCommand = IslandStateBus::command,
                    microDot = snapshot.triggerMode == IslandTriggerMode.VOLUME_KEY_ONLY,
                    onDragStart = { beginCollapsedDrag() },
                    onDrag = { dx, dy -> moveCollapsedDrag(dx, dy) },
                    onDragEnd = { finishCollapsedDrag() },
                    holeGapDp = capsuleGapDp,
                    leftColumnDp = capsuleLeftDp,
                )
            }
            if (!expanded) {
                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    // 只为首次放置自动居中，且偏移 > 2px 才 updateViewLayout：否则每次重排都会再触发本回调，
                    // 小窗 / 分屏下形成「重排 → 回调 → 重排」的自激抖动。
                    if (!IslandLayoutStabilityPolicy.canAutoRecenter(anchorWasPersisted, userMovedSinceShow, attachedExpanded == false) ||
                        v.width <= 0
                    ) return@addOnLayoutChangeListener
                    val target = initialAnchor(v.width)
                    if (!IslandLayoutStabilityPolicy.movedBeyondTolerance(lp.x, lp.y, target.x, target.y)) {
                        return@addOnLayoutChangeListener
                    }
                    collapsedAnchor = target
                    lp.x = target.x
                    lp.y = target.y
                    runCatching { wm.updateViewLayout(v, lp) }
                }
            }
            setOnTouchListener { _, event ->
                if (event.actionMasked == android.view.MotionEvent.ACTION_OUTSIDE && attachedExpanded == true) {
                    IslandStateBus.command(IslandCommand.SetExpanded(false))
                    true
                } else false
            }
        }
        return try {
            wm.addView(compose, lp)
            view = compose; params = lp; attachedExpanded = expanded
            previous?.let { retireAfterHandoff(it.first, it.second) }
            // The root insets/cutout are only available after attachment. Re-center the initial
            // collapsed anchor using the measured pill width, never overriding a user-dragged anchor.
            if (!expanded) {
                compose.post {
                    if (view === compose &&
                        IslandLayoutStabilityPolicy.canAutoRecenter(anchorWasPersisted, userMovedSinceShow, attachedExpanded == false)
                    ) {
                        val target = initialAnchor(compose.width.takeIf { it > 0 } ?: estimatedPillWidthPx())
                        if (IslandLayoutStabilityPolicy.movedBeyondTolerance(lp.x, lp.y, target.x, target.y)) {
                            collapsedAnchor = target
                            lp.x = target.x; lp.y = target.y
                            runCatching { wm.updateViewLayout(compose, lp) }
                        }
                    }
                }
            }
            true
        } catch (_: SecurityException) {
            view = null; params = null; attachedExpanded = null
            currentOwner.close(); owner = null
            previous?.let { disposeWindow(it.first, it.second) }
            false
        } catch (_: RuntimeException) {
            view = null; params = null; attachedExpanded = null
            currentOwner.close(); owner = null
            previous?.let { disposeWindow(it.first, it.second) }
            false
        }
    }

    fun onConfigurationChanged() {
        // 主界面进小米小窗 / 分屏时，本进程配置跟着小窗变，但物理屏没变：灵动岛原地不动，
        // 绝不按小窗宽度重算居中锚点。只有旋转 / 折叠 / 分辨率变化才重新放置。
        val display = physicalDisplaySize()
        if (!IslandLayoutStabilityPolicy.displayChanged(laidOutDisplay, display)) return
        laidOutDisplay = display
        initialCutout = displayCutoutBeforeAttach()
        capsuleGapDp = IslandCapsuleLayout.gapDp(topCutoutWidthPx(), context.resources.displayMetrics.density)
        capsuleLeftDp = capsuleLeftColumnDp()
        val mode = IslandStateBus.snapshot.value.triggerMode
        val width = collapsedWidthPx(mode)
        collapsedAnchor = initialAnchor(width)
        anchorWasPersisted = false
        // 只重排已显示的岛：用户关掉悬浮后，配置变化不得把它重新弹出来。
        if (view != null) relayoutForExpanded(IslandStateBus.snapshot.value.expanded)
    }

    /** Resize/reposition without mutating the persisted collapsed anchor. */
    fun relayoutForExpanded(expanded: Boolean): Boolean {
        val mode = IslandStateBus.snapshot.value.triggerMode
        if (view == null || attachedExpanded != expanded) {
            return show(expanded)
        }
        val v = view ?: return false
        val lp = params ?: return false
        if (!expanded && mode != laidOutTriggerMode) {
            // Never persist micro-dot (8dp) coordinates into normal pill anchor; recenter cleanly when switching modes.
            if (!anchorWasPersisted) {
                collapsedAnchor = initialAnchor(collapsedWidthPx(mode))
            }
        }
        laidOutTriggerMode = mode
        val placement = IslandWindowPolicy.forMode(
            expanded, mode, collapsedAnchor, displayWidthPx(), context.resources.displayMetrics.density,
        )
        val width = when (placement.width) {
            IslandWindowPolicy.Width.MATCH_PARENT -> WindowManager.LayoutParams.MATCH_PARENT
            IslandWindowPolicy.Width.WRAP_CONTENT -> WindowManager.LayoutParams.WRAP_CONTENT
            IslandWindowPolicy.Width.FIXED -> placement.explicitWidthPx ?: IslandWindowPolicy.expandedWidthPx(displayWidthPx(), context.resources.displayMetrics.density)
        }
        val height = WindowManager.LayoutParams.WRAP_CONTENT
        val targetY = if (expanded) maxOf(placement.y, expandedSafeTopPx()) else placement.y
        val targetFlags = IslandWindowPolicy.islandFlags(expanded, mode)
        if (lp.width == width && lp.height == height && lp.x == placement.x && lp.y == targetY &&
            lp.flags == targetFlags) return true
        lp.width = width
        lp.height = height
        lp.gravity = Gravity.TOP or Gravity.START
        lp.flags = targetFlags
        lp.x = placement.x
        lp.y = targetY
        return runCatching {
            wm.updateViewLayout(v, lp)
            v.requestLayout()
            v.post { if (view === v) runCatching { wm.updateViewLayout(v, lp) } }
            true
        }.getOrElse {
            hide()
            false
        }
    }

    private fun expandedSafeTopPx(): Int {
        val cutoutTop = (initialCutout ?: view?.let(::displayCutout))?.safeInsetTop ?: 0
        val insetStatusBar = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                wm.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars()).top
            }.getOrDefault(0)
        } else 0
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val dimenStatusBar = if (resId > 0) context.resources.getDimensionPixelSize(resId) else 0
        return IslandWindowPolicy.expandedSafeTopPx(
            cutoutTopPx = cutoutTop,
            insetStatusBarPx = insetStatusBar,
            dimenStatusBarPx = dimenStatusBar,
            density = context.resources.displayMetrics.density,
        )
    }

    fun resetToSafeAnchor() {
        val mode = IslandStateBus.snapshot.value.triggerMode
        val width = collapsedWidthPx(mode)
        collapsedAnchor = initialAnchor(width)
        anchorWasPersisted = false
        prefs.edit().remove(KEY_X_V6).remove(KEY_Y_V6).also { edit -> LEGACY_KEYS.forEach(edit::remove) }.apply()
        relayoutForExpanded(false)
    }

    fun updatePosition(x: Int, y: Int) = updateCollapsedPosition(x, y, persist = true)

    private fun updateCollapsedPosition(x: Int, y: Int, persist: Boolean) {
        if (IslandStateBus.snapshot.value.expanded) return
        val lp = params ?: return
        val pillW = view?.width?.takeIf { it > 0 } ?: estimatedPillWidthPx()
        val pillH = view?.height?.takeIf { it > 0 } ?: estimatedPillHeightPx()
        collapsedAnchor = enforceSafeTouchAnchor(
            CutoutAnchorCalculator.clampCollapsedAnchor(x, y, displayWidthPx(), displayHeightPx(), pillW, pillH),
        )
        if (IslandStateBus.snapshot.value.expanded) return
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = collapsedAnchor.x; lp.y = collapsedAnchor.y
        view?.let { runCatching { wm.updateViewLayout(it, lp) } }
        if (persist) persistCollapsedAnchor()
    }

    private fun beginCollapsedDrag() {
        val lp = params ?: return
        originX = lp.x
        originY = lp.y
        userMovedSinceShow = true
    }

    private fun moveCollapsedDrag(dx: Float, dy: Float) {
        if (params == null) return
        updateCollapsedPosition(originX + dx.toInt(), originY + dy.toInt(), persist = false)
    }

    private fun finishCollapsedDrag() {
        val v = view ?: return
        val topMagnetPx = (48f * context.resources.displayMetrics.density).toInt()
        val cutout = displayCutout(v)
        val rects = cutout?.boundingRects.orEmpty().map {
            CutoutAnchorCalculator.RectPx(it.left, it.top, it.right, it.bottom)
        }
        val safeTop = cutout?.safeInsetTop ?: 0
        val targetWidth = currentCollapsedWidthPx()
        val minTop = (6f * context.resources.displayMetrics.density).toInt()
        collapsedAnchor = enforceSafeTouchAnchor(
            CutoutAnchorCalculator.magnetToTopCutout(
                collapsedAnchor, displayWidthPx(), targetWidth, safeTop, rects, topMagnetPx, minTop,
                anchorOffsetPx = anchorOffsetPx(targetWidth),
            ),
        )
        updateCollapsedPosition(collapsedAnchor.x, collapsedAnchor.y, persist = true)
        anchorWasPersisted = true
    }

    private fun initialAnchor(pillWidthPx: Int): CutoutAnchorCalculator.AnchorPx {
        val cutout = initialCutout ?: view?.let(::displayCutout)
        val rects = cutout?.boundingRects.orEmpty().map {
            CutoutAnchorCalculator.RectPx(it.left, it.top, it.right, it.bottom)
        }
        // 灵动岛回归原生顶部挖孔正中位置（约 6dp 贴合挖孔），不压进页面内容区。
        val minTop = (6f * context.resources.displayMetrics.density).toInt()
        return enforceSafeTouchAnchor(
            CutoutAnchorCalculator.initialCollapsedAnchor(
                displayWidthPx(), pillWidthPx, cutout?.safeInsetTop ?: 0, rects, fallbackTopPx = minTop,
                anchorOffsetPx = anchorOffsetPx(pillWidthPx),
            ),
        )
    }

    private fun enforceSafeTouchAnchor(anchor: CutoutAnchorCalculator.AnchorPx): CutoutAnchorCalculator.AnchorPx {
        val maxY = (displayHeightPx() - estimatedPillHeightPx()).coerceAtLeast(0)
        return anchor.copy(y = anchor.y.coerceIn(0, maxY))
    }

    private fun displayCutoutBeforeAttach(): android.view.DisplayCutout? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wm.currentWindowMetrics.windowInsets.displayCutout }.getOrNull()
        } else null

    private fun displayCutout(v: ComposeView): android.view.DisplayCutout? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) v.rootWindowInsets?.displayCutout else null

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

    private fun displayWidthPx(): Int = physicalDisplaySize().width

    private fun displayHeightPx(): Int = physicalDisplaySize().height

    private fun currentCollapsedWidthPx(): Int = collapsedWidthPx(IslandStateBus.snapshot.value.triggerMode)
    private fun collapsedWidthPx(mode: IslandTriggerMode): Int =
        if (mode == IslandTriggerMode.VOLUME_KEY_ONLY) (8f * context.resources.displayMetrics.density).toInt()
        else (IslandCapsuleLayout.widthDp(capsuleGapDp, capsuleLeftDp) * context.resources.displayMetrics.density).toInt()

    /** 【第三波 6b】胶囊宽度与 Compose 布局同源（两栏 + 挖孔留空），居中 / 磁吸不再按 128dp 估算。 */
    private fun estimatedPillWidthPx() = (IslandCapsuleLayout.widthDp(capsuleGapDp, capsuleLeftDp) * context.resources.displayMetrics.density).toInt()

    /**
     * 【去 AI 味 I1】胶囊里对准物理挖孔中心的点：非对称分栏下是留空区中心而不是胶囊中心；
     * 音量键隐身微点没有分栏，仍取自身中心。
     */
    private fun anchorOffsetPx(pillWidthPx: Int): Int =
        if (IslandStateBus.snapshot.value.triggerMode == IslandTriggerMode.VOLUME_KEY_ONLY) pillWidthPx / 2
        else (IslandCapsuleLayout.gapCenterDp(capsuleGapDp, capsuleLeftDp) * context.resources.displayMetrics.density).toInt().coerceIn(0, pillWidthPx.coerceAtLeast(0))

    /** 左栏宽度：按物理屏宽与顶部挖孔中心反推（不随小窗 / 分屏的应用窗口变化）。 */
    private fun capsuleLeftColumnDp(): Float {
        val density = context.resources.displayMetrics.density.takeIf { it > 0f } ?: return IslandCapsuleLayout.LEFT_MIN_DP
        return IslandCapsuleLayout.leftDp(displayWidthPx() / density, topCutoutRect()?.exactCenterX()?.div(density), capsuleGapDp)
    }

    /** 顶部挖孔中最靠近屏幕中线的那一个的物理宽度（像素）；没有顶部挖孔返回 null。 */
    private fun topCutoutWidthPx(): Int? = topCutoutRect()?.width()

    private fun topCutoutRect(): android.graphics.Rect? {
        val cutout = initialCutout ?: return null
        val center = displayWidthPx() / 2f
        return cutout.boundingRects
            .filter { it.width() > 0 && it.top <= cutout.safeInsetTop }
            .minByOrNull { kotlin.math.abs(it.exactCenterX() - center) }
    }
    private fun estimatedPillHeightPx() = (40f * context.resources.displayMetrics.density).toInt()

    private fun readCollapsedX(): Int? {
        if (prefs.contains(KEY_X_V6) && prefs.contains(KEY_Y_V6)) return prefs.getInt(KEY_X_V6, 0)
        if (prefs.contains(KEY_X_V6) != prefs.contains(KEY_Y_V6) || LEGACY_KEYS.any(prefs::contains)) {
            prefs.edit().remove(KEY_X_V6).remove(KEY_Y_V6).apply {
                LEGACY_KEYS.forEach(::remove)
            }.apply()
        }
        return null
    }
    private fun readCollapsedY(): Int? = if (prefs.contains(KEY_X_V6) && prefs.contains(KEY_Y_V6)) prefs.getInt(KEY_Y_V6, 0) else null
    private fun persistCollapsedAnchor(anchor: CutoutAnchorCalculator.AnchorPx = collapsedAnchor) {
        prefs.edit().putInt(KEY_X_V6, anchor.x).putInt(KEY_Y_V6, anchor.y).apply {
            LEGACY_KEYS.forEach(::remove)
        }.apply()
    }

    fun hide() {
        // 交接中的旧窗口也立即回收：服务停止 / 关闭悬浮时不留任何残窗。
        handoffHandler.removeCallbacksAndMessages(null)
        staleWindows.toList().forEach { (stale, staleOwner) -> disposeWindow(stale, staleOwner) }
        staleWindows.clear()
        val v = view ?: return
        view = null; params = null; attachedExpanded = null
        runCatching { v.disposeComposition() }
        runCatching { wm.removeViewImmediate(v) }
        owner?.close(); owner = null
    }

    /** 【第三波 6a】新窗口已挂上：旧窗口再停留 HANDOFF_MS（约 3 帧）后拆除。 */
    private fun retireAfterHandoff(stale: ComposeView, staleOwner: IslandLifecycleHost?) {
        val entry = stale to staleOwner
        staleWindows += entry
        handoffHandler.postDelayed({
            if (staleWindows.remove(entry)) disposeWindow(stale, staleOwner)
        }, IslandTransitionPolicy.HANDOFF_MS)
    }

    private fun disposeWindow(stale: ComposeView, staleOwner: IslandLifecycleHost?) {
        runCatching { stale.disposeComposition() }
        runCatching { wm.removeViewImmediate(stale) }
        staleOwner?.close()
    }

    companion object {
        private const val KEY_X_V2 = "collapsed_x_px_v2"
        private const val KEY_Y_V2 = "collapsed_y_px_v2"
        private const val KEY_X_V3 = "collapsed_x_px_v3"
        private const val KEY_Y_V3 = "collapsed_y_px_v3"
        private const val KEY_X_V4 = "collapsed_x_px_v4"
        private const val KEY_Y_V4 = "collapsed_y_px_v4"
        private const val KEY_X_V5 = "collapsed_x_px_v5"
        private const val KEY_Y_V5 = "collapsed_y_px_v5"
        // 【去 AI 味 I1】非对称分栏后旧的居中锚点会让留空偏离摄像头：升级到 v6，v5 一并按旧键清理并重新居中。
        private const val KEY_X_V6 = "collapsed_x_px_v6"
        private const val KEY_Y_V6 = "collapsed_y_px_v6"
        private val LEGACY_KEYS = listOf("collapsed_x_px", "collapsed_y_px", "x", "y", KEY_X_V2, KEY_Y_V2, KEY_X_V3, KEY_Y_V3, KEY_X_V4, KEY_Y_V4, KEY_X_V5, KEY_Y_V5)
    }
}
