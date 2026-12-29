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

/** T-187：手机跟不上，变声正在做的事。[SWITCHING] = 正在换到省电档；[PAUSED] = 停下来等人决定，送出去的是安静。 */
internal enum class StrainStep { SWITCHING, PAUSED }

/** 通道没接上的原因。[NOT_SET_UP] = 从来没用起来过，不算坏了；其余都是本来该通却没通。 */
internal enum class ChannelFault { NOT_SET_UP, UNREACHABLE, FAILED, MIC, ENGINE }

internal data class ChannelLoss(val fault: ChannelFault, val why: String)

/**
 * 这一次开变声以来，通往其他应用的通道走到了哪（纯 JVM）。全应用只有这一份，每一步都由真的发生过的事推进，不靠猜。
 *
 * [settled]：开变声时那次自动接通已经有结果了。[listening]：读得到其他应用有没有在录音，按需接管才靠得住。
 * 分开记：[observed] 看到的每一路录音，[holding] 看到了但要缓几秒再接管的应用，[covered] 当前这条通道真的盖住的。
 * [route] 带着代次：上一代迟到的消息（断了、写成功了）改不动这一代。
 */
internal data class ChannelTrack(
    val settled: Boolean = false,
    val listening: Boolean = false,
    val loss: ChannelLoss? = null,
    val route: InjectRoute? = null,
    val delivery: Delivery = Delivery.PENDING,
    val observed: List<InjectArbiter.Rec> = emptyList(),
    val holding: Set<Int> = emptySet(),
    private val missed: Int = 0,
) {
    /** 没盖住的那几路录音。 */
    val uncovered: List<InjectArbiter.Rec> get() = observed.filter { it.uid in holding || route?.covers(it) != true }

    /** 每一路都盖住了的应用。同一个应用漏掉一路，对方就可能听到原声，整个应用都不算。 */
    val covered: List<InjectArbiter.Rec> get() {
        val leaky = uncovered.map { it.uid }.toSet()
        return observed.filter { it.uid !in leaky }
    }

    /** 连着几次都读不到，不是刚开始还没读。 */
    val blind: Boolean get() = !listening && missed >= MISSES

    /** 这一代登记成功。声音到没到另算，见 [delivered]。 */
    fun opened(route: InjectRoute) = copy(settled = true, loss = null, route = route, delivery = Delivery.PENDING, holding = emptySet())

    /** 正常关上：用户关的，或者对方录完了。 */
    fun closed() = copy(settled = true, loss = null).unrouted()

    /** 自动接通走完了。没成的话原因已经记下，这里不动它。 */
    fun settle() = copy(settled = true)

    /** Shizuku / Root 现在用不了。[worked] = 以前接通过：那就是断了，不是还没设置。 */
    fun notReady(why: String, worked: Boolean) =
        copy(settled = true, loss = ChannelLoss(if (worked) ChannelFault.UNREACHABLE else ChannelFault.NOT_SET_UP, why)).unrouted()

    /** 去接了，没接上；或者接上之后断了。[raw] 是引擎或通道自己的话。 */
    fun failed(raw: String?): ChannelTrack {
        val said = raw.orEmpty()
        val fault = when {
            said == InputDeadFuse.ENGINE_STARVE_REASON || said == StarveFuse.SWITCH_STUCK_REASON -> ChannelFault.ENGINE
            said == InputDeadFuse.INPUT_DEAD_REASON || said == BluetoothMicGuard.FUSE_REASON -> ChannelFault.MIC
            else -> ChannelFault.FAILED
        }
        return copy(settled = true, loss = ChannelLoss(fault, PlainWords.reason(raw))).unrouted()
    }

    /** 第 [gen] 代断了。说的不是当前这一代就不理。 */
    fun died(gen: Int, raw: String?): ChannelTrack = if (route?.gen == gen) failed(raw) else this

    /** 第 [gen] 代最近有没有写成功。 */
    fun delivered(gen: Int, now: Delivery): ChannelTrack = if (route?.gen == gen) copy(delivery = now) else this

    /**
     * 读到了其他应用的录音情况：[seen] 是此刻开着的每一路录音，[held] 是要缓几秒再接管的应用。
     * 读得到说明 Shizuku / Root 又能用了；接通失败的原因不因此消失，要真接上才算。
     */
    fun read(seen: List<InjectArbiter.Rec> = emptyList(), held: Set<Int> = emptySet()) = copy(
        listening = true,
        missed = 0,
        observed = seen,
        holding = held,
        loss = loss?.takeIf { it.fault != ChannelFault.NOT_SET_UP && it.fault != ChannelFault.UNREACHABLE },
    )

    /**
     * 没读到。偶尔一次是手机忙，连着 [MISSES] 次，之前看到的就不作数了。
     * 通道还开着时只是看不见谁在录音，不算断；通道关着，那就是断了。
     */
    fun unread(why: String): ChannelTrack {
        val times = missed + 1
        if (times < MISSES) return copy(missed = times)
        return unseen().copy(missed = times, loss = loss ?: if (route == null) ChannelLoss(ChannelFault.UNREACHABLE, why) else null)
    }

    /** 不再看谁在录音了：按需接管关了，或者变声停了。 */
    fun unseen() = copy(listening = false, missed = 0, observed = emptyList(), holding = emptySet())

    private fun unrouted() = copy(route = null, delivery = Delivery.PENDING, holding = emptySet())

    companion object {
        const val MISSES = 3
    }
}

internal data class MicFacts(
    val running: Boolean,
    /** 引擎还在启动，或者通道正在打开。 */
    val busy: Boolean,
    val mode: InjectMode,
    /** 其他应用一录音就自动接管。 */
    val onDemand: Boolean,
    val channel: ChannelTrack,
    val mic: MicTrouble? = null,
    val strain: StrainStep? = null,
)

/**
 * 开着变声时，对方到底听不听得见（纯 JVM）。页头、主卡、底栏、灵动岛、通知栏和开发者卡都用这一个结论，
 * 谁也不许自己另算；答不上来（还在启动、还没查清）就返回 null，界面上是灰的，不先报喜。
 *
 * 只有一种情形亮绿：正在录音的应用都被当前这一代通道盖住，而且刚刚真的写进去过声音。
 */
internal object MicCheck {
    /** [label] 给放不下整句的地方用：页头胶囊、开发者卡。 */
    enum class Reach(val tone: WhaleTone, val label: String) {
        SENDING(WhaleTone.OK, "正在送声"),
        /** 还没有应用在录音，或者没法确认送到了。 */
        WAITING(WhaleTone.WARN, "还没送出去"),
        /** 有应用正在录音，录到的是原声。 */
        MISSED(WhaleTone.WARN, "有应用没接上"),
        LISTEN_ONLY(WhaleTone.WARN, "仅本机试听"),
        BROKEN(WhaleTone.DANGER, "对方听不到变声"),
    }

    enum class Fix(val label: String) {
        SETUP("让对方也听到"),
        CONNECT("先接通"),
        SHIZUKU("重连 Shizuku"),
        CHANNEL("重新接通"),
        BLUETOOTH("检查蓝牙麦"),
        RESTART("重新开启变声"),
        MODEL("重载模型"),
        OFFLINE("去文件变声"),
    }

    /** [brief] 给灵动岛和通知栏：人在别的应用里，只看得到这一句，所以每种结论都得有。 */
    data class Verdict(val reach: Reach, val title: String, val detail: String, val fixes: List<Fix> = emptyList(), val brief: String = title)

    /** 只有一个点可以亮的地方亮什么颜色：没查清就是灰的。 */
    fun lamp(reach: Reach?): WhaleTone = reach?.tone ?: WhaleTone.NEUTRAL

    fun judge(facts: MicFacts): Verdict? {
        val channel = facts.channel
        if (!facts.running || facts.busy) return null
        // 引擎停着，后面那些都说不准：送出去的只有安静。
        if (facts.strain != null) return strained(facts.strain, channel.route != null)
        // 麦克风没声音，通道再通对方也听不到，先说它。
        if (facts.mic != null) return micSilent(facts.mic, channel.route != null)
        if (!channel.settled) return null
        val takesOver = facts.mode == InjectMode.SHIZUKU || facts.mode == InjectMode.ROOT
        val loss = channel.loss
        return when {
            !takesOver || loss?.fault == ChannelFault.NOT_SET_UP -> LISTENING
            loss != null -> broken(loss, facts.mode)
            channel.observed.isNotEmpty() -> recording(channel)
            channel.route == null -> if (!facts.onDemand) LISTENING else if (channel.listening) UNCONNECTED else null
            !facts.onDemand -> UNSEEN
            channel.listening -> IDLE
            channel.blind -> UNREADABLE
            else -> null
        }
    }

    /** 有应用在录音：盖住的和没盖住的分开说，点名只点真的盖住的。 */
    private fun recording(channel: ChannelTrack): Verdict? {
        val covered = channel.covered
        val missed = channel.uncovered
        if (missed.isEmpty()) return when (channel.delivery) {
            Delivery.PENDING -> null
            Delivery.FRESH -> names(covered).let {
                Verdict(Reach.SENDING, "正向${it}送声", "变声后的声音正在送进$it。想确认效果，先给自己发一条语音听听。")
            }
            Delivery.STALE -> Verdict(
                Reach.WAITING, "声音没有送过去", "通道开着，但这几秒没有声音送进${names(covered)}。一直这样就重新开启变声。", listOf(Fix.RESTART),
            )
        }
        val lost = missed.filterNot { it.uid !in channel.holding && channel.route?.unsure(it) == true }
        if (lost.isEmpty()) return names(missed).let {
            Verdict(
                Reach.WAITING, "没法确认${it}录到的是不是变声", "它用的录音方式，这条通道不一定盖得住。先给自己发一条语音听听。", brief = "没法确认${it}录到的是不是变声",
            )
        }
        val left = names(lost)
        val why = if (missed.any { it.uid in channel.holding }) {
            "它刚录完又进了通话，要等几秒再接管，免得打断录音。先别说话，等这里变绿。"
        } else {
            "通道还没有盖住它的录音。先别说话，等这里变绿；一直不变就停下录音再录一次。"
        }
        // 双开的两个微信同名：说了一个录到原声，就不再说「微信已接上」。
        val clear = covered.filter { rec -> missed.none { nameOf(it) == nameOf(rec) } }
        val sending = if (clear.isNotEmpty() && channel.delivery == Delivery.FRESH) "，${names(clear)}已接上" else ""
        return Verdict(Reach.MISSED, "${left}录到的是原声", why, brief = "${left}录到的是原声$sending")
    }

    /** 最多点两个名字，叫不出名字的合成一个「其他应用」。 */
    private fun names(recs: List<InjectArbiter.Rec>): String {
        val all = recs.map(::nameOf).distinct()
        return if (all.size <= 2) all.joinToString("和") else "${all.take(2).joinToString("、")}等 ${recs.distinctBy { it.uid }.size} 个应用"
    }

    private fun nameOf(rec: InjectArbiter.Rec): String = AppCaptureTable.row(rec.pkg)?.name ?: "其他应用"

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

    /** 按需接管候着，但一条通道也没开。人还在鲸变里时直接切走，本机试听会停下（[BackgroundMicPolicy]）。 */
    private val UNCONNECTED = Verdict(
        Reach.WAITING, "还没接通其他应用", "现在开口，对方听到的可能是原声。先接通再切应用：直接切走，变声会停下。", listOf(Fix.CONNECT), brief = "还没接通，开口可能是原声",
    )

    private val IDLE = Verdict(
        Reach.WAITING, "通道接好了，还没有应用录音", "去微信或游戏里打开麦克风。这里变绿，才是真的在送声。", brief = "通道已接通，等应用录音",
    )

    private val UNSEEN = Verdict(
        Reach.WAITING, "通道开着，没法确认对方听到什么", "关着按需接管时，看不到哪个应用在录音。先给自己发一条语音听听。", brief = "通道开着，没法确认送到了",
    )

    private val UNREADABLE = Verdict(
        Reach.WAITING, "通道开着，没法确认对方听到什么", "暂时读不到哪个应用在录音。先给自己发一条语音听听。", brief = "通道开着，没法确认送到了",
    )

    private fun strained(step: StrainStep, connected: Boolean): Verdict = when (step) {
        StrainStep.SWITCHING -> Verdict(
            Reach.WAITING, "正在换到省电档", "手机跟不上，要停几秒。" + if (connected) "这几秒对方听到的是安静，不是你的原声。" else "",
            brief = "正在换到省电档，稍等几秒",
        )
        StrainStep.PAUSED -> Verdict(
            Reach.WAITING, "变声已暂停：这部手机跟不上",
            (if (connected) "对方现在什么也听不到，也听不到你的原声；点「停止变声」就换回原来的麦克风。" else "") +
                if (OfflineConvertFeature.ENTRY_VISIBLE) "可以改用「文件变声」：先录好再慢慢转，不会断。" else "",
            if (OfflineConvertFeature.ENTRY_VISIBLE) listOf(Fix.OFFLINE, Fix.RESTART) else listOf(Fix.RESTART),
            brief = "手机跟不上，变声已暂停",
        )
    }

    private fun micSilent(mic: MicTrouble, connected: Boolean): Verdict {
        val now = if (connected) "对方现在听不到你。" else ""
        return when (mic) {
            MicTrouble.BLUETOOTH -> Verdict(
                Reach.BROKEN, "麦克风没有声音", "可能被蓝牙设备占着，断开它，或关掉它的通话音频。$now", listOf(Fix.BLUETOOTH, Fix.RESTART),
            )
            MicTrouble.SILENT -> Verdict(
                Reach.BROKEN, "麦克风没有声音", "可能正被别的应用占用，或者在控制中心里被关掉了。$now", listOf(Fix.RESTART),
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
