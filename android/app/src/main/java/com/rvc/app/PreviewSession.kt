package com.rvc.app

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
    private var diagHolder = DIAG_HOLDER

    /** 独占租约持有者名称（诊断自检 / 离线转换）。 */
    const val DIAG_HOLDER = "诊断自检"
    const val OFFLINE_HOLDER = "离线转换"

    fun beginIfNoDiag(): Int? = synchronized(lock) {
        if (diagActive) {
            startRejectedByDiag++
            return@synchronized null
        }
        beginLocked()
    }

    fun begin(): Int = synchronized(lock) { beginLocked() }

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
    fun busyMessage(): String = "${exclusiveHolder() ?: DIAG_HOLDER}正在占用音频资源，请等它结束后再开启变声"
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

        override fun close() {
            synchronized(lock) {
                if (diagToken == token) {
                    diagToken = 0
                    diagActive = false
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
        diagToken++
        if (diagToken == 0) diagToken++
        diagActive = true
        diagHolder = holder
        DiagLease(diagToken)
    }

    fun resetForTest() {
        synchronized(lock) {
            ownerSession = 0
            lastStartedSession = 0
            stopRequested = 0
            diagActive = false
            diagToken = 0
            diagHolder = DIAG_HOLDER
            startRejectedByDiag = 0
            seq.set(0)
        }
    }
}
