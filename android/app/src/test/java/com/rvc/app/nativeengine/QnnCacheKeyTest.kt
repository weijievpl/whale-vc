package com.rvc.app.nativeengine

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-108 N1（Astra v0.9.6 规格 3.2）：QNN 完整身份键、原子发布、失败分级冷却、单飞与选项工厂。 */
class QnnCacheKeyTest {
    private fun sha(c: Char) = c.toString().repeat(64)
    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private val id = QnnIdentity(
        baseQdqSha256 = sha('a'), effectiveGraphSha256 = sha('b'), precision = "QDQ", recipeRevision = 0, exporterRevision = 1,
        phaseLockVersion = 1, hasPh0 = true, rvcVersion = 2, emb = 768, frames = 35, tierBlockMs = 300, outputHz = 48_000,
        ortVersion = "1.22.0", qnnPackVersion = "2.42.0", libsDigest = "libQnnHtp.so=${sha('c')}", socRaw = "SM8750", socKey = "SM8750",
        htpArch = "V79", abi = "arm64-v8a", sdk = 37, buildFingerprint = "Xiaomi/x/y:17/AP:user/release-keys",
        epOptions = QnnCacheKey.epOptions(NativeQnn.EP_OPTIONS), graphOptLevel = "ALL_OPT",
    )

    @Test fun everyIdentityFieldChangesTheKeyAndMissingOnesDisableReuse() {
        val k = QnnCacheKey.of(id)
        assertNotNull(k)
        assertEquals("同身份同键", k, QnnCacheKey.of(id.copy()))
        val variants = listOf(
            id.copy(baseQdqSha256 = sha('d')), id.copy(effectiveGraphSha256 = sha('e')), id.copy(precision = "LIVE_TAIL19"),
            id.copy(recipeRevision = 1), id.copy(exporterRevision = 2), id.copy(phaseLockVersion = 2), id.copy(hasPh0 = false),
            id.copy(rvcVersion = 1), id.copy(emb = 256), id.copy(frames = 55), id.copy(tierBlockMs = 500), id.copy(outputHz = 40_000),
            id.copy(ortVersion = "1.22.1"), id.copy(qnnPackVersion = "2.43.0"), id.copy(libsDigest = "libQnnHtp.so=${sha('f')}"),
            id.copy(socRaw = "SM8750-AB"), id.copy(socKey = "SM8735"), id.copy(htpArch = "V81"), id.copy(abi = "armeabi-v7a"),
            id.copy(sdk = 36), id.copy(buildFingerprint = "other"), id.copy(epOptions = "enable_htp_fp16_precision=0"), id.copy(graphOptLevel = "BASIC"),
        )
        val keys = variants.map { QnnCacheKey.of(it) }
        assertTrue("任一身份变化都 miss", keys.all { it != null && it != k })
        assertEquals("互不相同", keys.size, keys.toSet().size)
        assertNull("关键身份缺失：跳过持久复用", QnnCacheKey.of(id.copy(buildFingerprint = "")))
        assertNull(QnnCacheKey.of(id.copy(libsDigest = "")))
        assertNull("摘要不是完整 64 位", QnnCacheKey.of(id.copy(effectiveGraphSha256 = "abc")))
        assertEquals("任一库摘要缺失即整体缺失", "", QnnCacheKey.libsDigest(mapOf("a.so" to sha('1'), "b.so" to null)))
        assertEquals("EP 选项按键排序", "a=1,b=2", QnnCacheKey.epOptions(mapOf("b" to "2", "a" to "1")))
        assertFalse("V79 不硬填 htp_arch", NativeQnn.EP_OPTIONS.containsKey("htp_arch"))
    }

    @Test fun failuresAreTieredAndUntrustedRecordsAreIgnored() {
        assertEquals(QnnFailurePolicy.FailureClass.UNSUPPORTED, QnnFailurePolicy.classify(RuntimeException("Op Resize not supported by QNN")))
        assertEquals(QnnFailurePolicy.FailureClass.SESSION_ONLY, QnnFailurePolicy.classify(RuntimeException("x", OutOfMemoryError())))
        assertEquals(QnnFailurePolicy.FailureClass.NOT_RECORDED, QnnFailurePolicy.classify(java.util.concurrent.CancellationException()))
        assertEquals(QnnFailurePolicy.FailureClass.NOT_RECORDED, QnnFailurePolicy.classify(RuntimeException("dlopen: cannot open shared object file")))
        assertEquals("认不出的按临时错误，绝不永久拉黑", QnnFailurePolicy.FailureClass.TRANSIENT, QnnFailurePolicy.classify(RuntimeException("QNN graph finalize failed 1002")))
        val k = sha('k')
        val now = 1_000_000_000L
        val un = QnnFailurePolicy.next(null, k, "compile", QnnFailurePolicy.FailureClass.UNSUPPORTED, now)!!
        assertEquals("不支持：同键冷却 24 h", now + 24 * 3600_000L, un.retryAfter)
        var r: QnnFailurePolicy.Record? = null
        val waits = (0 until 6).map { i ->
            val t = now + i * 1000L
            r = QnnFailurePolicy.next(r, k, "run", QnnFailurePolicy.FailureClass.TRANSIENT, t)
            r!!.retryAfter - t
        }
        assertEquals("5 min 起指数退避，封顶 1 h", listOf(5L, 10L, 20L, 40L, 60L, 60L).map { it * 60_000L }, waits)
        assertNull("内存压力 / 性能不足只在本会话降档", QnnFailurePolicy.next(null, k, "run", QnnFailurePolicy.FailureClass.SESSION_ONLY, now))
        assertNull(QnnFailurePolicy.next(null, k, "run", QnnFailurePolicy.FailureClass.NOT_RECORDED, now))
        assertTrue(QnnFailurePolicy.blocked(un, k, now + 1))
        assertFalse("别的键不受影响", QnnFailurePolicy.blocked(un, sha('z'), now + 1))
        assertFalse("冷却到期", QnnFailurePolicy.blocked(un, k, un.retryAfter))
        assertFalse("时钟回拨：记录视为失效", QnnFailurePolicy.blocked(un, k, now - 1))
        assertEquals(un, QnnFailurePolicy.decode(QnnFailurePolicy.encode(un)))
        assertNull("损坏记录", QnnFailurePolicy.decode("{"))
        assertFalse("schema 不符", QnnFailurePolicy.blocked(un.copy(schema = 1), k, now + 1))
    }

    private fun tmp() = Files.createTempDirectory("t108-n1-").toFile()

    @Test fun contextIsPublishedAtomicallyAndVerifiedOnLookup() {
        val root = tmp()
        try {
            val k = sha('1')
            assertNull(QnnContextCache.lookup(root, k))
            val staged = QnnContextCache.stage(root, k)
            staged.writeBytes("....node EPContext ....".toByteArray())
            assertTrue(QnnContextCache.publish(root, k, staged))
            assertFalse("临时目录已整代改名", root.listFiles()!!.any { it.name.startsWith(".tmp-") })
            val hit = QnnContextCache.lookup(root, k)
            assertNotNull(hit)
            hit!!.writeBytes("....node EPContext ...X".toByteArray())
            assertNull("同大小但内容被换：摘要不符，miss", QnnContextCache.lookup(root, k))
            val bad = QnnContextCache.stage(root, sha('2'))
            bad.writeBytes("no marker".toByteArray())
            assertFalse("没有 EPContext 的残缺产物不算成功", QnnContextCache.publish(root, sha('2'), bad))
            assertFalse("失败只清自己的临时目录", bad.parentFile!!.exists())
            val wrongKey = QnnContextCache.stage(root, sha('3'))
            wrongKey.writeBytes("EPContext".toByteArray())
            assertFalse("临时目录与键不符拒绝发布", QnnContextCache.publish(root, sha('4'), wrongKey))
            QnnContextCache.writeFailure(root, QnnFailurePolicy.Record(k, "compile", QnnFailurePolicy.FailureClass.TRANSIENT, 1, 1L, 2L))
            QnnContextCache.invalidate(root, k)
            assertNotNull("淘汰上下文不动失败记录", QnnContextCache.readFailure(root, k))
            assertEquals(1, QnnContextCache.clearAllFailures(root))
            assertNull(QnnContextCache.readFailure(root, k))
        } finally {
            root.deleteRecursively()
        }
    }

    /** T-110 P2-N3：清除失败记录 / 冷却到期后，旧的「没有分到 NPU」结论也要作废，否则永远不会重新探测。 */
    @Test fun clearingOrExpiringAFailureAlsoDropsTheNegativePlacement() {
        val root = tmp()
        try {
            val cpu = ProviderProfile.Result(ProviderProfile.Placement.CPU_ONLY, runs = 3, cpuUnits = 10)
            val npu = ProviderProfile.Result(ProviderProfile.Placement.MIXED, runs = 3, qnnUnits = 5, cpuUnits = 5)
            val now = 1_000_000L
            val cooling = QnnFailurePolicy.next(null, sha('1'), "placement", QnnFailurePolicy.FailureClass.UNSUPPORTED, now)!!
            QnnContextCache.writeFailure(root, cooling)
            assertTrue(QnnContextCache.writePlacement(root, sha('1'), cpu))
            assertEquals("冷却中：拦下，结论保留", cooling, QnnContextCache.activeCooldown(root, sha('1'), now + 1))
            assertEquals(cpu, QnnContextCache.readPlacement(root, sha('1')))
            assertNull("到期：放行", QnnContextCache.activeCooldown(root, sha('1'), cooling.retryAfter))
            assertNull("并且重新探测", QnnContextCache.readPlacement(root, sha('1')))

            assertTrue(QnnContextCache.writePlacement(root, sha('1'), cpu))
            assertTrue(QnnContextCache.writePlacement(root, sha('2'), npu))
            QnnContextCache.writeFailure(root, cooling.copy(key = sha('2')))
            assertTrue(QnnContextCache.writePlacement(root, sha('3'), npu))
            assertEquals("按键计数，一个键只算一次", 2, QnnContextCache.clearAllFailures(root))
            assertNull(QnnContextCache.readPlacement(root, sha('1')))
            assertNull(QnnContextCache.readFailure(root, sha('1')))
            assertNull(QnnContextCache.readFailure(root, sha('2')))
            assertEquals("有 NPU 证据的结论保留", npu, QnnContextCache.readPlacement(root, sha('2')))
            assertEquals(npu, QnnContextCache.readPlacement(root, sha('3')))
            assertEquals("没有可清的", 0, QnnContextCache.clearAllFailures(root))
        } finally {
            root.deleteRecursively()
        }
        val qnn = File("src/main/java/com/rvc/app/nativeengine/NativeQnn.kt").readText()
        assertTrue("准备时按同一口径判冷却", qnn.contains("QnnContextCache.activeCooldown(root, key, System.currentTimeMillis())?.let"))
    }

    @Test fun quotaEvictsTheLeastRecentlyUsedButNeverAnActiveKey() {
        val root = tmp()
        try {
            val keys = ('1'..'5').map { sha(it) }
            keys.forEachIndexed { i, k ->
                val s = QnnContextCache.stage(root, k)
                s.writeBytes("EPContext $i".toByteArray())
                assertTrue(QnnContextCache.publish(root, k, s))
                File(File(root, k), QnnContextCache.META).setLastModified(1_000_000L + i * 1000L)
            }
            File(root, ".tmp-orphan").mkdirs()
            QnnContextCache.prune(root, active = setOf(keys[0]))
            val alive = keys.filter { QnnContextCache.lookup(root, it) != null }
            assertTrue("活跃键不删", keys[0] in alive)
            assertEquals("最多保留 3 项（含活跃）", 3, alive.size)
            assertTrue("留下最近用过的", keys[4] in alive && keys[3] in alive)
            assertFalse("中断残留被清", File(root, ".tmp-orphan").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun legacyNamesAreOnlyCleanedNotMigrated() {
        val dir = tmp()
        try {
            File(dir, "voice_stream_qdq.qnn300_V79_2.42.0.ctx.onnx").writeText("x")
            File(dir, "voice_stream_qdq.qnn_V79_bad.json").writeText("{}")
            File(dir, "libQnnHtp.so").writeText("lib")
            assertEquals(2, QnnContextCache.dropLegacy(dir))
            assertTrue("组件不动", File(dir, "libQnnHtp.so").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun sameKeyIsSingleFlight() {
        val k = sha('9')
        assertSame(QnnCacheKey.lockFor(k), QnnCacheKey.lockFor(k))
        val inside = AtomicInteger()
        val maxInside = AtomicInteger()
        val pool = Executors.newFixedThreadPool(6)
        val done = CountDownLatch(60)
        repeat(60) {
            pool.execute {
                synchronized(QnnCacheKey.lockFor(k)) {
                    val n = inside.incrementAndGet()
                    maxInside.accumulateAndGet(n) { a, b -> maxOf(a, b) }
                    Thread.yield()
                    inside.decrementAndGet()
                }
                done.countDown()
            }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals("同键同时只有一个编译 / 加载", 1, maxInside.get())
    }

    @Test fun phaseLockReusesOnlyWhenTheSourceDigestMatches() {
        val dir = tmp()
        try {
            val model = File(dir, "v_stream_qdq.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val dst = File(dir, "v_stream_qdq.pl.onnx").apply { writeBytes(byteArrayOf(9)) }
            File(dir, "v_stream_qdq.pl.onnx.meta").writeText("v${PhaseLock.VERSION}|${sha('a')}")
            assertEquals("同源摘要：复用", dst, PhaseLock.prepare(model, sha('a')))
            dst.setLastModified(model.lastModified() + 60_000)
            assertNull("源换了内容（摘要不同）：即使改写产物更新也不复用", PhaseLock.prepare(model, sha('b')))
            assertFalse("旧产物被清", dst.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun sessionConfigGoesThroughSessionOptionsWithAFreshFactoryPerAttempt() {
        val qnn = src("nativeengine/NativeQnn.kt")
        val create = qnn.substringAfter("private fun create(").substringBefore("\n    }\n")
        for (k in listOf("ep.context_enable", "ep.context_file_path", "ep.context_embed_mode")) {
            assertTrue("$k 走 addConfigEntry", create.contains("addConfigEntry(\"$k\""))
        }
        assertFalse("ep.context_* 不再塞进 addQnn", qnn.substringAfter("val EP_OPTIONS").substringBefore(")\n").contains("ep.context"))
        assertTrue("路径直载 + 每次新建选项", create.contains("NativeOrtLoad.create(env, model.absolutePath) {\n            mk().apply {"))
        assertFalse("不再把同一个选项对象交给可能重试的 File 入口", qnn.contains("NativeOrtLoad.create(env, model) { opts }"))
        val open = qnn.substringAfter("fun openSession(").substringBefore("private fun create(")
        assertTrue("单飞", open.contains("synchronized(QnnCacheKey.lockFor(key ?: model.absolutePath))"))
        assertTrue("命中加载失败只淘汰本键再冷建", open.contains("QnnContextCache.invalidate(root, key)"))
        assertTrue("prepare 逐个核对五个库", qnn.contains("QnnPack.verifyFiles(dir, QnnPack.files(arch))"))
        val engine = src("nativeengine/NativeRvcEngine.kt")
        assertTrue(engine.contains("PhaseLock.prepare(genFile, role.generatorSha256(genFile))"))
        assertTrue("CPU .ort 缓存按内容身份隔离", engine.contains("NativeOrtLoad.create(env, genForUse, genIdentity)") &&
            src("nativeengine/NativeOrtLoad.kt").contains("identity?.let { \"id-\$it\" }"))
        assertTrue("运行失败在后台线程落盘", engine.contains("Thread({ NativeQnn.recordFailure(ctx, \"run\", t) }, \"whale-qnn-failure\")"))
        assertTrue("设置页可清除失败记录", src("GlassSettingsScreen.kt").contains("vm.clearQnnFailures()"))
    }
}
