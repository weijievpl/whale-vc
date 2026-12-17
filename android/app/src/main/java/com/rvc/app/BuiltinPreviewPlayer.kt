/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 内置音色「下载前试听」播放器：Android 标准 [MediaPlayer]，不引入第三方播放器库。
 *
 * - 进程内同一时刻只放一首：点另一张卡先停掉上一首（[PreviewAudioPolicy.decide]）；
 * - 与实时变声互斥：实时变声在跑（[AppAudioPreview.isRunning]）时拒绝开始；界面在实时变声开启、离开音色库、
 *   切到后台时调用 [stop]，立即停止并释放 MediaPlayer，绝不和实时音频抢通道；
 * - 所有方法在主线程调用；MediaPlayer 在主线程创建，回调也回到主线程。迟到的加载 / 回调用 token 丢弃。
 */
object BuiltinPreviewPlayer {
    /** [voiceId] 非空且 [playing] 为 false 表示正在取音频 / 准备播放。 */
    data class State(val voiceId: String? = null, val playing: Boolean = false)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: MediaPlayer? = null
    private var loadJob: Job? = null
    private var token = 0L

    fun toggle(context: Context, voiceId: String, url: String?, onError: (String) -> Unit) {
        if (PreviewAudioPolicy.decide(_state.value.voiceId, voiceId) == PreviewAudioPolicy.Action.STOP) {
            stop()
            return
        }
        stop()
        if (AppAudioPreview.isRunning()) {
            onError("实时变声中，先停止变声再试听")
            return
        }
        val app = context.applicationContext
        val mine = ++token
        _state.value = State(voiceId, playing = false)
        loadJob = scope.launch {
            val file = withContext(Dispatchers.IO) { PreviewAudioLoader.fetch(app, url) }
            if (mine != token) return@launch
            if (file == null) {
                stop()
                onError("试听音频暂时无法获取，请稍后再试")
                return@launch
            }
            if (AppAudioPreview.isRunning()) {
                stop()
                return@launch
            }
            val mp = MediaPlayer()
            player = mp
            runCatching {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                mp.setDataSource(file.absolutePath)
                mp.setOnPreparedListener { prepared ->
                    if (mine == token) {
                        prepared.start()
                        _state.value = State(voiceId, playing = true)
                    }
                }
                mp.setOnCompletionListener { if (mine == token) stop() }
                mp.setOnErrorListener { _, _, _ ->
                    if (mine == token) {
                        stop()
                        onError("试听播放失败")
                    }
                    true
                }
                mp.prepareAsync()
            }.onFailure {
                stop()
                onError("试听播放失败")
            }
        }
    }

    /** 当前这首的播放进度（0..1），只供环形进度在绘制阶段读取。 */
    fun progress(): Float {
        val p = player ?: return 0f
        if (!_state.value.playing) return 0f
        return runCatching { PreviewAudioPolicy.progress(p.currentPosition, p.duration) }.getOrDefault(0f)
    }

    /** 停止并释放 MediaPlayer（幂等）：离开音色库、开启实时变声、切到后台、切到另一张卡时调用。 */
    fun stop() {
        token++
        loadJob?.cancel()
        loadJob = null
        player?.let { p ->
            runCatching { p.stop() }
            p.release()
        }
        player = null
        if (_state.value != State()) _state.value = State()
    }
}
