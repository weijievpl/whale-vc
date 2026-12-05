package com.rvc.app

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestLimitsTest {
    private fun tempDir(): File = Files.createTempDirectory("manifest-limit-").toFile()

    private fun zipWithManifest(dir: File, manifestText: String): File {
        val zip = File(dir, "pkg.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifestText.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return zip
    }

    @Test
    fun `rejects manifest larger than 256 KiB`() {
        val dir = tempDir()
        try {
            val padding = "x".repeat(300 * 1024)
            val text = """{"type":"role","model_id":"hutao","version":1,"files":[{"name":"a.bin","sha256":"${"0".repeat(64)}"}],"pad":"$padding"}"""
            val zip = zipWithManifest(dir, text)
            val e = runCatching { RoleManager.importZipFile(zip, dir) }.exceptionOrNull()
            assertTrue("应因 manifest 过大被拒，实际: $e", e is IllegalArgumentException)
            assertTrue("错误应提到 manifest 限制，实际: ${e!!.message}", e.message!!.contains("manifest.json 超过"))
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `many file entries are rejected (byte cap trips first)`() {
        val dir = tempDir()
        try {
            val arr = JSONArray()
            val sha = "0".repeat(64)
            for (i in 0 until 4097) arr.put(JSONObject().put("name", "f$i.bin").put("sha256", sha))
            val manifest = JSONObject().put("type", "role").put("model_id", "hutao").put("version", 1).put("files", arr)
            val zip = zipWithManifest(dir, manifest.toString())
            val e = runCatching { RoleManager.importZipFile(zip, dir) }.exceptionOrNull()
            assertTrue("应被拒绝，实际: $e", e is IllegalArgumentException)
            val msg = e!!.message.orEmpty()
            assertTrue(
                "应因字节上限或条目数被拒；4097 条 JSON 本身已超 256KiB，字节上限会先触发。实际: $msg",
                msg.contains("manifest.json 超过") || msg.contains("文件数量无效"),
            )
        } finally { dir.deleteRecursively() }
    }
}
