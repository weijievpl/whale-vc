package com.rvc.app

/**
 * 审查 B05：本机 AudioTrack 写入不完整时补写（纯 JVM，不 import android.*，假写端可注入单测）。
 *
 * 旧写法忽略 `AudioTrack.write` 的返回值：只写进去一部分时，未写的尾部在下一轮被新数据覆盖（丢音）。现在：
 *  - 按返回的 float 数推进偏移，**有进展才补写**，连同首次总计最多 [MAX_ATTEMPTS] 次；每次调用前查停止 / 代际 / 静音；
 *  - 返回 0（无进展）或用完次数：放弃本块未写尾部并计数；返回负值：错误码原子记下，同样放弃（设备失效由控制端恢复）；
 *  - 连续 [SUSPEND_AFTER_STALLED_BLOCKS] 块零进展：暂停本机输出，播放线程改走已有的静音时钟（避免空转抽干队列）。
 *
 * 播放线程红线：零锁、零逐块分配、零 Binder / 文件 / 日志拼接。[Sink] / [Gate] / [Stats] 都在进入播放循环前建好一次；
 * 统计字段只由播放线程写（单写者），其他线程只读快照。注入不经过这里，活跃会话仍只送一次原整块。
 */
object LocalTrackWriter {
    const val MAX_ATTEMPTS = 3
    const val SUSPEND_AFTER_STALLED_BLOCKS = 3

    /** 本机写端：返回本次写入的 float 数，负值为 AudioTrack 错误码。 */
    fun interface Sink {
        fun write(buffer: FloatArray, offset: Int, size: Int): Int
    }

    /** 每次写调用前的检查：会话仍有效（未停止、仍是 owner）且本机未静音时返回 true。 */
    fun interface Gate {
        fun mayWrite(): Boolean
    }

    /** 会话级计数（播放线程单写者，其他线程只读）。 */
    class Stats {
        @Volatile var shortWrites = 0L
            private set
        /** T-215：一共写成了多少；减去声卡的播放位置就是它还没取走的。 */
        @Volatile var writtenSamples = 0L
            private set
        @Volatile var droppedSamples = 0L
            private set
        @Volatile var droppedBlocks = 0L
            private set
        @Volatile var errors = 0L
            private set
        /** 最近一次负返回值（0 = 从未出错）。 */
        @Volatile var lastError = 0
            private set
        @Volatile var stalledBlocks = 0
            private set
        /** 连续零进展到阈值后置位：播放线程把本机当作静音处理，走软件时钟。 */
        @Volatile var suspended = false
            private set

        internal fun onShort() { shortWrites++ }
        internal fun onWritten(samples: Int) { writtenSamples += samples }
        internal fun onError(code: Int) { errors++; lastError = code }
        internal fun onDropped(samples: Int) { droppedSamples += samples; droppedBlocks++ }
        internal fun onBlockDone(progressed: Boolean) {
            if (progressed) {
                stalledBlocks = 0
            } else {
                stalledBlocks++
                if (stalledBlocks >= SUSPEND_AFTER_STALLED_BLOCKS) suspended = true
            }
        }
    }

    /**
     * 把 `buffer[0, size)` 写给本机输出，返回实际写入的 float 数（0..size）。
     * 不足 size 的部分已计入 [Stats.droppedSamples]；本函数不分配、不加锁、不做 IO。
     */
    fun writeBlock(sink: Sink, gate: Gate, buffer: FloatArray, size: Int, stats: Stats): Int {
        val total = size.coerceIn(0, buffer.size)
        var offset = 0
        var attempts = 0
        while (offset < total && attempts < MAX_ATTEMPTS) {
            if (!gate.mayWrite()) {
                // 首次就被拦下（停止 / 换代 / 刚静音）：本块是有意不写，不算丢失也不算零进展。
                if (attempts == 0) return 0
                break
            }
            val n = sink.write(buffer, offset, total - offset)
            attempts++
            if (n < 0) {
                stats.onError(n)
                break
            }
            if (n == 0) break
            offset += minOf(n, total - offset)
            if (offset < total) stats.onShort()
        }
        stats.onWritten(offset)
        if (offset < total) stats.onDropped(total - offset)
        stats.onBlockDone(progressed = offset > 0 || total == 0)
        return offset
    }
}
