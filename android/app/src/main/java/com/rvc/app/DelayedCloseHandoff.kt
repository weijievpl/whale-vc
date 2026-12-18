package com.rvc.app

/** Parent owns cleanup until it either closes or hands it to a worker. All transitions are race-safe. */
internal class DelayedCloseHandoff(private val closeResources: () -> Unit) {
    private enum class State { PARENT, WORKER, CLOSED }
    private var state = State.PARENT
    private var workerDone = false

    @Synchronized fun handoffToWorker(): Boolean {
        if (state == State.CLOSED) return false
        if (state == State.PARENT) state = State.WORKER
        if (workerDone) closeOnce()
        return state == State.WORKER || state == State.CLOSED
    }

    @Synchronized fun workerFinished() {
        workerDone = true
        if (state == State.WORKER) closeOnce()
    }

    @Synchronized fun closeByParent() {
        if (state == State.PARENT) closeOnce()
    }

    private fun closeOnce() {
        if (state == State.CLOSED) return
        state = State.CLOSED
        closeResources()
    }

    @Synchronized fun isClosed(): Boolean = state == State.CLOSED
}

/** Deterministic policy: if the worker survived join, it owns eventual cleanup. */
internal fun handoffAfterJoinTimedOut(workerAlive: Boolean, handoff: DelayedCloseHandoff) {
    if (workerAlive) handoff.handoffToWorker() else handoff.closeByParent()
}

/** Capture read policy, isolated for deterministic JVM tests. */
internal class CaptureReadPolicy(
    private val park: (Long) -> Unit,
    private val fail: (String) -> Unit,
    private val maxZeroReads: Int = 20,
) {
    private var zeroReads = 0

    /** Returns false for an ordinary zero read; throws on fatal negative or excessive zeros. */
    fun onRead(result: Int): Boolean {
        if (result < 0) {
            fail("AudioRecord read failed: $result")
            throw IllegalStateException("AudioRecord read failed: $result")
        }
        if (result > 0) { zeroReads = 0; return true }
        zeroReads++
        if (zeroReads >= maxZeroReads) {
            fail("AudioRecord repeatedly returned 0 ($zeroReads reads)")
            throw IllegalStateException("AudioRecord repeatedly returned 0 ($zeroReads reads)")
        }
        park(5_000_000L)
        return false
    }

    /**
     * 审查 B02：shell 麦克风的一次空拉取（0 个样本）。只做同样的 5 ms 退避，**不计入**本地零读计数——
     * 空拉取由 [ShellMicHandoffPolicy] 计数，满 [ShellMicHandoffPolicy.MAX_CONSECUTIVE_EMPTY_PULLS] 次回退本地麦克风；
     * 若在这里也计数，第 20 次就会先判定采集失败停机，回退永远轮不到。
     */
    fun onEmptyShellPull() {
        park(5_000_000L)
    }
}

/**
 * 审查 B03：采集侧降噪的交付规则（纯 JVM）。
 * RNNoise 按 480 点一帧处理，不足一帧的样本留在 native 里攒着，此时返回 0。
 * 返回值 ≥ 0 一律交付降噪结果（0 = 本次不投递，下次凑满后随降噪输出一起交付）；
 * 只有负值（native 不可用）才退回原声。否则同一段声音会先以原声、再以降噪后各送一遍。
 */
internal object CaptureDenoiseDelivery {
    fun useDenoised(denoisedCount: Int): Boolean = denoisedCount >= 0
}
