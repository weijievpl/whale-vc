package com.rvc.app

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.io.File
import android.webkit.MimeTypeMap
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** 角色信息(从 filesDir/roles/<model_id>/manifest.json 读)。 */
data class RoleInfo(val modelId: String, val name: String, val dir: File)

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

    /** 返回缺失项；空列表 = 完整。 */
    fun missing(dir: File): List<String> {
        val miss = ArrayList<String>()
        for (f in REQUIRED) if (!File(dir, f).isFile) miss += f
        if (FEATURE_ANY.none { File(dir, it).isFile }) miss += FEATURE_ANY.joinToString(" / ")
        return miss
    }

    fun isComplete(dir: File): Boolean = missing(dir).isEmpty()

    /** 给 UI 看的一句话原因。 */
    fun reason(dir: File): String? {
        val m = missing(dir)
        return if (m.isEmpty()) null else "缺 " + m.joinToString("、")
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
            val s = p.inputStream.bufferedReader().readText().trim().lowercase()
            p.waitFor()
            if (s.isNotEmpty()) s else {
                val p2 = ProcessBuilder("getprop", "ro.board.platform")
                    .also { cleanEnv(it) }
                    .start()
                val s2 = p2.inputStream.bufferedReader().readText().trim().lowercase()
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
            JSONObject(f.readText()).optInt("version", 0)
        } catch (e: Exception) {
            Log.w(TAG, "bad shared manifest", e)
            0
        }
    }

    fun rolesDir(filesDir: File): File = File(filesDir, "roles").apply { mkdirs() }


    fun scanRoles(filesDir: File): List<RoleInfo> {
        val out = LinkedHashMap<String, RoleInfo>()

        // ① 角色包（filesDir/roles/<id>/manifest.json）
        val dir = rolesDir(filesDir)
        dir.listFiles { f -> f.isDirectory }?.mapNotNull { d ->
            val mf = File(d, "manifest.json")
            if (!mf.isFile) return@mapNotNull null
            try {
                val j = JSONObject(mf.readText())
                RoleInfo(j.getString("model_id"),
                         j.optString("name", j.getString("model_id")), d)
            } catch (e: Exception) {
                Log.w(TAG, "bad role manifest: $mf", e)
                null
            }
        }?.forEach { out[it.modelId] = it }

        // ② 磁盘上已有的模型目录（这才是引擎实际加载的那一份）
        // 【v0.3.1 修：用户问"模型页为什么没有模型啊？我们不是有个胡桃模型吗"】
        // 根因：引擎按硬编码路径找模型（OrtQnnProbe.findModelDir 里写死了
        //   /sdcard/models/胡桃），而模型页只扫 filesDir/roles/ —— 那目录是空的。
        // 两套路径从来没打通：用户把模型放 /sdcard/models/xxx/ 就能用，
        // 但界面上一个都不显示，看起来像"没有模型"。
        // 这里补上磁盘扫描：任何含 hutao.onnx 的目录都算一个可用模型。
        for (base in listOf(
            File(android.os.Environment.getExternalStorageDirectory(), "models"),
            File(android.os.Environment.getExternalStorageDirectory(), "源码/模型"),
            File(filesDir, "onnx"),
        )) {
            if (!base.isDirectory) continue
            base.listFiles { f -> f.isDirectory }?.forEach { d ->
                if (!File(d, "hutao.onnx").isFile) return@forEach
                // id 用 "disk:<目录名>"。
                // 【v0.4.18a / S1 修】不再把"胡桃"映射成 "hutao"——那个映射是
                // 为了让老预设复用，但实际后果是 /sdcard/models/hutao（旧残缺
                // 目录）和 /sdcard/models/胡桃（新完整目录）撞成同一个 ID，
                // 而扫描顺序先命中英文目录，导致引擎永远加载文件不全的那份
                // （真机实证：报 hubert768v2.onnx 不存在，重试无效）。
                // 现在每个目录都是独立卡片，名字只用于显示。
                val id = "disk:" + d.name
                // 去重只针对【同一路径】重复出现（理论上不会发生，防御性保留）。
                if (out.containsKey(id)) return@forEach
                out[id] = RoleInfo(id, d.name, d)
            }
        }
        return out.values.sortedBy { it.name }
    }

    /** 磁盘模型（disk:<名字>）对应的真实目录；角色包则走 rolesDir。 */
    fun resolveRoleDir(filesDir: File, modelId: String): File? {
        if (modelId.startsWith("disk:")) {
            val name = modelId.removePrefix("disk:")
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
                    if (File(d, "hutao.onnx").isFile) return d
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
                .flatMap { it.listFiles { f -> f.isDirectory }?.toList() ?: emptyList() }
                .filter { File(it, "hutao.onnx").isFile }
                .maxByOrNull { d ->
                    listOf("hubert768v2.onnx", "rmvpe.onnx", "contentvec_10240.onnx", "contentvec.onnx")
                        .count { File(d, it).isFile }
                }
        }
        val d = File(rolesDir(filesDir), modelId)
        return if (File(d, "manifest.json").isFile) d else null
    }

    fun currentRoleId(prefs: SharedPreferences): String? =
        prefs.getString(PREF_ROLE, null)

    fun currentRoleDir(filesDir: File, prefs: SharedPreferences): String? {
        val id = currentRoleId(prefs) ?: return null
        val dir = File(rolesDir(filesDir), id)
        return if (File(dir, "manifest.json").isFile) dir.absolutePath else null
    }

    fun setCurrentRole(prefs: SharedPreferences, id: String?) {
        prefs.edit().putString(PREF_ROLE, id).apply()
    }

    /** 删除角色(整个角色目录)。若删除的是当前角色,清除选中。 */
    fun deleteRole(filesDir: File, prefs: SharedPreferences, modelId: String): Boolean {
        val dir = File(rolesDir(filesDir), modelId)
        if (!dir.isDirectory) return false
        val ok = dir.deleteRecursively()
        if (ok && currentRoleId(prefs) == modelId) {
            setCurrentRole(prefs, null)
        }
        return ok
    }

    /** 重命名角色(只改 manifest.json 的 name,不动 model_id/目录名)。 */
    fun renameRole(filesDir: File, modelId: String, newName: String): Boolean {
        val dir = File(rolesDir(filesDir), modelId)
        val mf = File(dir, "manifest.json")
        if (!mf.isFile) return false
        return try {
            val j = JSONObject(mf.readText())
            j.put("name", newName.trim())
            mf.writeText(j.toString())
            true
        } catch (e: Exception) {
            Log.w(TAG, "rename role failed: $modelId", e)
            false
        }
    }

    /**
     * 把 SAF 选中的图片作为角色卡头像落到该角色的私有目录。
     * 玻璃模型页的相机不是装饰：写入 avatar.* 后，RoleAvatar 的既有优先级会
     * 立即使用它，且不会让用户手工找 Android 私有路径。
     */
    fun importAvatar(context: Context, uri: Uri, filesDir: File, modelId: String): String {
        // 玻璃页同时展示两类真实模型：私有 role 包和 /sdcard/models 下的
        // disk:<目录名>。旧实现只接受带 manifest 的私有角色，胡桃属于磁盘模型
        // 时会在真正复制图片前就报“目标角色不存在”，于是相机按钮看似无效。
        val dir = resolveRoleDir(filesDir, modelId)?.canonicalFile
            ?: error("目标模型目录不存在")
        if (!dir.isDirectory) error("目标模型目录不可用")

        val resolver = context.contentResolver
        val mime = resolver.getType(uri).orEmpty().lowercase()
        val nameExt = uri.lastPathSegment
            ?.substringAfterLast('.', missingDelimiterValue = "")
            ?.lowercase()
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            ?.lowercase()
            ?.takeIf { it in RoleAvatar.EXTS }
            ?: nameExt?.takeIf { it in RoleAvatar.EXTS }
            ?: "jpg"
        // 部分图库 Provider 会给 application/octet-stream；以可解码的 bitmap
        // 为最终准入条件，不因不可靠 MIME 把一张正常图片拒在选择器之后。
        val temp = File(dir, ".avatar-import-${System.nanoTime()}.$ext")
        try {
            resolver.openInputStream(uri)?.use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            } ?: error("无法读取所选图片")
            require(temp.length() > 0L) { "所选图片为空" }
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(temp.absolutePath, opts)
            require(opts.outWidth > 0 && opts.outHeight > 0) { "所选文件不是可读取的图片" }

            val target = File(dir, "avatar.$ext")
            // 先完成新文件的原子替换，再清理旧头像；失败时不会把旧头像删掉。
            if (target.exists()) target.delete()
            require(temp.renameTo(target)) { "保存头像失败" }
            RoleAvatar.PREFER.forEach { base ->
                RoleAvatar.EXTS.forEach { old ->
                    val candidate = File(dir, "$base.$old")
                    if (candidate.canonicalFile != target.canonicalFile) candidate.delete()
                }
            }
            return target.name
        } finally {
            temp.delete()
        }
    }

    fun isSharedReady(filesDir: File): Boolean =
        REQUIRED_SHARED.all { File(filesDir, it).isFile }

    /** 从 SAF content:// 导入 shared.zip 或 role.zip;返回 model_id(shared 返回 "shared")。 */
    fun importUri(context: Context, uri: Uri, filesDir: File): String {
        val ins = context.contentResolver.openInputStream(uri)
            ?: throw RuntimeException("无法打开所选文件")
        val tmp = File(filesDir, "import_${System.currentTimeMillis()}.zip")
        try {
            ins.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            return importZipFile(tmp, filesDir)
        } finally {
            tmp.delete()
        }
    }

    /** 导入本地 zip 文件(下载/复制后的路径)。 */
    fun importZipFile(zip: File, filesDir: File): String {
        val manifest = readManifest(zip)
        checkArch(manifest)
        val type = manifest.optString("type", "role")
        return if (type == "shared") {
            extractShared(zip, filesDir, manifest)
            "shared"
        } else {
            val modelId = ArchivePathSafety.validateModelId(manifest.getString("model_id"))
            val root = rolesDir(filesDir).canonicalFile
            val dest = ArchivePathSafety.resolveContained(root, modelId)
            // Extract and verify in a fresh staging directory first. A malformed or
            // corrupt update must never delete the currently installed working role.
            val staging = File(root, ".import-${System.currentTimeMillis()}-${Thread.currentThread().id}")
            require(!staging.exists()) { "导入暂存目录冲突，请重试" }
            require(staging.mkdirs()) { "无法创建音色导入暂存目录" }
            try {
                extractVerified(zip, staging, manifest)
                val installedManifest = JSONObject(File(staging, "manifest.json").readText())
                require(ArchivePathSafety.validateModelId(installedManifest.getString("model_id")) == modelId) {
                    "音色包内 manifest 与导入目录不一致"
                }
                if (dest.exists()) {
                    val backup = File(root, ".backup-${modelId}-${System.currentTimeMillis()}")
                    require(dest.renameTo(backup)) { "无法暂存旧音色目录" }
                    if (!staging.renameTo(dest)) {
                        backup.renameTo(dest)
                        error("无法切换新音色目录")
                    }
                    backup.deleteRecursively()
                } else {
                    require(staging.renameTo(dest)) { "无法安装音色目录" }
                }
            } finally {
                if (staging.exists()) staging.deleteRecursively()
            }
            modelId
        }
    }

    private fun readManifest(zip: File): JSONObject {
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (e.name == "manifest.json") {
                    val bytes = zis.readBoundedBytes(MAX_MANIFEST_BYTES)
                    return JSONObject(bytes.toString(Charsets.UTF_8))
                }
                e = zis.nextEntry
            }
        }
        throw RuntimeException("zip 根目录没有 manifest.json")
    }

    private fun java.io.InputStream.readBoundedBytes(maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 8 * 1024))
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = read(buf)
            if (n < 0) break
            total += n
            require(total <= maxBytes) { "manifest.json 超过 ${maxBytes / 1024} KiB 限制" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun checkArch(m: JSONObject) {
        val arch = m.optString("arch")
        if (arch.isNotEmpty() && arch != EXPECTED_ARCH) {
            throw RuntimeException("架构不匹配:包是 $arch,本机需要 $EXPECTED_ARCH")
        }
    }

    private fun extractShared(zip: File, filesDir: File, manifest: JSONObject) {
        val expected = readExpected(manifest)
        // shared.zip 写入的是 App 私有根目录，不能让一个伪造清单覆盖偏好设置、
        // 日志或其他文件；目前共享件包只允许这些固定的模型/周边文件。
        val allowed = REQUIRED_SHARED.toSet()
        require(expected.isNotEmpty() && expected.keys.all { it in allowed }) {
            "共享件清单包含未授权路径"
        }
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (!e.isDirectory) {
                    val name = e.name
                    if (name != "manifest.json" && expected.containsKey(name)) {
                        val out = ArchivePathSafety.resolveContained(filesDir, name)
                        out.parentFile?.mkdirs()
                        out.outputStream().use { output -> zis.copyTo(output) }
                    }
                }
                e = zis.nextEntry
            }
        }
        verifyFiles(filesDir, expected)
        // 共享件版本存档:供模型更新检测/最低版本门槛读取
        File(filesDir, SHARED_MANIFEST).writeText(manifest.toString())
    }

    private fun extractVerified(zip: File, dest: File, manifest: JSONObject) {
        val expected = readExpected(manifest)
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (!e.isDirectory) {
                    val name = e.name
                    // manifest.json 也要写进角色目录,App 靠它识别/列出角色。
                    // 所有目标都做 canonical containment 校验，防 ZIP Slip。
                    if (name == "manifest.json" || expected.containsKey(name)) {
                        val out = ArchivePathSafety.resolveContained(dest, name)
                        out.parentFile?.mkdirs()
                        out.outputStream().use { output -> zis.copyTo(output) }
                    }
                }
                e = zis.nextEntry
            }
        }
        verifyFiles(dest, expected)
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
            val sha = f.getString("sha256")
            require(sha.matches(Regex("[0-9a-fA-F]{64}"))) { "文件校验值格式错误: $name" }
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
