/*
 * Copyright (C) 2026 Taocrypt (MicMask) & WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Adapted from https://github.com/Taocrypt/MicMask ShellAudioRecord.kt (GPL-3.0-or-later,
 * commit 705e5505a9edf8bf9796493b2a8a914689ae496d) for WhaleVC's Shizuku shell (uid 2000)
 * concurrent microphone capture on Android 10-17.
 * Native reflection fallback inspired by scrcpy Workarounds (Apache-2.0) and
 * ShizuCallRecorder ShellWorkarounds (GPL-3.0).
 */
package com.rvc.app.inject

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import android.os.Looper
import android.os.Parcel
import java.lang.ref.WeakReference

/**
 * Creates an [AudioRecord] inside the Shizuku shell process (uid 2000 / com.android.shell)
 * with `privacySensitive = false` so foreground apps (WeChat/QQ/Games) do not silence our
 * capture stream under Android 10-17 concurrent-recording arbitration.
 */
object ShellAudioRecord {
    /**
     * Never record under uid 0 (root): on several OEM ROMs (Xiaomi/realme), uid 0 recording
     * silences the target app instead. Normalize uid 0 to shell uid 2000.
     */
    @JvmField
    val REC_UID: Int = android.os.Process.myUid().let { u -> if (u == 0) 2000 else u }

    private const val SHELL_PKG = "com.android.shell"

    @Volatile
    var privacySensitive: Boolean = false

    @Volatile
    var lastPath: String = ""
        private set

    data class Result(val rec: AudioRecord?, val path: String, val error: String)

    @Suppress("MissingPermission")
    fun create(
        source: Int,
        sampleRate: Int,
        bufBytes: Int,
        ctx: Context?,
        forceNativeFallback: Boolean = false,
        log: (Char, String) -> Unit = { _, _ -> },
    ): Result {
        var builderErr = ""
        if (!forceNativeFallback) {
            val built = runCatching {
                val fmt = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
                val b = AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufBytes)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && ctx != null) {
                    runCatching { b.setContext(ctx) }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching { b.setPrivacySensitive(privacySensitive) }
                }
                b.build()
            }
            val rec = built.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                lastPath = "builder"
                return Result(rec, lastPath, "")
            }
            runCatching { rec?.release() }
            builderErr = built.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" }
                ?: "state=${rec?.state}"
            log('W', "shell AudioRecord Builder 失败（src=$source）：$builderErr，尝试 native_setup 兜底")
        }
        return try {
            val (rec, path) = viaNativeSetup(source, sampleRate, bufBytes)
            lastPath = path
            log('I', "shell AudioRecord 兜底成功：$path session=${rec.audioSessionId}")
            Result(rec, path, "")
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            val msg = "${cause.javaClass.simpleName}: ${cause.message}"
            lastPath = "failed"
            log('E', "shell AudioRecord native_setup 失败：$msg")
            Result(
                rec = null,
                path = lastPath,
                error = listOfNotNull(
                    builderErr.takeIf { it.isNotEmpty() }?.let { "builder=$it" },
                    "native=$msg",
                ).joinToString("; "),
            )
        }
    }

    private fun field(name: String) = AudioRecord::class.java.getDeclaredField(name).apply {
        isAccessible = true
    }

    private fun viaNativeSetup(source: Int, sampleRate: Int, bufBytes: Int): Pair<AudioRecord, String> {
        val cls = AudioRecord::class.java
        val ctor = cls.getDeclaredConstructor(Long::class.javaPrimitiveType).apply { isAccessible = true }
        val rec = ctor.newInstance(0L)

        runCatching { field("mInitializationLooper").set(rec, Looper.myLooper() ?: Looper.getMainLooper()) }
        val ab = AudioAttributes.Builder()
        AudioAttributes.Builder::class.java
            .getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
            .invoke(ab, source)
        val attrs = ab.build()
        runCatching { field("mAudioAttributes").set(rec, attrs) }

        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val chMask = AudioFormat.CHANNEL_IN_MONO
        cls.getDeclaredMethod(
            "audioParamCheck",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }.invoke(rec, source, sampleRate, encoding)

        val setup = cls.declaredMethods
            .filter { it.name == "native_setup" }
            .maxByOrNull { it.parameterTypes.size }
            ?: throw NoSuchMethodException("native_setup")
        setup.isAccessible = true
        val pt = setup.parameterTypes

        // API 37 merged channelMask/channelIndexMask into AudioFormat.ChannelMasks.
        var channelMasksObj: Any? = null
        val cmType = pt.firstOrNull { !it.isPrimitive && it.name.endsWith("ChannelMasks") }
        if (cmType != null) {
            channelMasksObj = cmType.getDeclaredConstructor(
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }.newInstance(
                chMask,
                AudioFormat.CHANNEL_INVALID,
                AudioFormat.CHANNEL_INVALID,
            )
            runCatching { field("mChannelMask").set(rec, channelMasksObj) }
        } else {
            runCatching { field("mChannelCount").setInt(rec, 1) }
            runCatching { field("mChannelMask").setInt(rec, chMask) }
        }
        cls.getDeclaredMethod("audioBuffSizeCheck", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(rec, bufBytes)

        val srArr = intArrayOf(sampleRate)
        val session = intArrayOf(AudioManager.AUDIO_SESSION_ID_GENERATE)
        val fmt = runCatching { rec.audioFormat }.getOrDefault(encoding)
        val preInts = ArrayDeque(
            if (cmType != null) listOf(fmt, bufBytes) else listOf(chMask, 0, fmt, bufBytes),
        )

        var scoped: AutoCloseable? = null
        try {
            val args = arrayOfNulls<Any>(pt.size)
            var intArrays = 0
            for (i in pt.indices) {
                val t = pt[i]
                args[i] = when {
                    i == 0 -> WeakReference(rec)
                    i == 1 -> attrs
                    t == IntArray::class.java -> if (intArrays++ == 0) srArr else session
                    t == Int::class.javaPrimitiveType -> if (intArrays < 2) {
                        preInts.removeFirstOrNull()
                            ?: throw IllegalStateException("native_setup 参数表对不上：${sig(pt)}")
                    } else 0
                    t == Long::class.javaPrimitiveType -> 0L
                    t == String::class.java -> SHELL_PKG
                    t == Parcel::class.java -> {
                        val st = attributionParcelState()
                        scoped = st
                        st.javaClass.getDeclaredMethod("getParcel")
                            .apply { isAccessible = true }
                            .invoke(st) as Parcel
                    }
                    t == cmType -> channelMasksObj
                    t == Boolean::class.javaPrimitiveType -> false
                    else -> throw IllegalStateException("native_setup 未知参数类型 ${t.name}：${sig(pt)}")
                }
            }
            if (preInts.isNotEmpty()) throw IllegalStateException("native_setup 参数表对不上：${sig(pt)}")
            val r = setup.invoke(rec, *args) as Int
            if (r != AudioRecord.SUCCESS) throw IllegalStateException("native_setup 返回 $r（${sig(pt)}）")
        } finally {
            runCatching { scoped?.close() }
        }
        field("mSampleRate").setInt(rec, srArr[0])
        field("mSessionId").setInt(rec, session[0])
        field("mState").setInt(rec, AudioRecord.STATE_INITIALIZED)
        return rec to "native_setup/api${Build.VERSION.SDK_INT}/${pt.size}p"
    }

    @SuppressLint("NewApi")
    private fun attributionParcelState(): AutoCloseable {
        val src = AttributionSource.Builder(REC_UID).setPackageName(SHELL_PKG).build()
        return AttributionSource::class.java
            .getDeclaredMethod("asScopedParcelState")
            .apply { isAccessible = true }
            .invoke(src) as AutoCloseable
    }

    private fun sig(pt: Array<Class<*>>): String = pt.joinToString(",", "(", ")") { it.simpleName }
}
