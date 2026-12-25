package com.rvc.app

/** Pure policy for the explicitly opted-in Oboe output experiment. */
internal object OboeOutputPolicy {
    const val PREFERENCE_KEY = "oboe_output_experiment_enabled"
    const val DEFAULT_ENABLED = false
    /** T-141：Oboe 开着时再先试独占声卡。单独一个开关，方便和共享来回对比；默认关。 */
    const val EXCLUSIVE_KEY = "oboe_exclusive_enabled"
    const val EXCLUSIVE_DEFAULT = false
    private const val MIN_AAUDIO_API = 26

    fun shouldAttempt(userEnabled: Boolean, apiLevel: Int, aecAvailable: Boolean): Boolean =
        userEnabled && apiLevel >= MIN_AAUDIO_API && aecAvailable

    fun shouldUseOboe(available: Boolean, started: Boolean, echoControlActive: Boolean): Boolean =
        available && started && echoControlActive

    fun shouldFallbackToAudioTrack(expectedSamples: Int, acceptedSamples: Int, oboeRunning: Boolean): Boolean =
        expectedSamples <= 0 || acceptedSamples != expectedSamples || !oboeRunning

    fun shouldStartAudioTrackAtPlaybackStart(oboeSelected: Boolean, oboeRunning: Boolean): Boolean =
        oboeSelected && !oboeRunning

    fun copyWithLocalGain(input: FloatArray, output: FloatArray, gain: Float, count: Int = input.size) {
        require(count in 0..input.size && count <= output.size)
        for (i in 0 until count) output[i] = input[i] * gain
    }

    /** 从上一块的音量 [from] 平滑走到 [to]：拖音量滑杆时不会每跳一格就咔哒一声。最后一个采样正好是 [to]。 */
    fun copyWithGainRamp(input: FloatArray, output: FloatArray, from: Float, to: Float, count: Int = input.size) {
        if (from == to || count == 0) return copyWithLocalGain(input, output, to, count)
        require(count in 0..input.size && count <= output.size)
        val step = (to - from) / count
        for (i in 0 until count) output[i] = input[i] * (from + step * (i + 1))
    }
}
