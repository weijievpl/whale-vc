package com.rvc.app

/**
 * RNNoise 轻量降噪（官方 Xiph RNNoise v0.2 源码，CMake 可复现构建进 librnnoise.so）。
 *
 * 链路位置：麦克风输入 → RNNoise(轻降噪) → RVC → WhaleVC 自研 DSP 机架。
 * 固定 48kHz mono float 处理；采样率不匹配由调用侧重采样。
 * 每 480 样本（10ms）处理一帧，权重编译进 so，零模型文件依赖。
 *
 * 【PR-D3D 量程：单层缩放】
 * 官方要求 int16 量程。换算**只在 C 层** `rnnoise_jni.c` 做一次（进入放大到 int16 量程、输出还原）；
 * 本类输入 / 输出都是 -1~1 float，**不再缩放、也不再原地改写调用方的 input**。
 * 旧实现在这里先放大再交给预编译 so：一旦 so 自己也缩放就会双重缩放爆音，且会把调用方的
 * captureBuf 原地改成 int16 量程（RNNoise 本块未凑满一帧时，下游拿到的就是被放大到 int16 量程的原始块）。
 */
class RNNoiseDenoiser {

    @Volatile
    private var nativePtr: Long = 0

    val available: Boolean
        get() = runCatching {
            ensureLoaded()
            true
        }.getOrDefault(false)

    fun create(): Boolean {
        ensureLoaded()
        if (nativePtr != 0L) return true
        nativePtr = nativeCreate()
        return nativePtr != 0L
    }

    /**
     * 降噪：[input] 为 48kHz mono float（-1~1），只读；结果写入 [out]（-1~1）。
     * 返回写入的样本数（480 的整数倍，可能为 0：本块不足一帧时尾巴留在 native 上下文里）。
     * [out] 应至少能容纳 `input.size + frameSize` 个样本。
     */
    fun process(input: FloatArray, out: FloatArray): Int = process(input, input.size, out)

    /** 只处理 [input] 的前 [len] 个有效样本（采集读到的实际长度，可能小于缓冲大小）。 */
    fun process(input: FloatArray, len: Int, out: FloatArray): Int {
        val ptr = nativePtr
        if (ptr == 0L) return -1
        return nativeProcess(ptr, input, len.coerceIn(0, input.size), out)
    }

    fun reset() {
        val ptr = nativePtr
        if (ptr != 0L) nativeReset(ptr)
    }

    fun destroy() {
        val ptr = nativePtr
        if (ptr != 0L) {
            nativePtr = 0
            nativeDestroy(ptr)
        }
    }

    companion object {
        /** RNNoise v0.2 帧长：480 样本 @48kHz（10ms）。 */
        const val FRAME_SIZE = 480

        /** 输出比输入晚两帧（20 ms）：分析窗跨前后两帧，v0.2 的网络又多看一帧再给出增益（denoise.c 的 delayed_X）。 */
        const val LATENCY_SAMPLES = 2 * FRAME_SIZE

        @Volatile private var loaded = false

        fun load(): Boolean =
            runCatching {
                System.loadLibrary("rnnoise")
                loaded = true
            }.isSuccess

        private fun ensureLoaded() {
            if (!loaded) load()
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(ptr: Long)
    private external fun nativeReset(ptr: Long)
    private external fun nativeProcess(ptr: Long, input: FloatArray, len: Int, out: FloatArray): Int

    init {
        ensureLoaded()
    }
}
