package com.rvc.app.pthimport

/*
 * Copyright (C) 2026 Taocrypt (MicMask) — 原始实现见 MicMask。
 * 本文件移植自 https://github.com/Taocrypt/MicMask
 * （commit 705e5505a9edf8bf9796493b2a8a914689ae496d，
 *  原文件 app/src/main/kotlin/com/taocrypt/micmask/PthInstall.kt，50 行），
 * 改动：整角色子目录 roles/<vid>/ 两阶段提交 + SafeZipInstaller.promoteDirectoryTransactionally；
 * convertOnce 锁内缓存返回 PthImportResult；其余逻辑未改。
 * 本项目以 GNU General Public License v3.0 发布；本文件同样遵循 GPL-3.0。
 * 完整许可证见仓库根目录 LICENSE。
 */

import com.rvc.app.ArchivePathSafety
import com.rvc.app.RoleRegistrationPolicy
import com.rvc.app.SafeZipInstaller
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

internal object PthInstall {
    val suffixes = listOf("_stream_qdq.onnx", "_stream_b50_qdq.onnx")
    private val voiceId = Regex("[\\p{L}\\p{N}_-]+")
    private const val READY_DIR_NAME = ".pth-ready"
    private const val MARKER_NAME = "voice"
    internal const val STAGE_PREFIX = ".pth-stage-"
    private const val MAX_MANIFEST_BYTES = 256 * 1024
    // Only clear abandoned stages older than a full day: active conversions can outlive a model scan.
    private const val STALE_STAGE_AGE_MS = 24L * 60 * 60 * 1000

    private val conversion = Any()
    private val running = ConcurrentHashMap<String, PthImportResult>()

    fun convertOnce(uri: String, name: String, work: () -> PthImportResult?): PthImportResult? {
        val key = "$uri|$name"
        synchronized(conversion) {
            running[key]?.let { cached ->
                resolveCached(cached)?.let { return it }
                running.remove(key)
            }
            val result = work()
            if (result != null) running[key] = result
            return result
        }
    }

    fun invalidate(uri: String, name: String) {
        running.remove("$uri|$name")
        byRequest.remove("$uri|$name")?.let { built.remove(it) }
    }

    // ---- T-107 F1：按内容身份（BuildKey）去重，不再只按 URI + 显示名 ----

    /** 一次成功转换的缓存项：产物 + 生成器内容摘要 + 注册后实际落地的角色 ID（改名后绑定）。 */
    internal class BuiltEntry(val result: PthImportResult, val digests: Map<String, String>, @Volatile var finalId: String? = null)

    private val built = ConcurrentHashMap<BuildKey, BuiltEntry>()
    private val byRequest = ConcurrentHashMap<String, BuildKey>()

    /**
     * 同一份内容（.pth / 索引摘要、角色 ID、配方、导出器修订完全一致）只转换一次。
     * [request] 只用来兼容旧的 `invalidate(uri, name)`，不参与判定：同 URI 换了权重 / 索引 / 档位就是新键。
     * 命中时重验文件与摘要（[resolveBuilt]），任何不符都当未命中重新转换。
     * [reuse] = false：给已经装好的音色补东西，要的是新做出来的那一份；命中只会给回装好的那个文件夹，里面没有要补的。
     */
    fun convertOnce(key: BuildKey, request: String, reuse: Boolean = true, work: () -> PthImportResult?): PthImportResult? {
        synchronized(conversion) {
            if (!reuse) return work()
            byRequest[request] = key
            built[key]?.let { entry ->
                resolveBuilt(entry)?.let { return it }
                built.remove(key)
            }
            val result = work() ?: return null
            val digests = listOfNotNull(result.generatorStd, result.generatorB50, result.indexBin)
                .associate { it.name to sha256Of(it) }
            built[key] = BuiltEntry(result, digests)
            return result
        }
    }

    fun invalidate(key: BuildKey) {
        built.remove(key)
    }

    /** 注册事务确认最终角色 ID（复用 / 重名另存）后调用：之后的命中只认这个角色目录。 */
    fun bindFinal(key: BuildKey, finalId: String) {
        built[key]?.finalId = finalId
    }

    internal fun cachedEntry(key: BuildKey): BuiltEntry? = built[key]

    /**
     * 命中重验：还在暂存里就逐个核对摘要；已发布则只认绑定的最终角色目录，并按内容摘要（不是文件名）
     * 找回生成器与索引——同名的另一个角色、被换掉的文件都不会被当成命中。
     */
    internal fun resolveBuilt(entry: BuiltEntry): PthImportResult? {
        val cached = entry.result
        val originals = listOfNotNull(cached.generatorStd, cached.generatorB50, cached.indexBin)
        if (originals.all { it.isFile } && originals.all { entry.digests[it.name] == sha256Of(it) }) return cached
        val staging = (cached.generatorStd ?: cached.generatorB50)?.parentFile ?: return null
        val rolesDir = staging.parentFile ?: return null
        val roleId = entry.finalId ?: cached.vid
        val roleDir = File(rolesDir, roleId)
        if (!roleDir.isDirectory) return null
        val present = roleDir.listFiles { f -> f.isFile }?.toList().orEmpty()
        fun find(original: File?): File? {
            if (original == null) return null
            val want = entry.digests[original.name] ?: return null
            val renamed = if (roleId != cached.vid && original.name.startsWith(cached.vid)) roleId + original.name.removePrefix(cached.vid) else original.name
            return present.firstOrNull { it.name == renamed && sha256Of(it) == want }
        }
        val std = find(cached.generatorStd)
        val b50 = find(cached.generatorB50)
        val index = find(cached.indexBin)
        if (cached.generatorStd != null && std == null) return null
        if (cached.generatorB50 != null && b50 == null) return null
        if (cached.indexBin != null && index == null) return null
        return cached.copy(vid = roleId, generatorStd = std, generatorB50 = b50, indexBin = index)
    }

    // cached.indexBin != null 即「该角色需要 index」：两条命中路径上 index
    // 文件缺失一律返回 null（视作缓存未命中、重走转换），绝不静默丢 index；
    // 无 index 角色 indexBin 本为 null，行为不变。
    internal fun resolveCached(cached: PthImportResult): PthImportResult? {
        val available = listOfNotNull(cached.generatorStd, cached.generatorB50)
        if (available.all { it.isFile }) {
            if (cached.indexBin != null && !cached.indexBin.isFile) return null
            return cached
        }
        val staging = available.firstOrNull()?.parentFile ?: return null
        val rolesDir = staging.parentFile ?: return null
        val roleDir = File(rolesDir, cached.vid)
        val std = cached.generatorStd?.let { File(roleDir, it.name) }
        val b50 = cached.generatorB50?.let { File(roleDir, it.name) }
        if (listOfNotNull(std, b50).any { !it.isFile }) return null
        val index = cached.indexBin?.let { File(roleDir, it.name) }
        if (index != null && !index.isFile) return null
        return cached.copy(generatorStd = std, generatorB50 = b50, indexBin = index)
    }

    private fun declaredGenerators(dir: File, vid: String): List<File> {
        val manifest = JSONObject(readBounded(File(dir, "manifest.json"), MAX_MANIFEST_BYTES).toString(Charsets.UTF_8))
        val names = listOf("generator", "generator_b50").map { key -> manifest.optString(key).takeIf { it.isNotBlank() } }.filterNotNull()
        require(names.isNotEmpty()) { "stream-qdq manifest 必须声明至少一个生成器" }
        return names.map { name ->
            require(name.substringAfterLast('/') == name && name.startsWith(vid)) { "生成器路径非法：$name" }
            File(dir, name)
        }
    }

    private val backupName = Regex("""\.backup-(.+)-\d{13}""")

    /**
     * T-196：[id] 这个名字底下有没有用户的东西。文件夹里只要有内容就算，记录认不认得出来都一样；
     * 旧音色还躺在备份里没放回来的也算。空文件夹不算。
     */
    internal fun occupied(rolesDir: File, id: String): Boolean {
        fun holdsSomething(dir: File) = dir.exists() && dir.list()?.isEmpty() != true
        return holdsSomething(File(rolesDir, id)) ||
            rolesDir.listFiles { f -> backupName.matchEntire(f.name)?.groupValues?.get(1) == id }.orEmpty().any(::holdsSomething)
    }

    /** 换上去，返回最后装在哪个名字底下：那个名字已经有东西时会另起一个，见 [recover]。 */
    @Synchronized
    fun publish(rolesDir: File, staged: File, vid: String): String {
        require(voiceId.matches(vid)) { "非法音色 id：$vid" }
        require(staged.isDirectory) { "暂存目录不存在：${staged.name}" }
        require(staged.canonicalFile.parentFile == rolesDir.canonicalFile) { "暂存目录必须直接位于目标目录内" }
        require(staged.name.startsWith(STAGE_PREFIX)) { "暂存目录名无效：${staged.name}" }
        val generators = declaredGenerators(staged, vid)
        require(generators.all { it.isFile && it.length() > 0 }) { "缺少已转换的生成器档位" }
        val manifest = File(staged, "manifest.json")
        require(manifest.isFile && manifest.length() > 0) { "暂存包缺少 manifest.json" }
        recover(rolesDir)
        File(staged, MARKER_NAME).writeText(vid)
        Files.move(staged.toPath(), File(rolesDir, READY_DIR_NAME).toPath(), ATOMIC_MOVE)
        return recover(rolesDir) ?: vid
    }

    /**
     * 上次提交到一半的包接着装完，返回装在哪个名字底下；没有这样的包返回 null。
     * T-196：那个名字底下已经有东西就另起一个，绝不盖上去——原来的记录坏了、丢了，里面的模型和封面也还是用户的。
     */
    @Synchronized
    fun recover(rolesDir: File): String? {
        val cutoff = System.currentTimeMillis() - STALE_STAGE_AGE_MS
        rolesDir.listFiles { file -> file.isDirectory && file.name.startsWith(STAGE_PREFIX) }
            ?.filter { it.lastModified() <= cutoff }
            ?.forEach { runCatching { it.deleteRecursively() } }
        val ready = File(rolesDir, READY_DIR_NAME)
        if (!ready.isDirectory) return null
        val marker = File(ready, MARKER_NAME)
        val vid = if (marker.isFile) {
            marker.readText().trim().also { check(voiceId.matches(it)) { "已提交的音色标记无效" } }
        } else {
            val fromManifest = runCatching { readManifestModelId(File(ready, "manifest.json")) }.getOrNull()
            if (fromManifest == null) {
                if (ready.list()?.isEmpty() == true) {
                    Files.delete(ready.toPath())
                    return null
                }
                throw IllegalStateException("无法识别的已提交导入包：${ready.name}（既无 voice 标记又无合法 manifest.json），请手动处理")
            }
            fromManifest
        }
        for (f in declaredGenerators(ready, vid)) {
            check(f.isFile && f.length() > 0) { "缺少已转换的生成器 ${f.name}" }
        }
        check(File(ready, "manifest.json").isFile) { "已提交包缺少 manifest.json" }
        val id = if (occupied(rolesDir, vid)) freeId(rolesDir, vid) else vid
        if (id != vid) renameTo(File(ready, "manifest.json"), id)
        val dest = File(rolesDir, id)
        val backup = File(rolesDir, ".backup-$id-${System.currentTimeMillis()}")
        SafeZipInstaller.promoteDirectoryTransactionally(staging = ready, destination = dest, backup = backup)
        runCatching { File(dest, MARKER_NAME).delete() }
        return id
    }

    /** 占着 [base] 的东西不动，给新来的找一个空着的名字。 */
    internal fun freeId(rolesDir: File, base: String): String = RoleRegistrationPolicy.uniqueId(roomForSuffix(base)) { candidate ->
        runCatching { ArchivePathSafety.validateModelId(candidate) }.isFailure || File(rolesDir, candidate).exists() || occupied(rolesDir, candidate)
    }

    /** 名字本来就顶到长度上限的，先让出「_99」的位置，按整个字往回收。 */
    private fun roomForSuffix(base: String): String {
        val limit = ArchivePathSafety.MAX_MODEL_ID_UTF8_BYTES - "_${RoleRegistrationPolicy.MAX_SUFFIX}".length
        var end = base.length
        while (end > 0 && base.substring(0, end).toByteArray(Charsets.UTF_8).size > limit) end = base.offsetByCodePoints(end, -1)
        return base.substring(0, end)
    }

    /**
     * 把记录里的名字改成 [id]，模型文件不改名。整个文件一次换掉：换之前被杀掉，下次从头来过；
     * 换之后被杀掉，提交标记上还是原来的名字，下次会再走到这里，算出来的结果一样。
     */
    internal fun renameTo(manifest: File, id: String) {
        val json = JSONObject(readBounded(manifest, MAX_MANIFEST_BYTES).toString(Charsets.UTF_8))
        val old = json.optString("model_id")
        if (json.optString("name").let { it.isBlank() || it == old }) json.put("name", id)
        json.put("model_id", id)
        val written = File(manifest.parentFile, "manifest.json.tmp")
        written.outputStream().use { it.write(json.toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
        Files.move(written.toPath(), manifest.toPath(), ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    private fun readManifestModelId(manifestFile: File): String {
        val bytes = readBounded(manifestFile, MAX_MANIFEST_BYTES)
        val manifest = JSONObject(bytes.toString(Charsets.UTF_8))
        return manifest.getString("model_id").also { check(voiceId.matches(it)) { "manifest model_id 无效" } }
    }

    private fun readBounded(file: File, maxBytes: Int): ByteArray {
        file.inputStream().use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                require(total <= maxBytes) { "文件超过 ${maxBytes / 1024} KiB 上限" }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}
