/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.rvc.app.nativeengine.LoopbackKernel

/**
 * 用声音量延迟时的麦克风与喇叭。参数与实时变声的本机路径（AppAudioPreview）完全一样，量出来的才是变声时的数；
 * 改那边时这里要跟着改，单测会对照。
 */
internal class LoopbackDevice private constructor(private val record: AudioRecord, private val track: AudioTrack) : LoopLine {
    private val pcm16 = ShortArray(LoopTally.BLOCK)

    override fun read(into: FloatArray): Boolean {
        val n = record.read(pcm16, 0, pcm16.size, AudioRecord.READ_BLOCKING)
        for (i in 0 until n) into[i] = pcm16[i] / 32_768f
        return n == pcm16.size
    }

    override fun write(pcm: FloatArray): Boolean = track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING) == pcm.size
    override fun played(): Long = track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
    override fun underruns(): Int = track.underrunCount
    override fun nanos(): Long = System.nanoTime()

    override fun abort() {
        runCatching { record.stop() }
        runCatching { track.pause() }
        runCatching { track.flush() }
    }

    /** 声音确定不是从手机喇叭出来的（耳机、蓝牙、投屏）。 */
    private fun offSpeaker(): Boolean = track.routedDevice?.let { it.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ?: false

    private fun release() {
        abort()
        runCatching { record.release() }
        runCatching { track.release() }
    }

    companion object {
        private const val TAG = "WhaleLoopback"
        /** 提示音的峰值；实际多响由媒体音量决定。 */
        private const val TONE_LEVEL = 0.6f

        /** 在 IO 线程上调用，约三秒。占着与变声互斥的租约，中途开启变声会被请等一下。 */
        fun measure(context: Context, core: RvcCore): LoopResult {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return LoopResult.Refused(LoopRefusal.NO_MIC)
            }
            if (!LoopbackKernel.prepare()) return LoopResult.Refused(LoopRefusal.UNAVAILABLE)
            val audio = context.getSystemService(AudioManager::class.java) ?: return LoopResult.Refused(LoopRefusal.UNAVAILABLE)
            if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) return LoopResult.Refused(LoopRefusal.MUTED)
            val lease = PreviewSession.acquireExclusiveLease(PreviewSession.LATENCY_HOLDER)
                ?: return LoopResult.Refused(LoopRefusal.IN_USE, PreviewSession.exclusiveHolder()?.let { "${it}还没结束，等它完成再量" })
            var device: LoopbackDevice? = null
            return try {
                val opened = open(core, audio)
                device = opened
                opened.record.startRecording()
                opened.track.play()
                if (opened.offSpeaker()) return LoopResult.Refused(LoopRefusal.NOT_SPEAKER)
                val result = LatencyMeter.measure(opened, LoopbackKernel.tone(TONE_LEVEL))
                // 刚打开时系统可能还没说声音去了哪，放完再问一次。
                if (opened.offSpeaker()) LoopResult.Refused(LoopRefusal.NOT_SPEAKER) else result
            } catch (t: Throwable) {
                Log.w(TAG, "声学回环没有量成", t)
                LoopResult.Refused(LoopRefusal.FAILED)
            } finally {
                device?.release()
                lease.close()
            }
        }

        private fun open(core: RvcCore, audio: AudioManager): LoopbackDevice {
            val encoding = core.captureEncoding()
            val inMin = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, encoding).coerceAtLeast(LoopTally.BLOCK * 4)
            val picked = core.prefs.getInt("vm_capture_id", -1)
            val builder = AudioRecord.Builder()
                .setAudioSource(core.captureAudioSource())
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(encoding).build(),
                )
                .setBufferSizeInBytes(maxOf(inMin * 2, LoopTally.BLOCK * 8 * 4))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching { builder.setPrivacySensitive(false) }
            val record = builder.build()
            try {
                check(record.state == AudioRecord.STATE_INITIALIZED) { "麦克风没有打开" }
                audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == picked && it.isSource }?.let(record::setPreferredDevice)
                val outMin = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
                    .coerceAtLeast(RATE / 10 * 4)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(outMin * 2, RATE / 5 * 4))
                    .build()
                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    track.release()
                    error("喇叭没有打开")
                }
                return LoopbackDevice(record, track)
            } catch (t: Throwable) {
                record.release()
                throw t
            }
        }

        private const val RATE = LoopbackKernel.RATE
    }
}
