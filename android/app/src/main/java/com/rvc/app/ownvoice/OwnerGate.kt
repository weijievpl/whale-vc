/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.ownvoice

import android.content.Context
import android.os.Process
import com.rvc.app.AppPrefs
import com.rvc.app.SameMic
import com.rvc.app.VoiceCalibrationCapture
import com.rvc.app.nativeengine.NativeModelStore
import java.io.File
import java.util.concurrent.locks.LockSupport

/** 「防串麦」接到手机上的那一头：全进程一份。 */
internal object OwnerGate {
    /** 比一般线程低一点，但不进后台组：进了后台组只剩小核，会一直跟不上。 */
    private const val SIDE_PRIORITY = 4
    /** 隔多久来取一次原声。旁路里能存 2.4 秒，不怕晚。 */
    private const val REST_NS = 40_000_000L

    @Volatile private var made: OwnerGateDesk? = null

    fun desk(context: Context): OwnerGateDesk =
        made ?: synchronized(this) { made ?: make(context.applicationContext).also { made = it } }

    private fun make(app: Context) = OwnerGateDesk(
        prefs = AppPrefs.main(app),
        // 系统备份和换机迁移都不带这个目录。
        vault = OwnerVault({ File(app.noBackupFilesDir, "owner") }, KeystoreSeal()),
        model = { NativeModelStore().resolveOwnerVoice(app.filesDir) },
        open = { CamPlusOrt(it) },
        launch = { body ->
            Thread({
                Process.setThreadPriority(SIDE_PRIORITY)
                body()
            }, "whale-owner-gate").apply { isDaemon = true }.start()
        },
        rest = { LockSupport.parkNanos(REST_NS) },
    )
}

/** 用和实时变声同一路麦克风录；中途换了麦克风就作废，不拿两种麦克风的声音拼一份。 */
internal class PhoneRecorder(
    private val context: Context,
    private val source: Int,
    private val onStage: (Stage) -> Unit,
    /** 每 40 毫秒一次：这一小段有多响。 */
    private val onLevel: (Float) -> Unit,
    private val cancelled: () -> Boolean,
) : OwnerGateDesk.Recorder {
    enum class Stage { ROOM, TALK, ANALYZING }

    /** 听房间和说话是两次录音，要是同一个麦克风：拿这个的底噪去量那个的声音是不准的。 */
    private val mic = SameMic()

    override fun room(): FloatArray {
        onStage(Stage.ROOM)
        return VoiceCalibrationCapture.recordRoom(context, source, mic, cancelled)
    }

    override fun talk(): FloatArray {
        onStage(Stage.TALK)
        return VoiceCalibrationCapture.recordSeconds(context, OwnerEnroll.SECONDS, source, onLevel, mic, cancelled)
    }

    override fun analyzing() = onStage(Stage.ANALYZING)
}
