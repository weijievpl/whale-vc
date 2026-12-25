/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 连着蓝牙、又不在通话时，手机麦克风可能被蓝牙设备占住：录音照常进行，读到的却全是零（纯 JVM，可单测）。
 *
 * 以前要等满 5 秒的全零熔断把注入整个关掉，也不说原因。现在读到 0.6 秒全零就看一眼现场，像是被蓝牙占住就
 * 重新打开手机麦克风；试两次还没声音，再告诉用户该怎么办。
 *
 * 分工（采集线程不加锁、不分配、不做任何系统查询）：
 *  - 设备回调报告蓝牙设备的连上和断开；
 *  - 采集线程逐块报「是不是全零」（[onBlock]），够久了就留个号，请聚块线程去看现场；
 *  - 聚块线程看到号（[lookTicket]）就查一次系统状态写回来（[answer]），采集线程下一块再据此决定。
 *
 * 不乱动手的几种情况：没连蓝牙；正在通话（那时蓝牙本来就该用它自己的麦克风）；录音被系统静音（别的 App 在录，
 * 重开也没用）；用的是有线 / USB 麦克风（全零可能就是用户按了静音，绝不能替他切到手机麦克风）；
 * 带降噪的录音源、又没有别的 App 开着蓝牙通话链路（安静房间里它本来就会给出全零）。
 */
internal class BluetoothMicGuard {
    enum class Step {
        NONE,
        /** 重新打开手机麦克风。 */
        RETAKE,
        /** 重开过了还是没声音，告诉用户怎么办。 */
        TELL,
    }

    // ---- 设备回调（主线程）写 ----
    private val connectedIds = HashSet<Int>()
    @Volatile private var connected = false
    @Volatile private var connectSeq = 0

    // ---- 采集线程取号，聚块线程写回 ----
    @Volatile private var ticket = 0
    @Volatile private var answered = 0
    @Volatile private var scene = 0

    /** 蓝牙占住过麦克风：这次会话之后再开本地录音，一律指定手机自己的麦克风。 */
    @Volatile var phoneMicOnly = false
        private set

    // ---- 只有采集线程读写（单位都是样本数）----
    private var seenConnectSeq = 0
    private var silent = 0
    private var nextLook = 0
    private var waiting = false
    private var sound = 0
    private var gated = false
    private var retakes = 0
    private var retakesSinceConnect = 0
    private var told = false

    /** 这一路录音出过声（零星几个杂音不算）。 */
    private val heard: Boolean get() = sound >= SETTLED

    /** 采集线程：重开过麦克风、到现在还没听到声音，多半是蓝牙占着。 */
    val suspect: Boolean get() = retakes > 0 && !heard

    /** 设备回调：连上了哪些设备。注册回调时系统会先把已经连着的全报一遍。 */
    fun onDevicesAdded(devices: Collection<InputCandidate>) {
        val fresh = devices.filter { isBluetoothMic(it.type) }.map { it.id }
        if (!connectedIds.addAll(fresh)) return
        connected = true
        connectSeq++
    }

    fun onDevicesRemoved(devices: Collection<InputCandidate>) {
        for (d in devices) connectedIds.remove(d.id)
        connected = connectedIds.isNotEmpty()
    }

    /** 采集线程：换了一路录音（交接给 shell 麦、回到本地、重开）。[noiseGated] = 这种录音源自带降噪，安静时就会给全零。 */
    fun onInputOpened(noiseGated: Boolean) {
        gated = noiseGated
        sound = 0
        quietAgain()
    }

    /** 采集线程：每读到一块调用一次。 */
    fun onBlock(isSilent: Boolean, samples: Int): Step {
        if (seenConnectSeq != connectSeq) {
            seenConnectSeq = connectSeq
            retakes = 0
            retakesSinceConnect = 0
            told = false
            sound = 0
            quietAgain()
        }
        if (!isSilent) {
            quietAgain()
            if (!heard) {
                sound += samples
                if (heard) {
                    retakes = 0
                    told = false
                }
            }
            return Step.NONE
        }
        if (!connected) {
            quietAgain()
            return Step.NONE
        }
        if (silent == 0) nextLook = if (retakes > 0) AFTER_RETAKE else if (heard) AFTER_SOUND else FIRST_LOOK
        if (silent < MAX_COUNT) silent += samples
        if (silent < nextLook) return Step.NONE
        if (!waiting) {
            waiting = true
            ticket++
            return Step.NONE
        }
        if (answered != ticket) return Step.NONE
        waiting = false
        nextLook = silent + LOOK_AGAIN
        return decide(scene)
    }

    private fun decide(seen: Int): Step {
        if (seen and (IN_CALL or SILENCED or OTHER_MIC) != 0) return Step.NONE
        // 有别的 App 开着蓝牙通话链路就能断定；否则只认「一直没出过声」，或停得实在太久（每次连上蓝牙只猜一回）。
        val sure = seen and LINK_ON != 0
        val likely = !gated && (!heard || silent >= UNEXPLAINED && retakesSinceConnect == 0)
        if (!sure && !likely) return Step.NONE
        if (retakes < MAX_RETAKES) {
            if (retakesSinceConnect >= MAX_RETAKES_PER_CONNECT) return Step.NONE
            retakes++
            retakesSinceConnect++
            phoneMicOnly = true
            sound = 0
            quietAgain()
            return Step.RETAKE
        }
        if (told) return Step.NONE
        told = true
        return Step.TELL
    }

    private fun quietAgain() {
        silent = 0
        waiting = false
    }

    /** 聚块线程：有没有人等着看现场；0 = 没有。 */
    fun lookTicket(): Int {
        val t = ticket
        return if (t != answered) t else 0
    }

    fun answer(ticket: Int, scene: Int) {
        this.scene = scene
        answered = ticket
    }

    companion object {
        private const val PER_MS = 48

        /** 刚开录 / 刚连上蓝牙，一直没出过声：多久算「没声音」。 */
        const val FIRST_LOOK = MicTiming.BT_FIRST_LOOK_MS * PER_MS
        /** 刚才还有声音的：停久一点再看，正常说话的停顿不算。 */
        const val AFTER_SOUND = MicTiming.BT_AFTER_SOUND_MS * PER_MS
        /** 重开之后给它一点启动时间。 */
        const val AFTER_RETAKE = MicTiming.BT_AFTER_RETAKE_MS * PER_MS
        const val LOOK_AGAIN = MicTiming.BT_LOOK_AGAIN_MS * PER_MS
        /** 刚才还有声音，全零持续这么久、又没有别的解释。 */
        const val UNEXPLAINED = MicTiming.BT_UNEXPLAINED_MS * PER_MS
        /** 累计出声这么久，才算这一路麦克风是好的。 */
        const val SETTLED = 500 * PER_MS
        const val MAX_RETAKES = MicTiming.BT_RETAKES
        /** 连上蓝牙之后总共最多重开这么多次，时好时坏的设备也不会没完没了地重开。 */
        const val MAX_RETAKES_PER_CONNECT = MicTiming.BT_RETAKES_PER_CONNECT
        private const val MAX_COUNT = Int.MAX_VALUE / 2

        private const val IN_CALL = 1
        private const val SILENCED = 2
        private const val OTHER_MIC = 4
        private const val LINK_ON = 8

        /** `AudioDeviceInfo.TYPE_BLUETOOTH_SCO` / `TYPE_BLE_HEADSET`：带麦克风的蓝牙设备。只有听歌通道的不占麦克风。 */
        fun isBluetoothMic(type: Int): Boolean = type == 7 || type == 26

        /**
         * 现场打包成一个数。[routedType] = 本机录音实际用的是哪种麦克风（null = 不知道，或正在用 shell 麦）；
         * [callDeviceType] = 系统当前的通话设备；[scoOn] = 有 App 打开了蓝牙通话链路。
         */
        fun sceneOf(inCall: Boolean, silencedBySystem: Boolean, routedType: Int?, callDeviceType: Int?, scoOn: Boolean): Int {
            val onBluetooth = routedType != null && isBluetoothMic(routedType)
            val otherMic = routedType != null && !onBluetooth && routedType != InputRouteRecoveryPolicy.TYPE_BUILTIN_MIC
            val linkOn = scoOn || onBluetooth || callDeviceType != null && isBluetoothMic(callDeviceType)
            return (if (inCall) IN_CALL else 0) or (if (silencedBySystem) SILENCED else 0) or
                (if (otherMic) OTHER_MIC else 0) or (if (linkOn) LINK_ON else 0)
        }

        const val RETAKE_TEXT = "连着蓝牙时麦克风没有声音，已重新打开手机麦克风"
        const val STILL_SILENT_TEXT = "麦克风还是没有声音，可能被蓝牙设备占着。断开蓝牙，或在系统蓝牙设置里关掉这个设备的通话音频再试"
        /** 注入开着时接下来还会被全零熔断关掉，原因也说清楚。 */
        const val FUSE_REASON = "连着蓝牙时麦克风连续 5 秒没有声音，已自动关闭注入并恢复原始麦克风。断开蓝牙，或关掉这个设备的通话音频再试"
    }
}
