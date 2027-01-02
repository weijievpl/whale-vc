/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * T-236：AI 连着试变声时，上一次的模型先不关，下一次接着用（纯 JVM）。
 *
 * 一格只放一样。要的和放着的不是同一份，先把放着的关掉再去开新的，不同时占两份内存。放着的照样占内存和生成器额度，
 * 所以 [keepMs] 没人动它，或者有人要用声音这一路了（[drop]），就全部关掉。[drop] 的时候还拿在手里没放回来的，放回来时也不收。
 */
class WarmShelf(
    private val keepMs: Long = KEEP_MS,
    private val later: (afterMs: Long, work: () -> Unit) -> Unit = { afterMs, work -> onTheSide(afterMs, work) },
) {
    /** 一格，按对象本身认。 */
    class Spot<T>

    private class Kept(val key: String, val thing: Any, val close: () -> Unit)

    private val kept = LinkedHashMap<Spot<*>, Kept>()

    /** 动一次加一：只有最后一次动它时定下的那个钟才算数。 */
    private var moves = 0L

    /** [drop] 过几次。 */
    var era = 0L
        @Synchronized get
        private set

    val size: Int @Synchronized get() = kept.size

    /** 拿走放着的那一份，拿走以后归调用方。不是要的那一份就当场关掉，返回 null。 */
    fun <T> take(spot: Spot<T>, key: String): T? {
        val found = synchronized(this) { kept.remove(spot)?.also { touched() } } ?: return null
        if (found.key != key) {
            runCatching(found.close)
            return null
        }
        @Suppress("UNCHECKED_CAST") // 只有 [WarmHand] 往上放，放的就是从同一格开出来的那一样。
        return found.thing as T
    }

    /** 放回来。[since]（拿的时候的 [era]）以后 [drop] 过的不收，当场关掉。 */
    fun put(spot: Spot<*>, key: String, thing: Any, since: Long = era, close: () -> Unit) {
        val back = Kept(key, thing, close)
        val extra = synchronized(this) { if (since == era) kept.put(spot, back).also { touched() } else back }
        if (extra != null) runCatching(extra.close)
    }

    /** 全部不要了。关模型要几十毫秒，叫它的可能是主线程，所以放到旁边去关。 */
    fun drop() {
        val all = synchronized(this) {
            era++
            clear()
        }
        if (all.isNotEmpty()) later(0L) { all.forEach { runCatching(it.close) } }
    }

    /** 拿着锁叫。 */
    private fun clear(): List<Kept> {
        moves++
        return kept.values.toList().also { kept.clear() }
    }

    /** 拿着锁叫。到点时还是不是最后一次动它，和收走放着的，是同一把锁里的一件事：中间刚放回来的不会被旧的钟收走。 */
    private fun touched() {
        val now = ++moves
        if (kept.isNotEmpty()) later(keepMs) { synchronized(this) { if (moves == now) clear() else emptyList<Kept>() }.forEach { runCatching(it.close) } }
    }

    companion object {
        const val KEEP_MS = 60_000L

        /** 全应用只有这一个架子，只给 AI 试变声用。 */
        val trial = WarmShelf()

        private val side by lazy {
            ScheduledThreadPoolExecutor(1, ThreadFactory { work -> Thread(work, "whale-warm-shelf").apply { isDaemon = true } })
        }

        private fun onTheSide(afterMs: Long, work: () -> Unit) {
            side.schedule(Runnable { work() }, afterMs, TimeUnit.MILLISECONDS)
        }

        /** 换了内容就不是同一份了。 */
        fun mark(file: File): String = "${file.path}|${file.length()}|${file.lastModified()}"
    }
}

/**
 * 一台引擎手里的那几样：开的时候记下是哪一格的哪一份，用完了原样放回去。没有架子（实时变声、转换文件都没有）就和原来一样，
 * 现开、用完就关。
 */
internal class WarmHand(private val shelf: WarmShelf?) {
    private class Tag(val spot: WarmShelf.Spot<*>, val key: String)

    private val since = shelf?.era ?: 0L
    private val tags = Collections.synchronizedMap(IdentityHashMap<Any, Tag>())
    private val ready = AtomicInteger()
    private val fresh = AtomicInteger()

    /** 这一次好好做完了。没做完、出过错的，模型一律关掉，不留给下一次。 */
    @Volatile var keep = false

    /** 到现在为止要用的全是现成的，一样都没有重新加载。 */
    val warm: Boolean get() = ready.get() > 0 && fresh.get() == 0

    fun <T> open(spot: WarmShelf.Spot<T>, key: String, create: () -> T): T {
        val found = shelf?.take(spot, key)
        (if (found == null) fresh else ready).incrementAndGet()
        val thing = found ?: create()
        if (shelf != null && thing != null) tags[thing] = Tag(spot, key)
        return thing
    }

    /** 用完了一样。不是从 [open] 来的照旧关掉。 */
    fun <T : Any> done(thing: T, close: (T) -> Unit) {
        val tag = tags.remove(thing)
        if (shelf == null || tag == null || !keep) close(thing) else shelf.put(tag.spot, tag.key, thing, since) { close(thing) }
    }

    /** 全用完了。这次没做成的话，架子上没轮到用的也不留。 */
    fun end() {
        if (!keep) shelf?.drop()
    }
}
