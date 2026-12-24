/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import ai.onnxruntime.OrtEnvironment
import android.content.Context
import com.rvc.app.nativeengine.GeneratorOutputRate
import com.rvc.app.nativeengine.StreamQdqRole
import java.io.File
import java.io.InputStream
import java.nio.file.Files

/** 给已安装角色的一张基础 QDQ 图生成附图所需的全部身份。 */
internal data class Tail19Target(val baseSha256: String, val emb: Int, val outputHz: Int)

/**
 * T-116：生成一张末级 19 层 FP32 附图的事务（纯 JVM，可单测）。
 * 已有合格附图直接复用；否则在独立临时目录里构图 → 干跑验收 → 原子发布，任何一步失败或取消都不留残留、不动角色包。
 */
internal object Tail19Build {
    /** 原因可以直接给用户看的拒绝。 */
    class Refused(message: String) : IllegalArgumentException(message)

    fun publish(
        root: File,
        target: Tail19Target,
        key: RecipeKey,
        checkpoint: () -> Unit,
        build: (File) -> Unit,
        dryRun: (File) -> ModelCheck.DryRun,
    ): GeneratorAsset {
        VoiceVariants.resolve(root, target.baseSha256, key, target.emb, target.outputHz, hasPh0 = false)?.let { return it }
        return VoiceVariants.withStaging(root) { staging ->
            val graph = File(staging, VoiceVariants.GRAPH_NAME)
            checkpoint()
            build(graph)
            checkpoint()
            dryRun(graph).problem?.let { throw Refused("附图验收没通过：$it") }
            checkpoint()
            VoiceVariants.publish(
                root,
                GeneratorAsset(graph, sha256Of(graph), target.baseSha256, key, target.emb, target.outputHz, hasPh0 = false),
            )
        }
    }

    fun userMessage(e: Exception): String =
        if (e is Refused) e.message.orEmpty() else PthImportErrors.userMessage(e).replace("导入失败", "生成失败")
}

/**
 * T-116：端上入口——用原 .pth 给已安装的四级模板角色生成「实时末级 19 层 FP32」附图。
 * 只读角色包，不改也不重导；角色装了几张基础图（标准 / 省电）就各生成一张。必须在 IO 线程调用。
 */
internal object Tail19Convert {
    /** 拒绝抛 [Tail19Build.Refused]，取消抛 [PthImportCancelled]。 */
    fun run(
        ctx: Context,
        roleDir: File,
        openSource: () -> InputStream?,
        progress: (String, Int) -> Unit,
        isCancelled: () -> Boolean,
    ): List<GeneratorAsset> {
        val app = ctx.applicationContext
        fun checkpoint() {
            if (isCancelled()) throw PthImportCancelled()
            if (!roleDir.isDirectory) throw Tail19Build.Refused("这个音色已被删除，已停止生成")
        }
        fun step(stage: String, pct: Int) {
            checkpoint()
            progress(stage, pct)
        }
        val role = StreamQdqRole.open(roleDir)
        val base = Tail19Kit.baseOf(role.version, role.sr)
        Tail19Kit.unsupportedReason(base)?.let { throw Tail19Build.Refused(it) }
        val work = Files.createTempDirectory(app.cacheDir.toPath(), "tail19-").toFile()
        try {
            step("正在读取 .pth…", 3)
            val inPth = File(work, "in.pth")
            PthConvert.stageWithDigest(inPth) { out ->
                openSource()?.use { input -> PthConvert.copyCancellable(input, out, isCancelled); true } ?: false
            } ?: throw Tail19Build.Refused("无法读取所选文件")
            if (!PthConvert.hasDiskHeadroom(app, inPth.length(), 3)) {
                throw Tail19Build.Refused("存储空间不足：生成附图需要约 ${inPth.length() * 3 / 1024 / 1024} MB 可用空间")
            }
            return PthImport.openPth(inPth).use { pth ->
                val info = PthImport.info(pth)
                PthConvert.checkAdmissible(info)?.let { throw Tail19Build.Refused(it) }
                Tail19Kit.unsupportedVocoder(info.vocoder)?.let { throw Tail19Build.Refused(it) }
                val source = TemplateFit.base(info.version, info.sr)
                if (source != base) throw Tail19Build.Refused("所选文件是 $source 模型，这个音色是 $base，不是同一份")
                step("正在准备转换模板…", 6)
                val kit = PthTemplateKit.extractNeeded(app, base, File(work, "kit")) ?: throw Tail19Build.Refused(PthImportErrors.ERR_TEMPLATE_MISSING)
                val estimate = PthImport.estimatePeak(inPth, kit.plan("std").readText())
                if (estimate != null && estimate > Runtime.getRuntime().maxMemory() * 3 / 4) throw Tail19Build.Refused(PthImportErrors.ERR_TOO_LARGE)
                val cal = PthImport.readCal(kit.calBin, role.embHint)
                val env = OrtEnvironment.getEnvironment()
                val threads = (Runtime.getRuntime().availableProcessors() * 3 / 4).coerceIn(2, 6)
                val generators = role.generators()
                generators.mapIndexed { i, generator ->
                    val frames = role.generatorFrames(generator)
                    val tier = if (frames == GeneratorOutputRate.B50_FRAMES) "b50" else "std"
                    val label = if (generators.size > 1) "末级 FP32 附图 (${i + 1}/${generators.size})" else "末级 FP32 附图"
                    fun pct(fraction: Float) = (10 + 88 * (i + fraction.coerceIn(0f, 1f)) / generators.size).toInt()
                    step("$label：核对原权重", pct(0f))
                    val template = Tail19Kit.derive(base, frames, kit.plan(tier).readText(), kit.tplQdq(tier).readBytes())
                    SourceMatch.firstMismatch(generator, template.sourcePlan) { sink ->
                        PthImport.weightsToSink(pth, template.sourcePlan) { name, data, dims -> checkpoint(); sink.onWeight(name, data, dims) }
                    }?.let { throw Tail19Build.Refused("所选 .pth 与这个音色的权重对不上，请选当初导入它的那个文件") }
                    val outputHz = role.recordedOutputRate(generator)
                        ?: GeneratorOutputRate.fromOutputLength(ModelCheck.dryRunQdqDetailed(env, generator, role.embHint).audioLength, frames)
                        ?: throw Tail19Build.Refused("无法判定这个音色的输出采样率，不能生成附图")
                    val target = Tail19Target(
                        role.generatorSha256(generator) ?: throw Tail19Build.Refused("这个音色缺少校验信息，不能生成附图"), role.embHint, outputHz,
                    )
                    Tail19Build.publish(
                        VoiceVariants.root(app.filesDir), target, template.key, ::checkpoint,
                        build = { out ->
                            val tplQdq = File(work, "tail19_$tier.onnx").apply { writeBytes(template.graph) }
                            PthImport.build(
                                env, template.plan, { sink -> PthImport.weightsToSink(pth, template.plan, sink) },
                                kit.tplF32(tier), tplQdq, cal, role.embHint, File(work, "tmp_f32.onnx"), out, threads,
                            ) { stage, fraction -> step("$label：$stage", pct(0.1f + 0.8f * fraction)) }
                        },
                        dryRun = { out ->
                            step("$label：干跑验收", pct(0.95f))
                            ModelCheck.dryRunVariant(env, out, role.embHint, frames, outputHz, hasPh0 = false)
                        },
                    )
                }
            }
        } finally {
            runCatching { work.deleteRecursively() }
        }
    }
}
