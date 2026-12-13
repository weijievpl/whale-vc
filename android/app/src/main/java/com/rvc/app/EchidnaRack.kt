package com.rvc.app

/** Native, allocation-free DSP rack used on the audio capture path. */
object EchidnaRack {
    @Volatile
    private var loaded = false

    init {
        loaded = try {
            System.loadLibrary("whale_dsp")
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Native engine handle; zero means no engine is active. */
    @Volatile
    private var handle: Long = 0

    val available: Boolean get() = loaded

    fun load(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("whale_dsp")
            loaded = true
            true
        } catch (_: Throwable) {
            false
        }
    }

    // Keep these four external declarations in sync with whale_dsp_jni.cpp.
    private external fun nativeCreate(
        sampleRate: Int, channels: Int, quality: Int, maxFrames: Int, json: String,
    ): Long

    private external fun nativeProcess(handle: Long, input: FloatArray, output: FloatArray, frames: Int): Int

    private external fun nativeConfigure(handle: Long, json: String): Boolean

    private external fun nativeDestroy(handle: Long)

    private external fun nativeVersion(): Int

    /** Create/recreate the singleton rack. Audio blocks should stay at or below 960 frames. */
    @Synchronized
    fun ensureEngine(sampleRate: Int = 48000, channels: Int = 1, json: String): Boolean {
        if (!load()) return false
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0
        }
        val newHandle = nativeCreate(sampleRate, channels, 0, 4096, json)
        if (newHandle == 0L) return false
        handle = newHandle
        return true
    }

    /** Called by the capture thread between process blocks; synchronized against release/ensureEngine. */
    @Synchronized
    fun configure(json: String): Boolean {
        val current = handle
        if (current == 0L) return false
        return runCatching { nativeConfigure(current, json) }.getOrDefault(false)
    }

    /** Process one interleaved audio block. Input/output must contain frames * channels samples. */
    @Synchronized
    fun process(input: FloatArray, output: FloatArray, frames: Int): Boolean {
        val current = handle
        return current != 0L && nativeProcess(current, input, output, frames) == 0
    }

    @Synchronized
    fun release() {
        val current = handle
        if (current != 0L) {
            nativeDestroy(current)
            handle = 0
        }
    }

    fun version(): Int = if (load()) nativeVersion() else 0

    /** Rack controls serialized as the stable native DSP configuration schema. */
    data class Params(
        val masterEnabled: Boolean = true,
        val gateOn: Boolean = false,
        val gateThresholdDb: Float = -50f,
        val gateReleaseMs: Float = 120f,
        val eqOn: Boolean = false,
        // 5 EQ-band gains in dB: bass, low-mid, mid, upper-mid, treble.
        val eqGains: List<Float> = listOf(0f, 0f, 0f, 0f, 0f),
        val compOn: Boolean = false,
        val compThresholdDb: Float = -24f,
        val compRatio: Float = 3f,
        val compMakeupDb: Float = 3f,
        val highpassOn: Boolean = true,
        val highpassHz: Float = 80f,
        val reverbOn: Boolean = false,
        val reverbWetPercent: Float = 12f,
    ) {
        fun toJson(sampleRate: Int = 48000): String {
            val frequencies = listOf(120f, 400f, 1000f, 3000f, 8000f)
            val eqBands = frequencies.mapIndexed { index, frequency ->
                "{\"freq_hz\":$frequency,\"gain_db\":${eqGains.getOrElse(index) { 0f }},\"q\":0.9}"
            }
            return buildString {
                append('{')
                append("\"master_enabled\":$masterEnabled,")
                append("\"gate\":{\"enabled\":$gateOn,\"threshold_db\":$gateThresholdDb,\"release_ms\":$gateReleaseMs},")
                append("\"eq\":{\"enabled\":$eqOn,\"bands\":[${eqBands.joinToString(",")}]},")
                append("\"highpass\":{\"enabled\":$highpassOn,\"frequency_hz\":$highpassHz},")
                append("\"highpass_hz\":$highpassHz,")
                append("\"compressor\":{\"enabled\":$compOn,\"threshold_db\":$compThresholdDb,\"ratio\":$compRatio,\"makeup_gain_db\":$compMakeupDb},")
                append("\"reverb\":{\"enabled\":$reverbOn,\"wet_percent\":$reverbWetPercent},")
                append("\"reverb_wet\":${reverbWetPercent / 100f},")
                append("\"sample_rate\":$sampleRate")
                append('}')
            }
        }
    }

    fun fromPreferences(prefs: android.content.SharedPreferences): Params = Params(
            masterEnabled = prefs.getBoolean("rack_enabled", false),
            gateOn = prefs.getBoolean("rack_gate_on", false),
            gateThresholdDb = prefs.getFloat("rack_gate_th", -50f),
            eqOn = prefs.getBoolean("rack_eq_on", false),
            eqGains = (0..4).map { prefs.getFloat("rack_eq$it", 0f) },
            compOn = prefs.getBoolean("rack_comp_on", false),
            compThresholdDb = prefs.getFloat("rack_comp_th", -24f),
            compRatio = prefs.getFloat("rack_comp_ratio", 3f),
            compMakeupDb = prefs.getFloat("rack_comp_makeup", 3f),
            highpassOn = prefs.getBoolean("rack_hpf_on", true),
            highpassHz = prefs.getFloat("rack_hpf_hz", 80f),
            reverbOn = prefs.getBoolean("rack_reverb_on", false),
            reverbWetPercent = prefs.getFloat("rack_reverb_wet", 12f),
        )
}
