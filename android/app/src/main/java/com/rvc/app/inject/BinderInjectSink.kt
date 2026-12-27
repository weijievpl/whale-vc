package com.rvc.app.inject

/** Binder 推送端口（WhaleShizukuLauncher 实现；单测注入假实现）。 */
interface BinderPushPort {
    fun livePush(pcm: ShortArray)
    /** PR-D3C：按区间推送，生产实现复用预分配字节缓冲，避免每块分配。默认实现仅供测试替身。返回对面收下了没有。 */
    fun livePush(pcm: ShortArray, offset: Int, len: Int): Boolean {
        livePush(pcm.copyOfRange(offset, offset + len))
        return true
    }
    fun isBound(): Boolean
}

/**
 * SHIZUKU 模式的注入后端：经 [BinderPushPort.livePush]（生产实现为 WhaleShizukuLauncher）把 PCM 推给 shell 侧注入服务。
 *
 * 声道映射（只影响 SHIZUKU 模式）：MicMask 注入格式是 48 kHz PCM16 **立体声**，WhaleVC 是
 * 48 kHz PCM16 **mono**；Binder 仅发送 mono s16le，shell 侧 `WhaleInjectorService.liveLoop` 再将同一采样复制到左右声道。
 *
 * 事务分块：单次 TX_LIVE_PUSH ≤ 256 KB（Binder 驱动事务缓冲约 1 MB 总量，留足余量）。
 * 256 KiB 限值按 mono 线路上的 2 字节/样本计算，即最多 131,072 样本/事务。
 */
class BinderInjectSink(
    private val port: BinderPushPort,
    private val gen: Int,
) : MicInjectSink {
    override val sinkName: String = "binder"

    /** 单次 TX_LIVE_PUSH 的字节上限（256 KB）。 */
    private val maxChunkBytes = 256 * 1024

    @Volatile private var released = false

    override fun write(pcm: ShortArray, offset: Int, len: Int): Int {
        require(offset >= 0 && len >= 0 && offset + len <= pcm.size)
        if (released || !port.isBound()) return if (released) -1 else 0
        if (len <= 0) return 0
        return try {
            // Mono s16le crosses Binder; shell-side liveLoop performs stereo upmix.
            var sent = 0
            var off = offset
            var remain = len
            while (remain > 0) {
                // Mono s16le uses 2 Binder bytes/sample; stereo expansion happens in shell.
                val chunk = minOf(remain, maxChunkBytes / 2)
                // PR-D3C：直接按区间推送，不再为每个分块 new ShortArray。
                val taken = port.livePush(pcm, off, chunk)
                if (!port.isBound()) {
                    // binder 已死：撤 registered（调用方 VirtualMicEngine.writeRvcOutput 的门禁会看到），本帧按丢弃计
                    onBinderDead()
                    return 0
                }
                // 事务没成但注入进程还在：这一块丢了，不能算送到。
                if (taken) sent += chunk
                off += chunk
                remain -= chunk
            }
            sent
        } catch (_: Throwable) {
            // Binder call failed; mark the backend dead and drop without leaking to audio thread.
            onBinderDead()
            0
        }
    }

    private fun onBinderDead() {
        released = true
    }

    override fun isRunning(): Boolean = !released && port.isBound()

    /**
     * 带代际号的释放：只释放属于创建时代际的后端。代际不符直接返回。
     * 释放动作：停掉注入（TX_GUARD EXIT 由 launcher.stop 统一做，这里只撤本地状态），
     * 不直接碰 binder——避免旧代际的迟到 release 把新会话的 binder 断开。
     */
    override fun release(gen: Int) {
        if (gen != this.gen) return
        released = true
    }

    /**
     * 停机冲刷：写约 120 ms 零静音（48 kHz 立体声：5,760 帧 = 23,040 字节），
     * 冲掉注入轨残留尾帧。目标是“让目标 App 听到一段干净的静音收尾”，不是“让对方听到噪音”，
     * 故这里写纯 0（与 liveLoop 的 ±3 LSB 白噪不同：白噪是“持续无信号时防中断”，
     * 停机冲刷是“断开前清尾巴”，写 0 即可；对照 WhaleVC 现有 cleanupDetached 的 120 ms 零静音）。
     */
    override fun flushSilence() {
        if (released || !port.isBound()) return
        runCatching { port.livePush(SILENCE_120MS, 0, SILENCE_120MS.size) }
    }

    private companion object {
        /** 120 ms @48k mono 全 0（只读共享，不再每次停机分配）。 */
        val SILENCE_120MS = ShortArray(48_000 * 120 / 1000)
    }
}
