package com.rvc.app

/**
 * Optional low-latency AAudio/Oboe transport experiment. The native build may omit Oboe;
 * in that case every capability check and operation safely returns false/zero.
 *
 * Input can be captured into an 8192-frame native SPSC ring and consumed by [readInput].
 * [writeOutput] is the sole output-ring producer; Oboe's real-time callback is its consumer.
 * Keep one producer and one consumer per direction. Calls are non-blocking with respect to
 * the audio callback. JNI copies primitive arrays with region APIs, never pinned-array APIs.
 *
 * The native translation unit is built as the optional `oboe_audio_engine` shared library;
 * build-system integration is kept outside this bridge file.
 */
class OboeAudioBridge(
    val sampleRate: Int = DEFAULT_SAMPLE_RATE,
    val channels: Int = DEFAULT_CHANNELS,
    val inputEnabled: Boolean = true,
) : AutoCloseable {
    private val nativeHandle: Long
    private val nativeReady: Boolean
    @Volatile private var closed = false

    init {
        val argsValid = sampleRate in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE && channels in 1..2
        nativeReady = argsValid && loadNativeLibrary() &&
            runCatching { nativeBackendAvailable() }.getOrDefault(false)
        nativeHandle = if (nativeReady) {
            runCatching { nativeCreate(sampleRate, channels, inputEnabled) }.getOrDefault(0L)
        } else {
            0L
        }
    }

    /** True only when the optional native library and compiled Oboe backend are present. */
    @Synchronized
    fun isAvailable(): Boolean = !closed && nativeReady && nativeHandle != 0L

    /**
     * Starts AAudio output and optional input; false means callers should retain their fallback.
     *
     * T-141：[exclusive] 先试独占声卡。系统不给就直接用共享；放到一半被系统收走，原生层自己换成共享接着放，
     * 期间 [isRunning] 仍为 true。共享流也坏了才变成 false，由调用方改走 AudioTrack。
     */
    @Synchronized
    fun start(exclusive: Boolean = false): Boolean {
        if (closed || !nativeReady || nativeHandle == 0L) return false
        return runCatching { nativeStart(nativeHandle, exclusive) }.getOrDefault(false)
    }

    /** T-141：把输出实况抄进 [into]（顺序见 [OboeOutputStats]），返回抄了几个。不分配，也不等换流。 */
    @Synchronized
    fun readStats(into: IntArray): Int {
        if (closed || !nativeReady || nativeHandle == 0L) return 0
        return runCatching { nativeReadStats(nativeHandle, into) }.getOrDefault(0)
    }

    /** Current native stream state; errors transition to false and leave fallback usable. */
    @Synchronized
    fun isRunning(): Boolean {
        if (closed || !nativeReady || nativeHandle == 0L) return false
        return runCatching { nativeIsRunning(nativeHandle) }.getOrDefault(false)
    }

    /** Lock-free callback-side mute; native callback fades out, then drains the queued frames. */
    @Synchronized
    fun setOutputMuted(muted: Boolean) {
        if (!closed && nativeReady && nativeHandle != 0L)
            runCatching { nativeSetOutputMuted(nativeHandle, muted) }
    }

    /**
     * Queues interleaved Float PCM for playback. Returns samples accepted, possibly fewer than
     * requested when the 8192-frame output ring is full; returns zero if unavailable or stopped.
     */
    @Synchronized
    fun writeOutput(samples: FloatArray, offset: Int = 0, sampleCount: Int = samples.size): Int {
        if (closed || !nativeReady || nativeHandle == 0L || !isRunning()) return 0
        if (offset < 0 || sampleCount < 0 || offset > samples.size ||
            sampleCount > samples.size - offset || sampleCount % channels != 0) return 0
        return runCatching { nativeWriteOutput(nativeHandle, samples, offset, sampleCount) }
            .getOrDefault(0)
            .coerceIn(0, sampleCount)
    }

    /**
     * Reads available interleaved captured Float PCM into [destination]. Returns sample count;
     * any unread tail is left unchanged. This call never waits for a requested number of frames.
     */
    @Synchronized
    fun readInput(destination: FloatArray, offset: Int = 0, sampleCount: Int = destination.size): Int {
        if (closed || !nativeReady || nativeHandle == 0L || !isRunning()) return 0
        if (offset < 0 || sampleCount < 0 || offset > destination.size ||
            sampleCount > destination.size - offset || sampleCount % channels != 0) return 0
        return runCatching { nativeReadInput(nativeHandle, destination, offset, sampleCount) }
            .getOrDefault(0)
            .coerceIn(0, sampleCount)
    }

    /** Stops streams. A false result reports an Oboe stream error; resources are still closed. */
    @Synchronized
    fun stop(): Boolean {
        if (closed || !nativeReady || nativeHandle == 0L) return false
        return runCatching { nativeStop(nativeHandle) }.getOrDefault(false)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        if (nativeReady && nativeHandle != 0L) {
            runCatching { nativeStop(nativeHandle) }
            runCatching { nativeDestroy(nativeHandle) }
        }
    }

    private external fun nativeBackendAvailable(): Boolean
    private external fun nativeCreate(sampleRate: Int, channels: Int, inputEnabled: Boolean): Long
    private external fun nativeStart(handle: Long, exclusive: Boolean): Boolean
    private external fun nativeStop(handle: Long): Boolean
    private external fun nativeIsRunning(handle: Long): Boolean
    private external fun nativeSetOutputMuted(handle: Long, muted: Boolean)
    private external fun nativeWriteOutput(
        handle: Long, samples: FloatArray, offset: Int, sampleCount: Int,
    ): Int
    private external fun nativeReadInput(
        handle: Long, destination: FloatArray, offset: Int, sampleCount: Int,
    ): Int
    private external fun nativeReadStats(handle: Long, into: IntArray): Int
    private external fun nativeDestroy(handle: Long)

    companion object {
        const val RING_CAPACITY_FRAMES: Int = 8192
        const val DEFAULT_SAMPLE_RATE: Int = 48_000
        const val DEFAULT_CHANNELS: Int = 1
        private const val MIN_SAMPLE_RATE = 8_000
        private const val MAX_SAMPLE_RATE = 192_000
        @Volatile private var libraryLoaded = false
        @Volatile private var loadAttempted = false

        /** 只加载一次；后台预热提前调它，真正开始时就不用再等。 */
        internal fun loadNativeLibrary(): Boolean {
            if (libraryLoaded) return true
            synchronized(this) {
                if (libraryLoaded) return true
                if (loadAttempted) return false
                loadAttempted = true
                libraryLoaded = runCatching {
                    System.loadLibrary("oboe_audio_engine")
                    true
                }.getOrDefault(false)
                return libraryLoaded
            }
        }
    }
}
