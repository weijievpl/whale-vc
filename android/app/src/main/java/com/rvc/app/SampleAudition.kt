/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 听 VoiceModels 上的样音：不下载模型，也不留文件（纯 JVM）。
 *
 * 点了才去问那一页写着哪几段，再把选中的一段收进内存放出来；同一时刻只有一段，换一段先停旧的。
 * 每次开始、停下都换一张新票 [ticket]：网页、样音、播放器迟到的回报拿的是旧票，只收拾自己的，不碰现在这一段。
 * 停下时先放走等着读的，再断开连接，最后在播放器自己的线程上释放它。
 */
internal class SampleAudition(
    private val scope: CoroutineScope,
    /** 会等网络的活都在这上面。 */
    private val io: CoroutineContext,
    /** 要那个音色的网页；没有这一页给空的。 */
    private val page: suspend (id: String) -> String,
    private val fetch: SampleFetch,
    private val clips: ClipPlayer<SampleTank>,
    /** 让别的试听停下来。 */
    private val hushOthers: () -> Unit = {},
) {
    /** 从歇着到出声，再到放开。 */
    enum class Stage { IDLE, RESOLVING, PROBING, BUFFERING, READY, PLAYING, RELEASING }

    /** [card] 是正在听、或者刚听过的那张卡；[cell] 是选中的那一段；[note] 是这次为什么没听成。 */
    data class View(
        val card: String? = null,
        val stage: Stage = Stage.IDLE,
        val samples: VoiceSamples? = null,
        val cell: SampleCell? = null,
        val note: String? = null,
    ) {
        val busy: Boolean get() = stage != Stage.IDLE && stage != Stage.RELEASING
    }

    private val _view = MutableStateFlow(View())
    val view: StateFlow<View> = _view.asStateFlow()

    private val lock = Any()
    private var ticket = 0
    private var job: Job? = null
    private var cord: PartCord? = null
    private var tank: SampleTank? = null

    /** 问过的几页写着什么，应用关掉就忘。 */
    private val known = object : LinkedHashMap<String, VoiceSamples>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VoiceSamples>): Boolean = size > KEEP
    }

    /** 点了一张卡上的「试听」：正在放的是它就停，不是就放它。[refusal] 是现在为什么不能放。 */
    fun toggle(card: ModelScopeCatalog.ModelCard, refusal: String? = null) {
        val id = VoiceSamples.idOf(card) ?: return
        val now = _view.value
        val same = now.card == card.key
        if (same && now.busy) return stop()
        hushOthers()
        synchronized(lock) {
            halt()
            val samples = known[id]
            val cell = now.cell.takeIf { same } ?: samples?.first
            if (refusal != null) {
                _view.value = View(card.key, Stage.RELEASING, samples, cell, refusal)
                return
            }
            val mine = ticket
            val rope = PartCord()
            cord = rope
            _view.value = View(card.key, if (samples == null) Stage.RESOLVING else Stage.PROBING, samples, cell)
            job = scope.launch(io) { run(mine, id, samples, cell, rope) }
        }
    }

    /** 换一段：旧的停下来，新的等用户再点「试听」才放。 */
    fun choose(voice: SampleVoice, pitch: SamplePitch): Unit = synchronized(lock) {
        val now = _view.value
        val cell = now.samples?.nearest(voice, pitch) ?: return
        if (cell == now.cell) return
        halt()
        _view.value = now.copy(stage = Stage.RELEASING, cell = cell, note = null)
    }

    /** 停下来，没在放也可以叫。哪个线程都行，马上返回。 */
    fun stop(): Unit = synchronized(lock) {
        if (!_view.value.busy) return
        halt()
        _view.value = _view.value.copy(stage = Stage.RELEASING)
    }

    /** 停下来，等播放器真的放开了喇叭再返回。万一系统的播放服务卡住，最多等 [QUIET_MS]。 */
    suspend fun quiet() {
        stop()
        val released = CompletableDeferred<Unit>()
        clips.stop { released.complete(Unit) }
        withTimeoutOrNull(QUIET_MS) { released.await() }
    }

    private suspend fun run(mine: Int, id: String, before: VoiceSamples?, chosen: SampleCell?, rope: PartCord) {
        try {
            val samples = before ?: VoiceSamples.read(ask(mine, id) ?: return) ?: return end(mine, NONE)
            val cell = chosen?.takeIf { it in samples } ?: samples.first
            val url = samples.url(cell) ?: return end(mine, NONE)
            val on = step(mine) {
                known[id] = samples
                it.copy(stage = Stage.PROBING, samples = samples, cell = cell)
            }
            if (!on) return
            fetch.run(url, rope, still = { if (!current(mine)) throw CancellationException("停了") }) { play(mine, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SampleRefused) {
            end(mine, e.message)
        } catch (_: Throwable) {
            // 系统说的原因里可能带着样音的地址，不抄给界面，也不记进诊断报告。
            end(mine, SampleFetch.CUT)
        }
    }

    private suspend fun ask(mine: Int, id: String): String? = try {
        page(id)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        end(mine, PlainWords.why(t))
        null
    }

    private fun play(mine: Int, full: SampleTank) {
        val on = step(mine) {
            tank = full
            clips.play(full, Ear(mine))
            it.copy(stage = Stage.BUFFERING)
        }
        if (!on) full.close()
    }

    private inner class Ear(private val mine: Int) : ClipPlayer.Listener {
        override fun onReady() {
            step(mine) { it.copy(stage = Stage.READY) }
        }

        override fun onStarted(durationMs: Int) {
            step(mine) { it.copy(stage = Stage.PLAYING) }
        }

        override fun onFinished() = end(mine, null)
        override fun onFailed(why: Throwable?) = end(mine, (why as? NoFloor)?.message ?: SampleFetch.UNFIT)
    }

    private fun current(mine: Int): Boolean = synchronized(lock) { ticket == mine }

    /** 票还有效才往前走一步。 */
    private fun step(mine: Int, next: (View) -> View): Boolean = synchronized(lock) {
        val on = ticket == mine
        if (on) _view.value = next(_view.value)
        on
    }

    private fun end(mine: Int, note: String?): Unit = synchronized(lock) {
        if (ticket != mine) return
        halt()
        _view.value = _view.value.copy(stage = Stage.RELEASING, note = note)
    }

    /** 手上的全放开。只在 [lock] 里叫；断开连接可能要等，所以不在这个线程上做。 */
    private fun halt() {
        val now = ++ticket
        tank?.close()
        tank = null
        val rope = cord
        cord = null
        job?.cancel()
        job = null
        if (rope != null) scope.launch(io) { rope.pull() }
        clips.stop { step(now) { if (it.stage == Stage.RELEASING) it.copy(stage = Stage.IDLE) else it } }
    }

    /** 别的应用不肯让出声音。 */
    class NoFloor : IllegalStateException("别的应用正在用声音，这次没有放")

    companion object {
        const val NONE = "这个音色没有能听的样音"
        const val QUIET_MS = 1_500L

        /** 记着几个音色的。 */
        const val KEEP = 16
    }
}
