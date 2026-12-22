/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.soundboard

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.rvc.app.AppAudioPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 声垫的纯逻辑（纯 JVM，可单测）：点一下走哪条路、每格记住的播放方式、格子上写什么。 */
internal object SoundPadPolicy {
    enum class Tap { IMPORT, MIX, LOCAL }

    /**
     * 空槽去导入；变声进行中交给混音器，混进变声后的声音；没开变声时混音器没有人来取数据，
     * 点了只会一直没声音，所以改在本机直接放一遍。
     */
    fun onTap(loaded: Boolean, sessionRunning: Boolean): Tap = when {
        !loaded -> Tap.IMPORT
        sessionRunning -> Tap.MIX
        else -> Tap.LOCAL
    }

    fun modeOf(duckMask: Int, slot: Int): SoundboardMode =
        if (duckMask and (1 shl slot) != 0) SoundboardMode.DUCK else SoundboardMode.OVERLAY

    fun withMode(duckMask: Int, slot: Int, mode: SoundboardMode): Int =
        if (mode == SoundboardMode.DUCK) duckMask or (1 shl slot) else duckMask and (1 shl slot).inv()

    fun isPlaying(mask: Int, slot: Int): Boolean = mask and (1 shl slot) != 0

    /** 格子第二行：正在响就说正在响，否则写时长；会压低人声的那一格单独标出来。 */
    fun caption(durationSeconds: Float, mode: SoundboardMode, playing: Boolean): String {
        if (playing) return "播放中"
        val length = String.format(java.util.Locale.US, "%.1f 秒", durationSeconds.coerceAtLeast(0f))
        return if (mode == SoundboardMode.DUCK) "$length · 压麦" else length
    }

    /** 每次写进播放器的样本数（40 ms）：停止、换一格、让位给变声都在一小块之内生效。 */
    const val CHUNK_SAMPLES = 1_920
    /** 样本写完后再等一会儿才释放播放器：蓝牙输出有延迟，不等会吃掉尾巴。 */
    const val DRAIN_MS = 200L

    /** 片段写完后再补一整段缓冲的静音：阻塞写完它，前面的声音就一定已经送出去了。 */
    fun totalSamples(clipSamples: Int, bufferFrames: Int): Int = clipSamples + bufferFrames.coerceAtLeast(0)
}

/**
 * T-120：没开变声时的声垫试听。只在本机出声，不经过混音器，也不碰实时线程；
 * 变声一开就立即让位（之后再点由混音器播放）。同一时刻只放一格，再点一次从头放。
 */
internal object SoundPadPlayer {
    const val NONE = -1

    private val _slot = MutableStateFlow(NONE)
    /** 正在本机试听的槽，没有则 [NONE]。 */
    val slot: StateFlow<Int> = _slot.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var serial = 0
    private var job: Job? = null

    fun play(slot: Int, pcm48kMono: FloatArray, onError: (String) -> Unit) {
        synchronized(lock) {
            val mine = ++serial
            val previous = job
            previous?.cancel()
            _slot.value = slot
            job = scope.launch {
                // 等上一格把播放器释放掉再建新的（自己被取消也要等完），连点也不会攒出一串播放器。
                withContext(NonCancellable) { previous?.join() }
                val failed = try {
                    stream(pcm48kMono)
                    false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    true
                } finally {
                    synchronized(lock) { if (serial == mine) _slot.value = NONE }
                }
                if (failed) withContext(Dispatchers.Main) { onError("音效试听失败，请再点一次") }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            serial++
            job?.cancel()
            _slot.value = NONE
        }
    }

    private suspend fun stream(pcm: FloatArray) {
        val minBytes = AudioTrack.getMinBufferSize(SoundboardDecoder.TARGET_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        check(minBytes > 0) { "本机不支持这种播放格式" }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(SoundboardDecoder.TARGET_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minBytes, SoundPadPolicy.CHUNK_SAMPLES * 2 * Float.SIZE_BYTES))
            .build()
        try {
            track.play()
            val total = SoundPadPolicy.totalSamples(pcm.size, track.bufferSizeInFrames)
            val silence = FloatArray(SoundPadPolicy.CHUNK_SAMPLES)
            var at = 0
            while (at < total) {
                currentCoroutineContext().ensureActive()
                if (AppAudioPreview.isRunning()) return
                val written = if (at < pcm.size) {
                    track.write(pcm, at, minOf(SoundPadPolicy.CHUNK_SAMPLES, pcm.size - at), AudioTrack.WRITE_BLOCKING)
                } else {
                    track.write(silence, 0, minOf(SoundPadPolicy.CHUNK_SAMPLES, total - at), AudioTrack.WRITE_BLOCKING)
                }
                check(written > 0) { "音频设备没有收下这段声音" }
                at += written
            }
            delay(SoundPadPolicy.DRAIN_MS)
        } finally {
            runCatching { track.pause() }
            track.release()
        }
    }
}
