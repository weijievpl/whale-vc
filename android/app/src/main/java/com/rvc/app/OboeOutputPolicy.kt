package com.rvc.app

/** Pure policy for the explicitly opted-in Oboe output experiment. */
internal object OboeOutputPolicy {
    const val PREFERENCE_KEY = "oboe_output_experiment_enabled"
    const val DEFAULT_ENABLED = false
    /** T-141：Oboe 开着时再先试独占声卡。单独一个开关，方便和共享来回对比；默认关。 */
    const val EXCLUSIVE_KEY = "oboe_exclusive_enabled"
    const val EXCLUSIVE_DEFAULT = false
    private const val MIN_AAUDIO_API = 26

    /** T-215：还没去开就知道不行的原因；null = 可以去开。 */
    fun refusalBefore(userEnabled: Boolean, apiLevel: Int, aecAvailable: Boolean): OboeStop? = when {
        !userEnabled -> OboeStop.PREF_OFF
        apiLevel < MIN_AAUDIO_API -> OboeStop.API
        !aecAvailable -> OboeStop.AEC_UNAVAILABLE
        else -> null
    }

    /** T-215：去开了却没用上的原因；null = 就用它。没有回声消除时根本不会去启动，所以先看它。 */
    fun refusalAfter(available: Boolean, started: Boolean, echoControlActive: Boolean): OboeStop? = when {
        !available -> OboeStop.BRIDGE
        !echoControlActive -> OboeStop.AEC_INACTIVE
        !started -> OboeStop.OPEN
        else -> null
    }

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
