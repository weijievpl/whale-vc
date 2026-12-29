/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow

/**
 * 手机上放 VoiceModels 样音的那一个播放器，整个应用只有它一个；先后、票和停止的规矩见 [SampleAudition]。
 *
 * 声音从内存里读（[MediaDataSource]），不把地址交给系统去下，也就不会有第二条连接、不会有缓存文件。
 * 出声前请别的应用让一让，对方要回去、耳机拔掉，就停。
 */
internal object SamplePlayer {
    private val use = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    @Volatile private var app: Context? = null

    private val audition by lazy {
        SampleAudition(
            scope = CoroutineScope(SupervisorJob()),
            io = Dispatchers.IO,
            page = ModelHubNetwork::samplePage,
            fetch = SampleFetch(ModelHubNetwork::openSample),
            clips = ClipPlayer.ofMediaPlayer(floor = { tank, signals -> Borrowed(checkNotNull(app), tank, signals) }) { player, tank ->
                player.setAudioAttributes(use)
                player.setDataSource(InMemory(tank))
            },
            hushOthers = {
                BuiltinPreviewPlayer.stop()
                ReplayPlayer.stop()
            },
        )
    }

    val view: StateFlow<SampleAudition.View> get() = audition.view

    fun toggle(context: Context, card: ModelScopeCatalog.ModelCard, refusal: String?) {
        app = context.applicationContext
        audition.toggle(card, refusal)
    }

    fun choose(voice: SampleVoice, pitch: SamplePitch) = audition.choose(voice, pitch)

    /** 离开社区、切到后台、关掉抽屉、放别的声音时叫。没听过样音的，什么也不会建。 */
    fun stop() {
        if (app != null) audition.stop()
    }

    /** 开始变声之前叫：等它把喇叭放开。 */
    suspend fun quiet() {
        if (app != null) audition.quiet()
    }

    /** 播放器要哪一段就给哪一段，还没收到的等着。 */
    private class InMemory(private val tank: SampleTank) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = tank.read(position, buffer, offset, size)
        override fun getSize(): Long = tank.size.toLong()

        /** 什么时候收掉由 [SampleAudition] 说了算。 */
        override fun close() = Unit
    }

    /** 放的这一会儿向系统借来的：别的应用让出来的声音，和拔耳机的通知。 */
    private class Borrowed(private val context: Context, private val tank: SampleTank, private val signals: ClipPlayer.Signals) : ClipPlayer.Floor {
        private val audio = context.getSystemService(AudioManager::class.java)
        private var asked: AudioFocusRequest? = null
        private var unplugged: BroadcastReceiver? = null

        override fun take() {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) signals.finished()
                }
            }
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= 33) ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED) else context.registerReceiver(receiver, filter)
            unplugged = receiver
            // 只要求小声一点的也停：几秒钟的样音，压低了听不出好坏。
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(use)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener { change -> if (change < 0) signals.finished() }
                .build()
            asked = request
            if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) throw SampleAudition.NoFloor()
        }

        override fun wake() = tank.close()

        override fun leave() {
            unplugged?.let { runCatching { context.unregisterReceiver(it) } }
            unplugged = null
            asked?.let { runCatching { audio.abandonAudioFocusRequest(it) } }
            asked = null
        }
    }
}
