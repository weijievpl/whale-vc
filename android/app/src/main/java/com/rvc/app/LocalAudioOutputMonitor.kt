package com.rvc.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat

/** Session-owned local monitor policy. Injection output is deliberately not controlled here. */
internal class LocalAudioOutputMonitor(
    context: Context,
    private val onMutedChanged: (Boolean) -> Unit,
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val policy = LocalAudioSafetyPolicy()
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        val muted = when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> policy.on(LocalAudioSafetyPolicy.Event.FOCUS_GAIN)
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                policy.on(LocalAudioSafetyPolicy.Event.FOCUS_LOSS)
            else -> policy.isMuted()
        }
        if (!closed) onMutedChanged(muted)
    }
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (!closed) onMutedChanged(policy.on(LocalAudioSafetyPolicy.Event.ROUTE_BECOMING_NOISY, SystemClock.elapsedRealtime()))
                Earback.recheck()
            }
        }
    }
    private val routeWatcher: (EarbackState) -> Unit = { state ->
        val before = policy.isMuted()
        val muted = policy.routeChecked(state.on, SystemClock.elapsedRealtime())
        if (!closed && muted != before) onMutedChanged(muted)
    }
    private var receiverRegistered = false
    private var focusRequest: AudioFocusRequest? = null
    private var focusRequested = false
    @Volatile private var closed = false

    /** Requests transient duckable focus; denial starts safely muted. */
    fun start(): Boolean {
        val manager = audioManager ?: run {
            policy.on(LocalAudioSafetyPolicy.Event.FOCUS_LOSS)
            onMutedChanged(true)
            return true
        }
        return try {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= 33) {
                ContextCompat.registerReceiver(appContext, noisyReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appContext.registerReceiver(noisyReceiver, filter)
            }
            receiverRegistered = true
            Earback.watch(routeWatcher)
            val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setOnAudioFocusChangeListener(focusListener, Handler(Looper.getMainLooper()))
                    .setWillPauseWhenDucked(false)
                    .build()
                focusRequest = request
                manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                manager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK) ==
                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
            focusRequested = granted
            if (!granted) policy.on(LocalAudioSafetyPolicy.Event.FOCUS_LOSS)
            onMutedChanged(policy.isMuted())
            policy.isMuted()
        } catch (_: Throwable) {
            policy.on(LocalAudioSafetyPolicy.Event.FOCUS_LOSS)
            onMutedChanged(true)
            true
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        Earback.unwatch(routeWatcher)
        if (receiverRegistered) runCatching { appContext.unregisterReceiver(noisyReceiver) }
        receiverRegistered = false
        val manager = audioManager
        if (manager != null && focusRequested) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { runCatching { manager.abandonAudioFocusRequest(it) } }
            } else {
                @Suppress("DEPRECATION")
                runCatching { manager.abandonAudioFocus(focusListener) }
            }
        }
        focusRequested = false
        focusRequest = null
    }
}
