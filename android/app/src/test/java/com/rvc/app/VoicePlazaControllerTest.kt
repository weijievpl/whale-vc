/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ui.design.WhaleDynamicPalettePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class VoicePlazaControllerTest {

    private fun bundledCatalogFile(): File {
        val candidates = listOf(
            File("src/main/assets/catalog_v2_apache2.json"),
            File("app/src/main/assets/catalog_v2_apache2.json"),
            File("android/app/src/main/assets/catalog_v2_apache2.json"),
        )
        return candidates.first { it.isFile }
    }

    @Test
    fun bundledApache2CatalogParsesSixValidVoicesWithAttributionAndZeroRejections() {
        val raw = bundledCatalogFile().readText()
        val parsed = UniversalVoiceCatalog.parse(raw)
        assertTrue("unexpected catalog issues: ${parsed.issues}", parsed.issues.isEmpty())
        assertTrue("unexpected rejected entries: ${parsed.rejected}", parsed.rejected.isEmpty())
        val catalog = parsed.catalog
        assertNotNull(catalog)
        assertEquals(6, catalog!!.voices.size)
        val tmpRoot = File(System.getProperty("java.io.tmpdir"), "whalevc-plaza-test-${System.nanoTime()}")
        try {
            catalog.voices.forEach { voice ->
                assertEquals("Apache-2.0", voice.license)
                assertTrue("voice ${voice.id} must be one-tap downloadable", voice.canOneTapDownload)
                assertTrue(
                    "voice ${voice.id} must surface upstream VCTK attribution",
                    voice.attribution?.contains("VCTK", ignoreCase = true) == true,
                )
                assertNotNull(
                    "voice ${voice.id} must carry a valid HTTPS license URL",
                    voice.licenseUrl?.let { SharedDownloader.validateHttpsSource("license", it) },
                )
                assertNotNull(SharedDownloader.validateHttpsSource("pth", voice.pth.url))
                voice.index?.let { idx ->
                    assertNotNull(SharedDownloader.validateHttpsSource("index", idx.url))
                }
                val plan = UniversalVoiceImportPlan.build(voice, tmpRoot)
                assertEquals(voice.id, plan.roleId)
                assertTrue(plan.totalBytes > 0L)
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun exclusiveImportRejectsConcurrentSameAndDifferentVoiceWithoutClearingOwnerProgress() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val busyHits = AtomicInteger(0)
        val entries = AtomicInteger(0)

        val first = async(Dispatchers.Default) {
            VoicePlazaController.runExclusiveImport(
                voiceId = "voice-a",
                onBusy = { busyHits.incrementAndGet() },
            ) { publish ->
                entries.incrementAndGet()
                publish("downloading voice-a", 40)
                entered.complete(Unit)
                release.await()
                "role-a"
            }
        }

        entered.await()
        val ownerToken = VoicePlazaController.state.value.activeImport?.token
        assertNotNull("owner must have published activeImport", ownerToken)

        // Rapid double-tap on the same voice AND a concurrent tap on a different voice must both be rejected
        // atomically without clearing the first task's activeImport state.
        val dupSame = VoicePlazaController.runExclusiveImport(
            voiceId = "voice-a",
            onBusy = { busyHits.incrementAndGet() },
        ) {
            entries.incrementAndGet()
            "unexpected-same"
        }
        val dupOther = VoicePlazaController.runExclusiveImport(
            voiceId = "voice-b",
            onBusy = { busyHits.incrementAndGet() },
        ) {
            entries.incrementAndGet()
            "unexpected-other"
        }

        assertNull(dupSame)
        assertNull(dupOther)
        assertEquals(2, busyHits.get())
        assertEquals(1, entries.get())
        assertEquals(ownerToken, VoicePlazaController.state.value.activeImport?.token)
        assertEquals("voice-a", VoicePlazaController.state.value.activeImport?.voiceId)

        release.complete(Unit)
        assertEquals("role-a", first.await())
        assertNull("activeImport must be cleared after owner completes", VoicePlazaController.state.value.activeImport)
        assertEquals("role-a", VoicePlazaController.state.value.lastInstalledRoleId)
        VoicePlazaController.consumeLastInstalledRole("role-a")
        assertNull(VoicePlazaController.state.value.lastInstalledRoleId)
    }

    @Test
    fun exclusiveImportPropagatesCancellationAndReleasesMutexForNextInstall() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val holdForever = CompletableDeferred<Unit>()
        var sawCancellation = false

        val job = launch(Dispatchers.Default) {
            try {
                VoicePlazaController.runExclusiveImport(
                    voiceId = "voice-cancel",
                    onBusy = {},
                ) { publish ->
                    publish("running", 15)
                    started.complete(Unit)
                    holdForever.await()
                    "never"
                }
            } catch (ce: CancellationException) {
                sawCancellation = true
                throw ce
            }
        }

        started.await()
        assertEquals("voice-cancel", VoicePlazaController.state.value.activeImport?.voiceId)
        job.cancel()
        job.join()

        assertTrue("CancellationException must propagate instead of being swallowed", sawCancellation)
        assertNull("cancelled owner must release activeImport", VoicePlazaController.state.value.activeImport)

        val next = VoicePlazaController.runExclusiveImport(
            voiceId = "voice-after-cancel",
            onBusy = {},
        ) { "role-next" }
        assertEquals("role-next", next)
        VoicePlazaController.consumeLastInstalledRole("role-next")
    }

    @Test
    fun readBoundedCatalogRejectsOversizedRemoteResponses() {
        val valid = """{"schema":2,"roles":[]}"""
        assertEquals(valid, VoicePlazaController.readBoundedCatalog(ByteArrayInputStream(valid.toByteArray())))

        val oversized = ByteArray(UniversalVoiceCatalog.MAX_CATALOG_BYTES + 16) { 'a'.code.toByte() }
        var threw = false
        try {
            VoicePlazaController.readBoundedCatalog(ByteArrayInputStream(oversized))
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("oversized catalog payload must be rejected before full buffering", threw)
    }

    @Test
    fun formatMbFormatsSubHundredAndLargeSizesCleanly() {
        assertEquals("0.0 MB", VoicePlazaController.formatMb(0L))
        assertEquals("0.0 MB", VoicePlazaController.formatMb(-4096L))
        assertEquals("52.5 MB", VoicePlazaController.formatMb((52.5 * 1024 * 1024).toLong()))
        assertEquals("200 MB", VoicePlazaController.formatMb(200L * 1024L * 1024L))
    }

    @Test
    fun dynamicPaletteHarmonizesLowContrastAccentSeeds() {
        val washedLightSeed = 0xFFFDFEFF.toInt()
        val harmonizedOnLight = WhaleDynamicPalettePolicy.harmonizeAccentArgb(washedLightSeed, darkTheme = false)
        assertNotEquals(washedLightSeed, harmonizedOnLight)
        assertTrue(
            WhaleDynamicPalettePolicy.contrastRatio(
                harmonizedOnLight,
                WhaleDynamicPalettePolicy.LIGHT_SURFACE_ARGB,
            ) > WhaleDynamicPalettePolicy.contrastRatio(
                washedLightSeed,
                WhaleDynamicPalettePolicy.LIGHT_SURFACE_ARGB,
            ),
        )

        val washedDarkSeed = 0xFF151822.toInt()
        val harmonizedOnDark = WhaleDynamicPalettePolicy.harmonizeAccentArgb(washedDarkSeed, darkTheme = true)
        assertNotEquals(washedDarkSeed, harmonizedOnDark)
        assertTrue(
            WhaleDynamicPalettePolicy.contrastRatio(
                harmonizedOnDark,
                WhaleDynamicPalettePolicy.DARK_SURFACE_ARGB,
            ) > WhaleDynamicPalettePolicy.contrastRatio(
                washedDarkSeed,
                WhaleDynamicPalettePolicy.DARK_SURFACE_ARGB,
            ),
        )
    }
}
