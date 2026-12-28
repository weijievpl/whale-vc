/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import com.rvc.app.pthimport.GeneratorAsset
import com.rvc.app.pthimport.ModelCheck
import com.rvc.app.pthimport.Precision
import com.rvc.app.pthimport.Tail19Kit
import com.rvc.app.pthimport.VoiceVariants
import java.io.File
import java.io.InputStream

/** 路由候选的种类：决定状态文案里怎么称呼它、退回的是什么（[fallback] 直接接在「改用」后面）。 */
enum class CandidateKind(val label: String, val fallback: String) {
    NPU("NPU", " CPU"),
    TAIL19("末级 FP32", "标准 QDQ"),
    FAST("快速声码器", "原来的 8 位模型"),
}

/** 当前音色能不能用「高精度实验」（末级 19 层 FP32）。 */
sealed class Tail19Status {
    object Checking : Tail19Status()
    object NoRole : Tail19Status()
    /** 五级模板等没有配方的角色。 */
    data class Unsupported(val reason: String) : Tail19Status()
    /** 可以生成，但当前档位还没有已验收的附图。 */
    object Missing : Tail19Status()
    object Ready : Tail19Status()
}

/** T-116：实时末级 19 层 FP32 的附图查找与准入（纯 JVM）。基础 QDQ 永远单独常驻，这里只决定候选能不能用。 */
internal object LiveTail19 {
    data class Found(val asset: GeneratorAsset?, val reason: String)

    /** [outputHz] 传引擎实测的输出率；只查状态时可为空，按 manifest 记录或模板的 48k 核对。 */
    fun find(
        filesDir: File,
        role: StreamQdqRole,
        base: File,
        tierFrames: Int,
        phaseLock: Boolean,
        outputHz: Int? = null,
        openKit: () -> InputStream,
    ): Found {
        val template = Tail19Kit.baseOf(role.version, role.sr)
        Tail19Kit.unsupportedReason(template)?.let { return Found(null, it) }
        val sha = role.generatorSha256(base) ?: return Found(null, "基础图没有校验信息")
        val frames = role.generatorFrames(base)
        val key = Tail19Kit.keyFor(template, frames, openKit) ?: return Found(null, "安装包里没有对应模板")
        val hz = outputHz ?: role.recordedOutputRate(base) ?: TEMPLATE_OUTPUT_HZ
        val asset = VoiceVariants.resolve(VoiceVariants.root(filesDir), sha, key, role.embHint, hz, hasPh0 = false)
            ?: return Found(null, "本角色还没有末级 FP32 附图")
        val selection = GeneratorSelection.resolveForUse(
            base, sha, frames, tierFrames, role.embHint, phaseLock,
            GeneratorPurpose.LIVE, Precision.LIVE_TAIL19, NativeEngineConfig.BackendPreference.ORT, asset,
        )
        return Found(selection.candidate, selection.reason.removeSuffix("，使用基础 QDQ"))
    }

    fun status(filesDir: File, roleDir: File?, tier: NativeEngineConfig.Tier, openKit: () -> InputStream): Tail19Status {
        val role = StreamQdqRole.open(roleDir ?: return Tail19Status.NoRole)
        Tail19Kit.unsupportedReason(Tail19Kit.baseOf(role.version, role.sr))?.let { return Tail19Status.Unsupported(it) }
        val found = find(filesDir, role, role.generatorFor(tier), tier.len, phaseLock = true, openKit = openKit)
        return if (found.asset != null) Tail19Status.Ready else Tail19Status.Missing
    }

    /** 准入：和基础图同一相位接口、浊音探针输出合格、单次推理不超过一个块长。不准入返回原因。 */
    fun rejectReason(probe: ModelCheck.DryRun, runMs: Long, blockMs: Int, phaseLocked: Boolean, basePhaseLocked: Boolean): String? = when {
        phaseLocked != basePhaseLocked -> "相位接口与基础图不一致"
        probe.problem != null -> probe.problem
        runMs > blockMs -> "单次推理 $runMs ms，超过块长 $blockMs ms"
        else -> null
    }

    /** pthkit 模板图尾一律输出 48k。 */
    private const val TEMPLATE_OUTPUT_HZ = 48_000
}

/** T-116：「高精度实验」（实时末级 19 层 FP32）开关的规则与文案（纯 JVM）。 */
object LivePrecisionPolicy {
    const val KEY = "live_tail19_fp32"
    const val TITLE = "高精度实验（末级 FP32）"
    /** 不支持的原因不止一种（结构不同、读取失败），这里只说结果；具体原因看诊断报告。 */
    private const val UNSUPPORTED = "这个音色用不了高精度实验，继续用标准精度"

    /** 开了 NPU 时不参与：两种实验不叠加。 */
    fun requested(enabled: Boolean, backend: NativeEngineConfig.BackendPreference): Precision =
        if (enabled && backend == NativeEngineConfig.BackendPreference.ORT) Precision.LIVE_TAIL19 else Precision.QDQ

    /** 现在不能打开的原因；能打开返回 null。关闭永远允许。 */
    fun refuseEnable(npuOn: Boolean, status: Tail19Status): String? = when {
        npuOn -> "请先关掉 NPU 加速，再打开高精度实验"
        status is Tail19Status.Ready -> null
        status is Tail19Status.Unsupported -> UNSUPPORTED
        status is Tail19Status.Missing -> "当前音色还没有高精度文件，请先到音色页长按它，用原来的 .pth 生成"
        status is Tail19Status.NoRole -> "请先选一个音色"
        else -> "正在检查当前音色，请稍后再试"
    }

    fun subtitle(enabled: Boolean, npuOn: Boolean, status: Tail19Status): String {
        val state = when (status) {
            Tail19Status.Checking -> "正在检查当前音色"
            Tail19Status.NoRole -> "还没有选音色"
            is Tail19Status.Unsupported -> UNSUPPORTED
            Tail19Status.Missing -> "当前音色没有高精度文件，使用标准精度"
            Tail19Status.Ready -> if (enabled) "当前音色可用，下次开启变声生效；跟不上时自动退回标准精度" else "当前音色的高精度文件已备好，默认关"
        }
        return if (enabled && npuOn) "NPU 加速开着，这一项不生效" else state
    }

    /** 报告头里的精度：只写实际在用的；请求了但没用上时写明原因。 */
    fun describe(requested: Precision, inUse: Precision, note: String?): String = when {
        requested != Precision.LIVE_TAIL19 -> requested.name
        inUse == Precision.LIVE_TAIL19 -> "LIVE_TAIL19（末级 19 层 FP32 实验，生效中）"
        else -> "QDQ（末级 FP32 实验未生效：${note ?: "未启用"}）"
    }
}
