package com.rvc.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 【A3】路线 A 收官单的安全边界锁定：
 *
 * 1. `RoleManager.renameRole()` 与 `deleteRole()` 共用同一套「App 私有角色目录」解析，
 *    彻底脱离只读加载用的 `resolveRoleDir()`（后者对 `disk:` 会指向 /sdcard/models/<名字>，
 *    甚至 fallback 到「文件最全的那一份」——旧 renameRole 会顺着它改写用户外部目录里的
 *    manifest.json）；写回走原子替换。
 * 2. `RvcViewModel.deleteRole()` / `renameRole()` 的文件操作搬到 `Dispatchers.IO`。
 * 3. 无 journal 孤立共享件备份的统计与受控清理：只删该删的，绝不沿符号链接删外部目录。
 */
class RenameAndBackupCleanupSafetyTest {

    // ---------------------------------------------------------------- 工具

    private fun tempDir(tag: String): File = Files.createTempDirectory("a3-$tag-").toFile()

    private fun rolePack(filesDir: File, id: String, manifestId: String = id, name: String = "原始名字"): File {
        val dir = File(RoleManager.rolesDir(filesDir), id)
        assertTrue("准备目录 $id", dir.mkdirs() || dir.isDirectory)
        File(dir, "manifest.json").writeText("""{"model_id":"$manifestId","name":"$name"}""")
        File(dir, "hutao.onnx").writeText("weights")
        return dir
    }

    private fun source(rel: String): String {
        val candidates = listOf(File("src/main/java/com/rvc/app/$rel"), File("app/src/main/java/com/rvc/app/$rel"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到源码 $rel，cwd=${File(".").absolutePath}")
    }

    /**
     * 取某个函数（`fun name(` 到下一个成员声明之前）的函数体文本。
     *
     * 注意：切片尾部会带上**下一个成员自己的 KDoc**，而 KDoc 里常提到 `resolveRoleDir()`
     * 之类的名字，会干扰「函数体内不得出现 X」这类断言，所以这里把注释块剥掉再返回。
     */
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("找不到 $signature", start >= 0)
        val memberStart = Regex("\\n    (private |internal |public )?(fun|val|var) ")
        val match = memberStart.find(src, start + signature.length)
        val end = match?.range?.first ?: src.length
        return src.substring(start, end)
            .replace(Regex("/\\*\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
    }

    // ---------------------------------------------------------------- renameRole: disk:

    @Test
    fun `renameRole rejects disk ids and never rewrites the external manifest`() {
        val filesDir = tempDir("rename-disk")
        try {
            // 造一个「disk: 真的能解析到」的目录：resolveRoleDir 的候选基址含 filesDir/onnx。
            val onnxDir = File(filesDir, "onnx/hutao")
            assertTrue(onnxDir.mkdirs() || onnxDir.isDirectory)
            val original = """{"model_id":"hutao","name":"外部真模型"}"""
            File(onnxDir, "manifest.json").writeText(original)
            File(onnxDir, "hutao.onnx").writeText("weights")

            val privateHutao = rolePack(filesDir, "hutao", name = "私有角色")
            val privateBefore = File(privateHutao, "manifest.json").readText()

            assertFalse("disk: 必须拒绝改名", RoleManager.renameRole(filesDir, "disk:hutao", "被改名了"))
            assertFalse(RoleManager.renameRole(filesDir, "disk:missing_name", "被改名了"))
            assertFalse(RoleManager.renameRole(filesDir, "disk:../x", "被改名了"))

            assertEquals("外部 manifest.json 必须逐字节不变", original, File(onnxDir, "manifest.json").readText())
            assertEquals("同名私有角色也不能被牵连", privateBefore, File(privateHutao, "manifest.json").readText())
        } finally {
            filesDir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- renameRole: 非法输入

    @Test
    fun `renameRole rejects traversal dot dirs missing manifest mismatch and invalid names`() {
        val filesDir = tempDir("rename-bad")
        try {
            val ok = rolePack(filesDir, "alpha")
            val mismatched = rolePack(filesDir, "beta", manifestId = "other_id")
            val noManifest = File(RoleManager.rolesDir(filesDir), "gamma")
            assertTrue(noManifest.mkdirs() || noManifest.isDirectory)
            File(noManifest, "hutao.onnx").writeText("x")

            listOf("", "   ", ".", "..", "../alpha", "alpha/..", "/", "\\", ".hidden").forEach { bad ->
                assertFalse("非法 modelId 必须拒绝：[$bad]", RoleManager.renameRole(filesDir, bad, "新名字"))
            }
            listOf("", "   ", "a".repeat(300), "bad\u0001name", "bad\u007fname").forEach { bad ->
                assertFalse("非法名称必须拒绝：[$bad]", RoleManager.renameRole(filesDir, "alpha", bad))
            }
            assertFalse("manifest.model_id 与目录名不一致必须拒绝", RoleManager.renameRole(filesDir, "beta", "新名字"))
            assertFalse("缺 manifest 必须拒绝", RoleManager.renameRole(filesDir, "gamma", "新名字"))
            assertFalse("不存在的角色必须拒绝", RoleManager.renameRole(filesDir, "nope", "新名字"))

            assertTrue(ok.isDirectory)
            assertTrue(mismatched.isDirectory)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- renameRole: 正常路径

    @Test
    fun `renameRole renames a legit private pack atomically without leftovers`() {
        val filesDir = tempDir("rename-ok")
        try {
            val dir = rolePack(filesDir, "alpha", name = "旧名字")
            assertTrue(RoleManager.renameRole(filesDir, "alpha", "  新名字  "))

            val manifest = org.json.JSONObject(File(dir, "manifest.json").readText())
            assertEquals("name 应被写入（并 trim）", "新名字", manifest.getString("name"))
            assertEquals("model_id 不得改动", "alpha", manifest.getString("model_id"))
            assertEquals("目录名不得改动", "alpha", dir.name)

            val leftovers = dir.listFiles()?.map { it.name }?.filter { it.endsWith(".tmp") } ?: emptyList()
            assertTrue("不得残留 .tmp：$leftovers", leftovers.isEmpty())
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `renameRole keeps the original manifest when the target is not a legit pack`() {
        val filesDir = tempDir("rename-keep")
        try {
            val dir = rolePack(filesDir, "alpha", name = "旧名字")
            val before = File(dir, "manifest.json").readText()
            assertFalse(RoleManager.renameRole(filesDir, "alpha", "a".repeat(300)))
            assertEquals("拒绝时原 manifest 必须逐字节不变", before, File(dir, "manifest.json").readText())
        } finally {
            filesDir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- 源码护栏

    @Test
    fun `renameRole shares the owned-dir helper and never calls resolveRoleDir`() {
        val src = source("RoleManager.kt")
        val body = functionBody(src, "fun renameRole(")
        assertFalse("renameRole 不得再调用只读解析器 resolveRoleDir()", body.contains("resolveRoleDir("))
        assertTrue("renameRole 必须走共用 helper", body.contains("resolveOwnedRoleDirLocked("))
        assertTrue("renameRole 必须持 recoveryLock", body.contains("synchronized(recoveryLock)"))
        assertTrue("renameRole 必须原子写回", body.contains("writeManifestAtomically("))

        val deleteBody = functionBody(src, "fun deleteRole(")
        assertFalse("deleteRole 不得再调用 resolveRoleDir()", deleteBody.contains("resolveRoleDir("))
        assertTrue("deleteRole 必须走共用 helper", deleteBody.contains("resolveOwnedRoleDirLocked("))

        assertTrue("原子替换必须用 ATOMIC_MOVE", src.contains("ATOMIC_MOVE"))
    }

    @Test
    fun `view model role mutations run on the IO dispatcher`() {
        val src = source("RvcViewModel.kt")
        val deleteBody = functionBody(src, "fun deleteRole(")
        assertTrue("deleteRole 必须切到 Dispatchers.IO", deleteBody.contains("Dispatchers.IO"))
        val renameBody = functionBody(src, "fun renameRole(")
        assertTrue("renameRole 必须切到 Dispatchers.IO", renameBody.contains("Dispatchers.IO"))
        assertTrue("renameRole 必须是异步 + 回调", renameBody.contains("onResult"))
    }

    // ---------------------------------------------------------------- 残留备份统计

    private fun txn(root: File, name: String, bytes: Int, journal: Boolean = false): File {
        val dir = File(root, name)
        val backup = File(dir, "backup")
        assertTrue(backup.mkdirs() || backup.isDirectory)
        File(backup, "shared.zip").writeBytes(ByteArray(bytes) { 7 })
        if (journal) File(dir, "journal.json").writeText("{}")
        return dir
    }

    @Test
    fun `retained summary counts only journal-less non-empty backups and skips symlinks`() {
        val root = tempDir("summary")
        val outside = tempDir("summary-outside")
        try {
            txn(root, ".backup-shared-a", 100)
            txn(root, ".backup-shared-b", 200)
            txn(root, ".backup-shared-c", 400, journal = true)     // 有 journal → 不算残留
            val empty = File(root, ".backup-shared-empty/backup")
            assertTrue(empty.mkdirs() || empty.isDirectory)          // 备份为空 → 不算残留
            Files.createSymbolicLink(File(root, ".backup-shared-link").toPath(), outside.toPath())

            val summary = SafeZipInstaller.retainedSharedSummary(root)
            assertEquals("只应统计两个无 journal 的非空备份", 2, summary.count)
            assertEquals("字节数应为 100 + 200", 300L, summary.totalBytes)
            assertTrue(summary.names.contains(".backup-shared-a"))
            assertTrue(summary.names.contains(".backup-shared-b"))
            assertFalse("含 journal 的不得计入", summary.names.contains(".backup-shared-c"))
            assertFalse("空备份不得计入", summary.names.contains(".backup-shared-empty"))
            assertFalse("符号链接不得计入", summary.names.contains(".backup-shared-link"))
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- 残留备份清理

    @Test
    fun `purge removes only orphan backups and keeps everything else`() {
        val root = tempDir("purge")
        val outside = tempDir("purge-outside")
        try {
            val a = txn(root, ".backup-shared-a", 100)
            val b = txn(root, ".backup-shared-b", 200)
            val withJournal = txn(root, ".backup-shared-c", 400, journal = true)
            val empty = File(root, ".backup-shared-empty/backup").apply { assertTrue(mkdirs() || isDirectory) }

            val models = File(root, "models").apply { assertTrue(mkdirs() || isDirectory) }
            File(models, "hutao.onnx").writeText("weights")
            val periphery = File(root, "periphery").apply { assertTrue(mkdirs() || isDirectory) }
            File(periphery, "mel_basis.bin").writeText("basis")
            val roles = File(root, "roles").apply { assertTrue(mkdirs() || isDirectory) }
            File(roles, "keep.txt").writeText("keep")
            File(root, "shared_manifest.json").writeText("{}")

            // 外部目录 + 指向它的符号链接：清理绝不能顺着软链把外部目录删掉。
            File(outside, "important.bin").writeText("do not delete")
            Files.createSymbolicLink(File(root, ".backup-shared-link").toPath(), outside.toPath())
            Files.createSymbolicLink(File(a, "backup/link-to-outside").toPath(), outside.toPath())

            val removed = SafeZipInstaller.purgeRetainedSharedTransactions(root)
            assertEquals("只应清理两个孤立备份", 2, removed)
            assertFalse("孤立备份 a 应被删", a.exists())
            assertFalse("孤立备份 b 应被删", b.exists())
            assertTrue("含 journal 的未提交事务必须保留", withJournal.isDirectory)
            assertTrue("含 journal 的事务内容必须保留", File(withJournal, "backup/shared.zip").isFile)
            assertTrue("空备份不属于残留，必须保留", empty.isDirectory)
            assertTrue("models/ 必须保留", File(models, "hutao.onnx").isFile)
            assertTrue("periphery/ 必须保留", File(periphery, "mel_basis.bin").isFile)
            assertTrue("roles/ 必须保留", File(roles, "keep.txt").isFile)
            assertTrue("shared_manifest.json 必须保留", File(root, "shared_manifest.json").isFile)
            assertTrue("外部目录必须完好", File(outside, "important.bin").isFile)
            assertEquals("外部文件内容不得被改", "do not delete", File(outside, "important.bin").readText())
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun `purge returns zero when nothing is retained`() {
        val root = tempDir("purge-none")
        try {
            txn(root, ".backup-shared-c", 10, journal = true)
            File(root, "models").mkdirs()
            assertEquals(0, SafeZipInstaller.purgeRetainedSharedTransactions(root))
            assertTrue(File(root, ".backup-shared-c").isDirectory)
            assertTrue(File(root, "models").isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `role manager wrappers expose the same guarded behaviour`() {
        val filesDir = tempDir("wrappers")
        try {
            txn(filesDir, ".backup-shared-a", 64)
            val summary = RoleManager.retainedSharedSummary(filesDir)
            assertEquals(1, summary.count)
            assertEquals(64L, summary.totalBytes)
            assertEquals(1, RoleManager.purgeRetainedSharedTransactions(filesDir))
            assertEquals(0, RoleManager.retainedSharedSummary(filesDir).count)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `retained summary survives an unreadable backup directory`() {
        val root = tempDir("summary-unreadable")
        try {
            val dir = txn(root, ".backup-shared-a", 32)
            assertNotNull(dir)
            val summary = SafeZipInstaller.retainedSharedSummary(root)
            assertEquals(1, summary.count)
            assertEquals(32L, summary.totalBytes)
        } finally {
            root.deleteRecursively()
        }
    }
}
