/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.ArchivePathSafety
import com.rvc.app.PlainWords
import com.rvc.app.RoleInfo
import com.rvc.app.RoleManager
import com.rvc.app.UnseenText
import com.rvc.app.nativeengine.FaissIvfIndex
import com.rvc.app.nativeengine.GeneratorOutputRate
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/** 模型的两档：一次算 35 帧，或者 55 帧。 */
internal enum class BlendTier(val suffix: String, val key: String, val frames: Int) {
    STD(PthInstall.suffixes[0], "generator", GeneratorOutputRate.STD_FRAMES), B50(PthInstall.suffixes[1], "generator_b50", GeneratorOutputRate.B50_FRAMES)
}

/** 调色要用的一个音色，从它的文件夹里读出来的。 */
internal class BlendVoice private constructor(
    val name: String, val dir: File, val passport: ModelPassport, val generators: Map<BlendTier, File>, val index: File?,
    /** 哪一档输出多少赫兹；以前装的没写明。 */
    val rates: Map<BlendTier, Int>,
) {
    companion object {
        fun open(role: RoleInfo): BlendVoice {
            val passport = role.passport ?: throw BlendRefused("「${role.name}」是旧格式的音色，重新导入一次才能调色")
            return try {
                val manifest = RoleManager.readBoundedManifest(File(role.dir, "manifest.json"))
                fun named(key: String) = manifest.optString(key).takeIf { it.isNotBlank() }?.let { ArchivePathSafety.resolveContained(role.dir, ArchivePathSafety.validateRelativePath(it)) }?.takeIf { it.isFile }
                val generators = BlendTier.entries.mapNotNull { tier -> named(tier.key)?.let { tier to it } }.toMap()
                if (generators.isEmpty()) throw BlendRefused("「${role.name}」缺了模型文件，重新导入一次才能调色")
                val declared = manifest.optJSONObject("output_sr")
                BlendVoice(
                    role.name, role.dir, passport, generators, named("index").takeIf { passport.indexVectors > 0 },
                    generators.mapNotNull { (tier, file) -> declared?.optInt(file.name)?.takeIf { it > 0 }?.let { tier to it } }.toMap(),
                )
            } catch (refused: BlendRefused) {
                throw refused
            } catch (e: Exception) {
                PlainWords.keepOriginal("「${role.name}」读不出来：${e.message}")
                throw BlendRefused("「${role.name}」的文件读不出来，重新导入一次再试")
            }
        }
    }
}

/** 调好的音色。 */
internal data class BlendMade(
    val id: String, val name: String, val recipe: BlendRecipe, val sampleRate: Int, val hasIndex: Boolean, val hasFastDecoder: Boolean, val tookMs: Long,
    /** 调好了，但要留意的。 */
    val notes: List<String> = emptyList(),
)

/**
 * T-239：拿几个装好的音色按比例调出一个新的（纯 JVM）。调出来的和导入的一样，是个普通的音色，原来那几个一个字节都不动。
 *
 * 全在暂存文件夹里做，[probe] 真的跑过一遍、声音正常才登记；中途取消或者没做成，暂存的整个删掉。
 * 要读写几十上百 MB，不在主线程上叫；和变声、转换抢不抢，由调用方先占好租约。
 */
internal class VoiceBlender(
    private val filesDir: File,
    /** 拿调好的模型真的算一小段，第二个参数是特征维度。 */
    private val probe: (File, Int) -> ModelCheck.DryRun,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** 调用方盯着的那几样。 */
    interface Watch {
        /** 说停就停，随时问。 */
        fun stopped(): Boolean = false
        fun step(stage: String, percent: Int) {}
        /** 马上要登记了。不让登记就抛异常。 */
        fun registering() {}
        /** 往暂存文件夹里放一张头像；放不成不要紧。 */
        fun paint(staged: File) {}
    }

    /** [asked] 是选的音色和各自的份额；[taken] 是列表里已经有的名字。调不成抛 [BlendRefused]，取消了抛 [PthImportCancelled]。 */
    fun make(asked: List<Pair<RoleInfo, Double>>, name: String, includeIndex: Boolean, taken: Set<String>, watch: Watch): BlendMade {
        val began = clock()
        fun go(stage: String, percent: Int) {
            if (watch.stopped()) throw PthImportCancelled()
            watch.step(stage, percent)
        }
        val recipe = BlendRecipe.of(asked.map { (role, weight) -> BlendPart(role.modelId, role.name, weight) })
        val title = title(name, taken)
        val vid = ArchivePathSafety.validateModelId(PthConvert.cleanVoiceId("$title.pth"))
        go(CHECKING, 1)
        val voices = asked.map { BlendVoice.open(it.first) }
        for (voice in voices.drop(1)) BlendRecipe.mismatch(voices.first().passport, voice.passport)?.let { throw BlendRefused("「${voice.name}」调不进来：$it") }
        val passport = voices.first().passport
        val shares = recipe.parts.map { it.share }.toDoubleArray()
        // 大家都有的档位才做；凑不出一个共同的，就做其中一档，缺这一档的拿另一档的权重。
        val tiers = BlendTier.entries.filter { tier -> voices.all { tier in it.generators } }.ifEmpty { listOf(BlendTier.entries.first { tier -> voices.any { tier in it.generators } }) }
        val roles = RoleManager.rolesDir(filesDir)
        val need = 2 * (voices.maxOf { voice -> voice.generators.values.maxOf(File::length) } * tiers.size + voices.maxOf { File(it.dir, FastDecoder.FILE).length() })
        if (roles.usableSpace < need) throw BlendRefused("手机存储空间不够，调色需要约 ${need / 1024 / 1024} MB")
        val staged = File(roles, "${PthInstall.STAGE_PREFIX}$vid-${clock()}")
        if (!staged.mkdirs()) throw IOException("无法创建暂存目录")
        try {
            val made = LinkedHashMap<BlendTier, File>()
            val rates = LinkedHashMap<String, Int>()
            var voiceMark: ByteArray? = null
            var shift: FloatArray? = null
            tiers.forEachIndexed { t, tier ->
                fun percent(done: Float) = 3 + ((t + done) * GRAPHS / tiers.size).toInt()
                val lead = voices.indexOfFirst { tier in it.generators }
                val order = listOf(lead) + (voices.indices - lead)
                val graph = GraphBlend(
                    order.map { voices[it].generators[tier] ?: voices[it].generators.values.first() },
                    DoubleArray(order.size) { shares[order[it]] }, order.map { tier in voices[it].generators },
                )
                val file = File(staged, vid + tier.suffix)
                FileOutputStream(file).use { raw ->
                    raw.buffered(1 shl 18).let { out -> graph.write(out) { done -> go(MIXING, percent(0.8f * done)) }; out.flush() }
                    raw.fd.sync()
                }
                go(TRYING, percent(0.8f))
                rates[file.name] = tried(file, passport.features, tier, voices)
                made[tier] = file
                // 两档的权重是同一套，认音色的摘要也该一样；不一样就不配快速声码器。
                voiceMark = graph.voice?.takeIf { t == 0 || it.contentEquals(voiceMark) }
                if (t == 0) shift = graph.speakerShift()
            }
            go(FAST, 3 + GRAPHS)
            val fast = fastDecoder(voices, shares, voiceMark, shift, staged) { go(FAST, 3 + GRAPHS) }
            val notes = ArrayList<String>()
            var indexNote: String? = null
            val index = if (!includeIndex || voices.all { it.index == null }) null else try {
                go(SEARCHING, 85)
                index(voices, shares, passport.features, staged) { go(SEARCHING, 88) }
            } catch (stop: CancellationException) {
                throw stop
            } catch (e: Exception) {
                PlainWords.keepOriginal("调色时索引没合成：${e.message}")
                File(staged, IndexConvert.FILE_NAME).delete()
                indexNote = "几个音色的索引没能合到一起"
                notes += "$indexNote，音色度和辅音保护对它不起作用"
                null
            }
            go(SAVING, 95)
            // 头像画不成不要紧，说停就要停。
            runCatching { watch.paint(staged) }.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            if (watch.stopped()) throw PthImportCancelled()
            watch.registering()
            val info = PthImport.Info(
                passport.version, passport.sampleRate, f0 = if (passport.pitched) 1 else 0, upsample = emptyList(), vocoder = passport.vocoder,
                embedder = voices.mapNotNull { it.passport.embedder }.distinct().singleOrNull(), trained = 1,
            )
            val done = RoleManager.registerImportedRoleDetailed(
                filesDir, vid, made[BlendTier.STD], made[BlendTier.B50], index, passport.sampleRate, passport.version, allowSingleTier = true,
                outputSampleRates = rates, info = info, indexNote = indexNote, recipe = recipe, title = title,
            )
            return BlendMade(done.id, title, recipe, passport.sampleRate, index != null, fast, clock() - began, notes)
        } finally {
            // 登记成功的话，暂存文件夹已经整个搬走了。
            staged.deleteRecursively()
        }
    }

    /** 真的算一小段。返回输出采样率，和原来那几个说的不一样就不要。 */
    private fun tried(file: File, features: Int, tier: BlendTier, voices: List<BlendVoice>): Int {
        val run = probe(file, features)
        val rate = if (run.problem == null) GeneratorOutputRate.fromOutputLength(run.audioLength, tier.frames) else null
        if (rate == null || voices.any { (it.rates[tier] ?: rate) != rate }) {
            PlainWords.keepOriginal("调出来的模型校验失败：${run.problem ?: "输出长度 ${run.audioLength}"}")
            throw BlendRefused("调出来的声音不正常，没有装上。换个比例，或者换几个音色再试")
        }
        return rate
    }

    /** 每一个都有能用的快速声码器才做得出来；做不出来也不要紧，照常用 8 位模型，留一句原因给诊断报告看。 */
    private fun fastDecoder(voices: List<BlendVoice>, shares: DoubleArray, mark: ByteArray?, shift: FloatArray?, staged: File, step: () -> Unit): Boolean {
        val file = File(staged, FastDecoder.FILE)
        val why: String = try {
            val packs = voices.map { voice ->
                val pack = FastDecoder.find(voice.dir).pack ?: throw DecoderPack.Unfit("「${voice.name}」没有快速声码器，调出来的也就没有")
                val own = InitializerDigests.read(voice.generators.values.first(), setOf(VOICE))[VOICE]
                if (own != pack.voice) throw DecoderPack.Unfit("「${voice.name}」的快速声码器和它的模型不是一对")
                step()
                pack
            }
            if (mark == null || shift == null) throw DecoderPack.Unfit("模型里没有快速声码器要用的权重")
            DecoderPack.blend(packs, shares, mark, shift, file, step)
            FastDecoder.find(staged).reason ?: return true
        } catch (unfit: DecoderPack.Unfit) {
            unfit.message ?: "几份权重对不上"
        } catch (e: IOException) {
            "文件没能写进手机"
        }
        file.delete()
        runCatching { File(staged, FastDecoder.NOTE).writeText(why) }
        return false
    }

    private fun index(voices: List<BlendVoice>, shares: DoubleArray, features: Int, staged: File, step: () -> Unit): File {
        val out = File(staged, IndexConvert.FILE_NAME)
        val sources = voices.mapIndexedNotNull { i, voice -> voice.index?.let { IndexBlend.Source(it, shares[i]) } }
        val only = sources.singleOrNull()?.file
        if (only != null && FaissIvfIndex.vectorCount(only) <= IndexBlend.MOST) {
            only.copyTo(out)
            IndexConvert.proven(out, features)
            return out
        }
        IndexBlend.write(sources, features, out, step = step)
        step()
        IndexConvert.settle(out, features)
        return out
    }

    companion object {
        const val MOST_NAME = 32
        private const val VOICE = "n.${DecoderPack.VOICE_WEIGHT}"
        /** 调模型这一段占进度条的多少。 */
        private const val GRAPHS = 65
        private const val CHECKING = "正在核对这几个音色"
        private const val MIXING = "正在调和音色"
        private const val TRYING = "正在试着唱一小段"
        private const val FAST = "正在调快速声码器"
        private const val SEARCHING = "正在合成索引"
        private const val SAVING = "正在装进音色库"

        /** 名字里不能有换行这类看不见的字符；列表里已经有的，后面加个数。 */
        fun title(said: String, taken: Set<String>): String {
            val name = said.trim()
            if (UnseenText.blank(name) || name.codePointCount(0, name.length) > MOST_NAME) throw BlendRefused("名字要有 1 到 $MOST_NAME 个字")
            if (UnseenText.inside(name)) throw BlendRefused("名字里不能有换行这类看不见的字符")
            if (name !in taken) return name
            return generateSequence(2) { it + 1 }.map { "$name $it" }.first { it !in taken }
        }
    }
}
