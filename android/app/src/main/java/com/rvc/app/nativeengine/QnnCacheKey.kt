/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.nativeengine

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import org.json.JSONObject

/**
 * T-108 N1（Astra v0.9.6 规格 3.2「身份」）：QNN 上下文缓存与失败记录的完整身份键（纯 JVM）。
 *
 * `K = SHA256(canonicalUTF8(schema, fields))`：有类型、固定键序、长度前缀、无本地化浮点、缺值显式编码。
 * 任一关键身份缺失（空串）即返回 null —— 调用方跳过持久复用（每次冷建，不读不写缓存与失败记录）。
 * 临时路径、时间、profile 文件名不入键；同名同大小同时间但内容不同的模型因摘要不同必然 miss。
 */
data class QnnIdentity(
    /** 基础 QDQ 生成器完整摘要（manifest 已验签）。 */
    val baseQdqSha256: String,
    /** 实际喂进 ORT 的图字节摘要（相位改写后的那张）。 */
    val effectiveGraphSha256: String,
    val precision: String,
    val recipeRevision: Int,
    val exporterRevision: Int,
    val phaseLockVersion: Int,
    val hasPh0: Boolean,
    val rvcVersion: Int,
    val emb: Int,
    val frames: Int,
    val tierBlockMs: Int,
    val outputHz: Int,
    val ortVersion: String,
    val qnnPackVersion: String,
    /** 五个 QNN 库的完整摘要，按文件名排序后拼接。 */
    val libsDigest: String,
    val socRaw: String,
    val socKey: String,
    val htpArch: String,
    val abi: String,
    val sdk: Int,
    val buildFingerprint: String,
    /** 影响编译的 EP 选项（键=值按键排序）；模型精度与 enable_htp_fp16_precision 分列。 */
    val epOptions: String,
    val graphOptLevel: String,
) {
    /** 规范串；关键身份缺失返回 null。 */
    fun canonical(): String? {
        val fields = linkedMapOf(
            "baseQdqSha256" to baseQdqSha256, "effectiveGraphSha256" to effectiveGraphSha256, "precision" to precision,
            "recipeRevision" to recipeRevision.toString(), "exporterRevision" to exporterRevision.toString(),
            "phaseLockVersion" to phaseLockVersion.toString(), "hasPh0" to hasPh0.toString(), "rvcVersion" to rvcVersion.toString(),
            "emb" to emb.toString(), "frames" to frames.toString(), "tierBlockMs" to tierBlockMs.toString(), "outputHz" to outputHz.toString(),
            "ortVersion" to ortVersion, "qnnPackVersion" to qnnPackVersion, "libsDigest" to libsDigest,
            "socRaw" to socRaw, "socKey" to socKey, "htpArch" to htpArch, "abi" to abi, "sdk" to sdk.toString(),
            "buildFingerprint" to buildFingerprint, "epOptions" to epOptions, "graphOptLevel" to graphOptLevel,
        )
        if (fields.values.any { it.isBlank() }) return null
        if (!isHex64(baseQdqSha256) || !isHex64(effectiveGraphSha256)) return null
        return buildString {
            append("qnn-identity").append(';').append(QnnCacheKey.SCHEMA).append(';')
            for ((k, v) in fields) {
                val kb = k.toByteArray(Charsets.UTF_8).size
                val vb = v.toByteArray(Charsets.UTF_8).size
                append(kb).append(':').append(k).append('=').append(vb).append(':').append(v).append(';')
            }
        }
    }

    private fun isHex64(s: String) = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }
}

object QnnCacheKey {
    const val SCHEMA = 2

    /** 完整身份键 K（64 位十六进制）；关键身份缺失返回 null（跳过持久复用）。 */
    fun of(identity: QnnIdentity): String? = identity.canonical()?.let { sha256(it.toByteArray(Charsets.UTF_8)) }

    /** 排序后的 EP 选项串（只放影响编译的项）。 */
    fun epOptions(options: Map<String, String>): String = options.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" }

    /** 五个库的完整摘要按名排序拼接。 */
    fun libsDigest(digests: Map<String, String?>): String =
        if (digests.values.any { it.isNullOrBlank() }) "" else digests.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" }

    internal fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    // ---- 单飞：同一 K 同时只允许一个编译 / 加载 ----
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    fun lockFor(key: String): Any = locks.computeIfAbsent(key) { Any() }
}

/**
 * T-108 N1（规格 3.2「失败分级」）：失败只淘汰本键派生产物，并按类别冷却。
 * - UNSUPPORTED（可复现的不支持算子 / 零分区）：同键冷却 24 h；
 * - TRANSIENT（临时驱动 / 运行库错误）：5 min 起指数退避，封顶 1 h；
 * - SESSION_ONLY（热降频、内存压力、性能不足）：只在本会话降档，不落盘；
 * - NOT_RECORDED（缺组件、取消、用户停机、旧代回调、profile 不可读）：不得写坏任何记录。
 * 时钟回拨、记录损坏、schema 不符一律视为无记录。验证成功清掉对应记录。
 */
object QnnFailurePolicy {
    enum class FailureClass { UNSUPPORTED, TRANSIENT, SESSION_ONLY, NOT_RECORDED }

    const val UNSUPPORTED_COOLDOWN_MS = 24L * 60 * 60 * 1000
    const val TRANSIENT_BASE_MS = 5L * 60 * 1000
    const val TRANSIENT_MAX_MS = 60L * 60 * 1000

    data class Record(
        val key: String,
        val stage: String,
        val failureClass: FailureClass,
        val count: Int,
        val firstAt: Long,
        val retryAfter: Long,
        val schema: Int = QnnCacheKey.SCHEMA,
    )

    /** 按异常归类（宁可少记：认不出的按 TRANSIENT，绝不当成永久不支持）。 */
    fun classify(t: Throwable?): FailureClass {
        if (t == null) return FailureClass.NOT_RECORDED
        if (generateSequence(t) { it.cause }.any { it is OutOfMemoryError }) return FailureClass.SESSION_ONLY
        if (generateSequence(t) { it.cause }.any { it is java.util.concurrent.CancellationException || it is InterruptedException }) return FailureClass.NOT_RECORDED
        val m = generateSequence(t) { it.cause }.joinToString(" | ") { it.message.orEmpty() }.lowercase()
        return when {
            listOf("not supported", "unsupported", "getcapability", "no node", "0 node", "zero partition").any { it in m } -> FailureClass.UNSUPPORTED
            listOf("no such file", "缺少", "未下载", "cannot open shared object").any { it in m } -> FailureClass.NOT_RECORDED
            else -> FailureClass.TRANSIENT
        }
    }

    /** 记一次失败；不落盘的类别返回 null。 */
    fun next(previous: Record?, key: String, stage: String, cls: FailureClass, now: Long): Record? {
        if (cls == FailureClass.SESSION_ONLY || cls == FailureClass.NOT_RECORDED) return null
        val prev = previous?.takeIf { it.key == key && it.failureClass == cls && valid(it, now) }
        val count = (prev?.count ?: 0) + 1
        val first = prev?.firstAt ?: now
        val wait = when (cls) {
            FailureClass.UNSUPPORTED -> UNSUPPORTED_COOLDOWN_MS
            else -> (TRANSIENT_BASE_MS shl (count - 1).coerceAtMost(4)).coerceAtMost(TRANSIENT_MAX_MS)
        }
        return Record(key, stage, cls, count, first, now + wait)
    }

    /** 记录是否可信：schema 对、时间没有回拨（now ≥ firstAt）、retryAfter 合理。 */
    fun valid(r: Record, now: Long): Boolean =
        r.schema == QnnCacheKey.SCHEMA && now >= r.firstAt && r.retryAfter >= r.firstAt &&
            r.retryAfter - r.firstAt <= UNSUPPORTED_COOLDOWN_MS * 2

    /** 现在是否仍在冷却中（只认可信记录）。 */
    fun blocked(r: Record?, key: String, now: Long): Boolean = r != null && r.key == key && valid(r, now) && now < r.retryAfter

    fun encode(r: Record): String = JSONObject().apply {
        put("key", r.key); put("stage", r.stage); put("class", r.failureClass.name); put("count", r.count)
        put("firstAt", r.firstAt); put("retryAfter", r.retryAfter); put("schema", r.schema)
    }.toString()

    fun decode(text: String?): Record? = runCatching {
        val o = JSONObject(text ?: return null)
        Record(
            key = o.getString("key"), stage = o.optString("stage"),
            failureClass = FailureClass.valueOf(o.getString("class")), count = o.getInt("count"),
            firstAt = o.getLong("firstAt"), retryAfter = o.getLong("retryAfter"), schema = o.getInt("schema"),
        )
    }.getOrNull()
}

/**
 * T-108 N1（规格 3.2「命中和重建」）：私有 `noBackupFilesDir/qnn/v2/<K>/` 下的上下文缓存（纯 JVM 文件操作）。
 * - 命中：`meta.json` 的完整键、大小与摘要、配套文件都对上才算；只有「真以 ctx 图加载且验证通过」才由调用方 [markHit]。
 * - 写入：同卷临时目录里由 ORT 生成 `ctx.onnx`，确认存在 EPContext 后整代原子改名发布；残缺 / 无文件不算成功。
 * - 失败记录单独放 `failure.json`，只淘汰本键派生产物。
 * - 配额：最多 [MAX_ENTRIES] 项或 [MAX_BYTES]，先到先清未使用的最久项，活跃键不得被删。
 */
object QnnContextCache {
    const val CTX = "ctx.onnx"
    const val META = "meta.json"
    const val FAILURE = "failure.json"
    /** T-108 N2：本键已验证的放置证据（UNKNOWN 从不落盘）。 */
    const val PLACEMENT = "placement.json"
    const val MAX_ENTRIES = 3
    const val MAX_BYTES = 256L * 1024 * 1024
    private const val TMP = ".tmp-"

    fun root(noBackupFilesDir: File): File = File(File(noBackupFilesDir, "qnn"), "v${QnnCacheKey.SCHEMA}")

    /** 命中返回上下文图；任何不符返回 null（调用方从实际图冷建一次）。 */
    fun lookup(root: File, key: String): File? {
        val dir = File(root, key)
        val ctx = File(dir, CTX)
        val meta = File(dir, META)
        if (!ctx.isFile || ctx.length() <= 0 || !meta.isFile) return null
        val o = runCatching { JSONObject(meta.readText()) }.getOrNull() ?: return null
        if (o.optInt("schema") != QnnCacheKey.SCHEMA || o.optString("key") != key) return null
        if (o.optLong("size") != ctx.length()) return null
        if (sha256(ctx) != o.optString("sha256")) return null
        return ctx
    }

    /** 新开同卷临时目录，返回 ORT 应写入的上下文路径。 */
    fun stage(root: File, key: String): File {
        require(root.mkdirs() || root.isDirectory) { "无法创建 QNN 缓存目录" }
        val tmp = Files.createTempDirectory(root.toPath(), "$TMP$key-").toFile()
        return File(tmp, CTX)
    }

    /** ORT 写出的上下文是否像个完整 EPContext 图（非空且含 EPContext 节点）。 */
    fun looksLikeEpContext(ctx: File): Boolean {
        if (!ctx.isFile || ctx.length() <= 0) return false
        val marker = "EPContext".toByteArray(Charsets.US_ASCII)
        ctx.inputStream().buffered(1 shl 16).use { input ->
            var matched = 0
            while (true) {
                val b = input.read()
                if (b < 0) return false
                matched = if (b.toByte() == marker[matched]) matched + 1 else if (b.toByte() == marker[0]) 1 else 0
                if (matched == marker.size) return true
            }
        }
    }

    /**
     * 验收并整代原子发布；不合格返回 false 并清掉临时目录（只清自己的）。
     * T-110 P1-5：写清单 / 改名等文件错误（磁盘满、目录被占）同样返回 false——只是本次不能复用，不往上抛。
     */
    @Synchronized
    fun publish(
        root: File, key: String, staged: File,
        move: (java.nio.file.Path, java.nio.file.Path) -> Unit = { from, to -> Files.move(from, to, ATOMIC_MOVE) },
    ): Boolean {
        val tmp = staged.parentFile ?: return false
        try {
            if (tmp.parentFile?.canonicalFile != root.canonicalFile || !tmp.name.startsWith("$TMP$key-")) return false
            if (!looksLikeEpContext(staged)) return false
            File(tmp, META).writeText(JSONObject().apply {
                put("schema", QnnCacheKey.SCHEMA); put("key", key); put("size", staged.length()); put("sha256", sha256(staged))
                put("publishedAt", System.currentTimeMillis())
            }.toString())
            val dest = File(root, key)
            val failure = File(dest, FAILURE).takeIf { it.isFile }?.readText()
            if (dest.exists()) dest.deleteRecursively()
            move(tmp.toPath(), dest.toPath())
            if (failure != null) runCatching { File(dest, FAILURE).writeText(failure) }
            return true
        } catch (_: java.io.IOException) {
            return false
        } finally {
            if (tmp.exists() && tmp.name.startsWith(TMP)) runCatching { tmp.deleteRecursively() }
        }
    }

    /** 损坏 / 加载失败：只淘汰本键的上下文产物（失败记录另行处理）。 */
    fun invalidate(root: File, key: String) {
        val dir = File(root, key)
        runCatching { File(dir, CTX).delete() }
        runCatching { File(dir, META).delete() }
    }

    /** 命中且以 ctx 加载验证通过后由调用方记一次使用（LRU 用）。 */
    fun markHit(root: File, key: String) {
        runCatching { File(File(root, key), META).setLastModified(System.currentTimeMillis()) }
    }

    fun readFailure(root: File, key: String): QnnFailurePolicy.Record? = readSmall(File(File(root, key), FAILURE))?.let(QnnFailurePolicy::decode)

    /** 读一个小记录文件；不存在、过大、或读到一半被替换 / 读不出来都当作没有记录。 */
    private fun readSmall(f: File): String? = runCatching { f.takeIf { it.isFile && it.length() < 16 * 1024 }?.readText() }.getOrNull()

    fun writeFailure(root: File, record: QnnFailurePolicy.Record) {
        val dir = File(root, record.key)
        if (!dir.mkdirs() && !dir.isDirectory) return
        val tmp = File(dir, "$FAILURE.tmp")
        runCatching {
            tmp.writeText(QnnFailurePolicy.encode(record))
            Files.move(tmp.toPath(), File(dir, FAILURE).toPath(), ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { tmp.delete() }
    }

    fun readPlacement(root: File, key: String): ProviderProfile.Result? = readSmall(File(File(root, key), PLACEMENT))?.let(ProviderProfile::decode)

    /** 只落盘有结论的放置（CPU_ONLY / MIXED / QNN_ONLY_OBSERVED）。 */
    fun writePlacement(root: File, key: String, result: ProviderProfile.Result): Boolean {
        if (result.placement == ProviderProfile.Placement.UNKNOWN) return false
        val dir = File(root, key)
        if (!dir.mkdirs() && !dir.isDirectory) return false
        return runCatching { File(dir, PLACEMENT).writeText(ProviderProfile.encode(result)); true }.getOrDefault(false)
    }

    fun clearFailure(root: File, key: String) {
        runCatching { File(File(root, key), FAILURE).delete() }
    }

    /**
     * 设置页「清除 NPU 失败记录」：删掉所有键的失败记录（不需要先通过会被拦的 prepare）。返回清掉记录的键数。
     * T-110 P2-N3：同键「没有分到 NPU」的旧放置结论一并删掉，否则下次直接沿用旧结论，等于没清。
     */
    fun clearAllFailures(root: File): Int {
        var n = 0
        for (dir in root.listFiles().orEmpty()) {
            if (!dir.isDirectory) continue
            val failure = File(dir, FAILURE).let { it.isFile && it.delete() }
            if (dropNegativePlacement(root, dir.name) || failure) n++
        }
        return n
    }

    /** 本键仍在冷却就返回那条记录；否则返回 null，并删掉随冷却一起过期的负放置，让这次真正重新探测。 */
    fun activeCooldown(root: File, key: String, now: Long): QnnFailurePolicy.Record? {
        val failure = readFailure(root, key)
        if (QnnFailurePolicy.blocked(failure, key, now)) return failure
        dropNegativePlacement(root, key)
        return null
    }

    /** 删掉没有 NPU 证据的放置结论；有证据的（MIXED / QNN_ONLY_OBSERVED）保留。 */
    fun dropNegativePlacement(root: File, key: String): Boolean {
        val known = readPlacement(root, key) ?: return false
        if (known.npuEvidence) return false
        return runCatching { File(File(root, key), PLACEMENT).delete() }.getOrDefault(false)
    }

    /** 清中断残留，并按配额回收未使用的最久项；[active] 里的键不删。 */
    @Synchronized
    fun prune(root: File, active: Set<String>) {
        val entries = root.listFiles().orEmpty()
        for (f in entries) if (f.name.startsWith(TMP)) runCatching { f.deleteRecursively() }
        // 活跃键先占额度（绝不删），其余按最近使用排序。
        val live = root.listFiles().orEmpty().filter { it.isDirectory && File(it, CTX).isFile }
            .sortedWith(compareByDescending<File> { it.name in active }.thenByDescending { File(it, META).lastModified() })
        var count = 0
        var bytes = 0L
        for (dir in live) {
            val size = File(dir, CTX).length()
            if (dir.name in active || (count < MAX_ENTRIES && bytes + size <= MAX_BYTES)) {
                count++
                bytes += size
            } else {
                invalidate(root, dir.name)
            }
        }
    }

    /** 旧版按 stem 命名的上下文与 bad.json：只作过期清理，不迁移其判定。 */
    fun dropLegacy(componentDir: File): Int {
        var n = 0
        for (f in componentDir.listFiles().orEmpty()) {
            if (f.isFile && (f.name.endsWith(".ctx.onnx") || (f.name.contains(".qnn_") && f.name.endsWith("_bad.json")))) {
                if (f.delete()) n++
            }
        }
        return n
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
