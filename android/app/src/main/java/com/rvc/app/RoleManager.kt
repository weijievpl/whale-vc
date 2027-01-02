package com.rvc.app

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.io.File
import com.rvc.app.pthimport.BlendRecipe
import com.rvc.app.pthimport.FastPatch
import com.rvc.app.pthimport.IndexConvert
import com.rvc.app.pthimport.MiniZip
import com.rvc.app.pthimport.ModelPassport
import com.rvc.app.pthimport.PthImport
import com.rvc.app.pthimport.PthInstall
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * 角色信息(从 filesDir/roles/<model_id>/manifest.json 读)。外部目录和旧版角色没有 [passport]。
 * [weights] 是它几档生成器的摘要：同一个名字换了模型就认得出来，后来补出来的那一档不算换。
 * [recipe] 是 T-239 调色调出来的才有的：用了哪几个音色、各占多少。
 */
data class RoleInfo(
    val modelId: String,
    val name: String,
    val dir: File,
    val passport: ModelPassport? = null,
    val weights: Set<String> = emptySet(),
    val recipe: BlendRecipe? = null,
) {
    /** 模型跟着音高走，移调对它有用。 */
    val pitched: Boolean get() = passport?.pitched != false

    /** 有检索索引，音色度和辅音保护对它有用。 */
    val indexed: Boolean get() = passport == null || passport.indexVectors > 0
}

/**
 * 【v223.3 / P3】模型目录完整性。
 *
 * 真机事故：`/sdcard/models/hutao_broken_old/` 只有 `hutao.onnx` + `hubert.onnx`，
 * 缺 `hubert768v2.onnx` / `rmvpe.onnx` / `contentvec_*.onnx`，被模型页当作
 * 正常卡片列出，用户点选后引擎在 `onnx_role.create()` 里抛
 * `Load model ... hubert768v2.onnx failed: File doesn't exist`。
 * 模型页当时没有任何"不完整"标识，用户完全看不出区别。
 *
 * 这里只做只读扫描：列出每个目录实际缺哪些必需件，让 UI 标注并禁止选中。
 * 不改加载逻辑、不改任何数值路径。
 */
object ModelIntegrity {
    /** 引擎 create() 至少要有的特征提取器之一（onnx_role 里 _find_contentvec 的候选）。 */
    private val FEATURE_ANY = listOf(
        "contentvec_10240.onnx", "contentvec.onnx", "hubert768v2.onnx",
    )
    /** 必需件（必须全部存在）。 */
    private val REQUIRED = listOf("hutao.onnx", "rmvpe.onnx")

    private fun readRuntime(dir: File): JSONObject? = runCatching {
        val file = File(dir, "manifest.json")
        JSONObject(file.inputStream().use { BoundedStreams.readBounded(it, 256 * 1024, "manifest.json 超限").toString(Charsets.UTF_8) })
    }.getOrNull()

    /** 返回缺失项；stream-qdq 角色使用自己的两档 ONNX 必需项。 */
    fun missing(dir: File): List<String> {
        val manifest = readRuntime(dir)
        if (manifest?.optString("runtime") == "stream-qdq") {
            val generators = listOf("generator" to "标准档模型", "generator_b50" to "省电档 / 高音质档模型").mapNotNull { (key,label) ->
                manifest.optString(key).takeIf { it.isNotBlank() }?.let { label to it }
            }
            fun nonEmpty(relative: String): Boolean = runCatching {
                val f = ArchivePathSafety.resolveContained(dir, ArchivePathSafety.validateRelativePath(relative))
                f.isFile && f.length() > 0
            }.getOrDefault(false)
            return buildList {
                if (generators.isEmpty()) add("stream-qdq 生成器清单")
                generators.forEach { (label,path) -> if (!nonEmpty(path)) add(label) }
                manifest.optString("index").takeIf { it.isNotBlank() }?.let {
                    if (!nonEmpty(it)) add("索引文件")
                }
            }
        }
        val miss = ArrayList<String>()
        for (f in REQUIRED) if (!File(dir, f).isFile) miss += f
        if (FEATURE_ANY.none { File(dir, it).isFile }) miss += FEATURE_ANY.joinToString(" / ")
        return miss
    }

    fun isComplete(dir: File): Boolean = missing(dir).isEmpty()

    fun isStreamQdqRole(dir: File): Boolean = readRuntime(dir)?.optString("runtime") == "stream-qdq"

    /** 给 UI 看的一句话原因。 */
    fun reason(dir: File): String? {
        val m = missing(dir)
        if (m.isEmpty()) return null
        return if (isStreamQdqRole(dir)) "缺少${m.joinToString("或")}" else "缺 " + m.joinToString("、")
    }
}

/**
 * 角色包/共享件管理。
 *
 * 目录约定:
 *   filesDir/roles/<model_id>/  —— 角色包解压根目录(含 manifest.json)
 *   filesDir/models|periphery  —— 共享件(shared.zip 解压进来)
 *
 * 导入流程:SAF 选 zip → 读 manifest → 逐文件 SHA256 校验 → 解压。
 */

/** 要装的角色包和手机里已有的音色 [modelId] 是同一个 ID：没有装，原来的没有动。 */
internal class VoiceKept(val modelId: String, name: String) :
    IllegalArgumentException("你已经有「${name.take(24)}」了，原来的没动；要换成这个包里的，先删掉原来的")

object RoleManager {
    private const val TAG = "RoleManager"
    private const val MAX_MANIFEST_BYTES = 256 * 1024
    private const val MAX_MANIFEST_FILES = 4096
    const val PREF_ROLE = "current_role_id"

    /** 用户手动选择的 SoC(识别失败时弹窗选择后写入)。优先于自动探测。 */
    @Volatile var socOverride: String? = null

    /** 本机期望的 HTP 架构(如 sm8475 = V69)。QNN 编译产物绑死架构,对不上不能用。 */
    val EXPECTED_ARCH: String get() = socOverride ?: detectSoc()

    /** 手动选择优先,否则探测本机 SoC(小写);探测不到返回空串。 */
    fun effectiveSoc(): String = socOverride ?: detectSoc()

    /** 设置/清除手动 SoC 选择。 */
    fun setManualSoc(soc: String?) {
        socOverride = soc?.lowercase()?.ifBlank { null }
    }

    /**
     * 探测本机 SoC 型号(小写)。优先 ro.soc.model,回退 ro.board.platform。
     *
     * 【v0.4.3 / P0-02 修复】`getprop` 是 bionic 原生程序，会被 Chaquopy 注入的
     * `LD_LIBRARY_PATH` 污染 —— 真机实测：
     *   LD_LIBRARY_PATH=<app nativeLibraryDir> /system/bin/getprop ro.soc.model
     *   → CANNOT LINK EXECUTABLE "getprop": cannot locate symbol
     *     "_ZTVNSt3__118basic_stringstreamI..." referenced by "/system/bin/toolbox"
     * 结果**静默返回空串**（stderr 被父进程忽略），导致 effectiveSoc() 为空、
     * HTP 架构判定 fallback。这里不能走 su（探测 SoC 不该需要 root），
     * 而是给子进程显式清掉这两个变量 —— ProcessBuilder.environment() 可以做到，
     * 且只影响这一个子进程，不改动 App 自身环境。
     */
    fun detectSoc(): String {
        return try {
            val p = ProcessBuilder("getprop", "ro.soc.model")
                .also { cleanEnv(it) }
                .start()
            val s = p.inputStream.use { BoundedStreams.readUpTo(it, 4096).toString(Charsets.UTF_8) }.trim().lowercase()
            p.waitFor()
            if (s.isNotEmpty()) s else {
                val p2 = ProcessBuilder("getprop", "ro.board.platform")
                    .also { cleanEnv(it) }
                    .start()
                val s2 = p2.inputStream.use { BoundedStreams.readUpTo(it, 4096).toString(Charsets.UTF_8) }.trim().lowercase()
                p2.waitFor()
                s2
            }
        } catch (t: Throwable) {
            ""
        }
    }

    /**
     * 清掉会让动态链接器行为错乱的环境变量（只作用于该子进程）。
     * 与 VirtualMicEngine 的 `SHELL_ENV_CLEAN` 同一目的，但这里是 Java 层直接
     * 改 [ProcessBuilder] 的环境表，不经过 shell，因此不需要引号处理。
     */
    private fun cleanEnv(pb: ProcessBuilder) {
        runCatching {
            pb.environment().remove("LD_LIBRARY_PATH")
            pb.environment().remove("LD_PRELOAD")
            pb.environment().remove("LD_DEBUG")
        }
    }

    /** 共享件最小集合(shared.zip manifest 里应包含这些)。 */
    val REQUIRED_SHARED = arrayOf(
        "models/hubert_mix_def_t4800.bin",
        "models/rmvpe_fp32_64.bin.bin",
        "models/fcpe_256.bin",
        "models/df3r_T18_emb.onnx",
        "periphery/mel_basis.bin",
        "periphery/emb_params.npz",
        "periphery/sine_params.json",
        "periphery/cent_table.bin",
        "periphery/proj.bin"
    )

    /** 当前 App 能接受的最低共享件版本(manifest.version)。低于它禁止预载/推理。 */
    const val MIN_MODEL_VERSION = 1

    /** 已装共享件的 manifest 存档名(解压时从 shared.zip 里单独存出来)。 */
    const val SHARED_MANIFEST = "shared_manifest.json"

    /** 读取已装共享件版本;没装/读不到返回 0。 */
    fun installedSharedVersion(filesDir: File): Int {
        val f = File(filesDir, SHARED_MANIFEST)
        if (!f.isFile) return 0
        return try {
            readBoundedManifest(f).optInt("version", 0)
        } catch (e: Exception) {
            Log.w(TAG, "bad shared manifest", e)
            0
        }
    }

    fun rolesDir(filesDir: File): File {
        val roles = File(filesDir, "roles")
        require(roles.mkdirs() || roles.isDirectory) { "无法访问音色目录" }
        return roles
    }

    private val recoveryLock = Any()

    /** 正在拷贝或安装的临时包名。扫描音色随时会顺手清理残留，用着的包不能被当成残留删掉。 */
    private val incomingInUse = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Recover interrupted role swaps and remove stale scratch directories. */
    internal fun recoverPendingImports(filesDir: File) = synchronized(recoveryLock) {
        recoverAndCleanupImportsLocked(filesDir)
        PthInstall.recover(rolesDir(filesDir))
        // T-107 F1：附图只清中断残留与残缺目录；角色包本身不受附图影响。
        runCatching { com.rvc.app.pthimport.VoiceVariants.recover(com.rvc.app.pthimport.VoiceVariants.root(filesDir)) }
    }

    /**
     * T-107 F1：所有已安装角色当前引用的基础 QDQ 生成器摘要（附图按它归档、按引用回收）。
     * 读 manifest 的 files[] 摘要，不重算大文件。任何一个角色读不出就返回 null：
     * 调用方据此跳过回收（宁可少回收，绝不误删在用附图）。
     */
    internal fun liveGeneratorDigests(filesDir: File): Set<String>? {
        val out = HashSet<String>()
        for (dir in rolesDir(filesDir).listFiles().orEmpty()) {
            if (!dir.isDirectory || dir.name.startsWith(".")) continue
            val ok = runCatching { out += generatorDigests(readBoundedManifest(File(dir, "manifest.json"))) }.isSuccess
            if (!ok) return null
        }
        return out
    }

    private fun generatorDigests(manifest: JSONObject): Set<String> = generatorDigestList(manifest).toSet()

    /** 标准那一档在前。 */
    private fun generatorDigestList(manifest: JSONObject): List<String> {
        val expected = readExpected(manifest)
        return listOf("generator", "generator_b50").mapNotNull { expected[manifest.optString(it)] }
    }

    /** 这个目录里现在是哪个模型：清单上记着的几档生成器摘要，标准档在前。读不出来是空的。补快速声码器、改名都不变。 */
    internal fun modelDigests(roleDir: File): List<String> =
        runCatching { generatorDigestList(readBoundedManifest(File(roleDir, "manifest.json"))) }.getOrDefault(emptyList())

    internal fun mainDigest(roleDir: File): String? = modelDigests(roleDir).firstOrNull()

    internal fun readBoundedManifest(file: File): JSONObject =
        JSONObject(file.inputStream().use { it.readBoundedBytes(MAX_MANIFEST_BYTES).toString(Charsets.UTF_8) })

    private fun isValidInstalledRole(directory: File, modelId: String): Boolean = runCatching {
        directory.isDirectory && ArchivePathSafety.validateModelId(
            readBoundedManifest(File(directory, "manifest.json")).getString("model_id")
        ) == modelId
    }.getOrDefault(false)

    /** 清单上记的、磁盘上实有的，都和 [generators] 逐个对得上才算同一份权重；缺文件的旧音色复用了也用不了。 */
    private fun holdsSameWeights(existing: File, generators: List<File>): Boolean = runCatching {
        if (!ModelIntegrity.isStreamQdqRole(existing) || !ModelIntegrity.isComplete(existing)) return@runCatching false
        val staged = generators.filter { it.isFile }.associate { it.name to sha256(it) }
        RoleRegistrationPolicy.sameWeights(readExpected(readBoundedManifest(File(existing, "manifest.json"))), staged) &&
            RoleRegistrationPolicy.sameWeights(staged.mapValues { (name, _) -> sha256(File(existing, name)) }, staged)
    }.getOrDefault(false)

    private fun displayName(directory: File, modelId: String): String =
        readBoundedManifest(File(directory, "manifest.json")).optString("name").ifBlank { modelId }

    private fun recoverAndCleanupImportsLocked(filesDir: File) {
        SafeZipInstaller.recoverSharedTransactions(filesDir)
        filesDir.listFiles { file -> file.name.startsWith(".incoming-") && file.name !in incomingInUse }
            ?.forEach { if (it.isDirectory) it.deleteRecursively() else it.delete() }
        val root = rolesDir(filesDir).canonicalFile
        PthInstall.recover(root)
        val children = root.listFiles() ?: return
        val recovered = mutableSetOf<File>()
        val retainedBackups = mutableSetOf<File>()
        for (backup in children.filter { it.isDirectory && it.name.startsWith(".backup-") && !it.name.startsWith(".backup-shared-") }) {
            val suffix = backup.name.removePrefix(".backup-")
            val split = suffix.lastIndexOf('-')
            if (split <= 0) continue
            val id = suffix.substring(0, split)
            val stamp = suffix.substring(split + 1)
            if (stamp.length != 13 || !stamp.all(Char::isDigit)) { retainedBackups += backup; continue }
            val safeId = runCatching { ArchivePathSafety.validateModelId(id) }.getOrNull()
            if (safeId == null) { retainedBackups += backup; continue }
            val destination = runCatching { ArchivePathSafety.resolveContained(root, safeId) }.getOrNull()
            if (destination == null) { retainedBackups += backup; continue }
            if (!destination.exists()) {
                if (backup.renameTo(destination)) recovered += destination else retainedBackups += backup
            } else if (!isValidInstalledRole(destination, safeId)) {
                // Preserve both ambiguous directories; automated recovery must never delete user data.
                retainedBackups += backup
            }
        }
        root.listFiles()?.filter {
            it.isDirectory && (it.name.startsWith(".import-") ||
                (it.name.startsWith(".backup-") && !it.name.startsWith(".backup-shared-")))
        }?.filterNot { it in recovered || it in retainedBackups }?.forEach { scratch ->
            if (scratch.name.startsWith(".backup-") && !scratch.name.startsWith(".backup-shared-")) {
                val suffix = scratch.name.removePrefix(".backup-")
                val split = suffix.lastIndexOf('-')
                val id = suffix.takeIf { split > 0 }?.substring(0, split)
                val validId = id?.let { runCatching { ArchivePathSafety.validateModelId(it) }.getOrNull() }
                if (validId != null && !ArchivePathSafety.resolveContained(root, validId).exists()) {
                    // An unrecognized backup (timestamp malformed) may be the only recoverable copy.
                    return@forEach
                }
            }
            scratch.deleteRecursively()
        }
    }

    fun scanRoles(filesDir: File): List<RoleInfo> = synchronized(recoveryLock) {
        recoverAndCleanupImportsLocked(filesDir)
        val out = LinkedHashMap<String, RoleInfo>()

        scanPackagedRoles(rolesDir(filesDir), out)

        // ② 磁盘上已有的模型目录（这才是引擎实际加载的那一份）
        // 【v0.3.1 修：用户问"模型页为什么没有模型啊？我们不是有个胡桃模型吗"】
        // 根因：引擎按硬编码路径找模型（OrtQnnProbe.findModelDir 里写死了
        //   /sdcard/models/胡桃），而模型页只扫 filesDir/roles/ —— 那目录是空的。
        // 两套路径从来没打通：用户把模型放 /sdcard/models/xxx/ 就能用，
        // 但界面上一个都不显示，看起来像"没有模型"。
        // 这里补上磁盘扫描：任何含 hutao.onnx 的目录都算一个可用模型。
        val diskBases = listOf(
            File(android.os.Environment.getExternalStorageDirectory(), "models"),
            File(android.os.Environment.getExternalStorageDirectory(), "源码/模型"),
            File(filesDir, "onnx"),
        )
        scanDiskRoles(diskBases, out)
        out.values.sortedBy { it.name }
    }

    internal fun scanPackagedRoles(
        dir: File,
        out: MutableMap<String, RoleInfo>,
        onInvalid: (String) -> Unit = { Log.w(TAG, it) },
    ) {
        dir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.mapNotNull { rawDir ->
            val d = runCatching { ArchivePathSafety.resolveContained(dir, rawDir.name) }.getOrNull()
                ?: return@mapNotNull null
            if (d.canonicalFile != rawDir.canonicalFile) return@mapNotNull null
            val mf = File(d, "manifest.json")
            if (!mf.isFile) return@mapNotNull null
            try {
                val directoryId = ArchivePathSafety.validateModelId(d.name)
                val j = readBoundedManifest(mf)
                val manifestId = ArchivePathSafety.validateModelId(j.getString("model_id"))
                if (manifestId != directoryId) {
                    onInvalid("role manifest id mismatch: dir=${d.name}, manifest=$manifestId")
                    return@mapNotNull null
                }
                RoleInfo(
                    directoryId, j.optString("name", directoryId), d.canonicalFile, ModelPassport.read(j, d),
                    runCatching { generatorDigests(j) }.getOrDefault(emptySet()), BlendRecipe.read(j),
                )
            } catch (e: Exception) {
                onInvalid("bad role manifest: ${mf.name} (${e.javaClass.simpleName})")
                null
            }
        }?.forEach { out[it.modelId] = it }
    }

    internal fun scanDiskRoles(bases: List<File>, out: MutableMap<String, RoleInfo>) {
        for (base in bases) {
            if (!base.isDirectory) continue
            base.listFiles { f -> f.isDirectory }?.forEach { rawDir ->
                if (!ArchivePathSafety.isContainedDirectory(base, rawDir)) return@forEach
                if (!File(rawDir, "hutao.onnx").isFile) return@forEach
                val diskName = runCatching {
                    ArchivePathSafety.validateDiskDirectoryName(rawDir.name)
                }.getOrNull() ?: return@forEach
                val id = "disk:$diskName"
                if (!out.containsKey(id)) out[id] = RoleInfo(id, diskName, rawDir.canonicalFile)
            }
        }
    }

    /** 磁盘模型（disk:<名字>）对应的真实目录；角色包则走 rolesDir。 */
    fun resolveRoleDir(filesDir: File, modelId: String): File? {
        if (modelId.startsWith("disk:")) {
            val name = runCatching {
                ArchivePathSafety.validateDiskDirectoryName(modelId.removePrefix("disk:"))
            }.getOrNull() ?: return null
            for (base in listOf(
                File(android.os.Environment.getExternalStorageDirectory(), "models"),
                File(android.os.Environment.getExternalStorageDirectory(), "源码/模型"),
                File(filesDir, "onnx"),
            )) {
                // 先按原名找。
                // 【v0.4.18a / S1 修】原 alias 表达式 `listOf(name, if (name ==
                // "hutao") "胡桃" else "胡桃")` 两个分支恒为 "胡桃"，纯死代码；
                // 而且它让 disk:胡桃 有机会解析到英文 hutao 目录（文件不全的那份）。
                // 现在只按原名精确匹配，选哪个目录就加载哪个目录。
                for (cand in listOf(name)) {
                    val d = File(base, cand)
                    if (ArchivePathSafety.isContainedDirectory(base, d) && File(d, "hutao.onnx").isFile) return d.canonicalFile
                }
            }
            // 【v0.4.18a / S1 补】原名没找到 → 退回"所有候选目录里文件最全的
            // 那一份"。ONNX 引擎需要 hutao.onnx + hubert768v2.onnx + rmvpe.onnx
            // 三个文件（onnx_role.py create()），旧目录往往只塞了 hutao.onnx。
            // 按命中数排序取最高，避免再次加载残缺目录。
            val bases = listOf(
                File(android.os.Environment.getExternalStorageDirectory(), "models"),
                File(android.os.Environment.getExternalStorageDirectory(), "源码/模型"),
                File(filesDir, "onnx"),
            )
            return bases.filter { it.isDirectory }
                .flatMap { base -> base.listFiles { f -> f.isDirectory }?.filter { ArchivePathSafety.isContainedDirectory(base, it) } ?: emptyList() }
                .filter { File(it, "hutao.onnx").isFile }
                .map { it.canonicalFile }
                .maxByOrNull { d ->
                    listOf("hubert768v2.onnx", "rmvpe.onnx", "contentvec_10240.onnx", "contentvec.onnx")
                        .count { File(d, it).isFile }
                }
        }
        val safeId = runCatching { ArchivePathSafety.validateModelId(modelId) }.getOrNull() ?: return null
        val root = rolesDir(filesDir)
        val d = runCatching { ArchivePathSafety.resolveContained(root, safeId) }.getOrNull() ?: return null
        if (!d.isDirectory || d.name.startsWith(".")) return null
        val manifest = runCatching { readBoundedManifest(File(d, "manifest.json")) }.getOrNull() ?: return null
        val manifestId = runCatching { ArchivePathSafety.validateModelId(manifest.getString("model_id")) }.getOrNull()
        return if (manifestId == safeId) d else null
    }

    fun currentRoleId(prefs: SharedPreferences): String? =
        prefs.getString(PREF_ROLE, null)

    fun currentRoleDir(filesDir: File, prefs: SharedPreferences): String? {
        val id = currentRoleId(prefs) ?: return null
        return resolveRoleDir(filesDir, id)?.absolutePath
    }

    fun setCurrentRole(prefs: SharedPreferences, id: String?) {
        prefs.edit().putString(PREF_ROLE, id).apply()
    }

    /**
     * 删除角色包（仅限 App 私有 rolesDir 下、manifest 自证身份的单级目录）。
     *
     * 【P0 回归修复】历史实现复用 [resolveRoleDir] 定位目录，而那个函数是**只读加载**
     * 用的：它对 `disk:` 前缀会返回 `/sdcard/models/<名字>`，名字没命中时还会回退到
     * “所有候选目录里文件最全的那一份”。于是「删除外部磁盘模型」会把用户的真实模型
     * 目录整棵删掉，且因 fallback 可能删错到另一份目录——不可逆的数据丢失。
     *
     * 现在删除路径与加载路径彻底分离，只认 App 私有角色包，并且层层设防：
     *  1. `disk:` 前缀直接拒绝（外部磁盘目录归文件管理器管，App 不删）；
     *  2. modelId 必须是合法单级目录名（禁 `.` / `..` / `.前缀` / 路径分隔符）；
     *  3. 规范化后必须仍位于 rolesDir 之内；
     *  4. 目标必须存在、是目录、不以 `.` 开头，且 canonical 父目录严格等于 rolesDir；
     *  5. 目录内 manifest.json 必须可解析，且其 model_id 与目录名严格一致。
     * 只有全部满足才真正递归删除。整个过程持 [recoveryLock]，避免与导入/恢复并发。
     */
    /**
     * 【A3】「这个 modelId 对应的、由 App 拥有的角色目录」——**仅限持有 [recoveryLock] 时调用**。
     *
     * 把 `deleteRole()` / `renameRole()` 共用的 5 层防线收敛到一处，避免两处各写一份而漂移：
     *  1. `disk:` 前缀直接拒绝（外部磁盘目录归文件管理器管，App 既不删也不改名）；
     *  2. modelId 必须是合法单级目录名（禁 `.` / `..` / `.前缀` / 路径分隔符）；
     *  3. 规范化后必须仍位于 rolesDir 之内；
     *  4. 目标必须存在、是目录、不以 `.` 开头，且 canonical 父目录严格等于 rolesDir；
     *  5. 目录内 manifest.json 必须可按有界方式解析，且其 `model_id` 与目录名严格一致。
     *
     * @return 目录与其已解析的 manifest；任一层不满足返回 null。
     */
    private fun resolveOwnedRoleDirLocked(filesDir: File, modelId: String): Pair<File, JSONObject>? {
        if (modelId.startsWith("disk:")) return null
        val safeId = runCatching { ArchivePathSafety.validateModelId(modelId) }.getOrNull() ?: return null
        val root = runCatching { rolesDir(filesDir).canonicalFile }.getOrNull() ?: return null
        val dir = runCatching { ArchivePathSafety.resolveContained(root, safeId) }.getOrNull() ?: return null
        if (!dir.isDirectory || dir.name.startsWith(".")) return null
        if (runCatching { dir.canonicalFile.parentFile }.getOrNull() != root) return null
        val manifest = runCatching { readBoundedManifest(File(dir, "manifest.json")) }.getOrNull() ?: return null
        val manifestId = runCatching {
            ArchivePathSafety.validateModelId(manifest.getString("model_id"))
        }.getOrNull() ?: return null
        if (manifestId != safeId) return null
        return dir to manifest
    }

    /** 鲸变自己目录里、清单也对得上的那个音色；外面文件夹里的、没有的都是 null。 */
    internal fun ownDir(filesDir: File, modelId: String): File? = synchronized(recoveryLock) { resolveOwnedRoleDirLocked(filesDir, modelId)?.first }

    fun deleteRole(filesDir: File, prefs: SharedPreferences, modelId: String): Boolean = synchronized(recoveryLock) {
        val dir = resolveOwnedRoleDirLocked(filesDir, modelId)?.first ?: return@synchronized false
        val ok = runCatching { dir.deleteRecursively() }.getOrDefault(false)
        if (ok && currentRoleId(prefs) == modelId) {
            setCurrentRole(prefs, null)
        }
        if (ok) PresetStore.unpin(filesDir, modelId)
        // T-107 F1：同摘要的基础图可能被其它角色共用，按引用回收附图，在用的绝不删。
        if (ok) runCatching {
            liveGeneratorDigests(filesDir)?.let { live ->
                com.rvc.app.pthimport.VoiceVariants.pruneUnreferenced(com.rvc.app.pthimport.VoiceVariants.root(filesDir), live)
            }
        }
        ok
    }

    /**
     * 重命名角色（只改 manifest.json 的 `name`，不动 `model_id` / 目录名）。
     *
     * 【A3】与 [deleteRole] 共用 [resolveOwnedRoleDirLocked]：
     * - **彻底脱离 `resolveRoleDir()`** —— 那个函数对 `disk:` 会解析到 `/sdcard/models/<名字>`，
     *   旧实现会顺着它改写用户外部目录里的 `manifest.json`；现在 `disk:` 一律拒绝；
     * - 全程持 [recoveryLock]，避免与导入/恢复并发；
     * - 写回走**同目录临时文件 + 原子替换**（`fd.sync()` → `ATOMIC_MOVE`），
     *   中途异常只会留下一个待清理的 `.tmp`，**绝不会写坏原 `manifest.json`**。
     */
    fun renameRole(filesDir: File, modelId: String, newName: String): Boolean = synchronized(recoveryLock) {
        if (newName.isBlank() || newName.toByteArray(Charsets.UTF_8).size > 256 ||
            newName.any { it.code < 0x20 || it.code == 0x7f }
        ) {
            return@synchronized false
        }
        val dir = resolveOwnedRoleDirLocked(filesDir, modelId)?.first ?: return@synchronized false
        return@synchronized try {
            val j = readBoundedManifest(File(dir, "manifest.json"))
            j.put("name", newName.trim())
            writeManifestAtomically(File(dir, "manifest.json"), j.toString())
            true
        } catch (e: Exception) {
            Log.w(TAG, "rename role failed: $modelId", e)
            false
        }
    }

    /** 同目录临时文件 + 原子替换写 manifest；异常路径清理 `.tmp`，绝不先删原文件。 */
    private fun writeManifestAtomically(target: File, text: String) {
        val dir = target.parentFile ?: error("manifest 没有父目录")
        val temp = File(dir, ".manifest-${java.util.UUID.randomUUID()}.tmp")
        try {
            java.io.FileOutputStream(temp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            try {
                java.nio.file.Files.move(
                    temp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                // 同目录 rename 是次优回退；同样不先删原文件。
                require(temp.renameTo(target)) { "无法提交 manifest.json" }
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /**
     * T-133：给已经装好的音色多登记一张 [frames] 帧的生成器图（见 [com.rvc.app.pthimport.TierGraph]）。
     * 图先放进角色目录，清单最后才换：中途被杀时清单还是旧的，下次重做一遍就好。
     * 音色已经不在、不是应用自己目录里的那一份，或者清单里已经没有补图时用的那张原图（[madeFrom]），返回 false，什么也不动。
     */
    internal fun addGenerator(filesDir: File, roleDir: File, graph: File, frames: Int, outputRate: Int, madeFrom: String?): Boolean {
        val digest = sha256(graph)
        return synchronized(recoveryLock) {
            val (dir, manifest) = resolveOwnedRoleDirLocked(filesDir, roleDir.name) ?: return@synchronized false
            if (dir.canonicalFile != roleDir.canonicalFile || madeFrom !in readExpected(manifest).values) return@synchronized false
            val long = frames > com.rvc.app.nativeengine.GeneratorOutputRate.STD_FRAMES
            val name = dir.name + PthInstall.suffixes[if (long) 1 else 0]
            java.nio.file.Files.move(
                graph.toPath(), File(dir, name).toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            manifest.put(if (long) "generator_b50" else "generator", name)
            manifest.getJSONArray("files").put(JSONObject().put("name", name).put("sha256", digest))
            manifest.put("output_sr", (manifest.optJSONObject("output_sr") ?: JSONObject()).put(name, outputRate))
            writeManifestAtomically(File(dir, "manifest.json"), manifest.toString())
            true
        }
    }

    /**
     * 【A3】只读统计「无 journal 的孤立共享件备份」占用（持 [recoveryLock]，与导入互斥）。
     */
    internal fun retainedSharedSummary(filesDir: File): SafeZipInstaller.RetainedSharedSummary = synchronized(recoveryLock) {
        SafeZipInstaller.retainedSharedSummary(filesDir)
    }

    /**
     * 【A3】清理「无 journal 的孤立共享件备份」，返回清理个数（持 [recoveryLock]，与导入互斥）。
     * 具体安全边界见 [SafeZipInstaller.purgeRetainedSharedTransactions]。
     */
    internal fun purgeRetainedSharedTransactions(filesDir: File): Int = synchronized(recoveryLock) {
        SafeZipInstaller.purgeRetainedSharedTransactions(filesDir)
    }

    /**
     * 「放一张自己的图片」：系统照片选择器选中的图片 → 居中裁成正方形 → 缩到 ≤512px → WebP（≤300 KB）
     * 存为角色目录的 [CustomCoverPolicy.FILE_NAME]。不碰包内原有的 avatar / cover，
     * 「去掉这张图片」（[restoreDefaultCover]）只需删掉这一个文件。
     * 防 OOM：原文件先有界拷贝（32 MiB），ImageDecoder 按 2 的幂次降采样后再解码（并自动应用 EXIF 方向）。
     * 私有角色与 /sdcard/models 下的 disk: 角色都支持。
     */
    fun importCustomCover(context: Context, uri: Uri, filesDir: File, modelId: String): File {
        val dir = resolveRoleDir(filesDir, modelId)?.canonicalFile
            ?: error("目标模型目录不存在")
        if (!dir.isDirectory) error("目标模型目录不可用")
        // 临时文件用非图片后缀，别的地方不会把写到一半的当成图片。
        val source = File(dir, ".cover-src-${System.nanoTime()}.tmp")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                source.outputStream().use { output ->
                    BoundedStreams.copyBounded(input, output, CustomCoverPolicy.MAX_SOURCE_BYTES, "图片超过 32 MiB 上限")
                }
            } ?: error("无法读取所选图片")
            require(source.length() > 0L) { "所选图片为空" }
            saveCover(source, dir, modelId, keepOld = false)
            return File(dir, CustomCoverPolicy.FILE_NAME)
        } finally {
            source.delete()
        }
    }

    /**
     * 压缩包里作者自己带的那张图片，装好音色后替它放上，裁剪和压缩与自己选的一样。
     * 这个音色已经有图片了就不动，返回 false：用户放的那张永远不会被别人的包换掉。
     */
    internal fun addPackedCover(filesDir: File, modelId: String, picture: ByteArray): Boolean {
        val dir = resolveRoleDir(filesDir, modelId)?.canonicalFile?.takeIf { it.isDirectory } ?: return false
        if (hasCustomCover(dir)) return false
        val source = File(dir, ".cover-src-${System.nanoTime()}.tmp")
        try {
            source.writeBytes(picture)
            return saveCover(source, dir, modelId, keepOld = true)
        } finally {
            source.delete()
        }
    }

    private val coverLock = Any()

    /** 把写好的 [temp] 换成 [dir] 里的那张图片。[keepOld] 时已经有了就不换，返回 false。 */
    internal fun placeCover(temp: File, dir: File, keepOld: Boolean): Boolean = synchronized(coverLock) {
        val target = File(dir, CustomCoverPolicy.FILE_NAME)
        if (keepOld && target.exists()) return@synchronized false
        try {
            java.nio.file.Files.move(temp.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            require(temp.renameTo(target)) { "图片没能保存" }
        }
        true
    }

    /** 解码、裁方、压缩 [source]，放进 [dir]。 */
    private fun saveCover(source: File, dir: File, modelId: String, keepOld: Boolean): Boolean {
        val temp = File(dir, ".cover-out-${System.nanoTime()}.tmp")
        try {
            temp.writeBytes(squeezeCover(source))
            val placed = placeCover(temp, dir, keepOld)
            android.util.Log.i("RoleManager", "cover role=$modelId placed=$placed")
            return placed
        } finally {
            temp.delete()
        }
    }

    /** 解码、居中裁方、缩到 512、压成不超过 300 KB 的 WebP。不是图片、太大、太细长的都抛出原因。 */
    internal fun squeezeCover(source: File): ByteArray {
        var decoded: android.graphics.Bitmap? = null
        var square: android.graphics.Bitmap? = null
        var scaled: android.graphics.Bitmap? = null
        try {
            val bmp = runCatching {
                android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(source)) { decoder, info, _ ->
                    val w = info.size.width
                    val h = info.size.height
                    require(CustomCoverPolicy.acceptableSource(w, h)) { "图片尺寸过大（${w}×${h}）" }
                    // 复审 #7：同时按短边与内存预算（按本机堆上限收紧）算采样，超长图不整幅解进内存。
                    val sample = CustomCoverPolicy.sampleSize(
                        w, h, maxDecodePixels = CustomCoverPolicy.decodeBudgetPixels(Runtime.getRuntime().maxMemory()),
                    )
                    require(CustomCoverPolicy.thickEnough(w, h, sample)) { "图片过于细长（${w}×${h}），请先裁剪一下" }
                    decoder.setTargetSampleSize(sample)
                    decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }.getOrElse { throw IllegalArgumentException(it.message?.takeIf { m -> m.startsWith("图片") } ?: "所选文件不是可读取的图片") }
            decoded = bmp
            val crop = CustomCoverPolicy.centerSquare(bmp.width, bmp.height)
            val sq = android.graphics.Bitmap.createBitmap(bmp, crop.x, crop.y, crop.side, crop.side)
            square = sq
            val side = CustomCoverPolicy.outputSide(crop.side)
            val out = if (side == sq.width) sq else android.graphics.Bitmap.createScaledBitmap(sq, side, side, true)
            scaled = out
            @Suppress("DEPRECATION")
            val format = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                android.graphics.Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                android.graphics.Bitmap.CompressFormat.WEBP
            }
            var bytes = ByteArray(0)
            val quality = CustomCoverPolicy.pickQuality { q ->
                val buf = java.io.ByteArrayOutputStream()
                out.compress(format, q, buf)
                bytes = buf.toByteArray()
                bytes.size
            } ?: error("图片压缩后仍超过 300 KB")
            require(bytes.isNotEmpty()) { "图片编码失败" }
            android.util.Log.i("RoleManager", "cover ${side}px q=$quality ${bytes.size}B")
            return bytes
        } finally {
            scaled?.takeIf { it !== square }?.recycle()
            square?.takeIf { it !== decoded }?.recycle()
            decoded?.recycle()
        }
    }

    /** 「去掉这张图片」：只删放上去的那张；返回是否真的删除了。 */
    fun restoreDefaultCover(filesDir: File, modelId: String): Boolean {
        val dir = resolveRoleDir(filesDir, modelId)?.canonicalFile ?: return false
        val f = File(dir, CustomCoverPolicy.FILE_NAME)
        return f.isFile && f.delete()
    }

    fun hasCustomCover(dir: File?): Boolean = dir != null && File(dir, CustomCoverPolicy.FILE_NAME).isFile

    fun isSharedReady(filesDir: File): Boolean =
        REQUIRED_SHARED.all { File(filesDir, it).isFile }

    /** 从 SAF content:// 导入 shared.zip 或 role.zip;返回 model_id(shared 返回 "shared")。 */
    fun importUri(context: Context, uri: Uri, filesDir: File): String =
        importUri(context, uri, filesDir) { zip -> importZipFile(zip, filesDir) }

    /** 把选中的压缩包拷成临时文件交给 [install]。来源的流只开一次、拷完就关，之后慢慢装也不占着它。 */
    internal fun <T> importUri(context: Context, uri: Uri, filesDir: File, isCancelled: () -> Boolean = { false }, install: (File) -> T): T =
        withIncoming(filesDir) { tmp ->
            // 【A2】部分第三方 provider 的 SIZE 元查询会抛 SecurityException /
            // UnsupportedOperationException；元查询只是优化提示，失败不应阻断导入——
            // 真正的硬保护是下面的流式 2 GiB 上限。
            val declaredSize = runCatching {
                context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
                    ?.use { cursor -> if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L }
                    ?: -1L
            }.getOrDefault(-1L)
            require(declaredSize < 0L || declaredSize <= SafeZipInstaller.MAX_ARCHIVE_BYTES) { "ZIP 文件超过 2 GiB 导入上限" }
            // 【A2】整个导入只打开一次流：前 4 字节魔数校验与有界拷贝在同一条流里完成，
            // 兼容微信/QQ 那种「同一 URI 只能 openInputStream 一次」的一次性管道 provider。
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().buffered().use { output ->
                    BoundedStreams.copyZipStreamBounded(
                        CancellableInput(input, isCancelled),
                        output,
                        SafeZipInstaller.MAX_ARCHIVE_BYTES,
                        "ZIP 压缩文件超过 2 GiB 导入上限",
                    )
                }
            } ?: error("无法打开所选文件")
            install(tmp)
        }

    /** 最外层有 manifest.json 的，是鲸变自己的角色包或共享件；别的当成装着 .pth / .index 的普通压缩包。 */
    internal fun isRolePackage(zip: File): Boolean =
        runCatching { MiniZip(zip).use { z -> z.entries().any { it.name == "manifest.json" } } }
            .getOrElse { runCatching { readManifest(zip) }.isSuccess }

    /** 是不是公共文件（底模、音高模型这些）的包。读不出清单的不算。 */
    internal fun isSharedPackage(zip: File): Boolean = runCatching { readManifest(zip).optString("type", "role") == "shared" }.getOrDefault(false)

    /** 借一个临时包给 [block] 用。用完就删；用着的时候残留清理不会碰它（安装的第一步就是清残留）。 */
    internal fun <T> withIncoming(filesDir: File, block: (File) -> T): T {
        val tmp = SafeZipInstaller.newScratchFile(filesDir, ".incoming")
        incomingInUse += tmp.name
        try {
            return block(tmp)
        } finally {
            tmp.delete()
            incomingInUse -= tmp.name
        }
    }

    /**
     * 安装一个角色包或共享件，返回角色 ID（共享件返回 "shared"）。
     *
     * 手机里已经有同一个 ID 的音色时抛 [VoiceKept]，那个音色的目录一个字节都不动：旧权重、自选图都是用户的，
     * 不能因为别人的包恰好同 ID 就换掉。检查和安装在同一把锁里，不会有人插进来。
     * 那个 ID 的文件夹在、却读不出是谁的，也不动它：新的另起名字，返回的是新名字。
     */
    fun importZipFile(zip: File, filesDir: File, expectedModelId: String? = null): String = synchronized(recoveryLock) {
        require(zip.isFile && zip.length() in 1..SafeZipInstaller.MAX_ARCHIVE_BYTES) { "ZIP 文件为空或超过 2 GiB 导入上限" }
        recoverAndCleanupImportsLocked(filesDir)
        val manifest = readManifest(zip)
        checkArch(manifest)
        val type = manifest.optString("type", "role")
        if (type == "shared") {
            extractShared(zip, filesDir, manifest)
            return@synchronized "shared"
        } else {
            val modelId = ArchivePathSafety.validateModelId(manifest.getString("model_id"))
            expectedModelId?.let {
                require(ArchivePathSafety.validateModelId(it) == modelId) { "下载角色 ID 与音色包清单不一致" }
            }
            val root = rolesDir(filesDir).canonicalFile
            val dest = ArchivePathSafety.resolveContained(root, modelId)
            if (isValidInstalledRole(dest, modelId)) throw VoiceKept(modelId, displayName(dest, modelId))
            // T-196：那个名字的文件夹在、记录却丢了或坏了：里面的模型和图还是用户的，原样留着，新的另起名字。
            val targetId = if (PthInstall.occupied(root, modelId)) PthInstall.freeId(root, modelId) else modelId
            val staging = SafeZipInstaller.newScratchDir(root, ".import")
            val backupRoot = File(root, ".backup-$targetId-${System.currentTimeMillis()}")
            require(backupRoot.name.toByteArray(Charsets.UTF_8).size <= 200) { "角色备份目录名超过 200 字节" }
            try {
                SafeZipInstaller.extractAndVerify(
                    zip = zip,
                    stagingRoot = staging,
                    expectedSha256 = readExpected(manifest),
                    metadataEntries = setOf("manifest.json"),
                )
                val installedManifest = readBoundedManifest(File(staging, "manifest.json"))
                require(ArchivePathSafety.validateModelId(installedManifest.getString("model_id")) == modelId) {
                    "音色包内 manifest 与导入目录不一致"
                }
                if (targetId != modelId) {
                    PthInstall.renameTo(File(staging, "manifest.json"), targetId)
                    android.util.Log.w("RoleManager", "\"$modelId\" exists without a readable manifest; kept, installing as \"$targetId\"")
                }
                SafeZipInstaller.promoteDirectoryTransactionally(
                    staging = staging,
                    destination = ArchivePathSafety.resolveContained(root, targetId),
                    backup = backupRoot,
                )
                targetId
            } finally {
                if (staging.exists()) staging.deleteRecursively()
                // Never delete a remaining backup here: promotion may have failed to restore it.
                // recoverAndCleanupImportsLocked owns backup cleanup/recovery on the next access.
            }
        }
    }

    fun isStreamQdqRole(dir: File): Boolean = ModelIntegrity.isStreamQdqRole(dir)

    /** Backward-compatible dual-tier registration entry point. */
    fun registerImportedRole(
        filesDir: File,
        vid: String,
        generatorStd: File,
        generatorB50: File,
        indexBin: File?,
        sr: Int,
        version: String,
    ): String = registerImportedRole(filesDir, vid, generatorStd as File?, generatorB50 as File?, indexBin, sr, version, true)

    /** Registration supporting a single available tier; old seven-argument callers remain intact. */
    fun registerImportedRole(
        filesDir: File,
        vid: String,
        generatorStd: File?,
        generatorB50: File?,
        indexBin: File?,
        sr: Int,
        version: String,
        allowSingleTier: Boolean,
        /** P0：生成器文件名 → 输出采样率（导入干跑实测）；写入 manifest 的 output_sr，空则不写。 */
        outputSampleRates: Map<String, Int> = emptyMap(),
        info: PthImport.Info? = null,
        indexNote: String? = null,
    ): String = registerImportedRoleDetailed(
        filesDir, vid, generatorStd, generatorB50, indexBin, sr, version, allowSingleTier, outputSampleRates, info, indexNote,
    ).id

    /**
     * 复审 #9：注册并说明结果——新建 / 同一份权重复用 / 重名冲突另起新 ID（见 [RoleRegistrationPolicy]）。
     * 手机里已有的同 ID 音色，不管什么格式、缺没缺文件，一个字节都不动：证明得了是同一份权重才复用（清掉本次暂存），
     * 其余一律另存。检查和安装在同一把锁里；先收拾上次没装完的，免得把还在备份里的旧音色当成没有。
     * 文件夹在、记录却坏了的同样留着，见 [RoleRegistrationPolicy.Registration.damaged]。
     */
    fun registerImportedRoleDetailed(
        filesDir: File,
        vid: String,
        generatorStd: File?,
        generatorB50: File?,
        indexBin: File?,
        sr: Int,
        version: String,
        allowSingleTier: Boolean,
        outputSampleRates: Map<String, Int> = emptyMap(),
        /** T-133：原模型的结构，记进 manifest 供「模型体检身份证」显示。 */
        info: PthImport.Info? = null,
        /** T-133：附带的索引没用上的原因，同样记进 manifest。 */
        indexNote: String? = null,
        /** T-239：调色调出来的，配方记进 manifest。同一份配方调两次就是两个音色，不拿旧的顶替。 */
        recipe: BlendRecipe? = null,
        /** 列表里显示的名字，不写就用 ID。 */
        title: String? = null,
    ): RoleRegistrationPolicy.Registration = synchronized(recoveryLock) {
        ArchivePathSafety.validateModelId(vid)
        var generators = listOfNotNull(generatorStd, generatorB50)
        require(generators.isNotEmpty() && (!allowSingleTier && generators.size == 2 || allowSingleTier)) { "至少需要一个生成器档位" }
        recoverAndCleanupImportsLocked(filesDir)
        val root = rolesDir(filesDir).canonicalFile
        val existing = ArchivePathSafety.resolveContained(root, vid)
        val staging = generators.first().parentFile ?: throw IllegalArgumentException("生成器文件无父目录：${generators.first().name}")
        var targetId = vid
        var outcome = RoleRegistrationPolicy.Outcome.CREATED
        val healthy = isValidInstalledRole(existing, vid)
        // T-196：文件夹在，和读不读得出是谁的，是两回事。读不出来的也不能盖上去。
        val damaged = !healthy && PthInstall.occupied(root, vid)
        if (healthy || damaged) {
            if (healthy && recipe == null && holdsSameWeights(existing, generators)) {
                // T-189：以前装的没有快速声码器的权重，这次做出来的补给它；别的文件不动。
                val patch = com.rvc.app.pthimport.FastDecoder.adopt(staging, existing)
                if (staging.name.startsWith(".pth-stage-") && staging.canonicalFile.parentFile == root) {
                    runCatching { staging.deleteRecursively() }
                }
                return@synchronized RoleRegistrationPolicy.Registration(vid, RoleRegistrationPolicy.Outcome.REUSED_SAME, patch = patch)
            }
            targetId = PthInstall.freeId(root, vid)
            outcome = RoleRegistrationPolicy.Outcome.RENAMED_CONFLICT
            android.util.Log.i("RoleManager", "same-name role \"$vid\" ${if (damaged) "has no readable manifest" else "has different weights"}; registering as \"$targetId\"")
        }
        require(staging.canonicalFile.parentFile == root) { "暂存目录必须直接位于 roles 目录内" }
        require(staging.name.startsWith(".pth-stage-")) { "暂存目录名无效：${staging.name}" }
        require(generators.all { it.parentFile?.canonicalFile == staging.canonicalFile && it.isFile && it.length() > 0 }) { "生成器文件无效或不在同一暂存目录" }
        // 重名另存：暂存里以原 ID 开头的生成器 / 索引文件改成新 ID 前缀（安装器要求生成器名以角色 ID 开头）。
        fun renamedForTarget(f: File?): File? {
            if (f == null || targetId == vid || !f.name.startsWith(vid)) return f
            if (f.parentFile?.canonicalFile != staging.canonicalFile) return f
            val renamed = File(staging, targetId + f.name.removePrefix(vid))
            require(f.renameTo(renamed)) { "重名另存时无法重命名暂存文件：${f.name}" }
            return renamed
        }
        val rateByOldName = outputSampleRates
        val oldStdName = generatorStd?.name
        val oldB50Name = generatorB50?.name
        val generatorStd = renamedForTarget(generatorStd)
        val generatorB50 = renamedForTarget(generatorB50)
        val indexBin = renamedForTarget(indexBin)
        val outputSampleRates = buildMap {
            if (oldStdName != null && generatorStd != null) rateByOldName[oldStdName]?.let { r -> put(generatorStd.name, r) }
            if (oldB50Name != null && generatorB50 != null) rateByOldName[oldB50Name]?.let { r -> put(generatorB50.name, r) }
        }
        generators = listOfNotNull(generatorStd, generatorB50)
        val stagedIndex = when {
            indexBin == null -> null
            indexBin.parentFile?.canonicalFile == staging.canonicalFile -> indexBin
            else -> {
                require(indexBin.isFile && indexBin.length() > 0) { "索引文件无效：${indexBin.name}" }
                File(staging, IndexConvert.FILE_NAME).also { target ->
                    indexBin.inputStream().use { input -> target.outputStream().use { output -> input.copyTo(output, 64 * 1024) } }
                    require(target.length() == indexBin.length()) { "索引拷贝不完整" }
                }
            }
        }
        try {
            val files = generators + listOfNotNull(stagedIndex)
            val manifest = JSONObject().apply {
                put("model_id", targetId); put("name", title ?: targetId); put("author", if (recipe == null) "第三方（端上直导）" else "端上调色")
                put("license", "第三方模型，使用前请确认授权"); put("runtime", "stream-qdq")
                put("rvc_version", version); put("sr", sr)
                info?.let { put(ModelPassport.KEY, ModelPassport.record(it, indexNote)) }
                recipe?.let { put(BlendRecipe.KEY, it.toJson()) }
                generatorStd?.let { put("generator", it.name) }
                generatorB50?.let { put("generator_b50", it.name) }
                if (stagedIndex != null) put("index", stagedIndex.name)
                val rates = generators.mapNotNull { g -> outputSampleRates[g.name]?.let { g.name to it } }
                if (rates.isNotEmpty()) put("output_sr", JSONObject().apply { rates.forEach { (n, r) -> put(n, r) } })
                put("files", org.json.JSONArray().apply {
                    for (f in files) put(JSONObject().apply {
                        put("name", ArchivePathSafety.validateRelativePath(f.name)); put("sha256", sha256(f))
                    })
                })
            }
            val manifestText = manifest.toString()
            require(manifestText.toByteArray(Charsets.UTF_8).size <= MAX_MANIFEST_BYTES) { "manifest.json 超过 256 KiB 上限" }
            File(staging, "manifest.json").writeText(manifestText)
            verifyFiles(staging, readExpected(readBoundedManifest(File(staging, "manifest.json"))))
            RoleRegistrationPolicy.Registration(PthInstall.publish(root, staging, targetId), outcome, damaged)
        } catch (e: Exception) {
            runCatching { if (staging.exists()) staging.deleteRecursively() }
            throw e
        }
    }

    /** T-196：手机里的同名音色好好的，只差快速声码器的权重。[tier] 是它现有的档位，[voice] 用来核对是不是同一个音色。 */
    internal class DecoderGap(val id: String, val name: String, val tier: String, val voice: String)

    /** [vid] 能不能只补一个文件。没有这个音色、它缺文件、格式太旧、或者已经有了，都返回 null。要读完整个模型，只在 IO 线程调用。 */
    internal fun decoderGap(filesDir: File, vid: String): DecoderGap? {
        val dir = resolveRoleDir(filesDir, vid) ?: return null
        if (!ModelIntegrity.isStreamQdqRole(dir) || !ModelIntegrity.isComplete(dir)) return null
        if (com.rvc.app.pthimport.FastDecoder.find(dir).pack != null) return null
        val (tier, voice) = voiceMark(dir) ?: return null
        return DecoderGap(vid, displayName(dir, vid), tier, voice)
    }

    /** 装好的模型是哪一档、里面认音色的那张权重的摘要。 */
    private fun voiceMark(dir: File): Pair<String, String>? = runCatching {
        val manifest = readBoundedManifest(File(dir, "manifest.json"))
        val (tier, name) = listOf("std" to "generator", "b50" to "generator_b50")
            .firstNotNullOf { (label, key) -> manifest.optString(key).takeIf { it.isNotBlank() }?.let { label to it } }
        val weight = "n.${com.rvc.app.pthimport.DecoderPack.VOICE_WEIGHT}"
        val generator = ArchivePathSafety.resolveContained(dir, ArchivePathSafety.validateRelativePath(name))
        com.rvc.app.pthimport.InitializerDigests.read(generator, setOf(weight))[weight]?.let { tier to it }
    }.getOrNull()

    /**
     * T-196：同一份 .pth 又导入一次，只把快速声码器的权重补给装好的那个音色，模型、索引、封面、名字和当前选择都不动。
     * 放进去之前在锁里重新核对一遍：转换的这一两分钟里，那个音色可能已经被删了或换了。暂存不管成不成都清掉。
     */
    internal fun patchDecoder(filesDir: File, gap: DecoderGap, staging: File): FastPatch? = synchronized(recoveryLock) {
        val root = rolesDir(filesDir).canonicalFile
        require(staging.canonicalFile.parentFile == root && staging.name.startsWith(".pth-stage-")) { "暂存目录名无效：${staging.name}" }
        try {
            recoverAndCleanupImportsLocked(filesDir)
            val dir = resolveRoleDir(filesDir, gap.id)?.takeIf(ModelIntegrity::isComplete)
                ?: return@synchronized FastPatch(FastPatch.Outcome.FAILED, "原来的音色刚刚被删掉或改动过")
            val voice = voiceMark(dir)?.second
            if (voice != gap.voice) return@synchronized FastPatch(FastPatch.Outcome.OTHER_VOICE)
            com.rvc.app.pthimport.FastDecoder.adopt(staging, dir, voice)
        } finally {
            runCatching { staging.deleteRecursively() }
        }
    }

    private fun readManifest(zip: File): JSONObject {
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            var entryCount = 0
            var precedingBytes = 0L
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                require(entryCount <= SafeZipInstaller.MAX_ARCHIVE_ENTRIES) { "ZIP 条目数量超过限制" }
                if (entry.name == "manifest.json") {
                    val bytes = zis.readBoundedBytes(MAX_MANIFEST_BYTES)
                    return JSONObject(bytes.toString(Charsets.UTF_8))
                }
                var fileBytes = 0L
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = zis.read(buffer)
                    if (count < 0) break
                    fileBytes += count
                    precedingBytes += count
                    require(fileBytes <= SafeZipInstaller.MAX_ENTRY_BYTES) { "manifest 前的 ZIP 条目过大" }
                    require(precedingBytes <= SafeZipInstaller.MAX_TOTAL_BYTES) { "manifest 前的 ZIP 展开总量过大" }
                }
                zis.closeEntry()
            }
        }
        throw RuntimeException("zip 根目录没有 manifest.json")
    }

    private fun java.io.InputStream.readBoundedBytes(maxBytes: Int): ByteArray =
        BoundedStreams.readBounded(this, maxBytes, "manifest.json 超过 ${maxBytes / 1024} KiB 限制")

    private fun checkArch(m: JSONObject) {
        val arch = m.optString("arch")
        if (arch.isNotEmpty() && arch != EXPECTED_ARCH) {
            throw RuntimeException("架构不匹配:包是 $arch,本机需要 $EXPECTED_ARCH")
        }
    }

    @Synchronized
    private fun extractShared(zip: File, filesDir: File, manifest: JSONObject) {
        val expected = readExpected(manifest)
        // shared.zip writes only an allowlisted file set into private storage.
        val allowed = REQUIRED_SHARED.toSet()
        require(expected.keys == allowed) {
            "共享件清单必须且只能包含全部 ${allowed.size} 个共享件文件"
        }
        val root = filesDir.canonicalFile
        val staging = SafeZipInstaller.newScratchDir(root, ".import")
        val transaction = SafeZipInstaller.newScratchDir(root, ".backup-shared")
        val manifestStage = File(staging, SHARED_MANIFEST)
        try {
            SafeZipInstaller.extractAndVerify(
                zip = zip,
                stagingRoot = staging,
                expectedSha256 = expected,
                limits = SafeZipInstaller.DEFAULT_LIMITS,
            )
            manifestStage.writeText(manifest.toString())
            SafeZipInstaller.promoteSharedTransactionally(
                stagingRoot = staging,
                targetRoot = root,
                relativePaths = expected.keys,
                transactionDir = transaction,
                transactionManifest = manifestStage,
            )
        } finally {
            if (staging.exists()) staging.deleteRecursively()
            // If no journal was written, nothing had started to replace live files; otherwise
            // keep the transaction directory for startup recovery if rollback itself failed.
            if (transaction.exists() && !File(transaction, "journal.json").exists()) {
                transaction.deleteRecursively()
            }
        }
    }

    private fun extractVerified(zip: File, dest: File, manifest: JSONObject) {
        SafeZipInstaller.extractAndVerify(
            zip = zip,
            stagingRoot = dest,
            expectedSha256 = readExpected(manifest),
            metadataEntries = setOf("manifest.json"),
            limits = SafeZipInstaller.DEFAULT_LIMITS,
        )
    }

    private fun readExpected(manifest: JSONObject): Map<String, String> {
        val arr = manifest.getJSONArray("files")
        require(arr.length() in 1..MAX_MANIFEST_FILES) { "manifest 文件数量无效" }
        val map = HashMap<String, String>(arr.length())
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            val name = f.getString("name")
            // 预先验证整份清单，确保发现坏路径时尚未写入任何目标。
            ArchivePathSafety.validateRelativePath(name)
            val sha = f.getString("sha256").lowercase()
            require(sha.matches(Regex("[0-9a-f]{64}"))) { "文件校验值格式错误: $name" }
            require(map.put(name, sha) == null) { "文件清单重复: $name" }
        }
        return map
    }

    private fun verifyFiles(root: File, expected: Map<String, String>) {
        val missing = expected.keys.filter { !ArchivePathSafety.resolveContained(root, it).isFile }
        if (missing.isNotEmpty()) throw RuntimeException("解压后缺文件: ${missing.joinToString()}")
        val bad = expected.filter { (name, sha) ->
            sha256(ArchivePathSafety.resolveContained(root, name)) != sha
        }.keys
        if (bad.isNotEmpty()) throw RuntimeException("SHA256 校验失败: ${bad.joinToString()}")
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
