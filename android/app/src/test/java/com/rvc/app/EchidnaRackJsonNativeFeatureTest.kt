/* Copyright (C) 2026 WhaleVC contributors; SPDX-License-Identifier: GPL-3.0-only */
package com.rvc.app

import org.junit.Assert.*
import org.junit.Test

class EchidnaRackJsonNativeFeatureTest {
    @Test fun defaultJsonContainsEnabledEightyHertzHighpass() {
        val json = EchidnaRack.Params().toJson()
        assertTrue(json.contains("\"highpass\":{\"enabled\":true,\"frequency_hz\":80.0}"))
    }

    @Test fun defaultJsonContainsDisabledTwelvePercentReverb() {
        val json = EchidnaRack.Params().toJson()
        assertTrue(json.contains("\"reverb\":{\"enabled\":false,\"wet_percent\":12.0}"))
    }

    @Test fun customHighpassAndReverbSettingsAreSerialized() {
        val json = EchidnaRack.Params(highpassOn = false, highpassHz = 125.5f, reverbOn = true, reverbWetPercent = 37.25f).toJson(44_100)
        assertTrue(json.contains("\"highpass\":{\"enabled\":false,\"frequency_hz\":125.5}"))
        assertTrue(json.contains("\"reverb\":{\"enabled\":true,\"wet_percent\":37.25}"))
        assertTrue(json.contains("\"sample_rate\":44100"))
    }

    @Test fun highpassCanBeExplicitlyDisabledWithoutChangingFrequency() {
        val json = EchidnaRack.Params(highpassOn = false, highpassHz = 60f).toJson()
        assertTrue(json.contains("\"enabled\":false,\"frequency_hz\":60.0"))
    }

    @Test fun reverbCanBeExplicitlyEnabledAtZeroWetAmount() {
        val json = EchidnaRack.Params(reverbOn = true, reverbWetPercent = 0f).toJson()
        assertTrue(json.contains("\"reverb\":{\"enabled\":true,\"wet_percent\":0.0}"))
    }

    @Test fun configurationHasStableHighpassAndReverbKeys() {
        val json = EchidnaRack.Params().toJson()
        assertTrue(json.contains("\"highpass\":{"))
        assertTrue(json.contains("\"frequency_hz\":"))
        assertTrue(json.contains("\"reverb\":{"))
        assertTrue(json.contains("\"wet_percent\":"))
    }

    @Test fun serializedConfigurationContainsFiveEqBands() {
        val json = EchidnaRack.Params(eqGains = listOf(-4f, -2f, 0f, 2f, 4f)).toJson()
        assertEquals(5, Regex("freq_hz").findAll(json).count())
    }

    @Test fun shortEqGainListIsPaddedWithZeroGainBands() {
        val json = EchidnaRack.Params(eqGains = listOf(3f)).toJson()
        assertEquals(5, Regex("freq_hz").findAll(json).count())
        assertEquals(4, Regex("gain_db\":0.0").findAll(json).count())
    }

    @Test fun jsonHasObjectEnvelopeAndRequestedSampleRate() {
        val json = EchidnaRack.Params().toJson(48_000)
        assertTrue(json.startsWith("{"))
        assertTrue(json.endsWith("}"))
        assertTrue(json.contains("\"sample_rate\":48000"))
    }

    @Test fun masterBypassAndReverbSettingsAreSerializedForRuntimeUpdates() {
        val json = EchidnaRack.Params(masterEnabled = false, reverbOn = true, reverbWetPercent = 25f).toJson()
        assertTrue(json.contains("\"master_enabled\":false"))
        assertTrue(json.contains("\"reverb\":{\"enabled\":true,\"wet_percent\":25.0}"))
        assertTrue(json.contains("\"reverb_wet\":0.25"))
    }
}
