/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/**
 * [SilentAnchor] 在手机上的那条播放：半秒的全零、音量置零，交给系统自己循环，应用这边不用再送数据。
 * 不申请音频焦点，不动别的应用和通话的音量。它是什么样的信号只在这里定。
 */
internal class SilentAnchorTrack : SilentAnchor.Port {
    private var track: AudioTrack? = null
    private var head = 0

    override fun open(): Boolean {
        close()
        head = 0
        track = runCatching { build() }.getOrNull()
        return track != null
    }

    /** 播放状态是应用这边自己记的，被系统停下时不会变；走没走只看播放位置。 */
    override fun moving(): Boolean {
        val at = runCatching { track?.playbackHeadPosition }.getOrNull() ?: return false
        val moved = at != head
        head = at
        return moved
    }

    override fun close() {
        val old = track ?: return
        track = null
        runCatching { old.stop() }
        runCatching { old.release() }
    }

    private fun build(): AudioTrack {
        val made = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(FRAMES * Short.SIZE_BYTES)
            .build()
        try {
            check(made.write(ShortArray(FRAMES), 0, FRAMES) == FRAMES)
            check(made.setVolume(0f) == AudioTrack.SUCCESS)
            check(made.setLoopPoints(0, FRAMES, -1) == AudioTrack.SUCCESS)
            made.play()
            check(made.playState == AudioTrack.PLAYSTATE_PLAYING)
            return made
        } catch (t: Throwable) {
            made.release()
            throw t
        }
    }

    private companion object {
        const val RATE = 48_000
        const val FRAMES = RATE / 2
    }
}
