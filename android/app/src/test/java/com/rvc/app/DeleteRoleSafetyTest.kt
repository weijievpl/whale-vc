package com.rvc.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 【P0 回归护栏】RoleManager.deleteRole 只允许删除 App 私有角色包。
 *
 * 历史 bug：deleteRole 复用 resolveRoleDir()（只读加载用的解析器），对 `disk:<名字>`
 * 会解析到 /sdcard/models/<名字>，并在名字没命中时回退到“文件最全的那一份”，
 * 于是「删除外部磁盘模型」会整棵删掉用户的真实模型目录，不可逆。
 *
 * 这些用例锁定五层防线：禁 disk: 前缀 / 校验单级目录名 / 规范化后仍在 rolesDir 内 /
 * 父目录严格等于 rolesDir / manifest.model_id 与目录名一致。
 */
class DeleteRoleSafetyTest {

    private fun tempDir(tag: String): File = Files.createTempDirectory("del-role-$tag-").toFile()

    /** 造一个合法角色包：rolesDir/<id>/manifest.json（model_id 默认为 id）。 */
    private fun rolePack(filesDir: File, id: String, manifestId: String = id): File {
        val dir = File(RoleManager.rolesDir(filesDir), id)
        assertTrue("准备目录 $id", dir.mkdirs() || dir.isDirectory)
        File(dir, "manifest.json").writeText("""{"model_id":"$manifestId","name":"$id"}""")
        File(dir, "hutao.onnx").writeText("fake")
        File(dir, "sub").mkdirs()
        File(dir, "sub/deep.txt").writeText("x")
        return dir
    }

    // ---------------------------------------------------------------- disk:

    @Test
    fun `disk ids are rejected and never delete the same-named private role`() {
        val filesDir = tempDir("disk")
        try {
            // 私有角色包叫 hutao：如果 deleteRole 又走回 resolveRoleDir 的
            // disk: fallback，就可能把这份（或手机上的真模型）删掉。
            val privateHutao = rolePack(filesDir, "hutao")
            val prefs = FakePrefs()
            for (id in listOf("disk:hutao", "disk:missing_name", "disk:../x", "disk:..", "disk:.")) {
                assertFalse("disk: 模型必须拒绝删除：$id", RoleManager.deleteRole(filesDir, prefs, id))
            }
            assertTrue("同名私有角色包不能被 disk: 删除牵连", privateHutao.isDirectory)
            assertTrue(File(privateHutao, "manifest.json").isFile)
            assertTrue(File(privateHutao, "hutao.onnx").isFile)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    /**
     * 关键回归用例：让 disk: 解析真的命中一个可被删除的目录。
     *
     * resolveRoleDir 的候选基址包含 `filesDir/onnx`，所以在 JVM 里造一个
     * `filesDir/onnx/hutao/`（带 hutao.onnx）就能让旧的 deleteRole 真的删掉它——
     * 这正是线上「删 disk: 模型把真实模型目录整棵删掉」的同一段代码路径。
     */
    @Test
    fun `disk id must not delete the onnx directory it resolves to`() {
        val filesDir = tempDir("disk-hit")
        try {
            val onnxDir = File(filesDir, "onnx/hutao")
            assertTrue(onnxDir.mkdirs() || onnxDir.isDirectory)
            File(onnxDir, "hutao.onnx").writeText("weights")
            File(onnxDir, "hubert768v2.onnx").writeText("weights")
            val privateHutao = rolePack(filesDir, "hutao")

            // 只读加载路径必须照旧能解析到它（本次修复不许影响加载）。
            val resolved = RoleManager.resolveRoleDir(filesDir, "disk:hutao")
            assertEquals("disk: 仍应能解析到 onnx 目录", onnxDir.canonicalFile, resolved)

            assertFalse("disk: 模型不能走删除路径", RoleManager.deleteRole(filesDir, FakePrefs(), "disk:hutao"))
            assertTrue("外部/onnx 模型目录不能被删", onnxDir.isDirectory)
            assertTrue(File(onnxDir, "hutao.onnx").isFile)
            assertTrue("同名私有角色包也不能被牵连", privateHutao.isDirectory)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    /**
     * 旧的 fallback（“名字没命中就取文件最全的那一份”）同样会被删除路径复用，
     * 这里造一个名字对不上的 onnx 目录，确认它不会被 disk: 删除误伤。
     */
    @Test
    fun `disk fallback directory is not deleted by a non-matching id`() {
        val filesDir = tempDir("disk-fallback")
        try {
            val fallbackDir = File(filesDir, "onnx/only_hutao")
            assertTrue(fallbackDir.mkdirs() || fallbackDir.isDirectory)
            File(fallbackDir, "hutao.onnx").writeText("weights")

            // 旧代码：disk:no_such_dir 会 fallback 到上面这份并删掉它。
            assertEquals("fallback 仍应能解析到这份目录", fallbackDir.canonicalFile, RoleManager.resolveRoleDir(filesDir, "disk:no_such_dir"))
            assertFalse(RoleManager.deleteRole(filesDir, FakePrefs(), "disk:no_such_dir"))
            assertTrue("fallback 命中的目录不能被删", fallbackDir.isDirectory)
            assertTrue(File(fallbackDir, "hutao.onnx").isFile)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    // ------------------------------------------------- 穿越与保留名
    @Test
    fun `traversal and reserved ids return false and delete nothing`() {
        val filesDir = tempDir("trav")
        try {
            val victimOutsideRoles = File(filesDir, "victim").apply {
                assertTrue(mkdirs() || isDirectory)
                File(this, "data.bin").writeText("important")
            }
            val roles = RoleManager.rolesDir(filesDir)
            val keep = rolePack(filesDir, "keep")
            val prefs = FakePrefs()

            val ids = listOf("", " ", ".", "..", "../", "../victim", "keep/..", "/", "\\", ".import-1", ".backup-1")
            for (id in ids) {
                assertFalse("非法 modelId 必须拒绝删除：[$id]", RoleManager.deleteRole(filesDir, prefs, id))
            }

            assertTrue("rolesDir 外的目录不能被删", victimOutsideRoles.isDirectory)
            assertTrue(File(victimOutsideRoles, "data.bin").isFile)
            assertTrue("rolesDir 内的角色不能被穿越 ID 删", keep.isDirectory)
            assertTrue("rolesDir 自身必须还在", roles.isDirectory)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    // ------------------------------------------------- 身份自证

    @Test
    fun `directory without manifest is not deleted`() {
        val filesDir = tempDir("nomanifest")
        try {
            val dir = File(RoleManager.rolesDir(filesDir), "no_manifest")
            assertTrue(dir.mkdirs() || dir.isDirectory)
            File(dir, "keep.txt").writeText("x")
            assertFalse(RoleManager.deleteRole(filesDir, FakePrefs(), "no_manifest"))
            assertTrue("缺 manifest 的目录不能被删", dir.isDirectory)
            assertTrue(File(dir, "keep.txt").isFile)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `manifest model_id mismatch is not deleted`() {
        val filesDir = tempDir("mismatch")
        try {
            val dir = rolePack(filesDir, "dir_a", manifestId = "other_id")
            assertFalse(RoleManager.deleteRole(filesDir, FakePrefs(), "dir_a"))
            assertTrue("manifest 与目录名不一致时不能删", dir.isDirectory)
            assertTrue(File(dir, "manifest.json").isFile)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `unparsable manifest is not deleted`() {
        val filesDir = tempDir("badjson")
        try {
            val dir = File(RoleManager.rolesDir(filesDir), "bad_json")
            assertTrue(dir.mkdirs() || dir.isDirectory)
            File(dir, "manifest.json").writeText("{not json")
            assertFalse(RoleManager.deleteRole(filesDir, FakePrefs(), "bad_json"))
            assertTrue("manifest 解析失败时不能删", dir.isDirectory)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    // ------------------------------------------------- 正常删除

    @Test
    fun `valid private role pack is deleted recursively`() {
        val filesDir = tempDir("ok")
        try {
            val dir = rolePack(filesDir, "alpha")
            assertTrue(RoleManager.deleteRole(filesDir, FakePrefs(), "alpha"))
            assertFalse("合法角色包应被整个删掉（含子目录）", dir.exists())
            assertTrue("rolesDir 自身不能被删", RoleManager.rolesDir(filesDir).isDirectory)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `deleting the current role clears the selection`() {
        val filesDir = tempDir("current")
        try {
            val dir = rolePack(filesDir, "alpha")
            val prefs = FakePrefs(mapOf(RoleManager.PREF_ROLE to "alpha"))
            assertEquals("alpha", RoleManager.currentRoleId(prefs))
            assertTrue(RoleManager.deleteRole(filesDir, prefs, "alpha"))
            assertFalse(dir.exists())
            assertNull("删除当前角色后应清除选中", RoleManager.currentRoleId(prefs))
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `deleting another role keeps the current selection`() {
        val filesDir = tempDir("other")
        try {
            val keep = rolePack(filesDir, "gamma")
            val gone = rolePack(filesDir, "delta")
            val prefs = FakePrefs(mapOf(RoleManager.PREF_ROLE to "gamma"))
            assertTrue(RoleManager.deleteRole(filesDir, prefs, "delta"))
            assertFalse(gone.exists())
            assertEquals("删别的角色不能误清选中", "gamma", RoleManager.currentRoleId(prefs))
            assertTrue(keep.isDirectory)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `failed delete keeps the current selection`() {
        val filesDir = tempDir("fail")
        try {
            val prefs = FakePrefs(mapOf(RoleManager.PREF_ROLE to "ghost"))
            assertFalse(RoleManager.deleteRole(filesDir, prefs, "ghost"))
            assertEquals("删除失败不应改动选中", "ghost", RoleManager.currentRoleId(prefs))
        } finally {
            filesDir.deleteRecursively()
        }
    }

    // ------------------------------------------------- 源码级护栏

    private fun source(rel: String): String {
        val candidates = listOf(File("src/main/java/com/rvc/app/$rel"), File("app/src/main/java/com/rvc/app/$rel"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到源码 $rel，cwd=${File(".").absolutePath}")
    }

    @Test
    fun `both role dialogs hide the delete entry for disk models`() {
        // 【第四波 8b】旧版两个角色弹窗（GlassModelHub / RoleManageDialog.kt）随旧模型页删除，
        // 唯一的角色菜单是音色库的 RoleCardMenuDialog。
        val menu = source("GlassModelLibrary.kt").substringAfter("internal fun RoleCardMenuDialog(")
        assertTrue("角色菜单应识别 disk: 角色", menu.contains("val isDiskRole = role.modelId.startsWith(\"disk:\")"))
        assertTrue("角色菜单应给出非破坏性提示", menu.contains("改名或删除请用文件管理器"))
        assertTrue("disk: 角色不渲染删除入口", menu.substringAfter("if (isDiskRole) {").substringBefore("} else {").contains("改名或删除请用文件管理器"))
        assertFalse("旧版弹窗已删除", source("GlassModelHub.kt").contains("RoleManageDialog"))
    }

    @Test
    fun `deleteRole must not reuse resolveRoleDir`() {
        val src = source("RoleManager.kt")
        val start = src.indexOf("fun deleteRole(")
        assertTrue("RoleManager 里应有 deleteRole", start >= 0)
        val end = src.indexOf("fun renameRole(", start)
        assertTrue("deleteRole 之后应有 renameRole 作为边界", end > start)
        // 【A3】5 层防线已收敛到共用的 resolveOwnedRoleDirLocked()，注释里会提到
        // resolveRoleDir() 这个名字，断言前先把注释块剥掉，避免误判。
        val body = src.substring(start, end)
            .replace(Regex("/\\*\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        assertFalse("deleteRole 不得再复用只读解析器 resolveRoleDir()", body.contains("resolveRoleDir("))
        assertTrue("deleteRole 必须走共用的拥有权解析 helper", body.contains("resolveOwnedRoleDirLocked("))
        assertTrue("deleteRole 必须持有 recoveryLock", body.contains("synchronized(recoveryLock)"))

        // 防线本身（禁 disk: / 包含性校验 / 父目录严格相等 / manifest 自证）必须仍在 helper 里。
        val helperStart = src.indexOf("private fun resolveOwnedRoleDirLocked(")
        assertTrue("必须存在 resolveOwnedRoleDirLocked", helperStart >= 0)
        val helperEnd = src.indexOf("fun deleteRole(", helperStart)
        assertTrue("helper 之后应有 deleteRole 作为边界", helperEnd > helperStart)
        val helper = src.substring(helperStart, helperEnd)
            .replace(Regex("/\\*\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        assertTrue("helper 必须显式拒绝 disk: 前缀", helper.contains("startsWith(\"disk:\")"))
        assertTrue("helper 必须在 rolesDir 内做包含性校验", helper.contains("resolveContained("))
        assertTrue("helper 必须校验 canonical 父目录", helper.contains("parentFile"))
        assertTrue("helper 必须校验 manifest.model_id", helper.contains("model_id"))
        assertTrue("helper 必须持锁调用（renameRole 也用它）", src.contains("synchronized(recoveryLock)"))
    }
}

/** 极简内存版 SharedPreferences，避免 JVM 单测里 android 桩返回 null。 */
internal class FakePrefs(initial: Map<String, String?> = emptyMap()) : android.content.SharedPreferences {
    private val data = HashMap<String, String?>().apply { putAll(initial) }

    override fun getAll(): MutableMap<String, *> = HashMap(data)
    override fun getString(key: String?, defValue: String?): String? = if (data.containsKey(key)) data[key] else defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
    override fun getInt(key: String?, defValue: Int): Int = defValue
    override fun getLong(key: String?, defValue: Long): Long = defValue
    override fun getFloat(key: String?, defValue: Float): Float = defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
    override fun contains(key: String?): Boolean = data.containsKey(key)
    override fun edit(): android.content.SharedPreferences.Editor = EditorImpl()
    override fun registerOnSharedPreferenceChangeListener(
        listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(
        listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    private inner class EditorImpl : android.content.SharedPreferences.Editor {
        private val pending = HashMap<String, String?>()
        private val removed = HashSet<String>()
        private var clearAll = false

        override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor {
            if (key != null) pending[key] = value
            return this
        }

        override fun putStringSet(
            key: String?,
            values: MutableSet<String>?,
        ): android.content.SharedPreferences.Editor = this

        override fun putInt(key: String?, value: Int): android.content.SharedPreferences.Editor = this
        override fun putLong(key: String?, value: Long): android.content.SharedPreferences.Editor = this
        override fun putFloat(key: String?, value: Float): android.content.SharedPreferences.Editor = this
        override fun putBoolean(key: String?, value: Boolean): android.content.SharedPreferences.Editor = this

        override fun remove(key: String?): android.content.SharedPreferences.Editor =
            apply { key?.let { removed += it } }

        override fun clear(): android.content.SharedPreferences.Editor = apply { clearAll = true }

        override fun commit(): Boolean {
            applyChanges()
            return true
        }

        override fun apply() = applyChanges()

        private fun applyChanges() {
            if (clearAll) data.clear()
            removed.forEach { data.remove(it) }
            // 与真实 SharedPreferences 一致：putString(key, null) 等价于移除。
            pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
        }
    }
}
