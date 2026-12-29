package com.rvc.app

/**
 * 采集侧「麦克风连续全零」熔断（rvc-capture 线程单写者；零分配、无锁、纯 JVM 可测）。
 *
 * 只统计**同一代注入会话开着期间**的连续全零块：
 *   · 注入不在（代际 0）或换了一代 → 计数清零。注入关闭 / 重建期间（例如 shell 并发麦随注入进程退出、
 *     本地 AudioRecord 被前台录音 App 静音）积累的全零，不能在下一代注入一建立就瞬间熔断，
 *     否则新会话连 shell 并发麦都来不及起来就被关掉。
 *   · 读到非零 → 清零并允许下次再熔断。
 *   · 同一代会话至多熔断一次（异步释放在途时不重复触发）。
 *   · T-196：变声暂停着（[held]）时不计数。用户要的就是安静，麦克风读到什么都不能把通道关掉；恢复以后从头数满 5 秒。
 */
internal class InputDeadFuse(private val limitBlocks: Int) {
    init {
        require(limitBlocks > 0) { "limitBlocks must be positive" }
    }

    private var gen = 0
    private var silentBlocks = 0
    private var fired = false

    /** 变声是不是暂停着；每块之前由采集线程填。 */
    var held = false

    /** 当前连续全零块数（封顶 [limitBlocks]，诊断日志用）。 */
    val consecutiveSilentBlocks: Int get() = silentBlocks

    /**
     * @param silent    本块峰值低于静音阈值
     * @param injectGen 此刻存活注入会话的代际（`VirtualMicEngine.runningGeneration()`，0 = 没有注入）
     * @return true = 本块触发熔断，调用方应只释放 [injectGen] 这一代并提示用户
     */
    fun onBlock(silent: Boolean, injectGen: Int): Boolean {
        if (injectGen != gen) {
            gen = injectGen
            silentBlocks = 0
            fired = false
        }
        if (!silent || injectGen == 0 || held) {
            silentBlocks = 0
            fired = false
            return false
        }
        if (silentBlocks < limitBlocks) silentBlocks++
        if (fired || silentBlocks < limitBlocks) return false
        fired = true
        return true
    }

    /** T-198：整个进程被系统冻住过又放开，之前数的不和之后的连着算。 */
    fun thawed() {
        silentBlocks = 0
    }

    companion object {
        /** 20ms 块 × 250 ≈ 5 秒。 */
        const val DEFAULT_LIMIT_BLOCKS = 250

        /** 交给 ViewModel 看门狗的人话原因：主动熔断不是「helper 已退出」。 */
        const val INPUT_DEAD_REASON = "麦克风连续 5 秒读到全零，已自动关闭注入并恢复原始麦克风"
        const val ENGINE_STARVE_REASON = "原生引擎连续 5 秒零输出，已自动关闭注入并恢复原始麦克风"
    }
}
