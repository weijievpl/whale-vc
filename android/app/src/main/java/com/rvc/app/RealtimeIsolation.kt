package com.rvc.app

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * PR-D3C：实时线程用的 RCU / quiescent 句柄槽。
 *
 * - 实时线程用 [use] 借用当前对象：一次 CAS 引用计数，无锁、无分配（inline）。
 * - 配置线程用 [install] 原子替换；旧对象只在**最后一个借用者归还之后**才交给 closer 回收，
 *   因此 IO 线程永远不会 close 一个仍在推理 / 处理中的对象（ORT session、原生机架句柄等）。
 * - 实时线程永远不会因为配置线程在加载新模型而阻塞在同一把锁上。
 *
 * 不变量：槽里“当前”的 Ref 至少持有槽自己的 1 个计数；先换上新 Ref 再释放旧 Ref 的槽计数。
 */
internal class QuiescentSlot<T : Any>(private val closer: (T) -> Unit) {
    @PublishedApi internal class Ref<T : Any>(@JvmField val value: T) {
        @JvmField val count = AtomicInteger(1)
    }

    private val current = AtomicReference<Ref<T>?>(null)
    private val retired = AtomicLong(0)

    /** Replace the slot's object (null clears it). Returns true if an older object was retired. */
    fun install(value: T?): Boolean {
        val next = value?.let { Ref(it) }
        val previous = current.getAndSet(next) ?: return false
        releaseRef(previous)
        return true
    }

    fun clear(): Boolean = install(null)

    fun isPresent(): Boolean = current.get() != null

    /** Number of retired objects actually handed to the closer (for tests / telemetry). */
    fun closedCount(): Long = retired.get()

    @PublishedApi internal fun acquireRef(): Ref<T>? {
        while (true) {
            val ref = current.get() ?: return null
            val c = ref.count.get()
            // c <= 0：该 Ref 已被换下并回收，重新读取当前槽位。
            if (c > 0 && ref.count.compareAndSet(c, c + 1)) return ref
        }
    }

    @PublishedApi internal fun releaseRef(ref: Ref<T>) {
        if (ref.count.decrementAndGet() == 0) {
            retired.incrementAndGet()
            runCatching { closer(ref.value) }
        }
    }

    /** Borrow the current object for one block. Returns null (block not run) if the slot is empty. */
    inline fun <R> use(block: (T) -> R): R? {
        val ref = acquireRef() ?: return null
        try {
            return block(ref.value)
        } finally {
            releaseRef(ref)
        }
    }
}

/**
 * PR-D3C：实时线程的跨线程“请求重置”信号。
 * 任意线程 [request]；状态的唯一写者（采集 / 播放线程）在块边界调用 [consume]，返回 true 时自行重置。
 * 这样不会出现 IO / 启动线程与实时线程并发改写同一份状态。
 */
internal class ResetRequest {
    private val requested = AtomicInteger(0)
    private var applied = 0

    fun request() { requested.incrementAndGet() }

    /** Owner thread only: true once per batch of requests issued since the previous consume. */
    fun consume(): Boolean {
        val r = requested.get()
        if (r == applied) return false
        applied = r
        return true
    }
}

/**
 * PR-D3C：注入写点调试 trace 的无锁、零分配记录器（单生产者 = rvc-playback，单消费者 = 后台落盘线程）。
 * 实时线程只写预分配的 LongArray；格式化字符串与文件 IO 全在后台线程做。环满时丢弃并计数，绝不阻塞。
 */
internal class InjectTraceRecorder(capacity: Int = 256) {
    private val cap = capacity.coerceAtLeast(1)
    private val seq = LongArray(cap)
    private val samples = IntArray(cap)
    private val written = IntArray(cap)
    private val t0 = LongArray(cap)
    private val t1 = LongArray(cap)
    private val sinkCode = IntArray(cap)
    private val modeCode = IntArray(cap)
    private val head = AtomicLong(0)
    private val tail = AtomicLong(0)
    val dropped = AtomicLong(0)

    fun interface Consumer {
        fun accept(seq: Long, samples: Int, written: Int, t0: Long, t1: Long, sinkCode: Int, modeCode: Int)
    }

    /** Producer (realtime thread): no allocation, no lock, no IO. */
    fun record(seq: Long, samples: Int, written: Int, t0: Long, t1: Long, sinkCode: Int, modeCode: Int): Boolean {
        val t = tail.get()
        if (t - head.get() >= cap) { dropped.incrementAndGet(); return false }
        val i = (t % cap).toInt()
        this.seq[i] = seq; this.samples[i] = samples; this.written[i] = written
        this.t0[i] = t0; this.t1[i] = t1; this.sinkCode[i] = sinkCode; this.modeCode[i] = modeCode
        tail.set(t + 1)
        return true
    }

    /** Consumer (background thread): drains up to [max] records in order. */
    fun drain(max: Int = cap, consumer: Consumer): Int {
        var n = 0
        while (n < max) {
            val h = head.get()
            if (h == tail.get()) break
            val i = (h % cap).toInt()
            consumer.accept(seq[i], samples[i], written[i], t0[i], t1[i], sinkCode[i], modeCode[i])
            head.set(h + 1)
            n++
        }
        return n
    }

    fun pending(): Long = tail.get() - head.get()
}
