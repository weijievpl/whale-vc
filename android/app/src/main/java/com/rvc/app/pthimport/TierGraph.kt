/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import ai.onnxruntime.OrtEnvironment
import android.content.Context
import com.rvc.app.RoleManager
import com.rvc.app.RvcDiagnostics
import com.rvc.app.nativeengine.GeneratorOutputRate
import com.rvc.app.nativeengine.NativeEngineConfig
import com.rvc.app.nativeengine.StreamQdqRole
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * T-133：换档位不用重新导入。标准档和高级档用 35 帧的生成器图，省电档和高音质档用 55 帧的，导入时只按当时的档位转了一张；
 * 缺的那张在第一次用到时从已有的这张补出来，几秒钟的事，不需要原来的 .pth。
 *
 * 在手机上转换的图就是「模板 + 这个音色自己的权重」首尾相接（见 [PthImport.finish]）。两种帧数的权重清单完全一样，
 * 模板也只差切片起点和全 1 掩码，所以把开头那段模板换掉、后面原样接上，得到的就是另一张图。
 * 激活的缩放沿用原来那张的校准值：校准用的是同一份语料，只差取最后多少帧。
 */
internal object TierGraph {
    /** 补不出来，也没有别的图能顶上；原因可以直接给用户看。 */
    class Refused(message: String) : IllegalStateException(message)

    const val PROGRESS = "正在准备这一档要用的模型，只需一次…"

    /** 开始变声时还要在旁边写相位锁定的改写版和优化后的缓存，加上这张图自己，一共三份。 */
    private const val COPIES = 3
    private val lock = Any()

    /** 有没有正好对得上这一档的图。 */
    fun has(role: StreamQdqRole, tier: NativeEngineConfig.Tier): Boolean =
        role.generators().any { role.generatorFrames(it) == tier.len }

    /**
     * 缺 [tier] 要用的图就补上，返回补好以后的角色。补不出来时原样返回：原来那张帧数更多的话照样能用，不够就由档位预检
     * 说明原因。只有存储空间不足单独抛 [Refused]，因为重新导入也解决不了。要读写整个模型，须在后台线程调用。
     */
    fun ensure(context: Context, role: StreamQdqRole, tier: NativeEngineConfig.Tier): StreamQdqRole {
        if (has(role, tier)) return role
        val app = context.applicationContext
        return try {
            synchronized(lock) {
                // 等锁的时候，后台预热可能已经补好了。
                val now = StreamQdqRole.open(role.dir)
                if (has(now, tier)) now
                else make(app.filesDir, now, tier.len, { app.assets.open("pthkit.zip") }, { it.usableSpace }) { graph ->
                    ModelCheck.dryRunQdqDetailed(OrtEnvironment.getEnvironment(), graph, now.embHint)
                }.also { RvcDiagnostics.record("补出了 ${role.vid} 的 ${tier.len} 帧生成器图") }
            }
        } catch (refused: Refused) {
            if (role.generatorFrames(role.generatorFor(tier)) >= tier.len) role else throw refused
        } catch (e: Exception) {
            RvcDiagnostics.record("没能补出 ${role.vid} 的 ${tier.len} 帧生成器图：${e.message ?: e.javaClass.simpleName}")
            role
        }
    }

    /** [ensure] 的主体，不碰 Android。任何一步失败都不动已经装好的音色。 */
    internal fun make(
        filesDir: File,
        role: StreamQdqRole,
        frames: Int,
        openKit: () -> InputStream,
        freeBytes: (File) -> Long,
        dryRun: (File) -> ModelCheck.DryRun,
    ): StreamQdqRole {
        val rolesDir = RoleManager.rolesDir(filesDir).canonicalFile
        check(role.dir.canonicalFile.parentFile == rolesDir) { "外部目录里的音色不往里写文件" }
        val source = role.generators().first()
        val needed = source.length() * COPIES
        if (freeBytes(rolesDir) < needed) {
            throw Refused("存储空间不足，准备不出这一档要用的模型：约需 ${needed / 1024 / 1024} MB，请清理空间或换回原来的档位")
        }
        val kit = templates(openKit, TemplateFit.base("v${role.version}", role.sr), role.generatorFrames(source), frames)
        val (old, new) = matching(source, kit.getValue(role.generatorFrames(source)), kit.getValue(frames))
            ?: error("这张图不是在手机上转换的，结构不明")
        val stage = File(rolesDir, ".pth-stage-${role.vid}-${System.currentTimeMillis()}")
        try {
            require(stage.mkdirs()) { "无法创建暂存目录" }
            val made = File(stage, "graph.onnx")
            join(new, source, old.size.toLong(), made)
            val tried = dryRun(made)
            tried.problem?.let { error("干跑没通过：$it") }
            val rate = GeneratorOutputRate.fromOutputLength(tried.audioLength, frames) ?: error("输出 ${tried.audioLength} 点，对不上 $frames 帧")
            check(RoleManager.addGenerator(filesDir, role.dir, made, frames, rate, madeFrom = role.generatorSha256(source))) { "音色已经被删除或换掉" }
        } finally {
            stage.deleteRecursively()
        }
        return StreamQdqRole.open(role.dir)
    }

    private fun templates(openKit: () -> InputStream, base: String, vararg frames: Int): Map<Int, ByteArray> {
        val wanted = frames.associateBy { "${base}_L${it}_qdq.onnx" }
        val found = HashMap<Int, ByteArray>()
        ZipInputStream(openKit()).use { zip ->
            while (found.size < wanted.size) {
                val entry = zip.nextEntry ?: break
                wanted[entry.name.substringAfterLast('/')]?.let { found[it] = zip.readBytes() }
            }
        }
        return found
    }

    /** 认出 [graph] 开头用的是哪一款模板，返回「现在这段」和「要换成的那段」；标准款、MRF 款都对不上返回 null。 */
    private fun matching(graph: File, now: ByteArray, wanted: ByteArray): Pair<ByteArray, ByteArray>? {
        if (startsWith(graph, now)) return now to wanted
        val harmonics = InitializerDigests.shape(graph, "n.${PthTraits.SOURCE_MIX}")?.getOrNull(1) ?: return null
        val mrf = MrfTemplate.quantized(now, harmonics)
        return if (startsWith(graph, mrf)) mrf to MrfTemplate.quantized(wanted, harmonics) else null
    }

    private fun startsWith(file: File, head: ByteArray): Boolean {
        val read = ByteArray(head.size)
        var at = 0
        file.inputStream().use { input ->
            while (at < read.size) {
                val n = input.read(read, at, read.size - at)
                if (n < 0) break
                at += n
            }
        }
        return at == head.size && read.contentEquals(head)
    }

    /** [head] 后面接上 [graph] 第 [from] 字节起的全部内容。写实了才返回：随后清单就会指向它，断电也不能是半张。 */
    private fun join(head: ByteArray, graph: File, from: Long, out: File) = FileOutputStream(out).use { o ->
        o.write(head)
        FileInputStream(graph).use { input ->
            input.channel.position(from)
            input.copyTo(o, 1 shl 18)
        }
        o.fd.sync()
    }
}
