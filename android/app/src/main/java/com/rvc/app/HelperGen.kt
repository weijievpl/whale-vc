package com.rvc.app

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 【v0.4.10a / P1-C】helper 生命周期代际状态机。
 *
 * 为什么单独抽一个类（而不是留在 VirtualMicEngine 里）：
 *   VirtualMicEngine 是 Android `object`，引用 Context / AudioTrack / ProcessBuilder，
 *   在 JVM 上根本编不过，所以过去的"单测"只能测另一个**同构模型** HelperLifecycle
 *   —— 结果是：模型测得很漂亮，生产代码里"领号后立刻清掉自己"这个顺序错误
 *   一个字都没被覆盖，v0.4.9a 的注入通道因此 100% 起不来。
 *
 *   本类是**生产代码本身**：VirtualMicEngine 里的所有生命周期状态转换都
 *   委托到这里，没有第二份实现。测试驱动本类 == 测试真实调用顺序。
 *
 * 状态：owner（当前有权被清理的代际）、genSeq（单调计数器）、每次启动一张票
 * （[StartTicket]，保证每个请求的终态只回调一次）。
 *
 * 不变量（gate 逐条检查）：
 *   I1 同一时刻最多只有一个 owner；0 表示没有存活会话。
 *   I2 让位（[detach]）与认领（[claim]）语义不同，绝不合并：
 *        detach 只改状态 → 给"先清场后领号"用；
 *        claim  改状态并**返回是否认领成功** → 给"我要收掉这一代"用。
 *   I3 旧代际的 claim 必须返回 false，且不得产生任何副作用。
 *   I4 每张票只能 finish 一次。
 *   I5 生命周期锁内不做任何 IO（锁只保护几条赋值）。
 */
class HelperGen {

    private val lock = Any()
    private var genSeq: Int = 0
    private var owner: Int = 0
    private var last: Int = 0

    /** 当前有权被清理的代际。0 = 没有存活会话。 */
    val currentOwner: Int get() = synchronized(lock) { owner }

    /** 最近一次 [begin] 领到的代际（诊断用）。 */
    val lastStarted: Int get() = synchronized(lock) { last }

    /** 取号总数（= 调用过多少次 begin），用于断言"每次启动都领了新号"。 */
    val issued: Int get() = synchronized(lock) { genSeq }

    /**
     * 领一个新代际并成为 owner。
     *
     * **必须在清场之后调用**。v0.4.4～v0.4.9a 的致命顺序错误就是
     * 「先 begin 再 cleanup」——cleanup 的认领语义会把刚领到的号清掉，
     * 后台线程的 isOwner(gen) 从此恒为 false，onState 永不回调，
     * UI 永久停在"正在建立注入通道…"，开关永久禁用。
     */
    fun begin(): Int = synchronized(lock) {
        val g = genSeq + 1
        genSeq = g
        last = g
        owner = g
        g
    }

    /**
     * 原子地「让位」：返回让位前的 owner，并把 owner 置 0。
     *
     * 让位之后：
     *   · 该代际的后台线程 isOwner(prev) 立刻变 false，会自行退出；
     *   · 并发的 release/claim 读到 0 → no-op，不会把清理目标指到
     *     调用方即将创建的新代际上（这是"先清场再领号"能安全的前提）。
     *
     * 本函数**不碰任何资源**，只改状态，因此在锁内也是瞬时的。
     */
    fun detach(): Int = synchronized(lock) {
        val prev = owner
        owner = 0
        prev
    }

    /** 判断某个代际是否仍有权操作 helper 生命周期。 */
    fun isOwner(gen: Int): Boolean = synchronized(lock) { gen != 0 && gen == owner }

    /**
     * 认领一次清理：仅当 [gen] 仍是 owner 时成功，并**当场让位**。
     *
     * 让位与判断必须在同一临界区：否则"判断 gen == owner"与"置 0"
     * 之间的窗口里，两个并发请求会同时认领同一代 → 双方都去停 helper。
     *
     * @return true = 认领成功，调用方独占清理权；false = 旧代际，必须原样返回
     */
    fun claim(gen: Int): Boolean = synchronized(lock) {
        if (gen == 0 || gen != owner) {
            false
        } else {
            owner = 0
            true
        }
    }

    /** 仅测试/诊断用：把状态机复位到初始态。 */
    fun resetForTest() = synchronized(lock) {
        genSeq = 0
        owner = 0
        last = 0
    }

    /**
     * 【P1-C 核心】「先清场上一代、再领本代」—— 注入通道启动的**唯一正确顺序**。
     *
     * 这个方法就是生产路径本身：VirtualMicEngine.startHelper 直接调它，
     * 测试也直接调它。不存在"测试用模型"与"生产实现"两份代码 ——
     * P0-01 的教训正是模型测得好、生产顺序完全没被覆盖。
     *
     * 顺序与每一步的语义：
     *   ① [detach]        old → owner=0（只改状态，瞬时，锁内完成）
     *   ② [cleanup]       在锁外执行真正的资源清理（十几秒的 su 命令），
     *                     此时 owner==0，并发的 release/claim 全部 no-op，
     *                     绝不会把清理目标指到我们即将创建的新代际上
     *   ③ [begin]         领新号并成为 owner
     *
     * 反例（v0.4.4～v0.4.9a 的真实 bug）：
     *   begin() 然后 cleanup() —— cleanup 的认领语义把刚领到的号清成 0，
     *   后台线程 isOwner(gen) 从此恒 false，onState 永不回调，
     *   UI 永久停在"正在建立注入通道…"，开关永久禁用。
     *
     * @param cleanup 对"上一代"的实际清理动作；只在存在上一代时调用
     * @return 本请求的新代际号（> 0）
     */
    fun beginAfterCleanup(cleanup: (staleGen: Int) -> Unit): Int {
        val stale = detach()
        if (stale != 0) cleanup(stale)
        return begin()
    }

    // ---------------------------------------------------------------- 启动票据

    /**
     * 一次启动请求的终态票。每个 `startHelper` 调用 new 一张，跨请求天然隔离。
     * [tryFinish] 保证同一请求只可能回调一次 —— 后台线程有多条出口
     * （成功 / 失败 / 三处 owner 作废），漏一处就会让提示语闪两下，
     * 而重复的一条若晚于新请求，会把新请求的"正在建立"覆盖成失败。
     */
    class StartTicket internal constructor(val gen: Int) {
        private val fired = AtomicBoolean(false)

        /** @return true = 这是本请求的第一次终态；false = 重复，必须丢弃 */
        fun tryFinish(): Boolean = fired.compareAndSet(false, true)

        val finished: Boolean get() = fired.get()
    }

    /** 为本次启动分配一张票据。 */
    fun newTicket(gen: Int): StartTicket = StartTicket(gen)

    /**
     * 【P1-C 核心】判定一次启动终态该以什么形式交给 UI。
     *
     * 这个方法就是生产代码里 `finishStart` 的判定部分，被抽到状态机里
     * 以便用真实调用序列测试（VirtualMicEngine.finishStart 直接复用它）。
     *
     * 四条规则：
     *   ① 同一张票只能出结果一次 → 重复一律 [StartOutcome.SUPPRESSED]
     *   ② 取消（被更新请求取代）≠ 失败：UI 只能复位"建立中"，
     *      绝不能拿它去覆盖新请求的提示语
     *   ③ 成功但此刻已不是 owner → 降级为取消（不谎报成功），
     *      由调用方负责回收这一代 helper，避免孤儿进程占住唯一的
     *      LOOP_BACK 策略槽位
     *   ④ 只有仍是 owner 的失败才配写 lastError，
     *      否则旧请求会覆盖新请求的真实错误
     */
    fun ticketOutcome(
        ticket: StartTicket,
        ok: Boolean,
        err: String?,
        cancelled: Boolean,
    ): StartOutcome {
        if (!ticket.tryFinish()) return StartOutcome.SUPPRESSED
        val stillOwner = isOwner(ticket.gen)
        if (ok && !stillOwner) return StartOutcome.DELIVER_CANCELLED
        return when {
            cancelled -> StartOutcome.DELIVER_CANCELLED
            ok -> StartOutcome.DELIVER_OK
            else -> StartOutcome.DELIVER_FAIL
        }
    }
}

/**
 * 启动请求的终态分类。
 *
 * 三者必须分开，不能合并成"成功/失败"二分：
 *   · 失败 = 我们试过了，真的起不来 → 必须把原因告诉用户
 *   · 取消 = 被更新的请求取代，本次没意义 → 只能复位"建立中"，
 *            绝不能拿它去覆盖新请求的提示语
 */
enum class StartOutcome {
    /** 启动成功，且此刻仍是 owner → UI 可以置为运行中 */
    DELIVER_OK,

    /** 启动失败，原因有效 → UI 显示 [err] */
    DELIVER_FAIL,

    /** 被更新的请求取代 → UI 只复位"建立中"，不写提示语 */
    DELIVER_CANCELLED,

    /** 同一请求的第二次终态 → 必须丢弃，一行 UI 都不能改 */
    SUPPRESSED,
}

/** Serialize backend-start requests with release() before worker threads acquire an owner. */
class HelperStartRequestGate {
    private val seq = AtomicInteger(0)

    /** Reserve the newest backend-start request before its worker thread is scheduled. */
    fun reserve(): Int = seq.incrementAndGet()

    /** A stop invalidates every start that has not acquired the lifecycle owner yet. */
    fun invalidateAll(): Int = seq.incrementAndGet()

    fun isCurrent(request: Int): Boolean = request != 0 && request == seq.get()

    /** Serialize an external start side effect with release() invalidating the request. */
    fun runIfCurrent(request: Int, lifecycleLock: Any, action: () -> Boolean): Boolean =
        synchronized(lifecycleLock) { isCurrent(request) && action() }
}

/** Tracks the root shell before it execs the helper; cancellation also covers a delayed su. */
class RootHelperLaunch(directory: java.io.File, val generation: Int) {
    private val permit = java.io.File.createTempFile("root-launch-", ".permit", directory)
    private val pidFile = java.io.File(permit.path + ".pid").apply {
        check(createNewFile() || isFile) { "无法创建 Root helper PID 文件" }
    }
    private val token = permit.name

    private fun quoted(value: String): String = RootHelperScripts.quoted(value)
    private fun shellPath(file: java.io.File): String = quoted(file.absolutePath.replace(java.io.File.separatorChar, '/'))

    /** Publish the shell PID before checking permission, then keep that PID through exec. */
    fun command(body: String): String =
        "echo ${'$'}${'$'} > ${shellPath(pidFile)} || exit 125; " +
            "export VMIC_LAUNCH_TOKEN=${quoted(token)}; " + permissionCheck() + body

    fun permissionCheck(): String = "[ -f ${shellPath(permit)} ] || exit 125; "

    fun hasPid(): Boolean = readPidState().substringBefore(' ').toIntOrNull()?.let { it > 0 } == true

    fun preparedCommand(): String = "echo \"${'$'}${'$'} ready\" > ${shellPath(pidFile)} || exit 125; "

    fun isPrepared(): Boolean = readPidState().endsWith(" ready")

    private fun readPidState(): String = if (pidFile.isFile) pidFile.readText().trim() else ""

    /** Remove the app-side permission; root cleanup retries this if unlink fails. */
    fun cancel(): Boolean = !permit.exists() || permit.delete()

    /** Root-side backstop for a failed app-side unlink, then stop only this launch's PID. */
    fun revokeCommand(): String = "rm -f ${shellPath(permit)}; " + stopCommand()

    /** Match this launch's shell argument or exec environment before killing the recorded PID. */
    fun stopCommand(): String =
        "read p phase < ${shellPath(pidFile)} 2>/dev/null; " +
            "case \"${'$'}p\" in ''|*[!0-9]*) ;; *) " +
            "c=${'$'}(tr '\\0' ' ' < /proc/${'$'}p/cmdline 2>/dev/null); " +
            "case \"${'$'}c\" in *${shellPath(permit)}*) kill -9 ${'$'}p 2>/dev/null;; *) " +
            "if tr '\\0' '\\n' < /proc/${'$'}p/environ 2>/dev/null | " +
            "grep -Fx ${quoted("VMIC_LAUNCH_TOKEN=$token")} >/dev/null; then kill -9 ${'$'}p 2>/dev/null; fi;; esac;; esac; "

    fun removePidFile() { pidFile.delete() }
}

/** Request sequence used by the ViewModel to ignore stale async callbacks. */
class RequestSeq {
    private val seq = AtomicInteger(0)

    /** 发起新请求，返回它的令牌。 */
    fun next(): Int = seq.incrementAndGet()

    /** 该令牌是否仍是最新请求。 */
    fun isLatest(token: Int): Boolean = token == seq.get()

    /**
     * 让所有在途请求失效（关闭通道时调用）。
     * 不做这一步的话，关闭瞬间正在跑的建立请求晚一步回调，
     * 会把刚关掉的通道重新标成"已开启"。
     */
    fun invalidateAll(): Int = seq.incrementAndGet()
}
