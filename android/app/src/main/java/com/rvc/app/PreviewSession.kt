package com.rvc.app

import com.rvc.app.nativeengine.WarmShelf
import java.util.concurrent.atomic.AtomicInteger

/** Native preview session ownership and diagnostic exclusion. */
object PreviewSession {
    private val seq = AtomicInteger(0)
    private val lock = Any()

    @Volatile var ownerSession: Int = 0
        private set
    @Volatile var lastStartedSession: Int = 0
        private set
    @Volatile var stopRequested: Int = 0
        private set
    @Volatile var startRejectedByDiag: Int = 0
        private set

    private var diagActive = false
    private var diagToken = 0
    /** T-110：租约编号只增不减（关闭也不归零）；否则下一位会拿到同一个号，旧租约重复关闭会误放它。 */
    private var diagSerial = 0
    private var diagHolder = DIAG_HOLDER
    /** T-110 P1-6：持有者附带的当前状况（例如离线转换「正在停止」）；没有则用默认提示。 */
    private var diagNote: String? = null

    /** 独占租约持有者名称（诊断自检 / 文件转换 / AI 试变声 / 听自己的变声 / 延迟测量 / 声码器测速），会出现在提示里。 */
    const val DIAG_HOLDER = "诊断自检"
    const val OFFLINE_HOLDER = "文件转换"
    const val AI_HOLDER = "AI 试变声"
    const val FITTING_HOLDER = "「听自己的变声」"
    const val LATENCY_HOLDER = "延迟测量"
    const val G0_HOLDER = "声码器测速"
    const val BLEND_HOLDER = "调出新音色"

    /** T-236：声音这一路给了别人，AI 试变声留着的模型就马上放掉，把内存和额度让出来；下面几个入口都一样。 */
    fun beginIfNoDiag(): Int? = synchronized(lock) {
        if (diagActive) {
            startRejectedByDiag++
            return@synchronized null
        }
        beginLocked()
    }?.also { WarmShelf.trial.drop() }

    fun begin(): Int = synchronized(lock) { beginLocked() }.also { WarmShelf.trial.drop() }

    private fun beginLocked(): Int {
        val id = seq.incrementAndGet()
        lastStartedSession = id
        ownerSession = id
        stopRequested = 0
        return id
    }

    fun isDiagActive(): Boolean = synchronized(lock) { diagActive }

    /** 当前独占租约的持有者（没有则 null），用于给用户一句可操作的提示。 */
    fun exclusiveHolder(): String? = synchronized(lock) { if (diagActive) diagHolder else null }

    /** 实时变声被独占租约拒绝时的提示。 */
    fun busyMessage(): String = exclusiveNote() ?: "${exclusiveHolder() ?: DIAG_HOLDER}还没结束，请等它完成再开启变声"

    /** 独占租约的持有者留下的状况说明（没有持有者或没留说明则 null）。 */
    fun exclusiveNote(): String? = synchronized(lock) { if (diagActive) diagNote else null }
    fun noteStartRejectedByDiag() { synchronized(lock) { startRejectedByDiag++ } }
    fun isOwner(sid: Int): Boolean = sid != 0 && sid == ownerSession
    fun isStopped(sid: Int): Boolean = sid != 0 && sid == stopRequested
    fun requestStop(sid: Int) { if (sid != 0) stopRequested = sid }

    /**
     * PR-D3B owner CAS for publication: runs [publish] while holding the ownership lock, so
     * `begin` / `abandon` / `endIfOwner` cannot change the owner between the check and the
     * write. Returns false (and runs nothing) if [sid] is superseded or already stopped; the
     * caller must then release its resource locally.
     *
     * Lock order: this lock may be followed by `AppAudioPreview.stateLock`, never the reverse.
     */
    fun publishIfOwner(sid: Int, publish: () -> Unit): Boolean = synchronized(lock) {
        if (sid == 0 || ownerSession != sid || stopRequested == sid) return@synchronized false
        publish()
        true
    }

    fun abandon(sid: Int): Boolean = synchronized(lock) {
        if (sid == 0 || ownerSession != sid) return@synchronized false
        ownerSession = 0
        true
    }

    /** End the owning native session and run its local cleanup action once. */
    fun endIfOwner(sid: Int, cleanup: () -> Unit): Boolean {
        val owns = synchronized(lock) {
            if (sid == 0 || ownerSession != sid) false else {
                ownerSession = 0
                true
            }
        }
        if (!owns) return false
        runCatching(cleanup)
        return true
    }

    class DiagLease internal constructor(private val token: Int) : AutoCloseable {
        fun stillValid(): Boolean = synchronized(lock) { diagActive && diagToken == token }

        /** 说明自己为什么还占着（只改提示，不影响互斥；旧租约的说明不会盖掉新持有者的）。 */
        fun note(message: String) {
            synchronized(lock) { if (diagActive && diagToken == token) diagNote = message }
        }

        override fun close() {
            synchronized(lock) {
                if (diagToken == token) {
                    diagToken = 0
                    diagActive = false
                    diagNote = null
                }
            }
        }
    }

    fun acquireDiagLease(): DiagLease? = acquireExclusiveLease(DIAG_HOLDER)

    /**
     * 复审 #6：与实时会话互斥的原子租约（诊断自检、离线转换共用）。实时会话在册时拿不到；
     * 持有期间实时 [beginIfNoDiag] 一律拒绝。离线转换持有到引擎工作线程全部退出为止。
     */
    fun acquireExclusiveLease(holder: String): DiagLease? = synchronized(lock) {
        if (ownerSession != 0 || diagActive) return@synchronized null
        diagSerial++
        if (diagSerial == 0) diagSerial++
        diagToken = diagSerial
        diagActive = true
        diagHolder = holder
        diagNote = null
        DiagLease(diagToken)
    }?.also { if (holder != AI_HOLDER) WarmShelf.trial.drop() }

    fun resetForTest() {
        synchronized(lock) {
            ownerSession = 0
            lastStartedSession = 0
            stopRequested = 0
            diagActive = false
            diagToken = 0
            diagSerial = 0
            diagHolder = DIAG_HOLDER
            diagNote = null
            startRejectedByDiag = 0
            seq.set(0)
        }
    }
}
