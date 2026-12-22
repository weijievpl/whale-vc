/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.island

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-120：灵动岛 2.0 里跑不进 JVM 的那一层（窗口、触摸、服务、设置），用源码守卫锁住关键接线。 */
class IslandWorkbenchGuardTest {

    private fun source(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private fun String.occurrences(part: String) = split(part).size - 1

    private fun String.body(start: String, end: String = "\n    }\n"): String {
        assertTrue("缺少锚点：$start", contains(start))
        return substringAfter(start).substringBefore(end)
    }

    private fun assertInOrder(what: String, text: String, vararg parts: String) {
        val at = parts.map { part -> text.indexOf(part).also { assertTrue("$what 缺少 $part", it >= 0) } }
        assertEquals(what, at.sorted(), at)
    }

    private val host = source("island/FloatingIslandHost.kt")
    private val console = source("island/IslandConsole.kt")
    private val shell = source("island/IslandShell.kt")
    private val view = source("island/IslandWindowView.kt")
    private val service = source("island/IslandOverlayService.kt")

    // ---------------------------------------------------------------- 换窗

    /** 先挂新窗口，等它画出第一帧再拆旧的；中间任何一刻屏幕上都有东西。 */
    @Test fun theNewWindowIsDrawnBeforeTheOldOneIsRemoved() {
        val attach = host.body("private fun attach(kind: IslandPresence, previous: IslandWindow?, recenter: Boolean = false) {")
        assertInOrder("attach", attach, "window.view = createView(window)", "afterFirstFrame(window, if (previous == null) 0L else IslandMotionPolicy.HANDOFF_MS)",
            "wm.addView(window.view, window.params)", "current = window", "if (previous != null) retired += previous")
        assertFalse("挂新窗口时不得顺手拆旧窗口", attach.contains("dispose("))
        assertInOrder("第一帧之后", host.body("private fun afterFirstFrame("), "addOnPreDrawListener", "handler.postDelayed(ready, handoffMs)", "IslandMotionPolicy.FIRST_FRAME_TIMEOUT_MS")
        assertInOrder("交接", host.body("private fun enter(window: IslandWindow) {"), "if (current !== window) return", "disposeRetired()", "go(window, 1f)")
        val hide = host.body("fun hide() {")
        assertTrue("关掉时连排队的动作和交接中的旧窗口一起清", hide.contains("handler.removeCallbacksAndMessages(null)") && hide.contains("disposeRetired()") && hide.contains("dispose(window)"))
        assertTrue(host.body("private fun dispose(window: IslandWindow) {").contains("wm.removeViewImmediate(window.view)"))
    }

    /** 120 Hz：动画期间窗口大小不变，每帧最多挪一次位置，位置没变就不打扰系统。 */
    @Test fun animationNeverResizesTheWindow() {
        assertEquals("挪窗口只有一个出口", 1, host.occurrences("wm.updateViewLayout("))
        assertInOrder("place", host.body("private fun place(window: IslandWindow) {"), "if (params.x == x && params.y == y) return", "wm.updateViewLayout(window.view, params)")
        assertFalse("窗口宽高只在创建时给一次", Regex("\\.(width|height) = ").containsMatchIn(host))
        assertFalse("位置由唯一的进度推出来，宿主不另起动画", listOf("withFrame", "ValueAnimator.of", "ObjectAnimator", ".animate()").any { host.contains(it) })
        assertTrue("系统自带的移动动画会让窗口追不上手指", host.body("private fun layoutParams(", "\n    /**").contains("setCanPlayMoveAnimation(false)"))
        for (line in console.lines().filter { it.contains("motion.form") || it.contains("motion.alpha") }) {
            assertTrue("进度只在图层里读，不触发重组：$line", Regex("(alpha|translationX) = ").containsMatchIn(line))
        }
        assertTrue(shell.contains("compositingStrategy = CompositingStrategy.ModulateAlpha") && shell.contains("onDrawWithContent {"))
    }

    /** 控制台贴着挖孔的那一刻和胶囊画的是同一份东西、同一层底，换手才看不出来。 */
    @Test fun capsuleAndPanelShareOneFaceAndOneShell() {
        val panel = console.body("internal fun IslandConsole(", "internal fun IslandCollapsedCapsule(")
        val capsule = console.body("internal fun IslandCollapsedCapsule(", "private fun IslandCapsuleFace(")
        for ((name, text) in mapOf("控制台" to panel, "胶囊" to capsule)) {
            assertEquals("$name 的内容", 1, text.occurrences("IslandCapsuleFace(\n"))
            assertEquals("$name 的外壳", 1, text.occurrences("islandShell(motion, seed, "))
        }
        assertTrue("胶囊的真实大小告诉宿主", panel.contains(".onSizeChanged(onCapsuleMeasured)"))
        assertTrue("垫在下面的那一份不读给读屏听", panel.contains(".clearAndSetSemantics {},"))
    }

    // ---------------------------------------------------------------- 三个圆点

    /** 热区只占标题行正中没有按钮的一段：320dp 宽的小手机上也不压住启停和收起。 */
    @Test fun theHandleNeverCoversTheButtonsBesideIt() {
        val layout = IslandConsoleLayout
        assertEquals("三个圆点", 3, layout.HANDLE_DOTS)
        for (screen in listOf(320f, 360f, 411f, 800f)) {
            val panel = IslandPlacementPolicy.panelWidthPx(screen.toInt(), 1f).toFloat()
            val (left, right) = layout.handleClearanceDp(panel)
            assertTrue("屏宽 ${screen}dp：左 $left 右 $right", left >= 8f && right >= 8f)
        }
        assertTrue("圆点在标题行上方，不压字", layout.HANDLE_TOP_DP + layout.HANDLE_DOT_DP <= layout.HEADER_TOP_DP)
        val handle = shell.substringAfter("internal fun IslandHandle(")
        assertTrue(handle.contains(".width(IslandConsoleLayout.HANDLE_WIDTH_DP.dp)") && handle.contains(".height(IslandConsoleLayout.MIN_TOUCH_DP.dp)"))
        assertTrue(handle.contains("repeat(IslandConsoleLayout.HANDLE_DOTS)"))
        assertEquals("只有这一处能拖动控制台，而且在顶部正中", 1, console.occurrences("IslandHandle(grip, onMoveTo, Modifier.align(Alignment.TopCenter))"))
        assertFalse("控制台其余地方不碰拖动", console.body("internal fun IslandConsole(", "internal fun IslandCollapsedCapsule(").contains("grip."))
    }

    @Test fun talkBackCanMoveThePanelWithoutDragging() {
        val handle = shell.substringAfter("internal fun IslandHandle(")
        assertTrue(handle.contains("contentDescription = \"移动控制台\""))
        assertTrue(handle.contains("customActions = IslandPlacementPolicy.Spot.entries.map { spot ->"))
        assertTrue(host.body("private fun movePanelTo(").contains("IslandPlacementPolicy.spot(spot, window.params.width, window.view.height, safeArea)"))
    }

    /** 手指位移只认屏幕坐标，拖动中不问系统、不写偏好；窗口跟着走时手指在窗口里不动，所以要赶在界面层之前拿到。 */
    @Test fun draggingFollowsTheFingerOnScreen() {
        val grip = host.body("private inner class Grip(", "\n    /** 松手")
        assertTrue(grip.contains("IslandPlacementPolicy.clamp(x, y, window.params.width, window.view.height, safeArea)"))
        assertTrue(grip.contains("window.view.onFingerMove = ::follow") && grip.contains("window.view.onFingerMove = null"))
        for (slow in listOf("maximumWindowMetrics", "windowInsets", "prefs", "measure", "getSystemService")) assertFalse("拖动中不该 $slow", grip.contains(slow))
        assertTrue(view.contains("x = event.getRawX(index)") && view.contains("y = event.getRawY(index)"))
        assertInOrder("触摸", view.body("override fun dispatchTouchEvent(event: MotionEvent): Boolean {"),
            "MotionEvent.ACTION_OUTSIDE", "if (!acceptsTouch) {", "finger.observe(event)", "onFingerMove?.invoke()", "return super.dispatchTouchEvent(event)")
    }

    // ---------------------------------------------------------------- 收起

    /** 收起必回顶部正中：先忘掉记住的位置，再按挖孔算落点，从手指松开的地方飞过去。 */
    @Test fun closingForgetsWhereItWasDragged() {
        val leave = host.body("private fun leave(window: IslandWindow) {")
        assertInOrder("收起", leave, "window.view.acceptsTouch = false", "forgetAnchor()", "recenter = true)",
            "window.track.headingToDock(window.motion.form, dock)", "go(window, 0f)", "IslandMotionPolicy.LEAVE_TIMEOUT_MS")
        val rect = host.body("private fun capsuleRect(")
        assertTrue("回到正中时不读记住的位置", rect.contains("val saved = if (recenter) null else readAnchor()"))
        assertTrue("拖走之后是要一边用别的应用一边看着它：点窗口外面不收", host.body("private fun onOutsideTouch(").contains("window.leaving || window.moved) return"))
    }

    @Test fun reducedMotionFollowsBothTheAppAndTheSystem() {
        assertTrue(host.contains("AppPrefs.main(context).getBoolean(REDUCE_MOTION_KEY, false) || !ValueAnimator.areAnimatorsEnabled()"))
        assertTrue(host.contains("LocalGlassReduceMotion provides motion.reduced,"))
        assertEquals("读写同一个键", 2, source("RvcViewModel.kt").occurrences("REDUCE_MOTION_KEY"))
    }

    // ---------------------------------------------------------------- 应用内自动隐藏

    @Test fun everyAppearanceGoesThroughOneDecision() {
        assertEquals("服务只有一处决定岛长什么样", 1, service.occurrences("host?.present("))
        val apply = service.body("private fun applyPresence() {")
        assertTrue(apply.contains("IslandPresencePolicy.target(") && apply.contains("autoHideInApp = state.autoHideInApp,") && apply.contains("inApp = AppForeground.inApp.value,"))
        val follow = service.body("private fun followForeground() {")
        assertTrue("前后台与开关任何一个变了都重新决定", follow.contains("AppForeground.inApp,") && follow.contains("it.autoHideInApp }.distinctUntilChanged()"))
        assertInOrder("回到鲸变", follow, "IslandPresencePolicy.collapseOnReturn(autoHide, inApp, it.expanded)", "applyPresence()")
    }

    @Test fun theSwitchDefaultsToOnAndLeavesTheMasterSwitchAlone() {
        val read = service.body("fun autoHideInApp(context: Context): Boolean =", "\n\n")
        assertTrue(read.contains("getBoolean(IslandPresencePolicy.KEY_AUTO_HIDE, IslandPresencePolicy.AUTO_HIDE_DEFAULT)"))
        val write = service.body("fun setAutoHideInApp(context: Context, enabled: Boolean) {", "\n        }\n")
        assertTrue("当场生效", write.contains("IslandStateBus.update { it.copy(autoHideInApp = enabled) }"))
        assertFalse("不动总开关", write.contains("KEY_ENABLED") || write.contains("startForegroundService"))
        val settings = source("GlassSettingsScreen.kt")
        assertInOrder("设置 › 悬浮与快捷", settings, "SettingsSwitchRow(title=\"灵动岛悬浮工作台\"", "title = \"在鲸变应用内自动隐藏灵动岛\",",
            "IslandOverlayService.setAutoHideInApp(settingsContext, enabled)", "IslandOverlayService.setTriggerMode(settingsContext, islandTriggerMode)")
    }

    // ---------------------------------------------------------------- 岛上的状态

    /** 岛多半浮在别的应用上，那时主界面停在后台不会重组：状态必须直接从数据流来，否则换了音色岛上还是旧名字。 */
    @Test fun islandStateKeepsUpWhileAnotherAppIsInFront() {
        val app = source("GlassAppShell.kt")
        val sync = app.body("        LaunchedEffect(vm) {\n            combine(", ".collect()")
        assertTrue(sync.contains("vm.halActive, vm.injectRunning, vm.currentRoleId, vm.roles, vm.earbackEnabled,"))
        for (field in listOf("engineRunning = engineRunning,", "voiceName = role?.let", "voiceRoles = roles.map", "earbackEnabled = earbackEnabled,")) {
            assertTrue("岛上缺 $field", sync.contains(field))
        }
        assertEquals("只有这一处写音色", 1, app.occurrences("voiceRoles = "))
    }

    /** 从岛上点启动，没启动成也要有个交代：每一条退出路径都把「正在启动 / 正在停止」收回来。 */
    @Test fun everyFailedStartReachesTheIsland() {
        val vm = source("RvcViewModel.kt")
        assertTrue(vm.body("private fun reportStartFailure(").contains("WhaleCommandCoordinator.startFailed(starting)"))
        val start = vm.body("fun setHalActive(active: Boolean, forceStop: Boolean = false) {", "private var oneTapInjectionJob")
        for (blocked in listOf("if (active && roleDeletionInProgress) {", "PreviewSession.exclusiveHolder() == PreviewSession.OFFLINE_HOLDER) {")) {
            assertTrue("$blocked 直接返回时岛会一直转圈", start.body(blocked, "return\n").contains("WhaleCommandCoordinator.startFailed()"))
        }
        assertTrue("本来就是这个状态", start.body("_halActive.value = active\n", "return\n").contains("WhaleCommandCoordinator.syncRuntime(active, _injectRunning.value)"))
        val done = start.substringAfter("job.invokeOnCompletion { cause ->")
        assertInOrder("启动协程结束", done, "!AppAudioPreview.isRunning()) WhaleCommandCoordinator.startFailed()", "voiceStartJob?.isActive != true", "WhaleCommandCoordinator.syncRuntime(engineRunning = false, injectRunning = false)")
    }

    // ---------------------------------------------------------------- 红线

    @Test fun noBlurNoAccessibilityServiceNoRawColours() {
        val files = File("src/main/java/com/rvc/app/island").listFiles { f -> f.extension == "kt" }.orEmpty().toList() + File("src/main/java/com/rvc/app/AppForeground.kt")
        assertTrue(files.size > 12)
        val banned = listOf("FLAG_BLUR_BEHIND", "setBlurBehindRadius", "RenderEffect", "Haze", ".blur(", "CompositingStrategy.Offscreen", "layerBackdrop",
            "fadeVerticalEdges", "AccessibilityService", "Color(0x", "FLAG_NOT_TOUCHABLE")
        for (file in files) for (word in banned) assertFalse("${file.name} 禁止 $word", file.readText().contains(word))
    }
}
