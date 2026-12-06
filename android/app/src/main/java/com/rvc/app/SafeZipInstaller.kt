package com.rvc.app

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Safe extraction and transactional promotion for model archives.
 *
 * Limits are deliberately generous for large local ONNX/QNN assets, but bounded to prevent
 * accidental or hostile ZIP bombs from exhausting private storage:
 *  - 1 GiB per entry: current individual model/ctx assets are far below this size.
 *  - 2 GiB total: accommodates several large assets while bounding a single import operation.
 */
internal object SafeZipInstaller {
    const val MAX_ENTRY_BYTES = 1L shl 30       // 1 GiB per extracted file; individual ONNX/QNN assets are smaller.
    const val MAX_TOTAL_BYTES = 2L shl 30       // 2 GiB expanded per import; permits multi-model bundles while bounding ZIP bombs.
    const val MAX_ARCHIVE_ENTRIES = 8192        // 4096 manifest files plus bounded directory/metadata entries.
    const val MAX_ARCHIVE_BYTES = 2L shl 30     // 2 GiB compressed/local source file cap.

    data class Limits(val maxEntryBytes: Long, val maxTotalBytes: Long) {
        init {
            require(maxEntryBytes > 0 && maxTotalBytes >= maxEntryBytes)
        }
    }

    val DEFAULT_LIMITS = Limits(MAX_ENTRY_BYTES, MAX_TOTAL_BYTES)

    /** Extract only declared files (and explicitly permitted metadata entries), rejecting duplicates. */
    fun extractAndVerify(
        zip: File,
        stagingRoot: File,
        expectedSha256: Map<String, String>,
        metadataEntries: Set<String> = emptySet(),
        limits: Limits = DEFAULT_LIMITS,
    ) {
        require(stagingRoot.mkdirs() || stagingRoot.isDirectory) { "无法创建 ZIP 暂存目录" }
        val declared = expectedSha256.keys + metadataEntries
        declared.forEach(ArchivePathSafety::validateRelativePath)
        val seen = HashSet<String>()
        val extracted = HashSet<String>()
        var totalBytes = 0L
        var entryCount = 0
        ZipInputStream(BufferedInputStream(FileInputStream(zip))).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                require(entryCount <= MAX_ARCHIVE_ENTRIES) { "ZIP 条目数量超过限制" }
                val rawName = entry.name
                val name = ArchivePathSafety.validateRelativePath(
                    if (entry.isDirectory) rawName.removeSuffix("/") else rawName
                )
                require(seen.add(rawName)) { "ZIP 中存在重复条目: $rawName" }
                val outputAllowed = !entry.isDirectory && name in declared
                if (outputAllowed) {
                    require(extracted.add(name)) { "ZIP 中存在重复文件: $name" }
                    val out = ArchivePathSafety.resolveContained(stagingRoot, name)
                    val parent = out.parentFile
                    require(parent != null && (parent.mkdirs() || parent.isDirectory)) { "无法创建 ZIP 子目录" }
                    var fileBytes = 0L
                    val digest = MessageDigest.getInstance("SHA-256")
                    FileOutputStream(out).use { os ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = zis.read(buf)
                            if (n < 0) break
                            fileBytes += n
                            totalBytes += n
                            require(fileBytes <= limits.maxEntryBytes) {
                                "ZIP 单文件超过限制: $name"
                            }
                            require(totalBytes <= limits.maxTotalBytes) { "ZIP 解压总量超过限制" }
                            digest.update(buf, 0, n)
                            os.write(buf, 0, n)
                        }
                    }
                    expectedSha256[name]?.let { expected ->
                        val actual = digest.digest().toHex()
                        require(actual.equals(expected, ignoreCase = true)) {
                            "SHA256 校验失败: $name"
                        }
                    }
                } else {
                    // Still drain ignored/unlisted entries and count their expanded bytes,
                    // so a ZIP cannot hide a bomb in a path the application does not install.
                    var fileBytes = 0L
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = zis.read(buf)
                        if (n < 0) break
                        fileBytes += n
                        totalBytes += n
                        require(fileBytes <= limits.maxEntryBytes) { "ZIP 单文件超过限制: $name" }
                        require(totalBytes <= limits.maxTotalBytes) { "ZIP 解压总量超过限制" }
                    }
                }
                zis.closeEntry()
            }
        }
        val missing = expectedSha256.keys - extracted
        require(missing.isEmpty()) { "ZIP 缺少清单文件: ${missing.joinToString()}" }
    }

    /**
     * Transactional replace of shared files plus their version manifest. Journal and backups live
     * under an ignored `.backup-shared-<13-digit stamp>` directory. If the process is killed mid
     * promotion, [recoverSharedTransactions] restores every old file before a new import proceeds.
     */
    fun promoteSharedTransactionally(
        stagingRoot: File,
        targetRoot: File,
        relativePaths: Set<String>,
        transactionDir: File,
        transactionManifest: File,
    ) {
        require(relativePaths.isNotEmpty())
        relativePaths.forEach(ArchivePathSafety::validateRelativePath)
        val root = targetRoot.canonicalFile
        require(transactionDir.canonicalFile.parentFile == root &&
            transactionDir.name.matches(Regex("""\.backup-shared-\d{13}-[0-9a-fA-F-]{36}"""))) {
            "共享件事务目录名或位置无效"
        }
        require(!java.nio.file.Files.isSymbolicLink(transactionDir.toPath())) { "共享件事务目录不能是符号链接" }
        val backupRoot = File(transactionDir, "backup")
        require(!java.nio.file.Files.isSymbolicLink(backupRoot.toPath())) { "共享件备份根目录不能是符号链接" }
        val journal = File(transactionDir, "journal.json")
        val staged = relativePaths.associateWith { ArchivePathSafety.resolveContained(stagingRoot, it) }
        staged.forEach { (rel, file) -> require(file.isFile) { "暂存文件不存在: $rel" } }
        require(transactionManifest.isFile) { "共享件版本清单暂存文件不存在" }
        val targets = (relativePaths + "shared_manifest.json").associateWith {
            requireNoSymlinkComponents(root, it, "共享件目标")
            ArchivePathSafety.resolveContained(root, it)
        }
        targets.forEach { (rel, target) ->
            require(!target.exists() || target.isFile) { "共享件目标不是普通文件: $rel" }
        }
        require(transactionDir.mkdirs() || transactionDir.isDirectory) { "无法建立共享件事务目录" }
        val existed = targets.filterValues { it.exists() }.keys
        val journalData = org.json.JSONObject().apply {
            put("phase", "installing")
            put("paths", org.json.JSONArray(relativePaths.toList()))
            put("existed", org.json.JSONArray(existed.toList()))
        }
        writeJournalAtomically(journal, journalData.toString())
        try {
            val oldFiles = (existed + "shared_manifest.json").filter {
                ArchivePathSafety.resolveContained(root, it).exists()
            }.toSet()
            oldFiles.forEach { rel ->
                val source = ArchivePathSafety.resolveContained(root, rel)
                val backup = ArchivePathSafety.resolveContained(backupRoot, rel)
                val backupParent = backup.parentFile
                require(backupParent != null && (backupParent.mkdirs() || backupParent.isDirectory)) { "无法建立共享件备份目录" }
                require(source.renameTo(backup)) { "无法备份旧共享件: $rel" }
            }
            (relativePaths + "shared_manifest.json").forEach { rel ->
                val source = if (rel == "shared_manifest.json") transactionManifest
                    else staged.getValue(rel)
                val target = ArchivePathSafety.resolveContained(root, rel)
                val targetParent = target.parentFile
                require(targetParent != null && (targetParent.mkdirs() || targetParent.isDirectory)) { "无法建立共享件目标目录" }
                require(source.renameTo(target)) { "无法安装共享件: $rel" }
            }
            journalData.put("phase", "committed")
            writeJournalAtomically(journal, journalData.toString())
            transactionDir.deleteRecursively()
        } catch (t: Throwable) {
            runCatching { restoreSharedTransaction(root, transactionDir, journalData) }
                .onFailure { rollbackError ->
                    t.addSuppressed(rollbackError)
                    // Preserve the journal and backups for recovery on the next application start.
                }
            throw t
        }
    }

    private fun requireNoSymlinkComponents(root: File, relativePath: String, label: String): File {
        ArchivePathSafety.validateRelativePath(relativePath)
        var current = root.absoluteFile
        require(!java.nio.file.Files.isSymbolicLink(current.toPath())) { "$label 根目录不能是符号链接" }
        for (component in relativePath.split('/')) {
            current = File(current, component)
            require(!java.nio.file.Files.isSymbolicLink(current.toPath())) {
                "$label 不能经过符号链接: $relativePath"
            }
        }
        return current
    }

    private fun writeJournalAtomically(journal: File, text: String) {
        val temp = File(journal.parentFile, "journal-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            // Same-directory atomic replacement: never delete the previous recovery journal first.
            try {
                java.nio.file.Files.move(
                    temp.toPath(), journal.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                // Same-directory rename is the best available fallback; do not delete old journal first.
                require(temp.renameTo(journal)) { "无法提交共享件事务日志" }
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /** Restore an interrupted/uncommitted shared-file transaction. */
    /**
     * 列出「无 journal 但备份非空」而被保留的事务目录名，供诊断/人工清理提示。
     * 只读，不修改任何文件。
     */
    fun retainedSharedTransactions(targetRoot: File): List<String> {
        val root = targetRoot.canonicalFile
        val txns = root.listFiles { f -> f.isDirectory && f.name.startsWith(".backup-shared-") } ?: return emptyList()
        return txns.filter { txn ->
            if (java.nio.file.Files.isSymbolicLink(txn.toPath())) return@filter false
            if (File(txn, "journal.json").isFile) return@filter false
            val backup = File(txn, "backup")
            backup.exists() && (backup.listFiles()?.isNotEmpty() ?: true)
        }.mapNotNull { it.name }
    }

    /** 残留共享件备份的统计结果（只读）。 */
    data class RetainedSharedSummary(val names: List<String>, val totalBytes: Long) {
        val count: Int get() = names.size
    }

    /**
     * 【A3】统计「无 journal 但备份非空」的保留事务占用了多少字节。
     *
     * 只读；**不跟随符号链接**（软链一律跳过，避免把外部目录算进来）。
     */
    fun retainedSharedSummary(targetRoot: File): RetainedSharedSummary {
        val names = retainedSharedTransactions(targetRoot)
        if (names.isEmpty()) return RetainedSharedSummary(emptyList(), 0L)
        val root = targetRoot.canonicalFile
        var total = 0L
        for (name in names) {
            total += directoryBytesSkippingSymlinks(File(root, name))
        }
        return RetainedSharedSummary(names, total)
    }

    private fun directoryBytesSkippingSymlinks(dir: File): Long {
        if (java.nio.file.Files.isSymbolicLink(dir.toPath())) return 0L
        val children = dir.listFiles() ?: return 0L
        var total = 0L
        for (child in children) {
            if (java.nio.file.Files.isSymbolicLink(child.toPath())) continue
            total += if (child.isDirectory) directoryBytesSkippingSymlinks(child) else child.length()
        }
        return total
    }

    /**
     * 【A3】清理「无 journal 的孤立共享件备份」，返回成功清理的目录数。
     *
     * 严格只删同时满足下列全部条件的目录，任一不满足就跳过：
     *  1. 位于 `targetRoot.canonicalFile` 的**直接子级**；
     *  2. 本身不是符号链接；
     *  3. 名字在 [retainedSharedTransactions] 的结果集里（`.backup-shared-` 开头、无 `journal.json`、备份非空）；
     *  4. 目录内此刻确实**没有** `journal.json`（删除前再确认一次）。
     *
     * 删除过程同样不跟随符号链接：目录内若出现软链，只删链接本身，绝不进入其目标，
     * 因此不可能顺着软链删到外部目录。含 `journal.json` 的未提交事务、`models/`、
     * `periphery/`、`roles/`、`shared_manifest.json` 一律不碰（它们根本不在候选集里）。
     */
    fun purgeRetainedSharedTransactions(targetRoot: File): Int {
        val root = targetRoot.canonicalFile
        val names = retainedSharedTransactions(targetRoot)
        if (names.isEmpty()) return 0
        var removed = 0
        for (name in names) {
            val dir = File(root, name)
            if (dir.parentFile?.canonicalFile != root) continue
            if (!dir.name.startsWith(".backup-shared-")) continue
            if (java.nio.file.Files.isSymbolicLink(dir.toPath())) continue
            if (File(dir, "journal.json").isFile) continue
            if (!dir.isDirectory) continue
            if (runCatching { deleteTreeWithoutFollowingSymlinks(dir) }.getOrDefault(false)) removed++
        }
        return removed
    }

    /** 递归删除，但**绝不跟随符号链接**（软链只删链接本身）。 */
    private fun deleteTreeWithoutFollowingSymlinks(target: File): Boolean {
        if (java.nio.file.Files.isSymbolicLink(target.toPath())) return target.delete()
        val children = target.listFiles() ?: return target.delete()
        var allDeleted = true
        for (child in children) {
            val ok = if (child.isDirectory) deleteTreeWithoutFollowingSymlinks(child) else child.delete()
            if (!ok) allDeleted = false
        }
        return target.delete() && allDeleted
    }

    fun recoverSharedTransactions(targetRoot: File) {
        val root = targetRoot.canonicalFile
        val txns = root.listFiles { file -> file.isDirectory && file.name.startsWith(".backup-shared-") } ?: return
        for (txn in txns) {
            if (java.nio.file.Files.isSymbolicLink(txn.toPath())) continue
            val journal = File(txn, "journal.json")
            if (!journal.isFile) {
                // 没有 journal 不足以证明备份可丢：只有确认备份为空才清理，
                // 否则保留，避免删掉可能唯一的旧共享件。
                val backup = File(txn, "backup")
                // 备份存在且无法列出内容（I/O 异常返回 null）时按“可能非空”保留，
                // 宁可留下也不误删；只有确认不存在或确认为空才清理。
                val hasBackup = backup.exists() && (backup.listFiles()?.isNotEmpty() ?: true)
                if (!hasBackup) txn.deleteRecursively()
                continue
            }
            runCatching {
                val state = org.json.JSONObject(journal.readText())
                if (state.optString("phase") != "committed") {
                    restoreSharedTransaction(root, txn, state)
                } else txn.deleteRecursively()
            }.onFailure {
                // Retain malformed transaction backups; do not destroy possibly sole old copies.
            }
        }
    }

    private fun restoreSharedTransaction(root: File, transactionDir: File, state: org.json.JSONObject) {
        val paths = state.getJSONArray("paths").let { arr -> (0 until arr.length()).map { arr.getString(it) } }
        val existed = state.getJSONArray("existed").let { arr -> (0 until arr.length()).map { arr.getString(it) }.toSet() }
        val backupRoot = File(transactionDir, "backup")
        (paths + "shared_manifest.json").forEach { rel ->
            val target = requireNoSymlinkComponents(root, rel, "共享件恢复目标")
            val backup = requireNoSymlinkComponents(backupRoot, rel, "共享件事务备份")
            if (backup.exists()) {
                if (target.exists()) {
                    require(target.isFile) { "待回滚共享件目标不是普通文件: $rel" }
                    require(target.delete()) { "无法移除待回滚共享件: $rel" }
                }
                target.parentFile?.let { require(it.mkdirs() || it.isDirectory) { "无法创建共享件恢复目录: $rel" } }
                require(backup.renameTo(target)) { "无法恢复旧共享件: $rel" }
            } else if (rel !in existed && target.exists()) {
                require(target.isFile) { "新共享件目标不是普通文件: $rel" }
                require(target.delete()) { "无法移除新共享件: $rel" }
            }
        }
        require(transactionDir.deleteRecursively() || !transactionDir.exists()) {
            "共享件事务备份仍保留在 ${transactionDir.name}"
        }
    }

    /** Replace a complete role directory with rollback and a recoverable backup name. */
    fun promoteDirectoryTransactionally(staging: File, destination: File, backup: File) {
        require(staging.isDirectory) { "角色暂存目录不存在" }
        require(staging.canonicalFile.parentFile == destination.canonicalFile.parentFile) {
            "暂存目录与目标目录不在同一文件系统目录"
        }
        require(backup.canonicalFile.parentFile == destination.canonicalFile.parentFile) {
            "备份目录与目标目录不在同一文件系统目录"
        }
        require(backup.name.matches(Regex("""\.backup-.+-\d{13}"""))) { "备份名无效" }
        var oldMoved = false
        try {
            if (destination.exists()) {
                require(destination.renameTo(backup)) { "无法备份旧音色目录" }
                oldMoved = true
            }
            require(staging.renameTo(destination)) { "无法安装新音色目录" }
        } catch (t: Throwable) {
            if (destination.exists() && oldMoved) destination.deleteRecursively()
            if (oldMoved && backup.exists()) {
                val restored = backup.renameTo(destination)
                if (!restored) {
                    // Retain the backup. Startup recovery can restore it; do not destroy old data.
                    t.addSuppressed(IllegalStateException("旧音色备份仍保存在 ${backup.name}"))
                }
            }
            throw t
        }
        if (oldMoved && backup.exists()) backup.deleteRecursively()
    }

    fun newScratchFile(parent: File, prefix: String): File {
        require(prefix == ".incoming")
        val file = File(parent, "$prefix-${System.currentTimeMillis()}-${UUID.randomUUID()}.zip")
        require(file.createNewFile()) { "无法建立 ZIP 暂存文件" }
        return file
    }

    fun newScratchDir(parent: File, prefix: String): File {
        require(prefix == ".import" || prefix == ".backup" || prefix == ".backup-shared")
        val dir = File(parent, "$prefix-${System.currentTimeMillis()}-${UUID.randomUUID()}")
        require(dir.mkdir()) { "无法创建导入暂存目录" }
        return dir
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
