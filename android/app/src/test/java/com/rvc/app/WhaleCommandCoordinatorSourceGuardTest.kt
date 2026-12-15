package com.rvc.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WhaleCommandCoordinatorSourceGuardTest {
    private fun source(path: String): String {
        val candidates = listOf(File("src/main/java/com/rvc/app/$path"), File("app/src/main/java/com/rvc/app/$path"))
        return candidates.firstOrNull(File::isFile)?.readText() ?: error("missing $path")
    }

    @Test fun shellUsesCoordinatorInsteadOfShortLivedCommandHandler() {
        val shell = source("GlassAppShell.kt")
        assertTrue(shell.contains("WhaleCommandCoordinator.attachPrimary"))
        assertFalse(shell.contains("IslandStateBus.setCommandHandler"))
    }

    @Test fun overlayServiceRegistersCoordinatorPortsInsteadOfCollectingCommands() {
        val service = source("island/IslandOverlayService.kt")
        assertTrue(service.contains("WhaleCommandCoordinator.attachOverlay"))
        assertTrue(service.contains("WhaleCommandCoordinator.attachFallback"))
        assertFalse(service.contains("IslandStateBus.commands.collect"))
    }

    @Test fun tileStopUsesCoordinatorOrGenerationSafeFallback() {
        val tile = source("WhaleVcTileService.kt")
        assertTrue(tile.contains("WhaleCommandCoordinator.dispatch"))
        assertTrue(tile.contains("RvcAudioService.stopEverythingAsync"))
        assertFalse(tile.contains("VirtualMicEngine.release(appCtx)"))
    }

    @Test fun serviceTaskRemovalUsesUnifiedTeardown() {
        val service = source("RvcAudioService.kt")
        assertTrue(service.contains("override fun onTaskRemoved"))
        assertTrue(service.contains("stopEverythingAsync(applicationContext)"))
    }

    @Test fun foregroundControlServicesUseSharedPromoteHelper() {
        val root = source("hotkey/RootInputService.kt")
        val island = source("island/IslandOverlayService.kt")
        assertTrue(root.contains("BackgroundServiceNotice.promote"))
        assertTrue(island.contains("BackgroundServiceNotice.promote"))
        assertTrue(root.contains("stopForeground(STOP_FOREGROUND_REMOVE)"))
        assertTrue(island.contains("stopForeground(STOP_FOREGROUND_REMOVE)"))
    }
}
