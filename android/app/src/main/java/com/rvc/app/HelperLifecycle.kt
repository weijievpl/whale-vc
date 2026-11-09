package com.rvc.app

/**
 * 【P0-01 可测模型】helper 生命周期状态机。
 *
 * 为什么抽出来：VirtualMicEngine 是 Android `object`，直接跑并发测试需要设备。
 * 把「谁有权停谁」的决策逻辑抽成纯 Kotlin（无 Android 依赖），
 * 就能在 gate.py 里用 kotlinc 编一段 driver 反复跑，**证明竞态存在 / 证明修复有效**，
 * 而不是靠"我看了代码觉得修好了"。
 *
 * 设计（修复后）：
 *   · generation 单调递增；每次 startHelper 都领一个新代际号。
 *   · 每个 stop 请求必须携带**发起时捕获的代际号**；
 *     只有当 ownerGen 仍等于它时，才真正执行"停 helper + 删状态文件"。
 *   · 代际不匹配 = 旧任务的迟到请求 → 一律丢弃，绝不碰新会话的文件/进程。
 *
 * 关键不变量（gate 会检查这几条在 VirtualMicEngine 里真实存在）：
 *   I1 旧代际的 stop 不得 killProcess
 *   I2 旧代际的 stop 不得删除 status/log
 *   I3 旧代际的 stop 不得清 stop 文件（否则会放行另一个 helper）
 *   I4 startHelper 必须 bump generation，且 cleanup 必须带 gen 参数
 */
object HelperLifecycle {

    /** 当前"有权被停"的代际。0 = 从未启动过。 */
    @Volatile
    var ownerGen: Int = 0
        private set

    /** startHelper 被调用的总次数（= 最近一次领到的代际号）。 */
    @Volatile
    var lastStartedGen: Int = 0
        private set

    /** 真正的"停 helper + 删文件"动作是否被执行过（测试断言用）。 */
    @Volatile
    var teardownCount: Int = 0
        private set

    /** 每次被旧代际拦下的 stop 次数（测试断言用）。 */
    @Volatile
    var staleStopRejected: Int = 0
        private set

    /** 模拟"startHelper 开始"：领一个新代际号，成为当前 owner。 */
    @Synchronized
    fun onStart(): Int {
        val g = lastStartedGen + 1
        lastStartedGen = g
        ownerGen = g
        return g
    }

    /**
     * 模拟"某代际发起 stop/cleanup"。
     *
     * @param gen 发起者捕获的世代号
     * @return true = 允许执行真正的清理；false = 旧任务的迟到请求，必须丢弃
     */
    @Synchronized
    fun onStop(gen: Int): Boolean {
        if (gen != ownerGen) {
            staleStopRejected++
            return false
        }
        // owner 主动让位：清空 owner，避免重复清理（幂等）
        ownerGen = 0
        teardownCount++
        return true
    }

    @Synchronized
    fun resetForTest() {
        ownerGen = 0
        lastStartedGen = 0
        teardownCount = 0
        staleStopRejected = 0
    }
}
