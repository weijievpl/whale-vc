/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

/**
 * T-187：变声中途换一台引擎。录音、播放、通道都不停，换的这几秒送出去的是静音：停下再开的话通道会先关掉，对方就听到原声了。
 *
 * 旧的关干净才开新的，两台一起开内存不够；新的开不起来就把原来那种开回来，都不成才报错。
 * [current] 由喂数据的线程读，没有引擎可喂时是 null；换的活全在 [launch] 给的线程上做。
 */
internal class EngineHandover<E : Any>(first: E, private val ops: Ops<E>, private val launch: (() -> Unit) -> Unit) {
    interface Ops<E : Any> {
        /** 旧的还在出声时先把新的那一档要的模型备好；备不出来返回 false，就不换了。 */
        fun prepare(): Boolean

        /** 停掉并等它把模型真的放完。等不到返回 false：这时再开一台，两台会挤在一起。 */
        fun retire(engine: E): Boolean

        /** 只建对象，不加载。[lighter] = 换下来的那一档；false = 原来那一档。 */
        fun create(lighter: Boolean): E

        /** 加载模型，要几秒；停止变声时会从别的线程对它调 [abort]，这里随即抛错返回。 */
        fun start(engine: E)

        /** 没接上的那台收走。每台只叫一次：谁先发现用不上了谁叫。 */
        fun abort(engine: E)

        /** 从这一刻起轮到 [engine] 出声，null = 谁都不许出声。在锁里叫，只许改标志。 */
        fun onAir(engine: E?)

        /** 新的已经接上。[lighter] 是 false 说明没换成，退回了原来那一档。 */
        fun adopted(engine: E, lighter: Boolean)

        /** 没有动过旧的，照旧用着。 */
        fun kept()

        /** 旧的一直退不干净，没敢再开一台。会话留着、送静音，等人停下来重开。 */
        fun stuck()

        /** 两种都开不起来。 */
        fun failed(error: Throwable)
    }

    private enum class State { RUNNING, SWITCHING, PAUSED, CLOSED }

    private val lock = Any()
    @Volatile private var state = State.RUNNING
    /** 正在开的那台。谁把它从这里拿走，谁负责收尾。 */
    private var opening: E? = null
    private var tried = false
    @Volatile var current: E? = first
        private set

    /** 给录音线程看的，不取锁。 */
    val paused: Boolean get() = state == State.PAUSED
    val switching: Boolean get() = state == State.SWITCHING

    init { ops.onAir(first) }

    private fun seat(engine: E?) {
        current = engine
        ops.onAir(engine)
    }

    /** 没有声音出来是因为正在换或者已经暂停，不是坏了：断声保护先别关通道。换太久就不再替它担保。 */
    fun quiet(nowNs: Long): Boolean = synchronized(lock) {
        when (state) {
            State.PAUSED -> true
            State.SWITCHING -> {
                if (since == 0L) since = nowNs
                nowNs - since < SWITCH_LIMIT_NS
            }
            else -> false
        }
    }
    private var since = 0L

    /** 换到更省的那一档。已经在换、暂停了、停了都不接；一次变声只试一回，没换成不反复折腾。[accepted] 在动手之前叫。 */
    fun switchToLighter(accepted: () -> Unit = {}): ReliefReply {
        synchronized(lock) {
            if (state != State.RUNNING || tried) return ReliefReply.NEVER
            state = State.SWITCHING
            tried = true
            since = 0L
        }
        accepted()
        launch(::switch)
        return ReliefReply.TAKEN
    }

    /** 停掉引擎但会话留着：继续送静音，等人来决定。正在换的时候先不接，换完再来问。 */
    fun pause(): ReliefReply {
        val old = synchronized(lock) {
            if (state == State.SWITCHING) return ReliefReply.LATER
            if (state != State.RUNNING) return ReliefReply.NEVER
            state = State.PAUSED
            current.also { seat(null) }
        }
        if (old != null) launch { ops.retire(old) }
        return ReliefReply.TAKEN
    }

    /** 会话结束：手上的引擎交还给调用方去停；正在开的那台就地作废。 */
    fun close(): E? {
        val (mine, half) = synchronized(lock) {
            state = State.CLOSED
            val pair = current to opening
            seat(null)
            opening = null
            pair
        }
        if (half != null) ops.abort(half)
        return mine
    }

    private fun switch() {
        val ready = runCatching { ops.prepare() }.getOrDefault(false)
        val old = synchronized(lock) {
            if (state != State.SWITCHING) return
            if (!ready) {
                state = State.RUNNING
                null
            } else {
                since = 0L
                current.also { seat(null) }
            }
        }
        if (old == null) {
            if (!ready) ops.kept()
            return
        }
        if (!ops.retire(old)) {
            val held = synchronized(lock) { (state == State.SWITCHING).also { if (it) state = State.PAUSED } }
            if (held) ops.stuck()
            return
        }
        val failure = open(lighter = true) ?: return
        val again = open(lighter = false) ?: return
        again.addSuppressed(failure)
        ops.failed(again)
    }

    /** 开起来并接上了、或者已经停止变声不用再开，返回 null；开不起来返回原因。 */
    private fun open(lighter: Boolean): Throwable? {
        val engine = try { ops.create(lighter) } catch (t: Throwable) { return unlessClosed(t) }
        if (!claim(engine)) return null
        val failure = runCatching { ops.start(engine) }.exceptionOrNull()
        var mine = false
        val live = synchronized(lock) {
            mine = opening === engine
            opening = null
            (mine && failure == null && state == State.SWITCHING).also {
                if (it) {
                    state = State.RUNNING
                    seat(engine)
                }
            }
        }
        if (live) {
            ops.adopted(engine, lighter)
            return null
        }
        // 停止变声时 [close] 已经把它拿走并收过尾了，这里不再收第二遍。
        if (mine) ops.abort(engine)
        return failure?.let(::unlessClosed)
    }

    private fun unlessClosed(t: Throwable): Throwable? = synchronized(lock) { if (state == State.CLOSED) null else t }

    /** 每一台都有自己的一份等待时间，见 [quiet]。 */
    private fun claim(engine: E): Boolean = synchronized(lock) {
        (state == State.SWITCHING).also {
            if (it) {
                opening = engine
                since = 0L
            }
        }
    }

    companion object {
        const val SWITCH_LIMIT_NS = 20_000_000_000L
    }
}
