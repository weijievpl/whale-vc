package com.rvc.app.nativeengine

/*
 * Copyright (C) 2026 WhaleVC Contributors.
 * 本文件为 WhaleVC M3 新写，消费 M2 Kotlin 代码包定稿的 registerImportedRole 契约
 * （报告 ~/workspace/research/whalevc-m2-pth-code-zero-todo-2026-12-07.md §9：
 *  manifest.json 的 model_id 与目录名一致、runtime="stream-qdq"、
 *  files[] 为逐项 {name, sha256}（64 位小写 hex）、
 *  _stream_qdq.onnx + _stream_b50_qdq.onnx + 可选 _stream_index.bin）。
 * 校验口径与 M2 的 RoleManager.readExpected（RoleManager.kt:690-704）/
 * verifyFiles（RoleManager.kt:706）一致，不自造第二套校验。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import com.rvc.app.ArchivePathSafety
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** stream-qdq 角色包无效（manifest 缺失 / 字段不符 / 文件缺失 / SHA-256 不符）。拒绝启动，不带病运行。 */
class StreamQdqRoleException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * M2 导出的 stream-qdq 角色包（roles/<vid>/）的只读视图。
 *
 * 目录契约（M2 定稿）：
 *   roles/<vid>/manifest.json            // model_id == <vid>，runtime == "stream-qdq"
 *   roles/<vid>/_stream_qdq.onnx        // 标准 / 高级档生成器（L=35 帧；pthkit 模板图尾输出 48k）
 *   roles/<vid>/_stream_b50_qdq.onnx    // 省电 / 高音质档生成器（L=55 帧；pthkit 模板图尾输出 48k）
 *   roles/<vid>/manifest.json 可选 output_sr：{生成器文件名: 输出采样率}（导入干跑实测）
 *   roles/<vid>/_stream_index.bin       // 可选，ATRIIDX1 检索索引
 *   roles/<vid>/manifest.json 的 files[] 逐项含 {name, sha256}，本文件逐项验签。
 */
class StreamQdqRole private constructor(
    /** 角色 id（== 目录名 == manifest 的 model_id）。 */
    val vid: String,
    /** 角色包目录。 */
    val dir: File,
    /**
     * 角色的**训练**采样率（32k/40k/48k，manifest 的 `sr`）。
     * 注意：它不等于生成器的**输出**采样率——pthkit 模板图尾已重采样到 48k。
     * 运行链一律用 [GeneratorOutputRate] 按实际选中的图判定的输出率（P0），不得再用 `sr/100` 算帧长。
     */
    val sr: Int,
    /** manifest 的 version 字段（1 = RVC v1，2 = RVC v2）；仅作提示，特征维以会话实测为准。 */
    val version: Int,
    val embHint: Int,
    val indexBin: File?,
    private val generatorStdName: String?,
    private val generatorB50Name: String?,
    /** manifest 的 `output_sr`：生成器文件名 → 导入干跑实测的输出采样率（新转换写入；老包为空）。 */
    private val recordedOutputRates: Map<String, Int> = emptyMap(),
    /** T-107 F3：生成器文件名 → 已验签的完整 SHA-256（附图按它绑定基础图）。 */
    private val generatorDigests: Map<String, String> = emptyMap(),
) {
    /** 该生成器已验签的完整摘要；不是本角色的生成器返回 null。 */
    fun generatorSha256(generator: File): String? = generatorDigests[generator.name]

    /** 选中生成器图的帧数 L：标准 / 高级档图 35，省电 / 高音质档图 55（M2 / pthkit 契约）。 */
    fun generatorFrames(generator: File): Int = when (generator.name) {
        generatorB50Name -> GeneratorOutputRate.B50_FRAMES
        else -> GeneratorOutputRate.STD_FRAMES
    }

    /** manifest 记录的该生成器输出采样率；没有记录返回 null（老包由运行时按图推定）。 */
    fun recordedOutputRate(generator: File): Int? = recordedOutputRates[generator.name]

    /** 已安装的全部生成器图（标准档在前）。 */
    fun generators(): List<File> = listOfNotNull(generatorStdName, generatorB50Name).distinct()
        .map { ArchivePathSafety.resolveContained(dir, ArchivePathSafety.validateRelativePath(it)) }
        .filter { it.isFile && it.length() > 0L }

    fun generatorFor(tier: NativeEngineConfig.Tier): File {
        val long = tier.len > GeneratorOutputRate.STD_FRAMES
        val requested = if (long) generatorB50Name else generatorStdName
        val fallback = if (long) generatorStdName else generatorB50Name
        for (name in listOfNotNull(requested, fallback).distinct()) {
            val f = try { ArchivePathSafety.resolveContained(dir, ArchivePathSafety.validateRelativePath(name)) }
            catch (t: Throwable) { throw StreamQdqRoleException("角色 $vid 的生成器路径非法：$name", t) }
            if (f.isFile && f.length() > 0L) return f
        }
        throw StreamQdqRoleException("角色 $vid 缺 ${tier}档及回退档生成器")
    }

    companion object {
        const val STD_NAME = "_stream_qdq.onnx"
        const val B50_NAME = "_stream_b50_qdq.onnx"
        const val INDEX_NAME = "_stream_index.bin"
        const val MANIFEST_NAME = "manifest.json"
        fun defaultStdName(vid: String) = "${vid}_stream_qdq.onnx"
        fun defaultB50Name(vid: String) = "${vid}_stream_b50_qdq.onnx"
        fun defaultIndexName(vid: String) = "${vid}_stream_index.bin"
        /** manifest 有界读上限（与 RoleManager.MAX_MANIFEST_BYTES 同口径，RoleManager.kt:66）。 */
        const val MAX_MANIFEST_BYTES = 256 * 1024

        /** T-130：每次开始变声前后都要各验一遍；文件没动过就不再整份重读。 */
        private val verifiedDigests = DigestMemo { sha256Hex(it) }

        /**
         * 打开并校验角色包。任一校验失败即抛 StreamQdqRoleException。
         * @param roleDir roles/<vid>/ 目录。
         */
        fun open(roleDir: File): StreamQdqRole {
            if (!roleDir.isDirectory) throw StreamQdqRoleException("角色目录不存在：${roleDir.absolutePath}")
            val vid = roleDir.name
            val manifestFile = File(roleDir, MANIFEST_NAME)
            if (!manifestFile.isFile) throw StreamQdqRoleException("角色 $vid 缺 $MANIFEST_NAME（不是 M2 导出的 stream-qdq 角色包）")
            if (manifestFile.length() > MAX_MANIFEST_BYTES) throw StreamQdqRoleException("角色 $vid 的 manifest 超过 ${MAX_MANIFEST_BYTES}B")
            val manifest = try {
                JSONObject(manifestFile.readText(Charsets.UTF_8))
            } catch (t: Throwable) {
                throw StreamQdqRoleException("角色 $vid 的 manifest 解析失败：${t.message}", t)
            }
            val modelId = manifest.optString("model_id", "")
            if (modelId != vid) throw StreamQdqRoleException("角色 manifest 的 model_id（$modelId）与目录名（$vid）不一致")
            if (manifest.optString("runtime", "") != "stream-qdq") {
                throw StreamQdqRoleException("角色 $vid 的 runtime 不是 stream-qdq（${manifest.optString("runtime", "")}），请用 M2 导入流程重新导入")
            }
            val sr = manifest.optInt("sr", 0)
            if (sr !in setOf(32000, 40000, 48000)) throw StreamQdqRoleException("角色 $vid 的 sr 非法：$sr（须为 32000/40000/48000）")
            val versionRaw = manifest.opt("rvc_version") ?: manifest.opt("version") ?: 2
            val version = when (versionRaw) {
                is Number -> versionRaw.toInt()
                else -> versionRaw.toString().removePrefix("v").toIntOrNull() ?: 0
            }
            if (version !in 1..2) throw StreamQdqRoleException("角色 $vid 的 rvc_version 非法：$versionRaw（须为 v1/v2 或 1/2）")
            val stdName = manifest.optString("generator").takeIf { it.isNotBlank() }
            val b50Name = manifest.optString("generator_b50").takeIf { it.isNotBlank() }
            if (stdName == null && b50Name == null) throw StreamQdqRoleException("角色 $vid 未声明 generator 或 generator_b50")
            fun contained(name: String): File = try {
                ArchivePathSafety.resolveContained(roleDir, ArchivePathSafety.validateRelativePath(name))
            } catch (t: Throwable) { throw StreamQdqRoleException("角色 $vid 的文件路径非法：$name", t) }
            val files = manifest.optJSONArray("files")
                ?: throw StreamQdqRoleException("角色 $vid 的 manifest 缺 files[]（无法验签）")
            val seen = HashSet<String>()
            val verified = HashMap<String, String>()
            for (i in 0 until files.length()) {
                val item = files.optJSONObject(i) ?: throw StreamQdqRoleException("角色 $vid 的 files[$i] 不是对象")
                val name = item.optString("name", "")
                val sha = item.optString("sha256", "").lowercase()
                if (name.isEmpty() || sha.length != 64 || !sha.all { it in '0'..'9' || it in 'a'..'f' }) {
                    throw StreamQdqRoleException("角色 $vid 的 files[$i] 缺 name 或 sha256 非法")
                }
                val f = contained(name)
                if (!f.isFile) throw StreamQdqRoleException("角色 $vid 缺文件 $name（manifest 有记录但磁盘无文件）")
                val actual = verifiedDigests.digest(f)
                if (actual != sha) throw StreamQdqRoleException("角色 $vid 的 $name SHA-256 不符（manifest $sha，实测 $actual），文件可能损坏或被篡改")
                seen += name
                verified[name] = actual
            }
            for (name in listOfNotNull(stdName, b50Name)) {
                val f = contained(name)
                if (!f.isFile || f.length() == 0L) throw StreamQdqRoleException("角色 $vid 缺生成器 $name")
                if (name !in seen) throw StreamQdqRoleException("角色 $vid 的 $name 不在 manifest files[] 中（无法验签）")
            }
            val indexName = manifest.optString("index").ifBlank { defaultIndexName(vid) }
            val indexBin = if (manifest.has("index")) contained(indexName).takeIf { it.isFile && it.length() > 0 }
                ?: throw StreamQdqRoleException("角色 $vid 的 manifest 声明索引但文件缺失：$indexName")
            else null
            // P0：可选的 output_sr（生成器文件名 → 32000/40000/48000），非法值忽略、由运行时按图推定。
            val outputRates = HashMap<String, Int>()
            manifest.optJSONObject("output_sr")?.let { obj ->
                for (name in listOfNotNull(stdName, b50Name)) {
                    val rate = obj.optInt(name, 0)
                    if (rate in GeneratorOutputRate.SUPPORTED) outputRates[name] = rate
                }
            }
            val digests = listOfNotNull(stdName, b50Name).mapNotNull { n -> verified[n]?.let { n to it } }.toMap()
            return StreamQdqRole(vid, roleDir, sr, version, if (version == 1) 256 else 768, indexBin, stdName, b50Name, outputRates, digests)
        }

        /** 文件 SHA-256（64 位小写 hex），分块读（不整份进堆；与 M2 的 verifyFiles 同口径）。 */
        fun sha256Hex(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().buffered(64 * 1024).use { inp ->
                val buf = ByteArray(64 * 1024)
                var n: Int
                while (inp.read(buf).also { n = it } >= 0) md.update(buf, 0, n)
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
