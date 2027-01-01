package com.rvc.app.nativeengine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.rvc.app.pthimport.ModelCheck
import java.io.ByteArrayInputStream
import java.io.File

class NativeBaseModelsTest {
    private fun tempDir(): File = File(System.getProperty("java.io.tmpdir"), "native-base-${System.nanoTime()}").apply { mkdirs() }

    /** Protobuf-valid ModelProto with ir_version and empty GraphProto; pad using empty opset messages. */
    private fun minimalOnnx(): ByteArray {
        val bytes = ArrayList<Byte>()
        bytes += 0x08.toByte(); bytes += 0x08.toByte() // ir_version = 1
        bytes += 0x3a.toByte(); bytes += 0x02.toByte(); bytes += 0x08.toByte(); bytes += 0x00.toByte() // graph { node {} }
        while (bytes.size < 1100) { bytes += 0x12.toByte(); bytes += 0x00.toByte() } // empty opset_import messages
        return bytes.toByteArray()
    }

    @Test fun nativeModelStoreResolvesAliasesAndPrefersStandardNames() {
        val root = tempDir()
        try {
            val models = NativeModelStore.nativeModelsDir(root).apply { mkdirs() }
            File(models, "hubert_dyn8.onnx").writeBytes(byteArrayOf(1))
            File(models, "hubert.onnx").writeBytes(byteArrayOf(2))
            File(models, "rmvpe_q8.onnx").writeBytes(byteArrayOf(3))
            File(models, "fcpe_q8.onnx").writeBytes(byteArrayOf(4))
            val store = NativeModelStore()
            assertEquals("hubert.onnx", store.resolveHubert(root)?.name)
            assertEquals("rmvpe_q8.onnx", store.resolveRmvpe(root)?.name)
            assertEquals("fcpe_q8.onnx", store.resolveFcpe(root)?.name)
            assertEquals(models.canonicalFile, NativeModelStore.nativeModelsDir(root).canonicalFile)
        } finally { root.deleteRecursively() }
    }

    @Test fun invalidOnnxIsRejectedAndPartRemovedWithoutReplacingExistingTarget() {
        val root = tempDir()
        try {
            val target = File(NativeModelStore.nativeModelsDir(root).apply { mkdirs() }, NativeBaseModels.Kind.HUBERT.targetName)
            val original = minimalOnnx()
            target.writeBytes(original)
            val error = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                NativeBaseModels.installFromStream(root, NativeBaseModels.Kind.HUBERT, ByteArrayInputStream(ByteArray(1200)))
            }
            assertTrue(error.message!!.contains("ONNX 模型校验失败"))
            assertArrayEquals(original, target.readBytes())
            assertFalse(File(target.parentFile, target.name + ".part").exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun localImportStopsAtConfiguredByteLimitAndRemovesPart() {
        val root = tempDir()
        try {
            val error = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                NativeBaseModels.installFromStream(root, NativeBaseModels.Kind.FCPE, ByteArrayInputStream(minimalOnnx()), maxBytes = 64)
            }
            assertTrue(error.message!!.contains("导入上限"))
            val target = File(NativeModelStore.nativeModelsDir(root), NativeBaseModels.Kind.FCPE.targetName)
            assertFalse(target.exists())
            assertFalse(File(target.parentFile, target.name + ".part").exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun validOnnxIsInstalledFromStreamAndAtomicallyMatchesBytes() {
        val root = tempDir()
        try {
            val expected = minimalOnnx()
            val installed = NativeBaseModels.installFromStream(root, NativeBaseModels.Kind.RMVPE, ByteArrayInputStream(expected))
            assertTrue(installed.isFile)
            assertEquals("rmvpe.onnx", installed.name)
            assertArrayEquals(expected, installed.readBytes())
            assertTrue(ModelCheck.onnxProblem(installed) == null)
            assertFalse(File(installed.parentFile, installed.name + ".part").exists())
        } finally { root.deleteRecursively() }
    }

    /** T-227：还没发布的不去联网，只能导入；试算没过的不装，手机里原来那份也不动。 */
    @Test fun anUnpublishedModelIsOnlyEverImported() {
        val root = tempDir()
        try {
            val kind = NativeBaseModels.Kind.STREAM_EAR
            assertEquals(listOf(kind), NativeBaseModels.Kind.entries.filter { !it.published })
            val got = NativeBaseModels.fetch(root, kind, { _, _ -> }, pick = { throw AssertionError("不该联网") }, get = { _, _, _ -> throw AssertionError("不该联网") })
            assertEquals(NativeBaseModels.Fetched.FAILED, got)
            val store = NativeModelStore()
            assertEquals(null, store.resolveStreamEar(root))
            fun bring(why: String?) = NativeBaseModels.installFromStream(root, kind, ByteArrayInputStream(minimalOnnx()), trial = { why })
            val error = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { bring("状态没接上") }
            assertTrue(error.message!!.contains("流式新耳朵") && error.message!!.contains("状态没接上"))
            assertEquals(null, store.resolveStreamEar(root))
            val installed = bring(null)
            assertEquals(installed.canonicalFile, store.resolveStreamEar(root)?.canonicalFile)
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { bring("这一份不行") }
            assertArrayEquals("原来那份还在", minimalOnnx(), store.resolveStreamEar(root)!!.readBytes())
        } finally { root.deleteRecursively() }
    }

    // ===== T-218：AstraF0 只认官方那一份，过了检查才顶替旧的 =====

    private fun digest(bytes: ByteArray) =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** 候选文件过检的每一种结局：结果、正式文件最后是谁、候选有没有留下。 */
    @Test fun aBadCandidateNeverTouchesTheModelInUse() {
        val good = minimalOnnx()
        val sha = digest(good)
        val torn = good.copyOf(good.size - 2)
        val tampered = good.copyOf().also { it[it.size - 1] = 1 }
        val junk = ByteArray(1200) { 7 }
        fun outcome(old: ByteArray?, candidate: ByteArray?, size: Long = good.size.toLong(), want: String = sha, trial: (File) -> String?): Pair<NativeBaseModels.Fetched, ByteArray?> {
            val root = tempDir()
            try {
                val target = File(root, "astraf0.onnx")
                val dest = File(root, "astraf0.onnx.candidate")
                old?.let { target.writeBytes(it) }
                candidate?.let { dest.writeBytes(it) }
                val got = NativeBaseModels.settle(dest, target, "AstraF0", size, want, trial)
                assertEquals("候选、备份都不留下", listOfNotNull("astraf0.onnx".takeIf { target.exists() }), root.list().orEmpty().toList())
                return got to target.takeIf { it.exists() }?.readBytes()
            } finally { root.deleteRecursively() }
        }
        val before = byteArrayOf(1, 2, 3)
        var tried = 0
        val fine: (File) -> String? = { tried++; null }
        for (old in listOf(before, null)) {
            for ((name, bad) in listOf("少两个字节" to torn, "改过一个字节" to tampered, "没下到" to null)) {
                val (got, left) = outcome(old, bad, trial = fine)
                assertEquals(name, NativeBaseModels.Fetched.FAILED, got)
                assertArrayEquals(name, old, left)
            }
            val (got, left) = outcome(old, junk, junk.size.toLong(), digest(junk), fine)
            assertEquals("对得上、却不是模型", NativeBaseModels.Fetched.FAILED, got)
            assertArrayEquals(old, left)
        }
        assertEquals("内容不对的根本不拿去算", 0, tried)
        for (old in listOf(before, null)) {
            for (stuck in listOf<(File) -> String?>({ "接口对不上" }, { "算出来不是数" })) {
                val (got, left) = outcome(old, good, trial = stuck)
                assertEquals("文件没问题，是这部手机算不了", NativeBaseModels.Fetched.UNUSABLE, got)
                assertArrayEquals(old, left)
            }
            val (crash, kept) = outcome(old, good) { throw IllegalStateException("建不起来") }
            assertEquals(NativeBaseModels.Fetched.FAILED, crash)
            assertArrayEquals(old, kept)
            val (ok, now) = outcome(old, good, trial = fine)
            assertEquals(NativeBaseModels.Fetched.READY, ok)
            assertArrayEquals(good, now)
        }
    }

    @Test fun withoutANetworkNothingChanges() {
        val root = tempDir()
        try {
            val models = NativeModelStore.nativeModelsDir(root).apply { mkdirs() }
            val target = File(models, "astraf0.onnx").apply { writeBytes(byteArrayOf(9)) }
            val asked = ArrayList<String>()
            fun fetch(get: (com.rvc.app.SharedDownloader.Source, File, (Long, Long?) -> Unit) -> Boolean) =
                NativeBaseModels.fetch(root, NativeBaseModels.Kind.ASTRAF0, { _, _ -> }, pick = { null }, get = get, trial = { throw AssertionError("不该试算") })
            assertEquals(NativeBaseModels.Fetched.FAILED, fetch { source, into, _ ->
                asked += source.url
                assertEquals("先落在候选文件上", "astraf0.onnx.candidate", into.name)
                false
            })
            assertEquals("每个地址都试过", NativeBaseModels.Kind.ASTRAF0.mirrors.own.map { it.url }, asked)
            assertEquals("下载器说成了也要再核对", NativeBaseModels.Fetched.FAILED, fetch { _, into, _ -> into.writeBytes(minimalOnnx()); true })
            assertArrayEquals(byteArrayOf(9), target.readBytes())
            assertEquals(listOf("astraf0.onnx"), models.list().orEmpty().toList())
        } finally { root.deleteRecursively() }
    }

    /** 上次断在哪接着下，记的是候选文件；换了版本或地址的不接。 */
    @Test fun aStaleHalfDownloadIsNotContinued() {
        val root = tempDir()
        try {
            val kind = NativeBaseModels.Kind.ASTRAF0
            val dest = File(root, "astraf0.onnx.candidate")
            val meta = File(root, "astraf0.onnx.candidate.part-source")
            val url = kind.mirrors.own[1].url
            meta.writeText(com.rvc.app.SharedDownloader.resumeBindingKey(url, kind.size, kind.sha256))
            assertEquals(kind.mirrors.own[1], NativeBaseModels.resumable(kind, dest))
            for (stale in listOf(
                com.rvc.app.SharedDownloader.resumeBindingKey(url, kind.size, "b".repeat(64)),
                com.rvc.app.SharedDownloader.resumeBindingKey(url, kind.size - 1, kind.sha256),
                com.rvc.app.SharedDownloader.resumeBindingKey("https://example.com/astraf0.onnx", kind.size, kind.sha256),
            )) {
                meta.writeText(stale)
                assertEquals(null, NativeBaseModels.resumable(kind, dest))
            }
        } finally { root.deleteRecursively() }
    }

    /** 名字、大小都对，内容不对：不拿去变声，路由也当没有，退回原来的核。 */
    @Test fun aTamperedAstraFileCountsAsMissing() {
        val root = tempDir()
        try {
            val models = NativeModelStore.nativeModelsDir(root).apply { mkdirs() }
            File(models, "rmvpe.onnx").writeBytes(byteArrayOf(1))
            val fake = File(models, "astraf0.onnx").apply { writeBytes(ByteArray(NativeBaseModels.Kind.ASTRAF0.size.toInt())) }
            val store = NativeModelStore()
            assertEquals(null, store.resolveAstraF0(root))
            assertEquals("主线程上第一眼只看大小", fake.canonicalFile, store.glimpse(F0Core.ASTRA, root)?.canonicalFile)
            assertEquals(setOf(F0Core.RMVPE), F0Choice.onHand(root, store))
            assertEquals(F0Core.RMVPE, F0Choice.plan(F0Core.ASTRA, 6, F0Choice.onHand(root, store)).effective)
            fake.writeBytes(byteArrayOf(1))
            assertEquals("大小不对的一眼就不算", null, store.glimpse(F0Core.ASTRA, root))
        } finally { root.deleteRecursively() }
    }

    @Test fun importingAstraByHandIsCheckedJustAsStrictly() {
        val root = tempDir()
        try {
            for (bytes in listOf(minimalOnnx(), ByteArray(NativeBaseModels.Kind.ASTRAF0.size.toInt()))) {
                val error = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                    NativeBaseModels.installFromStream(root, NativeBaseModels.Kind.ASTRAF0, ByteArrayInputStream(bytes), trial = { throw AssertionError("不该试算") })
                }
                assertTrue(error.message!!, error.message!!.startsWith("AstraF0 "))
            }
            assertTrue("什么都没装进去", NativeModelStore.nativeModelsDir(root).list().orEmpty().isEmpty())
        } finally { root.deleteRecursively() }
    }
}
