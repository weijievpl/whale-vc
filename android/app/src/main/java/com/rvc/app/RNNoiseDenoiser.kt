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

    /**
     * 原地降噪：in 48kHz mono float，输出写入 out（需 ≥ frameSize 对齐缓冲）。
     *
     * 【v0.3.3 关键修复：RNNoise 的量程契约是 int16（±32768），不是 float -1~1】
     * 官方 rnnoise_process_frame 的接口说明明确要求输入/输出都在 16-bit 量程。
     * 之前直接喂 -1~1 的归一化 float → RNNoise 把它们当"极小信号"，
     * 内部按 int16 量程重建 → 放大几百倍，输出 pk 恰好被压到 128.0。
     * 真机日志：[gain] 收到 x48 rms=36~51 pk=128.0 就是这么来的。
     *
     * 修法：进来 ×32768 再喂 native，出来 ÷32768 还原成 float 量程。
     * （native 层已编译进预置 .so，只能在这一侧做换算，等效。）
     */
    fun process(input: FloatArray, out: FloatArray): Int {
        if (nativePtr == 0L) return -1
        // ① 升到 int16 量程
        for (i in input.indices) input[i] = input[i] * 32768f
        val n = nativeProcess(input, input.size, out)
        // ② 还原成 float 量程（native 写出的也是 int16 量程）
        if (n > 0) {
            for (i in 0 until n) out[i] = out[i] / 32768f
        }
        return n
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
