/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * T-117：回听「刚才 10 秒」的变声成品。直接播内存里的片段，不写文件。
 *
 * 与实时变声的关系：变声没停也能听，播放期间每 [ReplayPolicy.TICK_MS] 续一次 [ReplayHold] ——
 * 收音按静音处理、本机监听让位、缓冲暂停收录，扬声器里的成品不会被收进去再变一次声，注入通道不断开；
 * 播完、停止或播放器出错后租约自己到期，收音恢复。播放中又开了新的变声会话则立即让位。
 */
internal object ReplayPlayer {
    /** [positionMs] 按整秒更新，界面每秒最多刷新一次。 */
    data class State(val playing: Boolean = false, val positionMs: Long = 0L, val durationMs: Long = 0L)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private var serial = 0
    private var job: Job? = null

    /** 主线程调用：没在播就播，正在播就停。 */
    fun toggle(onMessage: (String) -> Unit) {
        if (_state.value.playing) stop() else start(onMessage)
    }

    fun stop() {
        synchronized(lock) {
            serial++
            job?.cancel()
            _state.value = State()
        }
    }

    private fun start(onMessage: (String) -> Unit) {
        // 音色试听与回听不同时出声。
        BuiltinPreviewPlayer.stop()
        SamplePlayer.stop()
        synchronized(lock) {
            val mine = ++serial
            val previous = job
            previous?.cancel()
            _state.value = State(playing = true)
            job = scope.launch {
                previous?.cancelAndJoin()
                val message = try {
                    play(mine)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (t: Throwable) {
                    "播放失败：${PlainWords.why(t)}"
                } finally {
                    publish(mine, State())
                }
                if (message != null) withContext(Dispatchers.Main) { onMessage(message) }
            }
        }
    }

    /** 迟到的旧播放不改新一次的状态。 */
    private fun publish(mine: Int, next: State) {
        synchronized(lock) { if (serial == mine) _state.value = next }
    }

    /** 返回要告诉用户的话；正常播完或让位返回 null。 */
    private suspend fun play(mine: Int): String? {
        val sessionAtStart = PreviewSession.ownerSession
        // 先暂停收音与收录，再取片段：取的就是点下去那一刻之前的声音。
        LiveReplay.hold.extend(ReplayPolicy.HOLD_LEASE_MS)
        val clip = LiveReplay.shelf.current()
        val refused = ReplayPolicy.refuse(clip != null, PreviewSession.exclusiveHolder())
        if (clip == null || refused != null) return refused
        val samples = clip.samples
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(ReplayRing.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * Float.SIZE_BYTES)
            .build()
        try {
            if (track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING) != samples.size) return "回听播放失败：音频设备没有收下这段声音"
            track.play()
            val startedAt = SystemClock.elapsedRealtime()
            while (!ReplayPolicy.mustYield(sessionAtStart, PreviewSession.ownerSession, PreviewSession.exclusiveHolder())) {
                currentCoroutineContext().ensureActive()
                LiveReplay.hold.extend(ReplayPolicy.HOLD_LEASE_MS)
                val played = track.playbackHeadPosition
                publish(mine, State(true, played / ReplayRing.SAMPLE_RATE * 1_000L, clip.durationMs))
                if (ReplayPolicy.finished(SystemClock.elapsedRealtime() - startedAt, clip.durationMs, played >= samples.size)) break
                delay(ReplayPolicy.TICK_MS)
            }
            return null
        } finally {
            runCatching { track.pause() }
            track.release()
        }
    }
}
