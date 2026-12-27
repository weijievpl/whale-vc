package com.rvc.app.inject

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * PR-D3C：SHIZUKU 注入的异步推送层 —— 让 `URGENT_AUDIO` 的 rvc-playback 线程**永不**阻塞在同步 Binder IPC 上。
 *
 * - playback 线程调用 [write]：只把 PCM 拷进预分配的有界槽位（SPSC，零分配、无锁），立即返回。
 * - 独立的 `ShizukuPushWriter` 线程按序取出，调用内层同步 sink（[BinderInjectSink]）做 `transact`。
 * - 队列满：丢弃**本次新块**（有界策略，避免生产者越权移动消费者索引），计数 [droppedFullBlocks] / [droppedFullSamples]。
 *   队列满本身意味着 Binder 端已经堵住；shell 侧 liveLoop 自有积压裁旧，不会把延迟越堆越高。
 * - 代际：[stillCurrent] 为 false（会话已被取代）或 sink 已释放 / 已死时，排队中的块一律作废并计数 [staleDroppedBlocks]，
 *   绝不把旧代际的音频推给新会话的注入服务。
 * - 停机：[flushSilence] 先把请求时刻之前排队的块推完，再由写线程推送 120 ms 静音（优雅 drain），调用方有界等待。
 * - 存活：[isRunning] 只读本地标志，不做 `pingBinder`；写线程在推送失败或空闲时（每 [PING_INTERVAL_NS]）探活。
 */
class ShizukuPushWriter(
    private val inner: MicInjectSink,
    private val gen: Int,
    private val stillCurrent: () -> Boolean = { true },
    slots: Int = DEFAULT_SLOTS,
    private val slotSamples: Int = DEFAULT_SLOT_SAMPLES,
    private val onWriterStart: () -> Unit = {},
    startThread: Boolean = true,
    private val clockNs: () -> Long = System::nanoTime,
    /** 发现对面没了的那一刻叫一次，在写线程上；自己被释放不算。 */
    private val onDead: () -> Unit = {},
    /** 对面还活着，但从收下变成拒收、或者又收下了：各叫一次，在写线程上。 */
    private val onTurn: () -> Unit = {},
) : MicInjectSink {
    override val sinkName: String = inner.sinkName

    private val capacity = slots.coerceAtLeast(1)
    private val data = Array(capacity) { ShortArray(slotSamples) }
    private val lens = IntArray(capacity)
    /** 消费者（写线程）读索引。 */
    private val head = AtomicLong(0)
    /** 生产者（playback 线程）写索引。 */
    private val tail = AtomicLong(0)

    @Volatile private var released = false
    @Volatile private var dead = false
    /** 只有写线程读写。 */
    private var refused = false
    /** 只有写线程写：真推过去了才更新，排进队列不算；被拒收就当场作废，等下一次成功。 */
    @Volatile override var deliveredAtNs: Long = Long.MIN_VALUE
        private set
    private val flushTarget = AtomicLong(NO_FLUSH)
    private val flushCompleted = AtomicLong(0)

    val droppedFullBlocks = AtomicLong(0)
    val droppedFullSamples = AtomicLong(0)
    val staleDroppedBlocks = AtomicLong(0)
    val pushedBlocks = AtomicLong(0)

    // 必须放在所有字段之后：线程启动时上面的状态已初始化完毕。
    private val thread: Thread? = if (startThread) {
        Thread({ runLoop() }, "ShizukuPushWriter-$gen").apply { isDaemon = true; start() }
    } else null

    /** playback 线程：拷贝入队，立即返回。返回接受的样本数；已释放 / 已死返回 -1。 */
    override fun write(pcm: ShortArray, offset: Int, len: Int): Int {
        require(offset >= 0 && len >= 0 && offset + len <= pcm.size)
        if (released || dead) return -1
        if (len == 0) return 0
        var off = offset
        var remain = len
        var accepted = 0
        while (remain > 0) {
            val t = tail.get()
            if (t - head.get() >= capacity) {
                droppedFullBlocks.incrementAndGet()
                droppedFullSamples.addAndGet(remain.toLong())
                break
            }
            val idx = (t % capacity).toInt()
            val chunk = minOf(remain, slotSamples)
            System.arraycopy(pcm, off, data[idx], 0, chunk)
            lens[idx] = chunk
            tail.set(t + 1) // volatile 写发布槽位内容
            off += chunk
            remain -= chunk
            accepted += chunk
        }
        thread?.let(LockSupport::unpark)
        return accepted
    }

    /** 写线程单步：推送一个槽位（或作废），返回是否做了工作。测试可在 startThread=false 时手动驱动。 */
    internal fun pumpOnce(): Boolean {
        val h = head.get()
        if (h == tail.get()) {
            maybeFlush(h)
            return false
        }
        val idx = (h % capacity).toInt()
        if (released || dead || !stillCurrent()) {
            staleDroppedBlocks.incrementAndGet()
        } else {
            val w = runCatching { inner.write(data[idx], 0, lens[idx]) }.getOrDefault(-1)
            if (w >= lens[idx]) {
                deliveredAtNs = clockNs()
                pushedBlocks.incrementAndGet()
                turn(false)
            } else if (w < 0 || !inner.isRunning()) die()
            else {
                deliveredAtNs = Long.MIN_VALUE
                turn(true)
            }
        }
        head.set(h + 1)
        maybeFlush(h + 1)
        return true
    }

    private fun turn(refusedNow: Boolean) {
        if (refused == refusedNow) return
        refused = refusedNow
        runCatching(onTurn)
    }

    private fun die() {
        if (dead) return
        dead = true
        if (!released) runCatching(onDead)
    }

    private fun maybeFlush(consumed: Long) {
        val target = flushTarget.get()
        if (target == NO_FLUSH || consumed < target) return
        if (!flushTarget.compareAndSet(target, NO_FLUSH)) return
        if (!released && !dead && stillCurrent()) runCatching { inner.flushSilence() }
        flushCompleted.incrementAndGet()
    }

    private fun runLoop() {
        runCatching(onWriterStart)
        var lastPing = clockNs()
        while (true) {
            if (pumpOnce()) continue
            if (released) break
            val now = clockNs()
            if (now - lastPing >= PING_INTERVAL_NS) {
                lastPing = now
                if (!runCatching { inner.isRunning() }.getOrDefault(false)) die()
            }
            LockSupport.parkNanos(this, IDLE_PARK_NS)
        }
    }

    /** 存活只读本地标志（不做 Binder IPC），可被实时线程安全调用。 */
    override fun isRunning(): Boolean = !released && !dead

    /** 只释放属于创建时代际的后端；排队中的块由写线程作废后线程退出。 */
    override fun release(gen: Int) {
        if (gen != this.gen) return
        released = true
        runCatching { inner.release(gen) }
        thread?.let(LockSupport::unpark)
    }

    /**
     * 停机冲刷（控制线程调用）：请求写线程推完当前已排队的块后推送 120 ms 静音，有界等待 [FLUSH_WAIT_NS]。
     */
    override fun flushSilence() {
        if (released || dead) return
        val before = flushCompleted.get()
        flushTarget.set(tail.get())
        val th = thread
        if (th == null) {
            while (pumpOnce()) { /* 同步驱动（测试 / 无写线程） */ }
            maybeFlush(head.get())
            return
        }
        LockSupport.unpark(th)
        val deadline = clockNs() + FLUSH_WAIT_NS
        while (flushCompleted.get() == before && !released && !dead && clockNs() < deadline) {
            LockSupport.parkNanos(2_000_000L)
        }
    }

    fun queuedBlocks(): Long = tail.get() - head.get()

    fun isWriterThread(t: Thread): Boolean = t === thread

    companion object {
        /** 8 × 2048 样本 ≈ 341 ms @48k：足够吸收一次 Binder 抖动，又不会让延迟无界增长。 */
        const val DEFAULT_SLOTS = 8
        const val DEFAULT_SLOT_SAMPLES = 2048
        const val IDLE_PARK_NS = 20_000_000L
        const val PING_INTERVAL_NS = 500_000_000L
        const val FLUSH_WAIT_NS = 400_000_000L
        private const val NO_FLUSH = -1L
    }
}
