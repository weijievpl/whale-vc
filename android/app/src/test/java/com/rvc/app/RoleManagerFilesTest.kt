package com.rvc.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoleManagerFilesTest {
    @Test
    fun `isSharedReady requires every shared file`() {
        val dir = Files.createTempDirectory("shared-ready-").toFile()
        try {
            assertFalse(RoleManager.isSharedReady(dir))
            val required = RoleManager.REQUIRED_SHARED
            required.dropLast(1).forEach { rel -> File(dir, rel).apply { parentFile?.mkdirs(); writeText("x") } }
            assertFalse("缺最后一个文件时不应 ready", RoleManager.isSharedReady(dir))
            File(dir, required.last()).apply { parentFile?.mkdirs(); writeText("x") }
            assertTrue(RoleManager.isSharedReady(dir))
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `rolesDir creates the roles directory`() {
        val dir = Files.createTempDirectory("roles-dir-").toFile()
        try {
            val roles = RoleManager.rolesDir(dir)
            assertTrue(roles.isDirectory)
            assertTrue(roles.name == "roles")
        } finally { dir.deleteRecursively() }
    }
}
