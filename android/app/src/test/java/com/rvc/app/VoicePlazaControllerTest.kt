/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.ui.design.WhaleDynamicPalettePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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
    fun bundledApache2CatalogParsesSixValidVoicesWithZeroRejections() {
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
