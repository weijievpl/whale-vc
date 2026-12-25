/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.inject.InjectMode
import com.rvc.app.ui.design.WhaleTone

/** 麦克风读到的全是零：连着蓝牙时多半是被它占了。 */
internal enum class MicTrouble {
    BLUETOOTH, SILENT;

    companion object {
        /** 从采集线程报的话里认；说的是别的事返回 null。 */
        fun of(status: String): MicTrouble? = when {
            status == BluetoothMicGuard.STILL_SILENT_TEXT || status == BluetoothMicGuard.FUSE_REASON -> BLUETOOTH
            status.startsWith("麦克风连续") -> SILENT
            else -> null
        }

        /** 真读到声音了就不再说麦克风没声音。与采集线程判全零的那条线相同。 */
        fun heard(level: Float): Boolean = level > 1e-4f
    }
}

/** 通道没接上的原因。[NOT_SET_UP] = 从来没用起来过，不算坏了；其余都是本来该通却没通。 */
internal enum class ChannelFault { NOT_SET_UP, UNREACHABLE, FAILED, MIC, ENGINE }

internal data class ChannelLoss(val fault: ChannelFault, val why: String)

/**
 * 这一次开变声以来，通往其他应用的通道走到了哪（纯 JVM）。每一步都由真的发生过的事推进，不靠猜。
 *
 * [settled]：开变声时那次自动接通已经有结果了。[listening]：读得到其他应用有没有在录音，按需接管才靠得住。
 */
internal data class ChannelTrack(
    val settled: Boolean = false,
    val listening: Boolean = false,
    val loss: ChannelLoss? = null,
    private val missed: Int = 0,
) {
    fun opened() = copy(settled = true, loss = null, missed = 0)

    /** 正常关上：用户关的，或者对方录完了。 */
    fun closed() = copy(settled = true, loss = null)

    /** 自动接通走完了。没成的话原因已经记下，这里不动它。 */
    fun settle() = copy(settled = true)

    /** Shizuku / Root 现在用不了。[worked] = 以前接通过：那就是断了，不是还没设置。 */
    fun notReady(why: String, worked: Boolean) =
        copy(settled = true, loss = ChannelLoss(if (worked) ChannelFault.UNREACHABLE else ChannelFault.NOT_SET_UP, why))

    /** 去接了，没接上；或者接上之后断了。[raw] 是引擎或通道自己的话。 */
    fun failed(raw: String?): ChannelTrack {
        val said = raw.orEmpty()
        val fault = when {
            said == InputDeadFuse.ENGINE_STARVE_REASON -> ChannelFault.ENGINE
            said == InputDeadFuse.INPUT_DEAD_REASON || said == BluetoothMicGuard.FUSE_REASON -> ChannelFault.MIC
            else -> ChannelFault.FAILED
        }
        return copy(settled = true, loss = ChannelLoss(fault, PlainWords.reason(raw)))
    }

    /** 读到了其他应用的录音情况：说明 Shizuku / Root 又能用了。接通失败的原因不因此消失，要真接上才算。 */
    fun read() = copy(
        listening = true,
        missed = 0,
        loss = loss?.takeIf { it.fault != ChannelFault.NOT_SET_UP && it.fault != ChannelFault.UNREACHABLE },
    )

    /** 没读到。偶尔一次是手机忙，连着 [MISSES] 次才算断了。 */
    fun unread(why: String): ChannelTrack {
        val times = missed + 1
        if (times < MISSES) return copy(missed = times)
        return copy(missed = times, listening = false, loss = loss ?: ChannelLoss(ChannelFault.UNREACHABLE, why))
    }

    companion object {
        const val MISSES = 3
    }
}

internal data class MicFacts(
    val running: Boolean,
    /** 引擎还在启动，或者通道正在打开。 */
    val busy: Boolean,
    val mode: InjectMode,
    val injectRunning: Boolean,
    /** 其他应用一录音就自动接管。 */
    val onDemand: Boolean,
    val channel: ChannelTrack,
    val mic: MicTrouble? = null,
    /** 正在录音的应用的包名。 */
    val live: List<String> = emptyList(),
)

/**
 * 开着变声时，对方到底听不听得见（纯 JVM）。只有三种答案，页头、主卡、灵动岛和通知栏都用这一个，
 * 谁也不许自己另算；答不上来（还在启动、还没查清）就返回 null，不先报喜。
 */
internal object MicCheck {
    enum class Reach(val tone: WhaleTone) { READY(WhaleTone.OK), LISTEN_ONLY(WhaleTone.WARN), BROKEN(WhaleTone.DANGER) }

    enum class Fix(val label: String) {
        SETUP("让对方也听到"),
        SHIZUKU("重连 Shizuku"),
        CHANNEL("重新接通"),
        BLUETOOTH("检查蓝牙麦"),
        RESTART("重新开启变声"),
        MODEL("重载模型"),
    }

    /** [brief] 给灵动岛和通知栏：人在别的应用里，只看得到这一句。一切正常时不用多说，为 null。 */
    data class Verdict(val reach: Reach, val title: String, val detail: String, val fixes: List<Fix> = emptyList(), val brief: String? = null)

    fun judge(facts: MicFacts): Verdict? {
        if (!facts.running || facts.busy) return null
        // 麦克风没声音，通道再通对方也听不到，先说它。
        if (facts.mic != null) return micSilent(facts.mic, facts.injectRunning)
        if (facts.injectRunning) return ready(facts)
        if (!facts.channel.settled) return null
        val takesOver = facts.mode == InjectMode.SHIZUKU || facts.mode == InjectMode.ROOT
        val loss = facts.channel.loss
        return when {
            !takesOver || loss?.fault == ChannelFault.NOT_SET_UP -> LISTENING
            loss != null -> broken(loss, facts.mode)
            !facts.onDemand -> LISTENING
            facts.channel.listening -> ready(facts)
            else -> null
        }
    }

    /** 变声没能开启或中途断了时，能一下解决的直接给按钮；看不准的返回 null，让人去设置里查。 */
    fun fixForStart(reason: String): Fix? = when {
        reason.contains("蓝牙") -> Fix.BLUETOOTH
        reason.contains("变声模型没能运行") -> Fix.MODEL
        reason.contains("麦克风没能打开") || reason.contains("麦克风断开") || reason.contains("声音输出没能打开") -> Fix.RESTART
        else -> null
    }

    private const val ORIGINAL = "对方听到的还是你的原声"

    private val LISTENING = Verdict(
        Reach.LISTEN_ONLY, "仅本机试听", "声音没有送进其他应用，$ORIGINAL。", listOf(Fix.SETUP), brief = "仅试听，对方听到的是原声",
    )

    private fun ready(facts: MicFacts): Verdict {
        val names = facts.live.map { AppCaptureTable.row(it)?.name ?: "其他应用" }.distinct()
        val detail = when {
            facts.injectRunning && names.isNotEmpty() -> "${names.joinToString("、")}正在用你变声后的声音。"
            facts.injectRunning -> "已授权，通道已接通，等微信或游戏打开麦克风。"
            else -> "已授权，微信或游戏一打开麦克风就接上。"
        }
        return Verdict(Reach.READY, "已就绪，对方能听到变声", detail)
    }

    private fun micSilent(mic: MicTrouble, injectRunning: Boolean): Verdict {
        val now = if (injectRunning) "对方现在听不到你。" else ""
        return when (mic) {
            MicTrouble.BLUETOOTH -> Verdict(
                Reach.BROKEN, "麦克风没有声音", "可能被蓝牙设备占着，断开它，或关掉它的通话音频。$now", listOf(Fix.BLUETOOTH, Fix.RESTART), "麦克风没有声音",
            )
            MicTrouble.SILENT -> Verdict(
                Reach.BROKEN, "麦克风没有声音", "可能正被别的应用占用，或者在控制中心里被关掉了。$now", listOf(Fix.RESTART), "麦克风没有声音",
            )
        }
    }

    private fun broken(loss: ChannelLoss, mode: InjectMode): Verdict {
        val fixes = when (loss.fault) {
            ChannelFault.MIC -> if (loss.why.contains("蓝牙")) listOf(Fix.BLUETOOTH, Fix.CHANNEL) else listOf(Fix.RESTART)
            ChannelFault.ENGINE -> listOf(Fix.MODEL)
            else -> listOf(if (mode == InjectMode.SHIZUKU) Fix.SHIZUKU else Fix.CHANNEL)
        }
        return Verdict(Reach.BROKEN, BusStatusProjection.CHANNEL_DOWN, "${loss.why.trimEnd('。')}。$ORIGINAL。", fixes, "通道断了，对方听到的是原声")
    }
}
