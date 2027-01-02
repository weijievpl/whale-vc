/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.mcp

import com.rvc.app.DenoiseLevel
import com.rvc.app.EarbackState
import com.rvc.app.EchidnaRack
import com.rvc.app.EchidnaRackPresets
import com.rvc.app.EngineMode
import com.rvc.app.audio.RecipeReach
import com.rvc.app.audio.RoleRange
import com.rvc.app.audio.Tuning
import com.rvc.app.audio.VitalityLook
import com.rvc.app.audio.VitalityPreset
import com.rvc.app.nativeengine.F0Core
import com.rvc.app.nativeengine.LiveVoiceParams
import com.rvc.app.nativeengine.StreamEarMode
import com.rvc.app.pthimport.BlendRecipe
import com.rvc.app.rack.RackPreset
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** 现在选着的音色。 */
internal data class PhoneVoice(val id: String, val name: String, val pitched: Boolean, val indexed: Boolean)

/** 这一刻的鲸变，一次读全，前后对得上。 */
internal data class PhoneNow(
    val voice: PhoneVoice?,
    val engine: EngineMode,
    /** 上次没能开始的原因。 */
    val trouble: String?,
    /** 送进别的应用走哪条路、送上没有。 */
    val channel: String,
    val sending: Boolean,
    val earback: EarbackState,
    val earbackVolume: Int,
    /** 用户点名的音高算法；null = 自动。 */
    val f0: F0Core?,
    /** 正在变声时真正在用的那个。 */
    val f0InUse: String?,
    val ear: StreamEarMode,
    val earReady: Boolean,
    val tuning: Tuning,
    val vitality: VitalityLook,
    val reach: RecipeReach,
    /** 鲸变的界面此刻在屏幕上。 */
    val inFront: Boolean,
    val microphone: Boolean,
)

/** 装着的一个音色。 */
internal data class PhoneShelfItem(
    val voice: PhoneVoice,
    val sampleRate: Int?,
    /** 参考音高；null = 还没有能用的。 */
    val referenceHz: Float?,
    val referenceFrom: String?,
    /** 为什么用不了；null = 能用。 */
    val trouble: String?,
    /** 调色调出来的：用了哪几个、各占多少。 */
    val blend: BlendRecipe? = null,
)

/** 拿哪几个音色调、各给多大的份额。 */
internal data class PhoneBlend(val sources: List<Pair<String, Double>>, val name: String, val includeIndex: Boolean)

/** 某个音色的一整套，用不用着都读得到。 */
internal data class PhoneRole(
    val voice: PhoneVoice,
    val tuning: Tuning,
    /** 关掉免夹嗓以后的样子。 */
    val bare: Tuning,
    val reach: RecipeReach,
    /** 为什么用不了；null = 能用。 */
    val trouble: String?,
)

/** 试变声要的东西，一次备齐；之后手机上怎么动都不影响它。 */
internal class PhoneOrder(val name: String, val dir: File, val voice: LiveVoiceParams, val rack: EchidnaRack.Params, val range: RoleRange?, val denoise: DenoiseLevel)

/** 变好了。[failedBlocks] 是没算出来、补成静音的段数；[reused] 是说接着用了上一次的模型，没有重新加载；[denoised] 是实际用上的那一档降噪。 */
internal class PhoneTake(val file: File, val failedBlocks: Int, val denoised: DenoiseLevel, val reused: Boolean = false, val tookMs: Long = 0L)

/**
 * 鲸变这一头（纯接口，单测里换成假的）。读写都走界面在用的同一份状态，没有第二份。
 * 除了标着「不在主线程上叫」的，都只在主线程上叫。返回字符串的，是没照办的原因；null = 照办了。
 */
internal interface McpPhone {
    fun now(): PhoneNow

    fun wearVoice(id: String): String?
    fun tune(next: Tuning, pitchPicked: Boolean)
    fun vitality(preset: VitalityPreset?)
    fun vitality(strength: Int)

    fun rack(preset: RackPreset)
    fun rack(change: (EchidnaRack.Params) -> EchidnaRack.Params)
    fun scene(preset: EchidnaRackPresets.Preset)
    fun recipe(code: String): String?

    /** 开始或停止变声。只是下了令，不等它做完。 */
    fun run(on: Boolean): String?
    fun earback(on: Boolean): String?
    fun earbackVolume(percent: Int)
    fun f0(core: F0Core?): String?
    fun streamEar(on: Boolean): String?

    /** 要读音色目录，不在主线程上叫。 */
    fun shelf(): List<PhoneShelfItem>

    /** 手机里有哪几个音高算法的模型。要翻文件，不在主线程上叫。 */
    fun f0OnHand(): Set<F0Core>

    /** 擦过隐私的诊断报告。要问系统服务，不在主线程上叫。 */
    fun report(): String

    /** 报告里最常看的几个数。不在主线程上叫。 */
    fun gist(): Map<String, Any?>

    /** null = 现在选着的。没有这个音色返回 null。 */
    fun role(id: String?): PhoneRole?

    /** 把 [id] 整套换成 [next]，不用切过去。 */
    fun wearOn(id: String, next: Tuning): String?

    /** 改名字，列表刷新好了才回来。返回没改成的原因。要写文件，不在主线程上叫。 */
    fun rename(id: String, name: String): String?

    /** 换头像，[picture] 是一整张图片；裁方、压缩、让页面跟着换都在这一步。返回没换成的原因。要解码，不在主线程上叫。 */
    fun dress(id: String, picture: ByteArray): String?

    /** 去掉头像，本来就没有返回 false，动不了的返回 null。不在主线程上叫。 */
    fun undress(id: String): Boolean?

    /**
     * 真的下载、转换、装上，做完才回来；和用户自己点导入是同一条路、同一把锁。被别的事占着、中途取消、没装上都抛 [McpNo]。
     * 不在主线程上叫。
     */
    fun install(ask: PhoneImport, cancel: AtomicBoolean, step: (OpPhase, String, Int) -> Unit): PhoneInstalled

    /** 真的调一个新音色、装上，做完才回来；和用户自己在调色盘上点的是同一条路。做不成抛 [McpNo]。不在主线程上叫。 */
    fun blend(ask: PhoneBlend, cancel: AtomicBoolean, step: (OpPhase, String, Int) -> Unit): PhoneInstalled

    /** 手机上录过的音高统计，只有几个数；没录过是 null。 */
    fun baseline(): Map<String, Any?>?
    /** [denoise] 不写就是实时变声现在选的那一档。 */
    fun order(id: String, tuning: Tuning, denoise: DenoiseLevel? = null): PhoneOrder

    /** 声音这一路正被谁占着。哪条线程都能叫。 */
    fun busy(): PhoneBusy? = PhoneBusy.now()

    /** 真的变一遍，结果放进 [into]。被别的事占着、中途取消、没做成都抛 [McpNo]。要跑模型，不在主线程上叫。 */
    fun convert(order: PhoneOrder, clip: File, into: File, cancel: AtomicBoolean, progress: (stage: String, done: Float) -> Unit): PhoneTake
}

/** 急停以后的样子。 */
internal data class PhoneHalt(val silent: Boolean, val sending: Boolean, val earback: Boolean)

/** 怎么找到鲸变这一头。都在处理请求的那条线程上叫。 */
internal interface McpDesk {
    val version: String
    val build: Int
    val room: McpRoom

    /** 轮到主线程时做 [work]，做完才回来。界面不在、或者太久没轮到，抛 [McpNo]；没轮到的就作废，不会晚些时候又冒出来。 */
    fun <T> onMain(work: (McpPhone) -> T): T

    /** 就在这条线程上做。 */
    fun <T> aside(work: (McpPhone) -> T): T

    /** 停声音、关耳返、关通道，界面在不在都管用。等到声音真的停了，或者等到头了才回来。 */
    fun halt(): PhoneHalt
}

/** 没照办。[code] 给程序认，[message] 给人和 AI 看。 */
internal class McpNo(val code: String, message: String, val more: Map<String, Any?> = emptyMap()) : Exception(message) {
    val say: String = message

    companion object {
        const val ARGUMENT = "invalid_argument"
        const val DENIED = "permission_denied"
        const val BUSY = "busy"
        const val MISSING = "not_found"
        const val CANNOT = "unsupported"
        const val AWAY = "app_not_ready"
        const val CLOSED = "disconnected"
        const val BROKE = "internal_error"
    }
}
