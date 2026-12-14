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
        assertFalse(bottom.contains("drawBackdrop("))
        assertFalse(bottom.contains("effects = {"))
    }

    @Test fun modelHubDoesNotRenderSamplesOrGuessBuiltinByFilename() {
        val screen = source("GlassModelScreen.kt")
        val hub = source("GlassModelHub.kt")
        assertFalse(screen.contains("GlassVoicePlazaSection("))
        assertFalse(hub.contains("sampleCloudPreviewItems"))
        assertFalse(hub.contains("ModelSource.BuiltIn"))
        assertFalse(hub.contains("guessRoleSource"))
        assertTrue(source("GlassRealModelScreen.kt").contains("listOf(\"我的模型\", \"专属仓库\", \"魔搭社区\")"))
    }
}
