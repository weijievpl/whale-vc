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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class VoicePlazaControllerTest {

    /** 装在旧版本手机上的应用还会来取这一份：它必须一直是好的。 */
    @Test
    fun theCatalogOlderVersionsStillFetchStaysValid() {
        val parsed = UniversalVoiceCatalog.parse(File("../../docs/catalog/catalog_v2_apache2.json").readText())
        assertTrue("unexpected catalog issues: ${parsed.issues}", parsed.issues.isEmpty())
        assertTrue("unexpected rejected entries: ${parsed.rejected}", parsed.rejected.isEmpty())
        val catalog = parsed.catalog
        assertNotNull(catalog)
        assertEquals(6, catalog!!.voices.size)
        catalog.voices.forEach { voice ->
            assertTrue("voice ${voice.id} must be one-tap downloadable", voice.canOneTapDownload)
            assertTrue("voice ${voice.id} must surface upstream VCTK attribution", voice.attribution?.contains("VCTK", ignoreCase = true) == true)
        }
    }

    @Test
    fun downloadsMoveToTheNextAddressUntilOneWorks() = runBlocking {
        val tried = mutableListOf<String>()
        assertTrue(VoicePlazaController.firstThatWorks(listOf("a", "b", "c")) { tried += it; it == "b" })
        assertEquals("第二个成了，就不再碰第三个", listOf("a", "b"), tried)
        tried.clear()
        assertFalse(VoicePlazaController.firstThatWorks(listOf("a", "b")) { tried += it; false })
        assertEquals("全都不行才算失败", listOf("a", "b"), tried)
        assertFalse(VoicePlazaController.firstThatWorks(emptyList<String>()) { true })
    }

    @Test
    fun cancellingStopsBeforeTheNextAddress() = runBlocking {
        val tried = mutableListOf<String>()
        val job = launch(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val self = coroutineContext[kotlinx.coroutines.Job]!!
            VoicePlazaController.firstThatWorks(listOf("a", "b")) { tried += it; self.cancel(); false }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals("取消以后不再去连下一个地址", listOf("a"), tried)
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

    /** 前一个还没来得及取，后一个又装好了：一个都不丢，按装好的先后取。 */
    @Test
    fun finishingTwoInARowLosesNeither() = runBlocking {
        for (id in listOf("role-1", "role-2")) VoicePlazaController.runExclusiveImport("voice-$id", onBusy = {}) { id }
        assertEquals(listOf("role-1", "role-2"), VoicePlazaController.state.value.installed.map { it.roleId })
        VoicePlazaController.consumeLastInstalledRole("role-1")
        assertEquals(listOf("role-2"), VoicePlazaController.state.value.installed.map { it.roleId })
        VoicePlazaController.consumeLastInstalledRole("role-2")
        assertNull(VoicePlazaController.state.value.lastInstalled)
    }

    /** T-197：装好以后是出卡片、轻轻说一句，还是按「下载并使用」直接用上，都看这份记录。 */
    @Test
    fun theFinishedVoiceSaysWhetherItIsNewAndWhetherToUseIt() = runBlocking {
        val said = VoicePlazaController.Installed("", fresh = false, said = "已经有了", use = true)
        suspend fun install() = VoicePlazaController.runExclusiveImport("voice-u", onBusy = {}, describe = { said.copy(roleId = it) }) { "role-u" }
        assertEquals("role-u", install())
        val first = VoicePlazaController.state.value.lastInstalled!!
        assertEquals(said.copy(roleId = "role-u", token = first.token), first)
        VoicePlazaController.consumeLastInstalledRole("role-u")
        assertNull("取走了就没有了", VoicePlazaController.state.value.lastInstalled)
        install()
        val second = VoicePlazaController.state.value.lastInstalled!!
        assertNotEquals("同一个音色再装一次，算新的一次", first.token, second.token)
        VoicePlazaController.consumeLastInstalledRole("role-u")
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
