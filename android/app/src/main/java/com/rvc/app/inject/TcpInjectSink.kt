package com.rvc.app.inject

import com.rvc.app.VirtualMicEngine

/**
 * ROOT 模式的注入后端：原样封装现有 [VirtualMicEngine.write]（TCP loopback）与
 * sinkStream 代际守卫，保证 Root 模式零回归。
 *
 * 本类不持有任何写端状态：写端（sinkStream / registered）仍在 VirtualMicEngine 内部，
 * 代际守卫（“只在写端仍是当前流时才清标志”，VirtualMicEngine.kt:918-930）原样生效。
 * [release] 的代际门走 [VirtualMicEngine.releaseIfOwner]（原子认领，见 §2 补丁 3.6），
 * 不直接调无参 release()——否则旧代际的迟到 release 会误杀新会话（P0-01 同款 bug）。
 */
class TcpInjectSink(
    private val gen: Int,
) : MicInjectSink {
    override val sinkName: String = "tcp"

    /** 只有播放线程写，界面那边读。 */
    @Volatile override var deliveredAtNs: Long = Long.MIN_VALUE
        private set

    override fun write(pcm: ShortArray, offset: Int, len: Int): Int {
        val sent = VirtualMicEngine.write(pcm, offset, len)
        if (len > 0) deliveredAtNs = if (sent > 0) System.nanoTime() else Long.MIN_VALUE
        return sent
    }

    override fun isRunning(): Boolean = VirtualMicEngine.isTcpReady()

    override fun release(gen: Int) {
        if (gen != this.gen) return
        VirtualMicEngine.releaseIfOwner(gen)
    }

    /**
     * 停机冲刷：复用现有 cleanupDetached 的 Submix flush（120 ms 零静音，VirtualMicEngine.kt:994-1000）。
     * 本函数不重复写静音——重复写会让残留尾帧被冲两遍，第二遍的 120 ms 静音可能盖掉新会话的首帧。
     * 实际冲刷动作由 VirtualMicEngine.release() / cleanupDetached() 在关流前统一做；
     * 这里只做“代际内幂等”的空实现占位，便于将来 ROOT 路径改走 Binder 时补齐。
     */
    override fun flushSilence() {
        //  intentionally no-op：冲刷由 VirtualMicEngine.cleanupDetached() 统一做（见上文注释）。
    }
}
