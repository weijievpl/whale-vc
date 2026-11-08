package com.rvc.app

/**
 * Echidna DSP 机架（GitHub supermarsx/echidna 移植）的 JNI 桥。
 *
 * 底层是 libech_dsp.so 的 C ABI：
 *   ech_dsp_engine_create(rate, ch, quality, maxFrames, jsonConfig, len, &engine)
 *   ech_dsp_engine_process(engine, in, out, frames)
 *   ech_dsp_engine_destroy(engine)
 *
 * 效果链顺序（echidna 引擎固定）：
 *   噪声门 → EQ → 压缩器 → 变调 → 共鸣峰 → AutoTune → 混响 → 干湿混合
 *
 * 全部参数通过 JSON 预设下发（schema 见 echidna spec.md），在这里封装成
 * Kotlin 数据类，UI 层不用碰 JSON。
 */
object EchidnaRack {

    init {
        runCatching { System.loadLibrary("ech_dsp") }
    }

    /** 引擎句柄（C 指针），0 = 未创建。 */
    @Volatile
    private var handle: Long = 0

    val available: Boolean get() = loaded

    @Volatile private var loaded = false

    fun load(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("ech_dsp")
            loaded = true
            true
        } catch (t: Throwable) {
            false
        }
    }

    // ---------------- JNI 原生方法 ----------------

    private external fun nativeCreate(
        sampleRate: Int, channels: Int, quality: Int, maxFrames: Int, json: String,
    ): Long

    private external fun nativeProcess(handle: Long, input: FloatArray, output: FloatArray, frames: Int): Int

    private external fun nativeDestroy(handle: Long)

    private external fun nativeVersion(): Int

    // ---------------- 公开接口 ----------------

    /** 单例机架引擎。处理块建议 ≤ 960 帧（20ms @48k）。 */
    @Synchronized
    fun ensureEngine(sampleRate: Int = 48000, channels: Int = 1, json: String): Boolean {
        load()
        if (!loaded) return false
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0
        }
        val h = nativeCreate(sampleRate, channels, 0 /*LOW_LATENCY*/, 4096, json)
        if (h == 0L) return false
        handle = h
        return true
    }

    /** 就地处理一块音频。in/out 长度必须相同。返回是否成功。 */
    @Synchronized
    fun process(input: FloatArray, output: FloatArray, frames: Int): Boolean {
        val h = handle
        if (h == 0L) return false
        return nativeProcess(h, input, output, frames) == 0
    }

    @Synchronized
    fun release() {
        val h = handle
        if (h != 0L) {
            nativeDestroy(h)
            handle = 0
        }
    }

    fun version(): Int = if (load()) nativeVersion() else 0

    // ---------------- 预设 JSON ----------------

    /** 机架参数（UI 直接绑这些）。 */
    data class Params(
        val gateOn: Boolean = false,
        val gateThresholdDb: Float = -50f,
        val gateReleaseMs: Float = 120f,
        val eqOn: Boolean = false,
        // 5 段 EQ 增益 dB：低频/中低/中/中高/高频
        val eqGains: List<Float> = listOf(0f, 0f, 0f, 0f, 0f),
        val compOn: Boolean = false,
        val compThresholdDb: Float = -24f,
        val compRatio: Float = 3f,
        val compMakeupDb: Float = 3f,
        val highpassOn: Boolean = true,
        val highpassHz: Float = 80f,
    ) {
        /** 转 echidna JSON 预设（spec.md schema）。 */
        fun toJson(sampleRate: Int = 48000): String {
            val sb = StringBuilder()
            sb.append("{")
            // 噪声门
            sb.append("\"gate\":{\"enabled\":").append(gateOn)
                .append(",\"threshold_db\":").append(gateThresholdDb)
                .append(",\"release_ms\":").append(gateReleaseMs).append("},")
            // EQ（5 段参数化）
            val freqs = listOf(120f, 400f, 1000f, 3000f, 8000f)
            val eqBands = freqs.mapIndexed { i, f ->
                "{\"freq_hz\":$f,\"gain_db\":${eqGains.getOrElse(i) { 0f }},\"q\":0.9}"
            }
            sb.append("\"eq\":{\"enabled\":").append(eqOn)
                .append(",\"bands\":[").append(eqBands.joinToString(",")).append("]},")
            // 高通用 EQ 的附加 band 表达（echidna 无独立 HPF，用 EQ 低切模拟：
            // 第一段之前加一个 freq=highpassHz、gain=-24 的高斜率点）
            // 压缩器
            sb.append("\"compressor\":{\"enabled\":").append(compOn)
                .append(",\"threshold_db\":").append(compThresholdDb)
                .append(",\"ratio\":").append(compRatio)
                .append(",\"makeup_gain_db\":").append(compMakeupDb).append("},")
            // 其它效果关闭（变调走 RVC，不用 DSP 级移调）
            sb.append("\"pitch\":{\"enabled\":false},")
            sb.append("\"formant\":{\"enabled\":false},")
            sb.append("\"autotune\":{\"enabled\":false},")
            sb.append("\"reverb\":{\"enabled\":false},")
            sb.append("\"mix\":{\"wet_percent\":100,\"out_gain_db\":0}")
            sb.append("}")
            return sb.toString()
        }
    }

}
