package com.rvc.app.inject

/** M1 injection modes; PRIV_APP and SHM are reserved and intentionally not surfaced. */
enum class InjectMode { SHIZUKU, ROOT, NORMAL, PRIV_APP, SHM }

interface MicInjectSink {
    val sinkName: String
    fun write(pcm: ShortArray, offset: Int = 0, len: Int = pcm.size): Int
    fun isRunning(): Boolean
    fun release(gen: Int)
    fun flushSilence()

    /** 上一次真的写进去是什么时候（`System.nanoTime`）；从来没有过、或者刚被拒收，就是 [com.rvc.app.Delivery.NEVER]。随后端对象走，不会串到下一代。 */
    val deliveredAtNs: Long get() = Long.MIN_VALUE
}
