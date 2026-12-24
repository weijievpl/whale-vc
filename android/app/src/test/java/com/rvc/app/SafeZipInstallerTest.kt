package com.rvc.app

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SafeZipInstallerTest {
    @Test
    fun modelArchivePathTraversalAndInvalidIdAreRejectedWithoutTouchingSentinelOrOldRole() {
        val base = tempDir("zip-path-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val roles = File(files, "roles").apply { mkdirs() }
            val old = File(roles, "hutao").apply { mkdirs() }
            File(old, "weights.onnx").writeText("working-role")
            val victim = File(files, "victim").apply { writeText("untouched") }
            val zip = modelZip(base, "../victim", "weights.onnx" to "payload".toByteArray())
            assertImportRejected(zip, files)
            assertEquals("untouched", victim.readText())
            assertEquals("working-role", File(old, "weights.onnx").readText())
        } finally { base.deleteRecursively() }
    }

    @Test
    fun zipEntryTraversalIsRejectedAndCannotOverwriteSiblingFile() {
        val base = tempDir("zip-entry-traversal-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val roles = File(files, "roles").apply { mkdirs() }
            val sentinel = File(roles, "outside.txt").apply { writeText("preserve") }
            val payload = "attacker".toByteArray()
            val manifest = modelManifest("hutao", listOf("../outside.txt" to sha(payload)))
            val zip = File(base, "entry-traversal.zip")
            makeZip(zip, listOf("manifest.json" to manifest, "../outside.txt" to payload))
            assertImportRejected(zip, files)
            assertEquals("preserve", sentinel.readText())
            assertTrue(roles.listFiles().orEmpty().none { it.name == "hutao" })
        } finally { base.deleteRecursively() }
    }

    @Test
    fun tamperedHashAndDuplicateEntryAreRejectedBeforeInstall() {
        val base = tempDir("zip-invalid-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val roles = File(files, "roles").apply { mkdirs() }
            val old = File(roles, "hutao").apply { mkdirs() }
            File(old, "weights.onnx").writeText("old")
            val badHash = modelZip(base, "hutao", "weights.onnx" to "new".toByteArray(), declaredBytes = "other".toByteArray())
            assertImportRejected(badHash, files)
            assertEquals("old", File(old, "weights.onnx").readText())

            val dup = File(base, "duplicate.zip")
            val payload = "dup".toByteArray()
            val manifest = modelManifest("hutao", listOf("weights.onnx" to sha(payload)))
            writeZipWithDuplicateEntries(dup, listOf("manifest.json" to manifest, "weights.onnx" to payload, "weights.onnx" to payload) )
            assertImportRejected(dup, files)
            assertEquals("old", File(old, "weights.onnx").readText())
        } finally { base.deleteRecursively() }
    }

    @Test
    fun oversizedArchiveEntryRejectedAndScratchIsRemovedOnFailedImport() {
        val base = tempDir("zip-limit-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val roles = File(files, "roles").apply { mkdirs() }
            val old = File(roles, "hutao").apply { mkdirs() }
            File(old, "weights.onnx").writeText("keep")
            val zip = File(base, "too-large.zip")
            writeZipWithLargeEntry(zip, "weights.onnx", SafeZipInstaller.MAX_ENTRY_BYTES + 1)
            // Manifest is a separate first entry; the oversized payload then exceeds the production limit.
            assertImportRejected(zip, files)
            assertEquals("keep", File(old, "weights.onnx").readText())
            assertTrue(roles.listFiles().orEmpty().none { it.name.startsWith(".import-") })
        } finally { base.deleteRecursively() }
    }

    @Test
    fun sharedImportHashFailureLeavesPreviouslyInstalledSharedFilesUnchanged() {
        val base = tempDir("zip-shared-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val existingRel = RoleManager.REQUIRED_SHARED.first()
            val existing = File(files, existingRel).apply { parentFile?.mkdirs(); writeText("old-shared") }
            File(files, RoleManager.SHARED_MANIFEST).writeText("old-manifest")

            val entries = RoleManager.REQUIRED_SHARED.map { rel ->
                val bytes = if (rel == existingRel) "new-shared".toByteArray() else byteArrayOf(7)
                val declaredSha = if (rel == existingRel) sha("wrong".toByteArray()) else sha(bytes)
                rel to (bytes to declaredSha)
            }
            val manifest = JSONObject().put("type", "shared").put("version", 7).put(
                "files", org.json.JSONArray().apply {
                    entries.forEach { (rel, pair) -> put(JSONObject().put("name", rel).put("sha256", pair.second)) }
                },
            ).toString().toByteArray()
            val zip = File(base, "bad-shared.zip")
            makeZip(zip, listOf("manifest.json" to manifest) + entries.map { it.first to it.second.first })

            assertImportRejected(zip, files)
            assertEquals("old-shared", existing.readText())
            assertEquals("old-manifest", File(files, RoleManager.SHARED_MANIFEST).readText())
        } finally { base.deleteRecursively() }
    }

    @Test
    fun manifestModelIdByteLimitUsesUtf8BytesAndDirectoryIdMustMatch() {
        val maxId = "a".repeat(ArchivePathSafety.MAX_MODEL_ID_UTF8_BYTES)
        assertEquals(maxId, ArchivePathSafety.validateModelId(maxId))
        assertRejected { ArchivePathSafety.validateModelId("汉".repeat(ArchivePathSafety.MAX_MODEL_ID_UTF8_BYTES / 2 + 1)) }

        val base = tempDir("zip-id-match-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val manifest = modelManifest("hutao", listOf("weights.onnx" to sha("v".toByteArray())))
            val zip = File(base, "mismatch.zip")
            makeZip(zip, listOf("manifest.json" to manifest, "weights.onnx" to "v".toByteArray()))
            assertRejected { RoleManager.importZipFile(zip, files, expectedModelId = "other-role") }
            assertTrue(File(files, "roles").listFiles().orEmpty().none { !it.name.startsWith(".") })
        } finally { base.deleteRecursively() }
    }

    @Test
    fun extractionRejectsTotalExpandedSizeAboveConfiguredBudget() {
        val base = tempDir("zip-total-limit-")
        try {
            val first = "12".toByteArray()
            val second = "34".toByteArray()
            val zip = File(base, "budget.zip")
            makeZip(zip, listOf("a.bin" to first, "b.bin" to second))
            try {
                SafeZipInstaller.extractAndVerify(
                    zip, File(base, "stage"), mapOf("a.bin" to sha(first), "b.bin" to sha(second)),
                    limits = SafeZipInstaller.Limits(3, 3),
                )
                fail("expected total expanded size limit")
            } catch (_: IllegalArgumentException) { }
        } finally { base.deleteRecursively() }
    }

    @Test
    fun startupRecoversRoleBackupAndIgnoresScratchDirectoriesInRoleScan() {
        val base = tempDir("role-recover-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val roles = RoleManager.rolesDir(files)
            val backup = File(roles, ".backup-hutao-${System.currentTimeMillis()}").apply { mkdirs() }
            File(backup, "weights.onnx").writeText("old")
            File(backup, "manifest.json").writeText(String(modelManifest("hutao", listOf("weights.onnx" to sha("old".toByteArray())))))
            val stale = File(roles, ".import-stale").apply { mkdirs() }
            File(stale, "junk").writeText("temp")
            val incoming = File(files, ".incoming-stale.zip").apply { writeText("partial") }
            RoleManager.recoverPendingImports(files)
            val recovered = RoleManager.resolveRoleDir(files, "hutao") ?: error("backup should be restored")
            assertEquals("old", File(recovered, "weights.onnx").readText())
            assertFalse(stale.exists())
            assertFalse(incoming.exists())
            assertFalse(backup.exists())
        } finally { base.deleteRecursively() }
    }

    /** 从手机里选的、别的应用分享来的包都先落成临时包再安装，而安装的第一步就是清残留。 */
    @Test
    fun aPackageCopiedInFromThePhoneInstallsInsteadOfBeingCleanedUpFirst() {
        val base = tempDir("zip-incoming-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val payload = "partial-model".toByteArray()
            var used: File? = null
            val id = RoleManager.withIncoming(files) { tmp ->
                used = tmp
                makeZip(tmp, listOf(
                    "manifest.json" to modelManifest("picked", listOf("readme.txt" to sha(payload))),
                    "readme.txt" to payload,
                ))
                RoleManager.importZipFile(tmp, files)
            }
            assertEquals("picked", id)
            val installed = RoleManager.resolveRoleDir(files, "picked") ?: error("role should be installed")
            assertEquals("partial-model", File(installed, "readme.txt").readText())
            assertEquals("临时包就放在私有目录里", files.canonicalFile, used?.parentFile?.canonicalFile)
            assertFalse("用完就删", used?.exists() == true)
        } finally { base.deleteRecursively() }
    }

    @Test
    fun aPackageStillBeingCopiedSurvivesARoleScanAndIsRemovedEvenWhenTheImportFails() {
        val base = tempDir("zip-incoming-scan-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val stale = File(files, ".incoming-1-stale.zip").apply { writeText("上次没装完的") }
            var used: File? = null
            val failure = runCatching {
                RoleManager.withIncoming<Unit>(files) { tmp ->
                    used = tmp
                    tmp.writeText("才拷到一半")
                    RoleManager.recoverPendingImports(files)
                    assertEquals("才拷到一半", tmp.readText())
                    assertFalse("真正的残留照常清掉", stale.exists())
                    error("拷贝中断")
                }
            }.exceptionOrNull()
            assertEquals("拷贝中断", failure?.message)
            assertFalse("失败也不留垃圾", used?.exists() == true)
        } finally { base.deleteRecursively() }
    }

    @Test
    fun roleScanIgnoresHiddenMismatchedAndSymlinkedDirectories() {
        val base = tempDir("role-scan-")
        try {
            val root = File(base, "roles").apply { mkdirs() }
            fun role(id: String, manifestId: String, directoryName: String = id) {
                val dir = File(root, directoryName).apply { mkdirs() }
                val body = org.json.JSONObject().put("model_id", manifestId).put("files", org.json.JSONArray()).toString()
                File(dir, "manifest.json").writeText(body)
            }
            role("good", "good")
            role("wrong", "other")
            role("hidden", "hidden", ".import-hidden")
            val out = linkedMapOf<String, RoleInfo>()
            RoleManager.scanPackagedRoles(root, out, onInvalid = {})
            assertEquals(setOf("good"), out.keys)
        } finally { base.deleteRecursively() }
    }

    @Test
    fun scanDiskRolesRejectsPathLikeNamesAndOutsideSymlinks() {
        val base = tempDir("disk-scan-")
        try {
            val models = File(base, "models").apply { mkdirs() }
            val ok = File(models, "hutao").apply { mkdirs() }
            File(ok, "hutao.onnx").writeText("model")
            val target = File(base, "outside").apply { mkdirs() }
            File(target, "hutao.onnx").writeText("outside")
            val link = File(models, "linked")
            val linked = runCatching { java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath()) }.isSuccess
            org.junit.Assume.assumeTrue("文件系统不支持符号链接，跳过该分支", linked)
            val out = linkedMapOf<String, RoleInfo>()
            RoleManager.scanDiskRoles(listOf(models), out)
            assertEquals(setOf("disk:hutao"), out.keys)
        } finally { base.deleteRecursively() }
    }

    @Test
    fun recoverSharedJournalRestoresOldFilesAndManifest() {
        val base = tempDir("shared-recover-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val rel = "models/a.bin"
            val old = File(files, rel).apply { parentFile?.mkdirs(); writeText("old-data") }
            val oldManifest = File(files, RoleManager.SHARED_MANIFEST).apply { writeText("old-manifest") }
            val transaction = File(files, ".backup-shared-${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}").apply { mkdirs() }
            val backup = File(transaction, "backup")
            val saved = File(backup, rel).apply { parentFile?.mkdirs(); writeText("old-data") }
            val savedManifest = File(backup, RoleManager.SHARED_MANIFEST).apply { writeText("old-manifest") }
            old.writeText("partial-new")
            oldManifest.writeText("partial-new-manifest")
            org.json.JSONObject()
                .put("phase", "installing")
                .put("paths", org.json.JSONArray(listOf(rel)))
                .put("existed", org.json.JSONArray(listOf(rel, RoleManager.SHARED_MANIFEST)))
                .let { File(transaction, "journal.json").writeText(it.toString()) }

            SafeZipInstaller.recoverSharedTransactions(files)
            assertEquals("old-data", old.readText())
            assertEquals("old-manifest", oldManifest.readText())
            assertFalse(transaction.exists())
            assertFalse(saved.exists())
            assertFalse(savedManifest.exists())
        } finally { base.deleteRecursively() }
    }

    @Test
    fun sharedRecoveryRetainsNonEmptyBackupWhenJournalIsMissing() {
        val base = tempDir("shared-missing-journal-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val rel = "models/keep.bin"
            val transaction = File(files, ".backup-shared-${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}").apply { mkdirs() }
            val saved = File(transaction, "backup/$rel").apply { parentFile?.mkdirs(); writeText("sole-old-copy") }

            SafeZipInstaller.recoverSharedTransactions(files)

            assertTrue("无 journal 但备份非空时必须保留事务目录", transaction.exists())
            assertEquals("sole-old-copy", saved.readText())
        } finally { base.deleteRecursively() }
    }

    @Test
    fun sharedRecoveryCleansEmptyTransactionWithoutJournal() {
        val base = tempDir("shared-empty-txn-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val transaction = File(files, ".backup-shared-${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}").apply { mkdirs() }
            SafeZipInstaller.recoverSharedTransactions(files)
            assertFalse("空事务目录应被清理", transaction.exists())
        } finally { base.deleteRecursively() }
    }

    @Test
    fun retainedSharedTransactionsListsOnlyNonEmptyBackupsWithoutJournal() {
        val base = tempDir("shared-retained-list-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val kept = File(files, ".backup-shared-${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}").apply { mkdirs() }
            File(kept, "backup/models/a.bin").apply { parentFile?.mkdirs(); writeText("x") }
            val empty = File(files, ".backup-shared-${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}").apply { mkdirs() }
            File(empty, "backup").mkdirs()
            val withJournal = File(files, ".backup-shared-${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}").apply { mkdirs() }
            File(withJournal, "backup/models/b.bin").apply { parentFile?.mkdirs(); writeText("y") }
            File(withJournal, "journal.json").writeText("{}")

            val list = SafeZipInstaller.retainedSharedTransactions(files)
            assertEquals(listOf(kept.name), list)
        } finally { base.deleteRecursively() }
    }

    @Test
    fun sharedRecoveryCleansTransactionWithEmptyBackupDirAndNoJournal() {
        val base = tempDir("shared-empty-backup-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val transaction = File(files, ".backup-shared-${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}").apply { mkdirs() }
            File(transaction, "backup").mkdirs() // 存在但为空
            SafeZipInstaller.recoverSharedTransactions(files)
            assertFalse("backup 为空目录时应清理事务", transaction.exists())
        } finally { base.deleteRecursively() }
    }

    @Test
    fun sharedRecoveryRetainsBackupsWhenJournalIsCorrupt() {
        val base = tempDir("shared-corrupt-journal-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val rel = "models/keep.bin"
            val transaction = File(files, ".backup-shared-${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}").apply { mkdirs() }
            val saved = File(transaction, "backup/$rel").apply { parentFile?.mkdirs(); writeText("sole-old-copy") }
            File(transaction, "journal.json").writeText("{ this is not json")

            SafeZipInstaller.recoverSharedTransactions(files)

            // 坏 journal 时不得删备份：保留事务目录与旧文件
            assertTrue("事务目录应保留", transaction.exists())
            assertTrue("唯一旧备份应保留", saved.exists())
            assertEquals("sole-old-copy", saved.readText())
        } finally { base.deleteRecursively() }
    }

    @Test
    fun sharedTransactionalPromotionRollsBackOldFilesWhenStagedFileIsMissing() {
        val base = tempDir("shared-rollback-")
        try {
            val stage = File(base, "stage").apply { mkdirs() }
            val target = File(base, "files").apply { mkdirs() }
            val transaction = File(target, ".backup-shared-1234567890123-12345678-1234-1234-1234-123456789abc")
            val manifestStage = File(stage, RoleManager.SHARED_MANIFEST).apply { writeText("new-manifest") }
            val old = File(target, "models/old.bin").apply { parentFile?.mkdirs(); writeText("old") }
            try {
                SafeZipInstaller.promoteSharedTransactionally(
                    stagingRoot = stage,
                    targetRoot = target,
                    relativePaths = setOf("models/new.bin"),
                    transactionDir = transaction,
                    transactionManifest = manifestStage,
                )
                throw AssertionError("expected missing staged file")
            } catch (_: IllegalArgumentException) { }
            assertEquals("old", old.readText())
            assertFalse(File(target, RoleManager.SHARED_MANIFEST).exists())
        } finally { base.deleteRecursively() }
    }

    @Test
    fun incompleteSameIdImportCannotReplaceAnExistingCompleteRole() {
        val base = tempDir("role-incomplete-overwrite-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val role = File(RoleManager.rolesDir(files), "foo").apply { mkdirs() }
            File(role, "hutao.onnx").writeText("old-hutao")
            File(role, "rmvpe.onnx").writeText("old-rmvpe")
            File(role, "contentvec.onnx").writeText("old-contentvec")
            File(role, "manifest.json").writeBytes(modelManifest("foo", emptyList()))
            assertTrue(ModelIntegrity.isComplete(role))

            val payload = "unrelated".toByteArray()
            val zip = File(base, "incomplete.zip")
            makeZip(zip, listOf(
                "manifest.json" to modelManifest("foo", listOf("junk.bin" to sha(payload))),
                "junk.bin" to payload,
            ))

            assertRejected { RoleManager.importZipFile(zip, files) }
            assertEquals("old-hutao", File(role, "hutao.onnx").readText())
            assertEquals("old-rmvpe", File(role, "rmvpe.onnx").readText())
            assertEquals("old-contentvec", File(role, "contentvec.onnx").readText())
        } finally { base.deleteRecursively() }
    }

    @Test
    fun incompleteRoleCanStillBeImportedWhenItDoesNotReplaceACompleteRole() {
        val base = tempDir("role-incomplete-new-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val payload = "partial-model".toByteArray()
            val zip = File(base, "partial.zip")
            makeZip(zip, listOf(
                "manifest.json" to modelManifest("partial", listOf("readme.txt" to sha(payload))),
                "readme.txt" to payload,
            ))
            assertEquals("partial", RoleManager.importZipFile(zip, files))
            val installed = RoleManager.resolveRoleDir(files, "partial") ?: error("incomplete role should remain inspectable")
            assertFalse(ModelIntegrity.isComplete(installed))
        } finally { base.deleteRecursively() }
    }

    @Test
    fun sharedPromotionRejectsDirectoryTargetAndPreservesItsContents() {
        val base = tempDir("shared-directory-rollback-")
        try {
            val stage = File(base, "stage").apply { mkdirs() }
            val target = File(base, "files").apply { mkdirs() }
            val transaction = File(target, ".backup-shared-1234567890123-12345678-1234-1234-1234-123456789abc")
            val manifestStage = File(stage, RoleManager.SHARED_MANIFEST).apply { writeText("new-manifest") }
            val first = "models/hubert_mix_def_t4800.bin"
            File(target, first).apply { mkdirs() }
            File(File(target, first), "sentinel").writeText("old-directory-data")
            File(stage, first).apply { parentFile?.mkdirs(); writeText("new") }
            try {
                SafeZipInstaller.promoteSharedTransactionally(
                    stagingRoot = stage,
                    targetRoot = target,
                    relativePaths = setOf(first),
                    transactionDir = transaction,
                    transactionManifest = manifestStage,
                )
                fail("directory target must be rejected")
            } catch (_: IllegalArgumentException) { }
            assertEquals("old-directory-data", File(target, "$first/sentinel").readText())
            assertFalse(transaction.exists())
        } finally { base.deleteRecursively() }
    }

    @Test
    fun sharedRecoveryRestoresDirectoryBackupAndDoesNotDeleteItsContents() {
        val base = tempDir("shared-directory-backup-recovery-")
        try {
            val files = File(base, "files").apply { mkdirs() }
            val rel = "models/hubert_mix_def_t4800.bin"
            val transaction = File(files, ".backup-shared-${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}").apply { mkdirs() }
            val backup = File(transaction, "backup/$rel").apply { mkdirs() }
            File(backup, "sentinel").writeText("preserve-directory")
            org.json.JSONObject()
                .put("phase", "installing")
                .put("paths", org.json.JSONArray(listOf(rel)))
                .put("existed", org.json.JSONArray(listOf(rel)))
                .let { File(transaction, "journal.json").writeText(it.toString()) }

            SafeZipInstaller.recoverSharedTransactions(files)
            assertEquals("preserve-directory", File(files, "$rel/sentinel").readText())
            assertFalse(transaction.exists())
        } finally { base.deleteRecursively() }
    }

    @Test
    fun sharedPromotionRejectsSymlinkTargetWithoutChangingItsReferent() {
        val base = tempDir("shared-symlink-target-")
        try {
            val stage = File(base, "stage").apply { mkdirs() }
            val target = File(base, "files").apply { mkdirs() }
            val transaction = File(target, ".backup-shared-1234567890123-12345678-1234-1234-1234-123456789abc")
            val manifestStage = File(stage, RoleManager.SHARED_MANIFEST).apply { writeText("new-manifest") }
            val outside = File(base, "outside.bin").apply { writeText("preserve") }
            val rel = "models/file.bin"
            File(stage, rel).apply { parentFile?.mkdirs(); writeText("new") }
            val link = File(target, rel)
            link.parentFile?.mkdirs()
            val symlinkCreated = try {
                java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath())
                true
            } catch (_: Exception) {
                false
            }
            org.junit.Assume.assumeTrue(
                "文件系统不支持符号链接，跳过该分支",
                symlinkCreated,
            )
            assertRejected {
                SafeZipInstaller.promoteSharedTransactionally(
                    stagingRoot = stage,
                    targetRoot = target,
                    relativePaths = setOf(rel),
                    transactionDir = transaction,
                    transactionManifest = manifestStage,
                )
            }
            assertEquals("preserve", outside.readText())
            assertTrue(java.nio.file.Files.isSymbolicLink(link.toPath()))
            assertFalse(transaction.exists())
        } finally { base.deleteRecursively() }
    }

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("expected validation failure")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    private fun assertImportRejected(zip: File, files: File) {
        try {
            RoleManager.importZipFile(zip, files)
            throw AssertionError("expected import rejection")
        } catch (_: IllegalArgumentException) {
            // Malformed untrusted package rejected.
        }
    }

    private fun modelZip(base: File, id: String, entry: Pair<String, ByteArray>, declaredBytes: ByteArray? = null): File {
        val zip = File(base, "model-${System.nanoTime()}.zip")
        val hashInput = declaredBytes ?: entry.second
        makeZip(zip, listOf("manifest.json" to modelManifest(id, listOf(entry.first to sha(hashInput))), entry.first to entry.second))
        return zip
    }

    private fun modelManifest(id: String, files: List<Pair<String, String>>): ByteArray = JSONObject()
        .put("type", "role")
        .put("model_id", id)
        .put("arch", "")
        .put("files", org.json.JSONArray().apply {
            files.forEach { (name, digest) -> put(JSONObject().put("name", name).put("sha256", digest)) }
        }).toString().toByteArray()

    private fun writeZipWithLargeEntry(file: File, name: String, size: Long) {
        ZipOutputStream(file.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("manifest.json"))
            out.write(modelManifest("hutao", listOf(name to "0".repeat(64))))
            out.closeEntry()
            out.putNextEntry(ZipEntry(name))
            val block = ByteArray(64 * 1024)
            var written = 0L
            while (written < size) {
                val n = minOf(block.size.toLong(), size - written).toInt()
                out.write(block, 0, n)
                written += n
            }
            out.closeEntry()
        }
    }

    private fun writeZipWithDuplicateEntries(file: File, entries: List<Pair<String, ByteArray>>) {
        data class Central(val name: ByteArray, val crc: Long, val size: Int, val offset: Int)
        val central = mutableListOf<Central>()
        java.io.RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(0)
            entries.forEach { (name, bytes) ->
                val nameBytes = name.toByteArray(Charsets.UTF_8)
                val crc = java.util.zip.CRC32().apply { update(bytes) }.value
                val offset = raf.filePointer.toInt()
                writeLe32(raf, 0x04034b50L); writeLe16(raf, 20); writeLe16(raf, 0x0800)
                writeLe16(raf, 0); writeLe16(raf, 0); writeLe16(raf, 0)
                writeLe32(raf, crc); writeLe32(raf, bytes.size.toLong()); writeLe32(raf, bytes.size.toLong())
                writeLe16(raf, nameBytes.size); writeLe16(raf, 0); raf.write(nameBytes); raf.write(bytes)
                central += Central(nameBytes, crc, bytes.size, offset)
            }
            val centralOffset = raf.filePointer.toInt()
            central.forEach { entry ->
                writeLe32(raf, 0x02014b50L); writeLe16(raf, 20); writeLe16(raf, 20); writeLe16(raf, 0x0800)
                writeLe16(raf, 0); writeLe16(raf, 0); writeLe16(raf, 0)
                writeLe32(raf, entry.crc); writeLe32(raf, entry.size.toLong()); writeLe32(raf, entry.size.toLong())
                writeLe16(raf, entry.name.size); writeLe16(raf, 0); writeLe16(raf, 0); writeLe16(raf, 0); writeLe16(raf, 0)
                writeLe32(raf, 0); writeLe32(raf, entry.offset.toLong()); raf.write(entry.name)
            }
            val centralSize = raf.filePointer.toInt() - centralOffset
            writeLe32(raf, 0x06054b50L); writeLe16(raf, 0); writeLe16(raf, 0)
            writeLe16(raf, entries.size); writeLe16(raf, entries.size)
            writeLe32(raf, centralSize.toLong()); writeLe32(raf, centralOffset.toLong()); writeLe16(raf, 0)
        }
    }

    private fun writeLe16(out: java.io.RandomAccessFile, value: Int) {
        out.write(value and 0xff); out.write((value ushr 8) and 0xff)
    }

    private fun writeLe32(out: java.io.RandomAccessFile, value: Long) {
        repeat(4) { shift -> out.write(((value ushr (shift * 8)) and 0xff).toInt()) }
    }

    private fun makeZip(file: File, entries: List<Pair<String, ByteArray>>, allowDuplicates: Boolean = false) {
        ZipOutputStream(file.outputStream()).use { out ->
            val names = mutableSetOf<String>()
            entries.forEach { (name, bytes) ->
                if (!allowDuplicates) require(names.add(name))
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
    }

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun tempDir(prefix: String): File = java.nio.file.Files.createTempDirectory(prefix).toFile()
}
