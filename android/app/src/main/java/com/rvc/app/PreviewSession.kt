package com.rvc.app

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * 【P0-03 会话门禁】AppAudioPreview 的会话代际 + Python 全局状态互斥。
 *
 * 这是**生产代码**（AppAudioPreview 直接调它），不是测试替身。
 * 单测驱动的是这里真实的 `begin/abandon/withPy/resetIfOwner`，
 * 只是无法验证 Chaquopy 内部的 C++ 并发语义 —— 那部分在真机验证里覆盖。
 *
 * ── 为什么必须有 ────────────────────────────────────────────
 * `onnx_role.py` 的推理状态是**模块级全局**（`_ROLE` / `_ACC` / `_OUT` / `_WS` …），
 * 全文件搜不到任何 `Lock` / `threading` —— 也就是说同一份 Python 全局
 * 一旦被两个线程同时操作，就是无保护并发写。
 *
 * 而 AppAudioPreview 的调用方来自三条互不相关的线程：
 *   · ViewModel（主线程/IO 协程）      → start() / stop()
 *   · Activity.onStop / onDestroy      → stop()
 *   · "rvc-app-preview" worker          → pyOnnxPush / pyOnnxReset
 *
 * 旧实现的 `stop()` 把 `running=false` 就直接返回，**不等** worker 退出；
 * worker 此刻很可能正卡在 `pyOnnxPush()`（一次 0.64s 块的推理）。
 * 于是新的 `start()` 立刻 `pyOnnxCreate()` 重建 `_ROLE`，
 * 与旧线程的 `push()` 并发读写同一份全局 → 状态错乱 / 静默 / 异常。
 *
 * ── 三条规则 ────────────────────────────────────────────────
 * R1 代际：每次 start 领一个单调递增的 session ID，只有 owner 有权操作。
 * R2 互斥：所有 Python 调用都必须经 [withPy] —— 内部 pyLock 保证同一时刻
 *          只有一个线程在 Python 里，跨会话也不例外。
 * R3 让位：旧会话**永不** reset 新会话的状态。它连 Python 都进不去
 *          （`withPy` 校验失败直接返回 null），所以 reset 天然不发生。
 *
 * ── 为什么 R2 就够了（不需要等旧线程彻底退出）────────────────
 * 关键洞察：`stop()` 之后旧线程唯一还可能执行的是**一次已经进入的** push。
 * 因为 pyLock 是排他的，新会话的 `create()` 必然排在这次 push 之后 ——
 * 两者不会并发。旧 push 写完就退出（数据被丢弃，但这无害：
 * 它写的是旧 `_ROLE` 的输出累积器，而 `create()` 马上会把全部全局重置）。
 * 所以「旧线程完全退出」不是必要条件，「不并发进入」才是 —— 后者由锁保证。
 */
object PreviewSession {

    private val seq = AtomicInteger(0)

    /** 当前有权操作会话状态的代际。0 = 无活跃会话。 */
    @Volatile
    var ownerSession: Int = 0
        private set

    /** 最近一次 begin() 领到的代际（诊断用）。 */
    @Volatile
    var lastStartedSession: Int = 0
        private set

    /**
     * Python 全局推理状态的排他锁。
     *
     * 用 ReentrantLock 而不是 synchronized：
     *   · 需要 try/finally 的确定性解锁（临界区里有会抛异常的 Python 调用）
     *   · 未来若要加 `tryLock(timeout)` 做降级，语义更清楚
     */
    private val pyLock = ReentrantLock()

    // -------------------- 诊断（gate / 单测 / 真机日志都用） --------------------

    /** 观测到的「同时处于 Python 内」的线程数峰值。健康值恒为 1。 */
    @Volatile
    var pyBusyPeak: Int = 0
        private set

    /** 因代际不符被拦在 Python 外的次数。 */
    @Volatile
    var staleRejected: Int = 0
        private set

    /**
     * 【P0-03】被要求停止的代际。
     *
     * 为什么不能靠 "abandon 让 ownerSession 归零" 来实现停止：
     *   worker 主循环的条件是 `isOwner(sid)`。若 stop() 直接 abandon，
     *   循环确实能退出，但接着 worker 的 finally 走 `endIfOwner(sid)` 时
     *   校验已经失败 → **Python 全局永不 reset**（ONNX session 泄漏）。
     *   反过来若不 abandon（只用本地字段），循环条件永远为真 → **永不退出**，
     *   引擎会一直跑、一直占麦克风、utime 一直涨（真机已实测复现）。
     *
     * 所以必须把两件事分开：
     *   · 停止信号（本字段）→ 让循环退出
     *   · 所有权（ownerSession）→ 让 finally 有权做 reset
     * stop() 只发停止信号，所有权留给 worker 自己收尾时释放。
     */
    @Volatile
    var stopRequested: Int = 0
        private set

    /** 请求停止某代际（只置信号，不动所有权）。 */
    fun requestStop(sid: Int) {
        if (sid != 0) stopRequested = sid
    }

    /** 该代际是否被要求停止。 */
    fun isStopped(sid: Int): Boolean = sid != 0 && stopRequested == sid

    /** 旧会话尝试 reset 被拒绝的次数。 */
    @Volatile
    var resetSkipped: Int = 0
        private set

    /** 累计进入 Python 的次数。 */
    @Volatile
    var pyEnterTotal: Int = 0
        private set

    private var pyDepth = 0
    private val statLock = Any()

    /**
     * 领一个新代际并成为 owner。
     *
     * synchronized 而不是纯 AtomicInteger：原子性的要求是
     * 「取号 + 写入 ownerSession」作为一个整体，否则两次并发 start
     * 可能乱序落地（A 拿 1、B 拿 2，A 后写 → owner 回退到 1）。
     */
    @Synchronized
    fun begin(): Int {
        val s = seq.incrementAndGet()
        lastStartedSession = s
        ownerSession = s
        stopRequested = 0      // 新会话自带全新的停止信号位
        return s
    }

    /** 某代际是否仍是当前 owner。0 永远不是 owner。 */
    fun isOwner(sid: Int): Boolean = sid != 0 && sid == ownerSession

    /**
     * 主动让位：把 ownerSession 清零。
     *
     * 只有 owner 自己能让位。被取代的旧会话调这里会返回 false，
     * 不会把新会话的 owner 抹掉。
     */
    @Synchronized
    fun abandon(sid: Int): Boolean {
        if (sid == 0 || ownerSession != sid) return false
        ownerSession = 0
        return true
    }

    /**
     * 在会话门禁保护下执行一段 Python 调用。
     *
     * @return block 的返回值；若该代际已不是 owner，返回 null（**什么都没执行**）
     *
     * 两次 owner 校验不是冗余：
     *   ① 抢锁前 —— 已被取代就根本不排队，避免旧线程白等
     *   ② 抢锁后 —— 排队期间可能刚好被 begin() 取代，必须重判
     */
    fun <T> withPy(sid: Int, block: () -> T): T? {
        if (!isOwner(sid)) {
            staleRejected++
            return null
        }
        pyLock.lock()
        try {
            if (!isOwner(sid)) {
                staleRejected++
                return null
            }
            synchronized(statLock) {
                pyEnterTotal++
                val d = ++pyDepth
                if (d > pyBusyPeak) pyBusyPeak = d
            }
            try {
                return block()
            } finally {
                synchronized(statLock) { pyDepth-- }
            }
        } finally {
            pyLock.unlock()
        }
    }

    /**
     * 由**仍是 owner** 的会话收尾：原子地「让位 + reset Python 全局」。
     *
     * 三个动作必须在同一把 pyLock 里完成，顺序不能变：
     *   ① isOwner(sid)  —— 已不是 owner 就直接跳过（旧会话绝不清新会话的状态）
     *   ② abandon(sid)  —— 原子让位，此后任何新会话的 create() 才可能进来
     *   ③ doReset()     —— 让位之后立刻 reset，中间不给新会话插队的机会
     *
     * 若把 ③ 放到 abandon 之前，新会话可能在两步之间 begin()+create()，
     * 随后我们的 reset 会把**它刚建好的**状态清空 —— 这正是"变声突然没声"。
     *
     * @return true = 真的 reset 了；false = 已非 owner，跳过
     */
    fun endIfOwner(sid: Int, doReset: () -> Unit): Boolean {
        if (!isOwner(sid)) {
            resetSkipped++
            return false
        }
        pyLock.lock()
        try {
            // 拿到锁后重判 + 同时让位：这一步是原子的（abandon 本身 synchronized）
            if (!abandon(sid)) {
                resetSkipped++
                return false
            }
            // reset 里可能抛（Chaquopy 在 Python 解释器已关闭时会抛）。
            // 让位已经完成，这里吞掉异常即可 —— 绝不能让 finally 里的异常
            // 覆盖掉真正的错误（那正是"报错信息永远牛头不对马嘴"的来源）。
            runCatching { doReset() }
            return true
        } finally {
            pyLock.unlock()
        }
    }

    /** 单测用：把全部状态复位。生产路径永不调用。 */
    @Synchronized
    fun resetForTest() {
        ownerSession = 0
        lastStartedSession = 0
        pyBusyPeak = 0
        staleRejected = 0
        resetSkipped = 0
        pyEnterTotal = 0
        stopRequested = 0
        synchronized(statLock) { pyDepth = 0 }
        seq.set(0)
    }
}
