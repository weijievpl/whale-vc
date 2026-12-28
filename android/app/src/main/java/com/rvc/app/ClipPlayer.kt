/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.util.concurrent.atomic.AtomicInteger

/**
 * 放一段现成的音频文件，一次只放一段。
 *
 * 播放器的新建、准备、开始、停止、释放都要等系统的播放服务，全在 [lane] 那条后台线程上按先后做；
 * [play] 和 [stop] 在主线程上马上返回。回报经 [main] 回到主线程；已经停掉、或者换了下一段的，它迟到的回报一概不理。
 * 顺序和代次是纯 JVM 逻辑，真正的播放器是 [Device]。
 */
internal class ClipPlayer<S>(
    private val lane: (() -> Unit) -> Unit,
    private val main: (() -> Unit) -> Unit,
    private val open: (S, Signals) -> Device,
) {
    /** 一个真正的播放器，只在 [lane] 上碰它。 */
    interface Device {
        /** 开始出声，返回整段多少毫秒。 */
        fun start(): Int
        fun close()
    }

    /** 播放器自己的回报，哪个线程来都行。 */
    interface Signals {
        fun ready()
        fun finished()
        fun failed(why: Throwable?)
    }

    /** 给界面的回报，都在主线程。停掉以后不会再来。 */
    interface Listener {
        fun onStarted(durationMs: Int) = Unit
        fun onFinished()

        /** [why] 为 null 是播放器自己报的错，说不出原因。 */
        fun onFailed(why: Throwable?)
    }

    private val turn = AtomicInteger()

    /** 只在 [lane] 上读写。 */
    private var device: Device? = null

    /** 先停掉正在放的，再放 [source]。 */
    fun play(source: S, listener: Listener) {
        val mine = turn.incrementAndGet()
        lane {
            closeDevice()
            if (turn.get() == mine) {
                try {
                    device = open(source, signalsOf(mine, listener))
                } catch (t: Throwable) {
                    end(mine) { listener.onFailed(t) }
                }
            }
        }
    }

    /** 停止并释放，没在放也可以叫。 */
    fun stop() {
        turn.incrementAndGet()
        lane { closeDevice() }
    }

    private fun signalsOf(mine: Int, listener: Listener) = object : Signals {
        override fun ready() = lane {
            val ready = device
            if (turn.get() == mine && ready != null) {
                try {
                    val lasts = ready.start()
                    main { if (turn.get() == mine) listener.onStarted(lasts) }
                } catch (t: Throwable) {
                    end(mine) { listener.onFailed(t) }
                }
            }
        }

        override fun finished() = lane { end(mine) { listener.onFinished() } }

        override fun failed(why: Throwable?) = lane { end(mine) { listener.onFailed(why) } }
    }

    /** 这一段到此为止：先释放，再回报。只在 [lane] 上调用。 */
    private fun end(mine: Int, report: () -> Unit) {
        if (turn.get() != mine) return
        closeDevice()
        main { if (turn.compareAndSet(mine, mine + 1)) report() }
    }

    private fun closeDevice() {
        val old = device ?: return
        device = null
        runCatching { old.close() }
    }

    companion object {
        /** 整个应用的试听共用一条后台线程；MediaPlayer 在它上面新建，回报也就回到它上面。 */
        private val thread by lazy { Handler(HandlerThread("whale-clip").apply { start() }.looper) }
        private val ui by lazy { Handler(Looper.getMainLooper()) }

        /** 用系统的 MediaPlayer 放；[load] 设好数据源和声音用途。 */
        fun <S> ofMediaPlayer(load: (MediaPlayer, S) -> Unit): ClipPlayer<S> = ClipPlayer(
            lane = { work -> thread.post(work) },
            main = { work -> ui.post(work) },
            open = { source, signals ->
                val player = MediaPlayer()
                try {
                    load(player, source)
                    player.setOnPreparedListener { signals.ready() }
                    player.setOnCompletionListener { signals.finished() }
                    player.setOnErrorListener { _, _, _ ->
                        signals.failed(null)
                        true
                    }
                    player.prepareAsync()
                } catch (t: Throwable) {
                    player.release()
                    throw t
                }
                object : Device {
                    override fun start(): Int {
                        player.start()
                        return player.duration
                    }

                    override fun close() {
                        runCatching { player.stop() }
                        player.release()
                    }
                }
            },
        )
    }
}
