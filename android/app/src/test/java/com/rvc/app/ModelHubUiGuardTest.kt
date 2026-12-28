package com.rvc.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ModelHubUiGuardTest {
    private fun source(path: String): String {
        val candidates = listOf(File("src/main/java/com/rvc/app/$path"), File("app/src/main/java/com/rvc/app/$path"))
        return candidates.firstOrNull(File::isFile)?.readText() ?: error("Missing source: $path")
    }

    @Test fun shellAndBottomBarDoNotCaptureOrBlurFullScreenBackdrop() {
        val shell = source("GlassAppShell.kt")
        val bottom = source("ui/liquid/WhaleSlidingBottomBar.kt")
        assertFalse(shell.contains(".layerBackdrop("))
        assertFalse(shell.contains("rememberLayerBackdrop"))
        assertFalse(shell.contains(".fadeVerticalEdges("))
        assertFalse(bottom.contains("drawBackdrop("))
        assertFalse(bottom.contains("effects = {"))
    }

    @Test fun bottomBarIndicatorUsesRenderLayerInsteadOfLayoutOffset() {
        val bottom = source("ui/liquid/WhaleSlidingBottomBar.kt")
        assertTrue(bottom.contains("Animatable(0f)"))
        assertTrue(bottom.contains("if (dragging) dragOffsetPx else offsetPx.value"))
        assertTrue("涨大只在图层里读", bottom.contains("scaleX = (1f + .06f * swell.value) * DropletTail.wide(stretch)"))
        assertTrue(bottom.contains("finally"))
        assertTrue(bottom.contains("role = Role.Tab"))
        assertTrue(bottom.contains("this.selected = selected"))
        assertFalse(bottom.contains("animateDpAsState"))
        assertFalse(bottom.contains(".offset(x ="))
    }

    @Test fun bottomBarTintFollowsPillPositionNotTargetIndex() {
        val bottom = source("ui/liquid/WhaleSlidingBottomBar.kt")
        // 高亮由胶囊实际位置驱动，只在 graphicsLayer 中读取（不触发逐帧重组）。
        assertTrue(bottom.contains("LiquidGlassPolicies.highlightFraction("))
        assertTrue(bottom.contains("alpha = if (f.isNaN())"))
        assertTrue(bottom.contains("content(index, false)"))
        assertTrue(bottom.contains("content(index, true)"))
        // 视觉副本清空语义，读屏不重复。
        assertTrue(bottom.contains(".clearAndSetSemantics {}"))
        // 点击松手即出发，不再只在拖拽时才启动胶囊动画。
        assertTrue(bottom.contains("val releaseOffset = if (dragging) dragOffsetPx else Float.NaN"))
        assertFalse(bottom.contains("content(index, selected)"))
    }

    @Test fun shellKeepsVisitedTabsComposedWithoutAnimatedContent() {
        val shell = source("GlassAppShell.kt")
        assertTrue(shell.contains("visitedTabs"))
        assertTrue(shell.contains("GlassTabLifecycleOwner"))
        assertTrue(shell.contains("LocalLifecycleOwner provides pageOwner"))
        assertTrue(shell.contains("if (!active) event.changes.forEach { it.consume() }"))
        assertTrue(shell.contains("Modifier.clearAndSetSemantics { }"))
        assertTrue(shell.contains("focusProperties { canFocus = active }"))
        assertTrue(shell.contains("hostLifecycleState"))
        assertTrue(shell.contains("zIndex(if (active) 1f else 0f)"))
        assertFalse(shell.contains("AnimatedContent("))
    }

    @Test fun shellCachesThemeStoreColorReadsByThemeVersion() {
        val shell = source("GlassAppShell.kt")
        assertTrue(shell.contains("remember(themeStore, themeVersion)"))
        assertTrue(shell.contains("val explicit = themeStore.accentColor()"))
        assertTrue(shell.contains("val photoColor = themeStore.photoColor()"))
        assertFalse(shell.contains("selectedAccent(themeStore.photoColor(), explicitAccent)"))
    }

    @Test fun hiddenSettingsTabStopsNativePerfPolling() {
        val settings = source("GlassSettingsScreen.kt")
        assertTrue(settings.contains("lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED)"))
        assertTrue(settings.contains("while (halActive && developerUnlocked) {"))
    }

    @Test fun modelHubDoesNotRenderSamplesOrGuessBuiltinByFilename() {
        val screen = source("GlassModelScreen.kt")
        val hub = source("GlassModelHub.kt")
        assertFalse(screen.contains("GlassVoicePlazaSection("))
        assertFalse(hub.contains("sampleCloudPreviewItems"))
        assertFalse(hub.contains("ModelSource.BuiltIn"))
        assertFalse(hub.contains("guessRoleSource"))
    }

    @Test fun builtInModelTabHidesDeveloperSourceDetails() {
        val screen = source("GlassRealModelScreen.kt")
        assertFalse("没联网时不说「筹备中」", screen.contains("敬请期待"))
        assertFalse(screen.contains("catalog.json 使用 schema=2"))
        assertFalse(screen.contains("owner/repo 或 GitHub raw catalog.json"))
    }

    /** T-156：几千个文件的仓库也只画看得见的几条；按路径当 key，同名的不会撞在一起闪退。 */
    @Test fun repoSheetIsVirtualizedAndKeyedByFullPath() {
        val sheet = source("RepoSheet.kt")
        assertTrue(sheet.contains("LazyColumn("))
        assertTrue(sheet.contains("items(shown, key = { it.key }, contentType = { \"voice\" })"))
        assertTrue("主按钮浮在列表上面", sheet.contains("ImportBar(view, onImport, Modifier.align(Alignment.BottomCenter))"))
    }

    @Test fun pthCancelButtonOnlyShownWhileCancellable() {
        val screen = source("GlassRealModelScreen.kt")
        // 第二波 5b：导入状态改由底部任务条显示，「取消」只在 pth 转换真正可取消时出现。
        assertTrue(screen.contains("LibraryTaskPolicy.Kind.LOCAL_IMPORT -> if (pthImportCancellable) vm.cancelPthImport()"))
        assertTrue(screen.contains("localCancellable = pthImportCancellable,"))
    }

    @Test fun c5RestoresRoleArtControlsAndRemovesAccessibilityFallback() {
        val screen = source("GlassRealModelScreen.kt")
        val library = source("GlassModelLibrary.kt")
        val settings = source("GlassSettingsScreen.kt")
        val manifest = File("src/main/AndroidManifest.xml").let { if (it.isFile) it.readText() else File("app/src/main/AndroidManifest.xml").readText() }
        assertTrue(library.contains("RoleAvatarView("))
        assertTrue(library.contains("WhaleSlider(\"音调\", keyValue,"))
        assertTrue(screen.contains("onChangeCover = {"))
        assertTrue(settings.contains("vm.downloadAllRequiredBaseModels()"))
        assertTrue(settings.contains("液态玻璃"))
        assertFalse(settings.contains("零读屏无障碍后备"))
        assertFalse(manifest.contains("VolumeKeyService"))
    }

    @Test fun c6UnifiesThemePillShapeAndRoutesShizukuSelfTestWithoutFalseRedLoopback() {
        val settings = source("GlassSettingsScreen.kt")
        val vm = source("RvcViewModel.kt")
        val vmic = source("GlassVmicScreen.kt")
        assertTrue("T-119：深浅模式改为海景双卡，圆角跟随皮肤", settings.contains("ThemeSceneCards(themeMode) { mode ->"))
        assertTrue(source("ThemeSceneCards.kt").contains("val shape = RoundedCornerShape(GlassPalette.cardRadius().dp)"))
        assertTrue(vm.contains("ShizukuSelfTestPolicy.evaluate("))
        assertTrue(vmic.contains("按需待命：目标 App 开麦时自动接管注入轨"))
    }

    @Test fun c6RestoresLightweightLiquidGlassOpticsAndCircularRevealTransition() {
        val widgets = source("GlassWidgets.kt")
        val bottom = source("ui/liquid/WhaleSlidingBottomBar.kt")
        val shell = source("GlassAppShell.kt")
        assertTrue("T-163：缩略图和页面上的卡片是同一种磨砂", widgets.contains("frostPane(effectiveShape)") && source("WhaleGroup.kt").contains("return frostPane(shape)"))
        assertTrue(bottom.contains("GlassPalette.liquidCapsuleBaseBrush()"))
        assertTrue(bottom.contains("GlassPalette.liquidLensFillBrush()"))
        assertTrue(bottom.contains("GlassPalette.liquidLensRimBrush()"))
        assertTrue("T-129：换外观改成整屏平滑过渡，画出来的四样由同一处换上", shell.contains("val (skin, resolvedThemeMode, themeAccent, material) = looks.shown\n"))
        assertTrue("旧画面盖在所有东西上面", shell.substringAfter("GlassVmicSheet(vm = vm,").contains("OldLookCover(looks, Modifier.matchParentSize())"))
    }

    @Test fun c7KeepsFloatingIslandClickableBelowStatusBarAndNonRootTouchOnly() {
        val host = source("island/FloatingIslandHost.kt")
        val settings = source("GlassSettingsScreen.kt")
        val shell = source("GlassAppShell.kt")
        val rootSvc = source("hotkey/RootInputService.kt")
        assertFalse(host.contains("FLAG_NOT_TOUCHABLE"))
        assertTrue(host.contains("enforceSafeTouchAnchor("))
        // T-129：选哪种模式由人说了算；音量键接不上时由岛自己退回「手点也行」，不再靠设置页改掉人的选择。
        assertTrue(source("island/IslandOverlayService.kt").contains("IslandTriggerPolicy.effectiveModeForChannel(triggerMode(context), VolumeKeyTransportController.reachable.value)"))
        assertFalse(settings.contains("effectiveModeForChannel("))
        assertFalse(settings.contains("重置位置到安全区"))
        assertTrue(shell.contains("VolumeKeyTransportController.reconcile("))
        assertTrue(rootSvc.contains("if (active) IslandStateBus.notify("))
    }

    @Test fun shizukuVolumeKeyDualEngineUsesSystemLongPressGrantAndDoubleTapRollbackWithoutAccessibility() {
        val userService = source("hotkey/VolumeKeyUserService.kt")
        val transport = source("hotkey/ShizukuVolumeKeyTransport.kt")
        val bridge = source("hotkey/VolumeKeySystemLongPressBridge.kt")
        val manifest = File("src/main/AndroidManifest.xml").let { if (it.isFile) it.readText() else File("app/src/main/AndroidManifest.xml").readText() }
        assertTrue(manifest.contains("android.permission.SET_VOLUME_KEY_LONG_PRESS_LISTENER"))
        assertFalse(manifest.contains("VolumeKeyService"))
        assertTrue(userService.contains("TX_GRANT_LONG_PRESS"))
        assertTrue(transport.contains("VolumeKeySystemLongPressBridge.start("))
        assertTrue(bridge.contains("setOnVolumeKeyLongPressListener"))
        assertTrue(bridge.contains("VolumeChangeDoubleTapDetector"))
    }

    @Test fun accentBarAvoidsZeroColorBitBugAndIslandConsoleAvoidsBottomClipping() {
        val settings = source("GlassSettingsScreen.kt")
        val themeStore = source("theme/CustomThemeStore.kt")
        val console = source("island/IslandConsole.kt")
        val host = source("island/FloatingIslandHost.kt")
        for (page in listOf(settings, source("AccentBar.kt"))) assertFalse(page.contains("value.toLong().toInt()"))
        assertTrue(themeStore.contains("(it ushr 24) != 0"))
        assertFalse(console.contains(".statusBarsPadding()"))
        // 「半截」的根因是一扇窗口在两种大小之间改来改去：现在大小在创建时就定死，内容按自己的高度量。
        assertFalse(Regex("\\.(width|height) = ").containsMatchIn(host))
        assertTrue(host.contains("width,\n        WindowManager.LayoutParams.WRAP_CONTENT,") || host.contains("width,\r\n        WindowManager.LayoutParams.WRAP_CONTENT,"))
    }

    @Test fun floatingIslandRecreatesWindowOnExpandTransitionAndRunsOverlayCommandsOnMainLooper() {
        val host = source("island/FloatingIslandHost.kt")
        val svc = source("island/IslandOverlayService.kt")
        assertTrue("胶囊和控制台各用一扇窗口，换形态必重建", host.contains("IslandStagePolicy.Step.ATTACH -> attach(target, window)"))
        assertTrue(host.contains("KEY_X_V7"))
        assertTrue(host.contains("IslandWindowPolicy.expandedSafeTopPx("))
        assertTrue(svc.contains("Looper.getMainLooper()"))
        assertTrue(svc.contains("runOnMain {"))
    }
}
