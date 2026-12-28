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

        /** 停掉并等它把模型真的放完。 */
        fun retire(engine: E)

        /** 只建对象，不加载。[lighter] = 换下来的那一档；false = 原来那一档。 */
        fun create(lighter: Boolean): E

        /** 加载模型，要几秒；停止变声时会从别的线程对它调 [abort]，这里随即抛错返回。 */
        fun start(engine: E)
        fun abort(engine: E)

        /** 新的已经接上。[lighter] 是 false 说明没换成，退回了原来那一档。 */
        fun adopted(engine: E, lighter: Boolean)

        /** 没有动过旧的，照旧用着。 */
        fun kept()

        /** 两种都开不起来。 */
        fun failed(error: Throwable)
    }

    private enum class State { RUNNING, SWITCHING, PAUSED, CLOSED }

    private val lock = Any()
    private var state = State.RUNNING
    private var opening: E? = null
    private var tried = false
    @Volatile var current: E? = first
        private set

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
    fun switchToLighter(accepted: () -> Unit = {}): Boolean {
        synchronized(lock) {
            if (state != State.RUNNING || tried) return false
            state = State.SWITCHING
            tried = true
            since = 0L
        }
        accepted()
        launch(::switch)
        return true
    }

    /** 停掉引擎但会话留着：继续送静音，等人来决定。 */
    fun pause(): Boolean {
        val old = synchronized(lock) {
            if (state != State.RUNNING) return false
            state = State.PAUSED
            current.also { current = null }
        }
        if (old != null) launch { ops.retire(old) }
        return true
    }

    /** 会话结束：手上的引擎交还给调用方去停；正在开的那台就地作废。 */
    fun close(): E? {
        val (mine, half) = synchronized(lock) {
            state = State.CLOSED
            val pair = current to opening
            current = null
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
                current.also { current = null }
            }
        }
        if (old == null) {
            if (!ready) ops.kept()
            return
        }
        ops.retire(old)
        val failure = open(lighter = true) ?: return
        val again = open(lighter = false) ?: return
        again.addSuppressed(failure)
        ops.failed(again)
    }

    /** 开起来并接上了、或者已经停止变声不用再开，返回 null；开不起来返回原因。 */
    private fun open(lighter: Boolean): Throwable? {
        var made: E? = null
        try {
            val engine = ops.create(lighter)
            made = engine
            if (!claim(engine)) return null
            ops.start(engine)
            val live = synchronized(lock) {
                opening = null
                (state == State.SWITCHING).also { if (it) { current = engine; state = State.RUNNING } }
            }
            if (live) ops.adopted(engine, lighter) else ops.abort(engine)
            return null
        } catch (t: Throwable) {
            val closed = synchronized(lock) {
                opening = null
                state == State.CLOSED
            }
            made?.let(ops::abort)
            return if (closed) null else t
        }
    }

    private fun claim(engine: E): Boolean = synchronized(lock) {
        (state == State.SWITCHING).also { if (it) opening = engine }
    }

    companion object {
        const val SWITCH_LIMIT_NS = 20_000_000_000L
    }
}
