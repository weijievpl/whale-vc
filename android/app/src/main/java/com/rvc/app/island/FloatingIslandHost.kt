/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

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
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun show(): Boolean {
        if (view != null) return true
        if (!Settings.canDrawOverlays(context)) return false
        initialCutout = displayCutoutBeforeAttach()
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
        collapsedAnchor = if (anchorWasPersisted) {
            val clamped = CutoutAnchorCalculator.clampCollapsedAnchor(savedX!!, savedY!!, displayWidthPx(), displayHeightPx(), pillWidth, estimatedPillHeightPx())
            enforceSafeTouchAnchor(clamped).also { lifted ->
                if (lifted != clamped) persistCollapsedAnchor(lifted)
            }
        } else initialAnchor(pillWidth)

        val currentOwner = IslandLifecycleHost().apply { create() }
        owner = currentOwner
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            IslandWindowPolicy.islandFlags(expanded = false, mode = initialMode),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
            x = collapsedAnchor.x
            y = collapsedAnchor.y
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
                if (snapshot.expanded) IslandConsole()
                else IslandCollapsedCapsule(
                    onCommand = IslandStateBus::command,
                    microDot = snapshot.triggerMode == IslandTriggerMode.VOLUME_KEY_ONLY,
                    onDragStart = { beginCollapsedDrag() },
                    onDrag = { dx, dy -> moveCollapsedDrag(dx, dy) },
                    onDragEnd = { finishCollapsedDrag() },
                )
            }
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (!anchorWasPersisted && !userMovedSinceShow && !IslandStateBus.snapshot.value.expanded && v.width > 0) {
                    val mode = IslandStateBus.snapshot.value.triggerMode
                    collapsedAnchor = initialAnchor(collapsedWidthPx(mode))
                    lp.x = collapsedAnchor.x
                    lp.y = collapsedAnchor.y
                    runCatching { wm.updateViewLayout(v, lp) }
                }
            }
            setOnTouchListener { _, event ->
                if (event.actionMasked == android.view.MotionEvent.ACTION_OUTSIDE && IslandStateBus.snapshot.value.expanded) {
                    IslandStateBus.command(IslandCommand.SetExpanded(false))
                    true
                } else false
            }
        }
        return try {
            wm.addView(compose, lp)
            view = compose; params = lp
            // The root insets/cutout are only available after attachment. Re-center the initial
            // anchor using the measured pill width, but never override a persisted/user anchor.
            compose.post {
                if (view === compose && !anchorWasPersisted && !userMovedSinceShow && !IslandStateBus.snapshot.value.expanded) {
                    collapsedAnchor = initialAnchor(compose.width.takeIf { it > 0 } ?: estimatedPillWidthPx())
                    lp.x = collapsedAnchor.x; lp.y = collapsedAnchor.y
                    runCatching { wm.updateViewLayout(compose, lp) }
                }
            }
            true
        } catch (_: SecurityException) {
            view = null; params = null
            currentOwner.close(); owner = null
            false
        } catch (_: RuntimeException) {
            view = null; params = null
            currentOwner.close(); owner = null
            false
        }
    }

    fun onConfigurationChanged() {
        initialCutout = displayCutoutBeforeAttach()
        val mode = IslandStateBus.snapshot.value.triggerMode
        val width = collapsedWidthPx(mode)
        collapsedAnchor = initialAnchor(width)
        anchorWasPersisted = true
        persistCollapsedAnchor()
        relayoutForExpanded(IslandStateBus.snapshot.value.expanded)
    }

    /** Resize/reposition without mutating the persisted collapsed anchor. */
    fun relayoutForExpanded(expanded: Boolean): Boolean {
        val v = view ?: return false
        val lp = params ?: return false
        val mode = IslandStateBus.snapshot.value.triggerMode
        if (!expanded && mode != laidOutTriggerMode) {
            val oldWidth = v.width.takeIf { it > 0 } ?: collapsedWidthPx(laidOutTriggerMode)
            val newWidth = collapsedWidthPx(mode)
            collapsedAnchor = CutoutAnchorCalculator.clampCollapsedAnchor(
                collapsedAnchor.x + (oldWidth - newWidth) / 2, collapsedAnchor.y,
                displayWidthPx(), displayHeightPx(), newWidth, estimatedPillHeightPx(),
            )
            persistCollapsedAnchor()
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
        if (lp.width == width && lp.height == height && lp.x == placement.x && lp.y == placement.y &&
            lp.flags == IslandWindowPolicy.islandFlags(expanded, mode)) return true
        lp.width = width
        lp.height = height
        lp.gravity = Gravity.TOP or Gravity.START
        lp.flags = IslandWindowPolicy.islandFlags(expanded, mode)
        lp.x = placement.x
        lp.y = placement.y
        return runCatching {
            wm.updateViewLayout(v, lp)
            true
        }.getOrElse {
            hide()
            false
        }
    }

    fun resetToSafeAnchor() {
        val mode = IslandStateBus.snapshot.value.triggerMode
        val width = collapsedWidthPx(mode)
        collapsedAnchor = initialAnchor(width)
        anchorWasPersisted = true
        persistCollapsedAnchor(collapsedAnchor)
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
        val topMagnetPx = safeTouchTopPx() + (36f * context.resources.displayMetrics.density).toInt()
        val cutout = displayCutout(v)
        val rects = cutout?.boundingRects.orEmpty().map {
            CutoutAnchorCalculator.RectPx(it.left, it.top, it.right, it.bottom)
        }
        val safeTop = cutout?.safeInsetTop ?: 0
        val targetWidth = currentCollapsedWidthPx()
        val minTop = safeTouchTopPx()
        collapsedAnchor = enforceSafeTouchAnchor(
            CutoutAnchorCalculator.magnetToTopCutout(
                collapsedAnchor, displayWidthPx(), targetWidth, safeTop, rects, topMagnetPx, minTop,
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
        val minTop = safeTouchTopPx()
        return enforceSafeTouchAnchor(
            CutoutAnchorCalculator.initialCollapsedAnchor(
                displayWidthPx(), pillWidthPx, cutout?.safeInsetTop ?: 0, rects, fallbackTopPx = minTop,
            ),
        )
    }

    private fun safeTouchTopPx(): Int {
        val cutoutTop = (initialCutout ?: view?.let(::displayCutout))?.safeInsetTop ?: 0
        val statusBar = statusBarHeightPx()
        val clearance = (10f * context.resources.displayMetrics.density).toInt()
        val fallback = (56f * context.resources.displayMetrics.density).toInt()
        return maxOf(maxOf(cutoutTop, statusBar) + clearance, fallback)
    }

    private fun enforceSafeTouchAnchor(anchor: CutoutAnchorCalculator.AnchorPx): CutoutAnchorCalculator.AnchorPx {
        val cutoutTop = (initialCutout ?: view?.let(::displayCutout))?.safeInsetTop ?: 0
        val statusBar = statusBarHeightPx()
        val clearance = (10f * context.resources.displayMetrics.density).toInt()
        val lifted = CutoutAnchorCalculator.enforceSafeTouchTop(
            anchor = anchor,
            safeInsetTopPx = maxOf(cutoutTop, (46f * context.resources.displayMetrics.density).toInt()),
            statusBarHeightPx = statusBar,
            clearancePx = clearance,
            displayHeightPx = displayHeightPx(),
            pillHeightPx = estimatedPillHeightPx(),
        )
        return lifted
    }

    private fun statusBarHeightPx(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val top = runCatching {
                wm.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars()).top
            }.getOrDefault(0)
            if (top > 0) return top
        }
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) context.resources.getDimensionPixelSize(resId) else 0
    }

    private fun displayCutoutBeforeAttach(): android.view.DisplayCutout? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wm.currentWindowMetrics.windowInsets.displayCutout }.getOrNull()
        } else null

    private fun displayCutout(v: ComposeView): android.view.DisplayCutout? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) v.rootWindowInsets?.displayCutout else null

    private fun displayWidthPx(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        wm.currentWindowMetrics.bounds.width()
    } else context.resources.displayMetrics.widthPixels

    private fun displayHeightPx(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        wm.currentWindowMetrics.bounds.height()
    } else context.resources.displayMetrics.heightPixels

    private fun currentCollapsedWidthPx(): Int = collapsedWidthPx(IslandStateBus.snapshot.value.triggerMode)
    private fun collapsedWidthPx(mode: IslandTriggerMode): Int =
        if (mode == IslandTriggerMode.VOLUME_KEY_ONLY) (8f * context.resources.displayMetrics.density).toInt()
        else (128f * context.resources.displayMetrics.density).toInt()

    private fun estimatedPillWidthPx() = (128f * context.resources.displayMetrics.density).toInt()
    private fun estimatedPillHeightPx() = (40f * context.resources.displayMetrics.density).toInt()

    private fun readCollapsedX(): Int? {
        if (prefs.contains(KEY_X_V2) && prefs.contains(KEY_Y_V2)) return prefs.getInt(KEY_X_V2, 0)
        if (prefs.contains(KEY_X_V2) != prefs.contains(KEY_Y_V2) || LEGACY_KEYS.any(prefs::contains)) {
            prefs.edit().remove(KEY_X_V2).remove(KEY_Y_V2).apply {
                LEGACY_KEYS.forEach(::remove)
            }.apply()
        }
        return null
    }
    private fun readCollapsedY(): Int? = if (prefs.contains(KEY_X_V2) && prefs.contains(KEY_Y_V2)) prefs.getInt(KEY_Y_V2, 0) else null
    private fun persistCollapsedAnchor(anchor: CutoutAnchorCalculator.AnchorPx = collapsedAnchor) {
        prefs.edit().putInt(KEY_X_V2, anchor.x).putInt(KEY_Y_V2, anchor.y).apply {
            LEGACY_KEYS.forEach(::remove)
        }.apply()
    }

    fun hide() {
        val v = view ?: return
        view = null; params = null
        runCatching { v.disposeComposition() }
        runCatching { wm.removeViewImmediate(v) }
        owner?.close(); owner = null
    }

    companion object {
        private const val PREFS = "island"
        private const val KEY_X_V2 = "collapsed_x_px_v2"
        private const val KEY_Y_V2 = "collapsed_y_px_v2"
        private val LEGACY_KEYS = listOf("collapsed_x_px", "collapsed_y_px", "x", "y")
    }
}
