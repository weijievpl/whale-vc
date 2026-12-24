/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.fitting

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.max
import kotlin.math.min

/** 边算边播：算好多少播多少，没算好就等一等。 */
internal object FittingPlayer {
    const val REFUSED = "喇叭没有收下这段声音，再点一次试试"

    private const val CHUNK = FittingPolicy.RATE / 50
    private const val BUFFER = FittingPolicy.RATE / 10

    /** 播完或 [cancelled] 变真才返回；[onPosition] 报播到哪儿了（0 到 1）。 */
    fun play(clip: Clip, cancelled: () -> Boolean, onPosition: (Float) -> Unit) {
        val total = clip.samples.size
        val least = AudioTrack.getMinBufferSize(FittingPolicy.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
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
                    .setSampleRate(FittingPolicy.RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(max(least, BUFFER * Float.SIZE_BYTES))
            .build()
        try {
            track.play()
            val silence = FloatArray(CHUNK)
            var written = 0
            var padded = 0
            // 垫了好几秒静音还没播完，说明喇叭那头不动了，不再等。
            while (!cancelled() && padded < MAX_PADDED) {
                val played = track.playbackHeadPosition
                onPosition((played / total.toFloat()).coerceIn(0f, 1f))
                if (played >= total) break
                val ready = min(CHUNK, clip.ready - written)
                val took = when {
                    ready > 0 -> track.write(clip.samples, written, ready, AudioTrack.WRITE_BLOCKING)
                    // 都写完了：垫静音把缓冲里剩下的推出去。不用 stop()，它一停播放位置就归零，不知道播完没有。
                    written == total -> track.write(silence, 0, CHUNK, AudioTrack.WRITE_BLOCKING).also { padded++ }
                    else -> 0.also { Thread.sleep(WAIT_MS) }
                }
                if (took < 0) throw FittingError(REFUSED)
                if (ready > 0) written += took
            }
        } finally {
            runCatching {
                track.pause()
                track.flush()
            }
            track.release()
        }
    }

    private const val WAIT_MS = 10L
    private const val MAX_PADDED = 250
}
