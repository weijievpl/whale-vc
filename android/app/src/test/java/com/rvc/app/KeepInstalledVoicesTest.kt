/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.pthimport.PthInstall
import com.rvc.app.pthimport.VoicePackage
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 导入的角色包和手机里已有的音色同一个 ID 时，已有的那个绝不能被换掉（真写盘、真解包）。 */
class KeepInstalledVoicesTest {
    private val base = kotlin.io.path.createTempDirectory("keep-voices").toFile()
    private val files = File(base, "files").apply { mkdirs() }
    private val roles get() = File(files, "roles")

    @After fun cleanUp() {
        base.deleteRecursively()
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun zip(name: String, entries: List<Pair<String, ByteArray>>): File = File(base, name).also { file ->
        ZipOutputStream(file.outputStream()).use { out ->
            for ((path, bytes) in entries) {
                out.putNextEntry(ZipEntry(path))
                out.write(bytes)
                out.closeEntry()
            }
        }
    }

    /** 一个能用的完整角色包：[weights] 不同，就是同一个 ID 的另一份模型。 */
    private fun pack(file: String, id: String, weights: String, name: String = id): File {
        val model = weights.toByteArray()
        val manifest = JSONObject()
            .put("type", "role").put("model_id", id).put("name", name).put("arch", "")
            .put("runtime", "stream-qdq").put("generator", "$id.onnx")
            .put("files", JSONArray().put(JSONObject().put("name", "$id.onnx").put("sha256", sha(model))))
        return zip(file, listOf("manifest.json" to manifest.toString().toByteArray(), "$id.onnx" to model))
    }

    private fun snapshot(dir: File): Map<String, String> =
        dir.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dir).path to sha(it.readBytes()) }

    private fun import(file: File): String = RoleManager.importZipFile(file, files)

    /** 名字顶到长度上限时，「_2」接不上去；以前会说成副本太多、装不进来。 */
    @Test fun theLongestNamesStillGetASecondCopy() {
        for (base in listOf("a".repeat(178), "音".repeat(59) + "a", "音".repeat(59), "a" + "\uD842\uDFB7".repeat(44))) {
            assertEquals(base, ArchivePathSafety.validateModelId(base))
            // 几个名字收短以后可能一样，各试各的。
            roles.deleteRecursively()
            File(roles, base).mkdirs()
            val second = PthInstall.freeId(roles, base)
            assertEquals(second, ArchivePathSafety.validateModelId(second))
            assertTrue(second, second.endsWith("_2") && base.startsWith(second.removeSuffix("_2")))
            assertTrue("只收掉放不下的那几个字", second.toByteArray().size > 178 - 8)
            assertFalse("不留半个字", second.removeSuffix("_2").last().isHighSurrogate())
            File(roles, second).mkdirs()
            assertTrue(PthInstall.freeId(roles, base).endsWith("_3"))
        }
        assertEquals("短的不动", "walnut_2", PthInstall.freeId(roles, "walnut"))
    }

    @Test fun aSecondPackageWithTheSameIdLeavesWeightsPictureAndChoiceAlone() {
        assertEquals("walnut", import(pack("one.zip", "walnut", "old weights", name = "胡桃")))
        val dir = File(roles, "walnut")
        assertTrue(ModelIntegrity.isComplete(dir))
        File(dir, CustomCoverPolicy.FILE_NAME).writeText("my picture")
        val prefs = FakePrefs(mapOf(RoleManager.PREF_ROLE to "walnut"))
        val before = snapshot(dir)

        val other = pack("two.zip", "walnut", "new weights from someone else", name = "别人的胡桃")
        repeat(2) {
            val kept = assertThrows(VoiceKept::class.java) { import(other) }
            assertEquals("walnut", kept.modelId)
            assertTrue("说的是用户自己那个的名字", kept.message!!.contains("你已经有「胡桃」了，原来的没动"))
        }
        assertEquals(before, snapshot(dir))
        assertTrue(RoleManager.hasCustomCover(dir))
        assertEquals("walnut", RoleManager.currentRoleId(prefs))
        assertEquals(dir.canonicalPath, RoleManager.currentRoleDir(files, prefs)?.let { File(it).canonicalPath })
        assertEquals("不留暂存和备份", listOf("walnut"), roles.list()!!.toList())
        assertThrows("同一份包重复导入也一样", VoiceKept::class.java) { import(File(base, "one.zip")) }
        assertEquals(before, snapshot(dir))
    }

    /** 缺文件的旧音色也在列表里，里面可能还有用户的图：同样不替他做主。 */
    @Test fun aDamagedVoiceIsNotReplacedBehindTheUsersBackEither() {
        import(pack("one.zip", "walnut", "old weights"))
        val dir = File(roles, "walnut")
        File(dir, "walnut.onnx").delete()
        File(dir, CustomCoverPolicy.FILE_NAME).writeText("my picture")
        assertFalse(ModelIntegrity.isComplete(dir))
        assertThrows(VoiceKept::class.java) { import(pack("two.zip", "walnut", "new weights")) }
        assertEquals("my picture", File(dir, CustomCoverPolicy.FILE_NAME).readText())
        assertTrue("删掉以后就能装", RoleManager.deleteRole(files, FakePrefs(), "walnut"))
        assertEquals("walnut", import(File(base, "two.zip")))
        assertEquals("new weights", File(dir, "walnut.onnx").readText())
    }

    @Test fun aBundleInstallsEverythingExceptWhatIsAlreadyThere() {
        import(pack("mine.zip", "walnut", "old weights", name = "胡桃"))
        val before = snapshot(File(roles, "walnut"))
        val bundle = zip("bundle.zip", listOf(
            "a/walnut.zip" to pack("p1.zip", "walnut", "new weights").readBytes(),
            "b/ganyu.zip" to pack("p2.zip", "ganyu", "ganyu weights").readBytes(),
            "c/ganyu.zip" to pack("p3.zip", "ganyu", "another ganyu").readBytes(),
            "d/keqing.zip" to pack("p4.zip", "keqing", "keqing weights").readBytes(),
        ))
        assertFalse("外层没有清单，按合集拆", RoleManager.isRolePackage(bundle))

        fun installAll(): BatchImportPlan {
            val work = File(base, "work").apply { deleteRecursively(); mkdirs() }
            return VoicePackage.open(bundle, "bundle.zip", work).use { all ->
                BatchImportPlan(all.items.map { BatchImportPlan.Item(it.path, it.name) }).also { plan ->
                    plan.runEach(AtomicBoolean(false), { _, _ -> }) { i, _, _ -> import((all.items[i] as VoicePackage.Pack).file); null }
                }
            }
        }

        val plan = installAll()
        val (ok, skipped) = BatchImportPlan.Outcome.OK to BatchImportPlan.Outcome.SKIPPED
        assertEquals(listOf(skipped, ok, skipped, ok), List(plan.size) { plan.outcome(it) })
        assertTrue(plan.summary(), plan.summary().startsWith("批量导入结束：成功 2/4 个\n跳过 2 个：") && plan.summary().contains("你已经有「胡桃」了"))
        assertEquals(before, snapshot(File(roles, "walnut")))
        assertEquals("同一个包里撞了 ID，先到的那个留下", "ganyu weights", File(roles, "ganyu/ganyu.onnx").readText())
        assertEquals("keqing weights", File(roles, "keqing/keqing.onnx").readText())

        val all = roles.listFiles()!!.associate { it.name to snapshot(it) }
        assertEquals("再导一遍什么都不变", 4, installAll().count(skipped))
        assertEquals(all, roles.listFiles()!!.associate { it.name to snapshot(it) })
    }

    /** 转换好、等着注册的生成器：内置音色下载和 .pth 导入最后都走这一步。 */
    private fun converted(id: String, weights: String): File =
        File(roles, ".pth-stage-${System.nanoTime()}").apply { mkdirs() }.let { File(it, "${id}_stream_qdq.onnx").apply { writeText(weights) } }

    private fun register(id: String, weights: String): RoleRegistrationPolicy.Registration =
        RoleManager.registerImportedRoleDetailed(files, id, converted(id, weights), null, null, 40_000, "v2", true)

    /** 旧格式的角色包：没有 runtime，靠几个固定名字的模型文件。 */
    private fun oldFormat(id: String): File {
        val models = listOf("hutao.onnx", "rmvpe.onnx", "contentvec.onnx").map { it to "old $it".toByteArray() }
        val manifest = JSONObject().put("type", "role").put("model_id", id).put("name", id).put("arch", "")
            .put("files", JSONArray().apply { models.forEach { (name, bytes) -> put(JSONObject().put("name", name).put("sha256", sha(bytes))) } })
        return zip("$id-old.zip", listOf("manifest.json" to manifest.toString().toByteArray()) + models)
    }

    /** 下载内置音色撞上同 ID 的旧音色：不管旧的是什么格式、缺没缺文件，都原样留着，新的另起名字。 */
    @Test fun registeringAConvertedVoiceNeverReplacesAnOlderOne() {
        val id = "温柔女声"
        val table = listOf(
            "旧格式" to emptySet<String>(),
            "旧格式，缺文件" to setOf("rmvpe.onnx"),
            "旧格式，模型全没了" to setOf("hutao.onnx", "rmvpe.onnx", "contentvec.onnx"),
        )
        for ((case, lost) in table) {
            roles.deleteRecursively()
            import(oldFormat(id))
            val dir = File(roles, id)
            assertTrue(ModelIntegrity.isComplete(dir))
            for (name in lost) assertTrue(File(dir, name).delete())
            File(dir, CustomCoverPolicy.FILE_NAME).writeText("my picture")
            val prefs = FakePrefs(mapOf(RoleManager.PREF_ROLE to id))
            val before = snapshot(dir)

            val done = register(id, "new weights")
            assertEquals(case, RoleRegistrationPolicy.Registration("${id}_2", RoleRegistrationPolicy.Outcome.RENAMED_CONFLICT), done)
            assertEquals(case, before, snapshot(dir))
            assertTrue(case, RoleManager.hasCustomCover(dir))
            assertEquals(case, dir.canonicalPath, RoleManager.currentRoleDir(files, prefs)?.let { File(it).canonicalPath })
            val added = File(roles, done.id)
            assertTrue(case, ModelIntegrity.isComplete(added))
            assertEquals(case, "new weights", File(added, "${id}_2_stream_qdq.onnx").readText())
            assertFalse("$case：图是旧音色的，不跟着走", RoleManager.hasCustomCover(added))
            assertEquals("$case：不留暂存和备份", setOf(id, done.id), roles.list()!!.toSet())
            assertEquals(
                "已安装「温柔女声」，另存为「温柔女声_2」；你原来的「温柔女声」没动",
                RoleRegistrationPolicy.installedNotice(id, wanted = id, done = done, usedExisting = false),
            )
        }
    }

    /** 清单上写着同一份权重还不够：文件缺了或被改过，复用等于让用户拿着一个坏的。 */
    @Test fun onlyWeightsThatAreReallyThereAreReused() {
        val same = RoleRegistrationPolicy.Outcome.REUSED_SAME
        assertEquals(RoleRegistrationPolicy.Outcome.CREATED, register("walnut", "weights").outcome)
        val model = File(roles, "walnut/walnut_stream_qdq.onnx")
        val before = snapshot(File(roles, "walnut"))
        assertEquals(RoleRegistrationPolicy.Registration("walnut", same), register("walnut", "weights"))
        assertEquals(before, snapshot(File(roles, "walnut")))
        model.writeText("changed")
        assertEquals("walnut_2", register("walnut", "weights").id)
        assertEquals("changed", model.readText())
        model.delete()
        assertEquals("walnut_3", register("walnut", "weights").id)
        assertFalse("缺的文件也不替他补", model.exists())
    }

    /** 上一次装到一半被杀掉，旧音色还在备份里：先还原，再按已有处理。 */
    @Test fun aVoiceStillInItsBackupCountsAsInstalled() {
        import(oldFormat("walnut"))
        val dir = File(roles, "walnut")
        val before = snapshot(dir)
        assertTrue(dir.renameTo(File(roles, ".backup-walnut-1766800000000")))
        assertEquals("walnut_2", register("walnut", "new weights").id)
        assertEquals(before, snapshot(dir))
    }

    /** T-196：文件夹在、里面的记录却丢了或坏了：模型、封面、索引都还是用户的。每一种坏法、两条安装的路，一个字节都不能动。 */
    @Test fun aFolderWhoseRecordIsLostOrBrokenIsNeverOverwritten() {
        val table = listOf<Pair<String, (File) -> Unit>>(
            "记录丢了" to { assertTrue(File(it, "manifest.json").delete()) },
            "记录只写了一半" to { File(it, "manifest.json").writeText("{\"model_id\": \"wal") },
            "记录写着别的音色" to { File(it, "manifest.json").run { writeText(readText().replace("\"walnut\"", "\"ganyu\"")) } },
            "记录大得读不了" to { File(it, "manifest.json").appendText(" ".repeat(300 * 1024)) },
            "记录和模型都丢了，只剩封面" to { assertTrue(File(it, "manifest.json").delete() && File(it, "walnut.onnx").delete()) },
        )
        for ((case, hurt) in table) for (asPackage in listOf(true, false)) {
            val label = "$case，${if (asPackage) "装压缩包" else "装转换好的"}"
            roles.deleteRecursively()
            import(pack("one.zip", "walnut", "old weights", name = "胡桃"))
            val dir = File(roles, "walnut")
            File(dir, CustomCoverPolicy.FILE_NAME).writeText("my picture")
            File(dir, "walnut_stream_index.bin").writeText("my index")
            hurt(dir)
            val prefs = FakePrefs(mapOf(RoleManager.PREF_ROLE to "walnut"))
            val before = snapshot(dir)

            val id = if (asPackage) {
                import(pack("two.zip", "walnut", "new weights", name = "新来的"))
            } else {
                val done = register("walnut", "new weights")
                assertEquals(label, RoleRegistrationPolicy.Registration("walnut_2", RoleRegistrationPolicy.Outcome.RENAMED_CONFLICT, damaged = true), done)
                val said = RoleRegistrationPolicy.installedNotice("胡桃", wanted = "walnut", done = done, usedExisting = false)
                assertEquals("已安装「胡桃」，另存为「walnut_2」；原来那个「walnut」的文件坏了，先原样留着", said)
                assertTrue(PlainWords.isPlain(said))
                done.id
            }
            assertEquals(label, "walnut_2", id)
            repeat(2) { RoleManager.recoverPendingImports(files) }
            assertEquals("$label：原来的一个字节都没动", before, snapshot(dir))
            assertEquals("$label：选着谁还是谁", "walnut", RoleManager.currentRoleId(prefs))
            val added = RoleManager.resolveRoleDir(files, id) ?: throw AssertionError("$label：新的那个要能用")
            assertTrue(label, ModelIntegrity.isComplete(added))
            assertEquals(label, "new weights", File(added, if (asPackage) "walnut.onnx" else "walnut_2_stream_qdq.onnx").readText())
            assertEquals(label, if (asPackage) "新来的" else "walnut_2", JSONObject(File(added, "manifest.json").readText()).getString("name"))
            assertFalse("$label：图不跟着走", RoleManager.hasCustomCover(added))
            assertEquals("$label：不留暂存和备份", setOf("walnut", "walnut_2"), roles.list()!!.toSet())
        }
    }

    @Test fun anEmptyFolderIsNobodys() {
        assertTrue(File(roles, "walnut").mkdirs() && File(roles, "ganyu").mkdirs())
        assertEquals(RoleRegistrationPolicy.Registration("walnut", RoleRegistrationPolicy.Outcome.CREATED), register("walnut", "weights"))
        assertEquals("ganyu", import(pack("one.zip", "ganyu", "weights")))
        assertEquals(setOf("walnut", "ganyu"), roles.list()!!.toSet())
    }

    /** 已经提交、还没换上去就被杀掉的包。[renamed] = 名字已经改过，改完才被杀的。 */
    private fun committed(id: String, weights: String, renamed: String = id) {
        val ready = File(roles, ".pth-ready").apply { mkdirs() }
        File(ready, "voice").writeText(id)
        File(ready, "${id}_stream_qdq.onnx").writeText(weights)
        val manifest = JSONObject().put("model_id", renamed).put("name", renamed).put("runtime", "stream-qdq").put("generator", "${id}_stream_qdq.onnx")
        File(ready, "manifest.json").writeText(manifest.toString())
    }

    /** 上次装到一半被杀掉，重启接着装：那个名字底下已经有东西，就另起名字；旧音色还在备份里的，先回到原来的名字。 */
    @Test fun finishingAnInterruptedInstallNeverTakesANameThatIsInUse() {
        val table = listOf<Pair<String, (File) -> Unit>>(
            "旧的还在备份里" to { assertTrue(it.renameTo(File(roles, ".backup-walnut-1766800000000"))) },
            "旧的记录坏了" to { File(it, "manifest.json").writeText("坏的") },
            "旧的好好的" to { },
        )
        for ((case, state) in table) for (renamed in listOf("walnut", "walnut_2")) {
            roles.deleteRecursively()
            import(oldFormat("walnut"))
            val dir = File(roles, "walnut")
            File(dir, CustomCoverPolicy.FILE_NAME).writeText("my picture")
            state(dir)
            val before = snapshot(if (dir.exists()) dir else File(roles, ".backup-walnut-1766800000000"))
            committed("walnut", "new weights", renamed)
            repeat(2) { RoleManager.recoverPendingImports(files) }
            assertEquals(case, before, snapshot(dir))
            val added = RoleManager.resolveRoleDir(files, "walnut_2") ?: throw AssertionError("$case：新的也没丢")
            assertTrue(case, ModelIntegrity.isComplete(added))
            assertEquals(case, "new weights", File(added, "walnut_stream_qdq.onnx").readText())
            assertEquals("$case：装好就收拾干净", setOf("walnut", "walnut_2"), roles.list()!!.toSet())
        }
    }

    /** 多选导入时，一个压缩包只占一行：里面有失败的才算失败，只是跳过了已有的不算。 */
    @Test fun aWholeArchiveIsOneLineInTheOuterList() {
        fun line(vararg inner: (BatchImportPlan, Int) -> Unit): Pair<BatchImportPlan.Outcome, String?> {
            val plan = BatchImportPlan(List(inner.size) { BatchImportPlan.Item("k$it", "v$it.zip") })
            inner.forEachIndexed { i, settle -> settle(plan, i) }
            val outer = BatchImportPlan(listOf(BatchImportPlan.Item("z", "合集.zip")))
            plan.foldInto(outer, 0)
            return outer.outcome(0) to outer.reason(0)
        }
        val ok = { p: BatchImportPlan, i: Int -> p.ok(i) }
        val had = { p: BatchImportPlan, i: Int -> p.skip(i, "已经有了") }
        val bad = { p: BatchImportPlan, i: Int -> p.fail(i, "打不开") }
        assertEquals(BatchImportPlan.Outcome.OK to null, line(ok, ok))
        assertNull(line(ok).second)
        assertEquals(BatchImportPlan.Outcome.OK to "跳过 1 个：v1.zip（已经有了）", line(ok, had))
        assertEquals(BatchImportPlan.Outcome.SKIPPED to "已经有了", line(had))
        assertEquals(BatchImportPlan.Outcome.SKIPPED to "跳过 2 个：v0.zip（已经有了）；v1.zip（已经有了）", line(had, had))
        assertEquals(BatchImportPlan.Outcome.FAILED to "打不开", line(bad))
        assertEquals(BatchImportPlan.Outcome.FAILED to "里面 3 个装上了 1 个，失败 1 个：v1.zip（打不开），跳过 1 个：v2.zip（已经有了）", line(ok, bad, had))
    }
}
