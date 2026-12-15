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

    /**
     * PR-D3C：原生机架句柄放进 RCU 槽。采集线程的 [process] / [configure] 无锁借用句柄；
     * [ensureEngine] / [release]（会话启停线程）只串行化彼此，换下的旧句柄在最后一个借用者归还后才 nativeDestroy，
     * 采集线程不再与建 / 拆引擎争同一把 `@Synchronized` 锁，也不会用到已销毁的句柄。
     */
    private val engine = QuiescentSlot<Long> { h -> nativeDestroy(h) }
    private val lifecycleLock = Any()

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
    fun ensureEngine(sampleRate: Int = 48000, channels: Int = 1, json: String): Boolean {
        if (!load()) return false
        return synchronized(lifecycleLock) {
            // 先换下旧句柄（若仍被旧采集线程借用，则待其归还后销毁），再建新引擎。
            engine.clear()
            val newHandle = nativeCreate(sampleRate, channels, 0, 4096, json)
            if (newHandle == 0L) return@synchronized false
            engine.install(newHandle)
            true
        }
    }

    /** Called only by the capture thread between process blocks; lock-free borrow of the current handle. */
    fun configure(json: String): Boolean =
        engine.use { h -> runCatching { nativeConfigure(h, json) }.getOrDefault(false) } ?: false

    /** Process one interleaved audio block (capture thread only). Input/output must contain frames * channels samples. */
    fun process(input: FloatArray, output: FloatArray, frames: Int): Boolean =
        engine.use { h -> nativeProcess(h, input, output, frames) == 0 } ?: false

    fun release() {
        synchronized(lifecycleLock) { engine.clear() }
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
