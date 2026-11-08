package com.rvc.app

/**
 * RNNoise 轻量降噪（Xiph v0.2 移植，Clarifae 后端同源）。
 *
 * 链路位置：麦克风输入 → RNNoise(轻降噪) → RVC(HTP) → 机架(Echidna)。
 * 固定 48kHz mono float 处理；采样率不匹配由调用侧重采样。
 * 每块处理 480 样本（10ms），CPU <2ms/块，零模型依赖（权重编译进 so）。
 *
 * 与 DF3 的关系：DF3 是重度档（ONNX），RNNoise 是轻量档（C 常驻），
 * 组成轻/重双档降噪，UI 上单选。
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

    /** 原地降噪：in 48kHz mono float，输出写入 out（需 ≥ frameSize 对齐缓冲）。返回产出样本数。 */
    fun process(input: FloatArray, out: FloatArray): Int {
        if (nativePtr == 0L) return -1
        return nativeProcess(input, input.size, out)
    }

    fun reset() {
        if (nativePtr != 0L) nativeReset()
    }

    fun destroy() {
        if (nativePtr != 0L) {
            nativeDestroy()
            nativePtr = 0
        }
    }

    companion object {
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
    private external fun nativeDestroy()
    private external fun nativeReset()
    private external fun nativeProcess(input: FloatArray, len: Int, out: FloatArray): Int

    init {
        ensureLoaded()
    }
}
