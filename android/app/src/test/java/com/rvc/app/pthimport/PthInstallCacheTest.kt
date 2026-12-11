package com.rvc.app.pthimport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * PthInstall.resolveCached 缓存 index 隐患的纯 JVM 单测。
 *
 * 判据：cached.indexBin != null 即「该角色需要 index」。两条命中路径
 * （生成器原位 / 已迁移到角色目录）上 index 缺失一律未命中（返回 null，
 * convertOnce 据此重走转换），绝不静默丢 index；无 index 角色兼容命中。
 */
class PthInstallCacheTest {

    private fun tempDir(tag: String): File = Files.createTempDirectory("pth-cache-$tag-").toFile()

    private fun writeFile(dir: File, name: String): File =
        File(dir, name).apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }

    private fun cached(std: File, index: File?) = PthImportResult(
        vid = "voice1",
        sr = 40000,
        version = "v2",
        generatorStd = std,
        generatorB50 = null,
        indexBin = index,
    )

    @Test
    fun migratedGeneratorsButIndexMissingIsCacheMiss() {
        val root = tempDir("migrated-no-index")
        try {
            val staging = File(root, ".pth-stage-1").apply { mkdirs() }
            val roleDir = File(root, "voice1").apply { mkdirs() }
            writeFile(roleDir, "voice1_stream_qdq.onnx")
            // 生成器已迁移到角色目录，但 index 没有跟过去 -> 未命中。
            val result = cached(
                std = File(staging, "voice1_stream_qdq.onnx"),
                index = File(staging, "voice1.index.bin"),
            )
            assertNull(PthInstall.resolveCached(result))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun indexPresentHitsOnBothPaths() {
        val root = tempDir("index-present")
        try {
            val staging = File(root, ".pth-stage-1").apply { mkdirs() }
            val std = writeFile(staging, "voice1_stream_qdq.onnx")
            val index = writeFile(staging, "voice1.index.bin")
            // 原位命中：原样返回，index 不丢。
            val inPlace = PthInstall.resolveCached(cached(std, index))
            assertNotNull(inPlace)
            assertEquals(index, inPlace!!.indexBin)

            // 迁移命中：生成器与 index 都在角色目录，index 指向迁移后的文件。
            val roleDir = File(root, "voice1").apply { mkdirs() }
            val migratedStd = writeFile(roleDir, "voice1_stream_qdq.onnx")
            val migratedIndex = writeFile(roleDir, "voice1.index.bin")
            std.delete()
            index.delete()
            val migrated = PthInstall.resolveCached(cached(std, index))
            assertNotNull(migrated)
            assertEquals(migratedStd, migrated!!.generatorStd)
            assertEquals(migratedIndex, migrated.indexBin)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun noIndexRoleStillHits() {
        val root = tempDir("no-index")
        try {
            val staging = File(root, ".pth-stage-1").apply { mkdirs() }
            val std = writeFile(staging, "voice1_stream_qdq.onnx")
            // 无 index 角色原位命中（100% 兼容）。
            val inPlace = PthInstall.resolveCached(cached(std, null))
            assertNotNull(inPlace)
            assertNull(inPlace!!.indexBin)

            // 无 index 角色迁移后同样命中。
            val roleDir = File(root, "voice1").apply { mkdirs() }
            val migratedStd = writeFile(roleDir, "voice1_stream_qdq.onnx")
            std.delete()
            val migrated = PthInstall.resolveCached(cached(std, null))
            assertNotNull(migrated)
            assertEquals(migratedStd, migrated!!.generatorStd)
            assertNull(migrated.indexBin)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun inPlaceGeneratorsButIndexDeletedIsCacheMiss() {
        val root = tempDir("in-place-index-deleted")
        try {
            val staging = File(root, ".pth-stage-1").apply { mkdirs() }
            val std = writeFile(staging, "voice1_stream_qdq.onnx")
            val index = writeFile(staging, "voice1.index.bin")
            index.delete()
            // 生成器原位都在，但 index 已被删 -> 未命中，绝不返回指向不存在文件的 indexBin。
            assertNull(PthInstall.resolveCached(cached(std, index)))
        } finally {
            root.deleteRecursively()
        }
    }
}
