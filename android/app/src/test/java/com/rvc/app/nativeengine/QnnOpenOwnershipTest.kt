package com.rvc.app.nativeengine

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-110 P1-5：QNN 会话建好之后的缓存记账逐点注入失败——会话不丢、只停用复用、记录失败也不盖掉原错误。 */
class QnnOpenOwnershipTest {
    private class FakeSession

    private val key = "c".repeat(64)
    private fun withRoot(block: (root: File, model: File, ctx: NativeQnn.QnnContext) -> Unit) {
        val dir = Files.createTempDirectory("t110-qnn-").toFile()
        try {
            val root = File(dir, "v2")
            block(root, File(dir, "m.onnx").apply { writeText("model") }, NativeQnn.QnnContext(dir, "v79", root, key))
        } finally {
            dir.deleteRecursively()
        }
    }
    private fun noStagingLeft(root: File) = root.listFiles().orEmpty().none { it.name.startsWith(".tmp-") }

    @Test fun failingToWriteTheManifestKeepsTheOpenedSession() = withRoot { root, model, ctx ->
        val opened = FakeSession()
        val got = NativeQnn.openOwned(ctx, model) { _, contextOut ->
            // 审计复现的那一例：清单同名位置是个目录，写入必然抛 FileNotFoundException。
            contextOut!!.writeText("EPContext")
            File(contextOut.parentFile, QnnContextCache.META).mkdirs()
            opened
        }
        assertSame("已打开的会话照常交给调用方", opened, got)
        assertEquals("COLD", ctx.openMode)
        assertNull("只是本次不能复用", QnnContextCache.lookup(root, key))
        assertNull("不是编译失败，不记冷却", QnnContextCache.readFailure(root, key))
        assertTrue("半成品清掉", noStagingLeft(root))
    }

    @Test fun failingToMoveTheContextIsNotAnError() = withRoot { root, _, _ ->
        val staged = QnnContextCache.stage(root, key)
        staged.writeText("EPContext")
        assertFalse(QnnContextCache.publish(root, key, staged, move = { _, _ -> throw IOException("改名失败") }))
        assertTrue(noStagingLeft(root))
        val again = QnnContextCache.stage(root, key)
        again.writeText("EPContext")
        assertTrue("下一次照常能发布", QnnContextCache.publish(root, key, again))
        assertNotNull(QnnContextCache.lookup(root, key))
    }

    @Test fun aBrokenHitIsDroppedAndRebuiltExactlyOnce() = withRoot { root, model, ctx ->
        NativeQnn.openOwned(ctx, model) { _, out -> out!!.writeText("EPContext"); FakeSession() }
        val graphs = ArrayList<String>()
        val cold = FakeSession()
        val got = NativeQnn.openOwned(ctx, model) { graph, _ ->
            graphs += graph.name
            if (graph.name == QnnContextCache.CTX) throw IllegalStateException("上下文加载失败") else cold
        }
        assertSame(cold, got)
        assertEquals("坏命中一次 + 冷建一次", listOf(QnnContextCache.CTX, "m.onnx"), graphs)
        assertNull("坏产物已淘汰", QnnContextCache.lookup(root, key))
    }

    @Test fun aFailedBuildReportsTheOriginalErrorEvenWhenNothingCanBeRecorded() = withRoot { root, model, ctx ->
        val cause = IllegalStateException("Qnn graph finalize failed")
        assertSame(cause, runCatching { NativeQnn.openOwned<FakeSession>(ctx, model) { _, _ -> throw cause } }.exceptionOrNull())
        assertEquals(QnnFailurePolicy.FailureClass.TRANSIENT, QnnContextCache.readFailure(root, key)?.failureClass)
        assertTrue(noStagingLeft(root))
        // 缓存根目录被一个普通文件占住：什么都写不进去，也只抛原来的错误。
        val blocked = File(root.parentFile, "blocked").apply { writeText("x") }
        val broken = NativeQnn.QnnContext(ctx.dir, "v79", blocked, key)
        assertSame(cause, runCatching { NativeQnn.openOwned<FakeSession>(broken, model) { _, _ -> throw cause } }.exceptionOrNull())
        val session = FakeSession()
        assertSame("写不了缓存也能用", session, NativeQnn.openOwned(broken, model) { _, out -> assertNull(out); session })
    }

    @Test fun unreadableRecordsCountAsMissing() = withRoot { root, _, _ ->
        val dir = File(root, key).apply { mkdirs() }
        for (name in listOf(QnnContextCache.PLACEMENT, QnnContextCache.FAILURE)) {
            File(dir, name).apply { writeText("{残缺") }.setReadable(false)
        }
        assertNull(QnnContextCache.readPlacement(root, key))
        assertNull(QnnContextCache.readFailure(root, key))
    }
}
