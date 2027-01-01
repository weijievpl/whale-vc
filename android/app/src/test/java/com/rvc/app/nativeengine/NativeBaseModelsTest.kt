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

    // ===== T-228：流式耳朵——下载只认官方的，导入可以是自己练的 =====

    private val ear = NativeBaseModels.Kind.STREAM_EAR

    /** 开头是模型的样子、正好 [size] 个字节的文件。边读边给，不在内存里摆一份。 */
    private fun modelOf(size: Long): java.io.InputStream {
        val graph = byteArrayOf(0x08, 0x08, 0x3a, 0x02, 0x08, 0x00, 0x12)
        fun varint(value: Long): ByteArray {
            val out = ArrayList<Byte>()
            var rest = value
            while (rest >= 0x80) { out += ((rest and 0x7f) or 0x80).toByte(); rest = rest ushr 7 }
            out += rest.toByte()
            return out.toByteArray()
        }
        val length = (1..5).firstNotNullOf { width -> varint(size - graph.size - width).takeIf { it.size == width } }
        var left = size - graph.size - length.size
        val rest = object : java.io.InputStream() {
            override fun read(): Int = if (left-- > 0) 0 else -1
            override fun read(into: ByteArray, from: Int, count: Int): Int {
                if (left <= 0) return -1
                val n = minOf(left, count.toLong()).toInt()
                into.fill(0, from, from + n)
                left -= n
                return n
            }
        }
        return java.io.SequenceInputStream(ByteArrayInputStream(graph + length), rest)
    }

    @Test fun yourOwnEarOnlyHasToWorkOnThisPhone() {
        val root = tempDir()
        try {
            val store = NativeModelStore()
            assertEquals(null, store.resolveStreamEar(root))
            fun bring(bytes: ByteArray, trial: (File) -> String?) = NativeBaseModels.installFromStream(root, ear, ByteArrayInputStream(bytes), trial = trial)
            fun refused(bytes: ByteArray, trial: (File) -> String?) = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { bring(bytes, trial) }.message!!
            assertTrue(refused(minimalOnnx()) { "状态没接上" }.let { it.contains("流式新耳朵") && it.contains("状态没接上") })
            assertTrue("不是模型的，不拿去算", refused(ByteArray(1_200)) { throw AssertionError("不该试算") }.contains("ONNX 模型校验失败"))
            assertEquals("没过的什么都没留下", emptyList<String>(), NativeModelStore.nativeModelsDir(root).list().orEmpty().toList())

            val mine = bring(minimalOnnx()) { null }
            assertEquals(mine.canonicalFile, store.resolveStreamEar(root)?.canonicalFile)
            assertFalse("能用，但不冒充官方的", NativeBaseModels.isGenuine(mine, ear))

            val newer = minimalOnnx() + byteArrayOf(0x12, 0x00)
            refused(newer) { "这一份不行" }
            assertArrayEquals("原来那份还在", minimalOnnx(), store.resolveStreamEar(root)!!.readBytes())
            bring(newer) { null }
            assertArrayEquals("过了就换上", newer, store.resolveStreamEar(root)!!.readBytes())
        } finally { root.deleteRecursively() }
    }

    /** 微调过的和官方的结构一样，字节数多半也一样。不能因为「大小一样、内容不一样」就当成下坏了的官方文件。 */
    @Test fun aFineTunedEarWeighsExactlyTheSameAndIsStillWelcome() {
        val root = tempDir()
        try {
            var tried = 0
            val mine = NativeBaseModels.installFromStream(root, ear, modelOf(ear.size)) { tried++; null }
            assertEquals(ear.size, mine.length())
            assertEquals(1, tried)
            assertEquals(mine.canonicalFile, NativeModelStore().resolveStreamEar(root)?.canonicalFile)
            assertFalse(NativeBaseModels.isGenuine(mine, ear))
            // 放错了行照样认得出来。
            val wrongRow = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { NativeBaseModels.installFromStream(root, NativeBaseModels.Kind.HUBERT, modelOf(ear.size)) }
            assertTrue(wrongRow.message!!, wrongRow.message!!.contains("选的是 contentvec_stream_15f.onnx"))
            assertEquals(null, NativeModelStore().resolveHubert(root))
        } finally { root.deleteRecursively() }
    }

    /** 下载这条路不讲情面：哪怕下来的是一份能用的模型，只要不是官方那一份就不装；手机里自己那份一个字节都不动。 */
    @Test fun downloadingTheEarOnlyEverInstallsTheOfficialFile() {
        val root = tempDir()
        try {
            val mine = NativeBaseModels.installFromStream(root, ear, ByteArrayInputStream(minimalOnnx())) { null }
            val asked = ArrayList<String>()
            fun download(get: (File) -> Boolean) = NativeBaseModels.fetch(
                root, ear, { _, _ -> }, pick = { null },
                get = { source, into, _ -> asked += source.url; assertEquals("contentvec_stream_15f.onnx.candidate", into.name); get(into) },
                trial = { throw AssertionError("内容不对的不拿去算") }, stuck = { throw AssertionError("不是手机的问题") },
            )
            assertEquals("断网", NativeBaseModels.Fetched.FAILED, download { false })
            assertEquals("每个地址都试过", ear.mirrors.own.map { it.url }, asked)
            assertEquals("大小不对", NativeBaseModels.Fetched.FAILED, download { it.writeBytes(minimalOnnx()); true })
            assertEquals("大小对、内容不对", NativeBaseModels.Fetched.FAILED, download { into -> modelOf(ear.size).use { from -> into.outputStream().use { from.copyTo(it) } }; true })
            assertArrayEquals(minimalOnnx(), mine.readBytes())
            assertEquals("候选没留下", listOf(ear.targetName), mine.parentFile!!.list().orEmpty().toList())
        } finally { root.deleteRecursively() }
    }

    /** 下来的是对的、这部手机却算不了：说得出为什么，装着的那份不动；换一部算得了的就顶替上去。 */
    @Test fun whenThePhoneCannotRunItTheReasonComesBack() {
        val root = tempDir()
        try {
            val official = minimalOnnx() + byteArrayOf(0x12, 0x00)
            val target = File(root, ear.targetName).apply { writeBytes(minimalOnnx()) }
            val said = ArrayList<String>()
            fun settle(why: String?): NativeBaseModels.Fetched {
                val dest = File(root, ear.targetName + ".candidate").apply { writeBytes(official) }
                return NativeBaseModels.settle(dest, target, ear.title, official.size.toLong(), digest(official), { why }, said::add)
            }
            assertEquals(NativeBaseModels.Fetched.UNUSABLE, settle("第 2 步算不出来"))
            assertEquals(listOf("第 2 步算不出来"), said)
            assertArrayEquals(minimalOnnx(), target.readBytes())
            assertEquals(NativeBaseModels.Fetched.READY, settle(null))
            assertEquals("装上了就没什么可说", 1, said.size)
            assertArrayEquals(official, target.readBytes())
        } finally { root.deleteRecursively() }
    }

    /** 放宽的只有流式耳朵。别的「只认这一份」的，手动导入时照旧一个字节都不能差。 */
    @Test fun everyOtherOfficialOnlyModelStaysStrictWhenImported() {
        val strict = NativeBaseModels.Kind.entries.filter { it.exact && !it.ownWelcome }
        assertEquals(listOf(NativeBaseModels.Kind.SILERO_VAD, NativeBaseModels.Kind.ASTRAF0, NativeBaseModels.Kind.OWNER_VOICE), strict)
        assertEquals(listOf(ear), NativeBaseModels.Kind.entries.filter { it.ownWelcome })
        assertTrue("不比 SHA-256 的，必须试算", ear.exact && ear.tried)
        val root = tempDir()
        try {
            for (kind in strict) for ((bytes, why) in listOf(ByteArrayInputStream(minimalOnnx()) to "大小不对", modelOf(kind.size) to "SHA-256 校验失败")) {
                val error = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                    NativeBaseModels.installFromStream(root, kind, bytes) { throw AssertionError("不该试算") }
                }
                assertTrue("$kind：${error.message}", error.message!!.startsWith(kind.title) && error.message!!.contains(why))
            }
            assertEquals(emptyList<String>(), NativeModelStore.nativeModelsDir(root).list().orEmpty().toList())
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
