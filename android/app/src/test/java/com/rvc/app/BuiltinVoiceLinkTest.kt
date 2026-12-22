/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import com.rvc.app.BuiltinVoiceLink.Match
import com.rvc.app.BuiltinVoiceLink.RoleRef
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 音色库：内置音色「已下载仍显示下载图标」、归属误标与元数据丢写的修复。 */
class BuiltinVoiceLinkTest {

    private fun src(rel: String) = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    private val entries = listOf(
        "maobailing" to "猫白灵",
        "rio" to "Rio 男声中音",
        "yinlai_female_bright" to "清亮女声",
        "vctk_p226_male" to "青年男声·清朗（VCTK p226）",
    )

    @Test
    fun installedVoicesAreFoundByLinkIdOrTheOldDisplayNameId() {
        assertEquals("旧版按显示名生成角色 ID", "Rio_男声中音", BuiltinVoiceLink.legacyRoleId("Rio 男声中音"))
        assertEquals("青年男声_清朗_VCTK_p226", BuiltinVoiceLink.legacyRoleId("青年男声·清朗（VCTK p226）"))
        val roles = listOf(
            RoleRef("猫白灵", linkedCatalogId = null, pthImported = true),
            RoleRef("Rio_男声中音", linkedCatalogId = "rio", pthImported = true),
            RoleRef("清亮女声", linkedCatalogId = null, pthImported = true),
            RoleRef("vctk_p226_male", linkedCatalogId = null, pthImported = true),
        )
        assertEquals(
            mapOf(
                "rio" to Match("Rio_男声中音", legacy = false),
                "vctk_p226_male" to Match("vctk_p226_male", legacy = false),
                "maobailing" to Match("猫白灵", legacy = true),
                "yinlai_female_bright" to Match("清亮女声", legacy = true),
            ),
            BuiltinVoiceLink.match(entries, roles),
        )
    }

    @Test
    fun legacyMatchingIsConservative() {
        val roles = listOf(
            RoleRef("猫白灵", linkedCatalogId = "other_voice", pthImported = true),
            RoleRef("清亮女声", linkedCatalogId = null, pthImported = false),
        )
        assertTrue("已关联别的条目、或不是端上直导的同名角色都不认", BuiltinVoiceLink.match(entries, roles).isEmpty())
        val dup = listOf("a" to "猫白灵", "b" to "猫白灵")
        val one = BuiltinVoiceLink.match(dup, listOf(RoleRef("猫白灵", null, true)))
        assertEquals("一个角色只认领一个条目", mapOf("a" to Match("猫白灵", legacy = true)), one)
    }

    @Test
    fun theLinkFileRoundTripsAndRejectsForeignFiles() {
        val dir = Files.createTempDirectory("builtin-link").toFile()
        try {
            val identity = BuiltinVoiceLink.Identity("maobailing", "猫白灵", "apache-2.0", listOf("角色模型", "女声"), null)
            BuiltinVoiceLink.write(dir, identity)
            assertEquals(identity, BuiltinVoiceLink.read(dir))
            val withRef = identity.copy(catalogId = "yinlai_female_bright", refF0Hz = 250.3f)
            BuiltinVoiceLink.write(dir, withRef)
            assertEquals(250.3f, BuiltinVoiceLink.read(dir)?.refF0Hz ?: 0f, 1e-3f)
            assertFalse("临时文件不残留", File(dir, ".${BuiltinVoiceLink.FILE_NAME}.tmp").exists())
            assertNull(BuiltinVoiceLink.decode("""{"source":"local","catalogId":"x"}"""))
            assertNull(BuiltinVoiceLink.decode("""{"source":"builtin","catalogId":""}"""))
            assertNull(BuiltinVoiceLink.decode("not json"))
            File(dir, BuiltinVoiceLink.FILE_NAME).writeText("x".repeat(BuiltinVoiceLink.MAX_BYTES + 1))
            assertNull("超长文件不读", BuiltinVoiceLink.read(dir))
            val filesDir = File(dir, "files")
            assertSame("同一份元数据只有一个实例，下载与界面写入串行", RoleMetaStore.forFilesDir(filesDir), RoleMetaStore.forFilesDir(filesDir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cardsStayEqualHeightAndTabsClearTheIsland() {
        assertEquals("猫白灵：权重 + 索引共 140 MB，单行", "140 MB · apache-2.0", ModelLibraryGeometry.builtinSizeLabel(55_225_035L, 92_566_459L, "apache-2.0"))
        assertEquals("1 MB · mit", ModelLibraryGeometry.builtinSizeLabel(1_000L, null, "mit"))
        assertEquals("状态栏较矮时让开收起态灵动岛（6 + 40 + 8）", 54f, ModelLibraryGeometry.topClearanceDp(41f), 0f)
        assertEquals("状态栏更高时以 Shell 为准", 80f, ModelLibraryGeometry.topClearanceDp(80f), 0f)
        val library = src("GlassModelLibrary.kt")
        assertTrue(library.contains("maxLines = subtitleLines,"))
        assertTrue("已安装也显示勾选徽标", library.contains("if (selected || installed) {"))
        val mini = library.substringAfter("internal fun CurrentVoiceMiniBar(").substringBefore("internal fun VoiceParamsSheet(")
        assertTrue(mini.contains("if (running) \"试听中\" else \"当前音色\""))
        assertTrue(mini.contains("if (running) \"停止试听\" else \"开始试听\""))
        assertTrue(mini.contains("VoiceParamText.parseKey(key)"))
        assertTrue(mini.contains("onClick = onOpenParams"))
        assertFalse(library.contains("点右侧播放键开始实时试听"))
    }

    @Test
    fun installAndLibraryAreWiredToTheLink() {
        val controller = src("VoicePlazaController.kt")
        val registered = controller.indexOf("val registration = RoleManager.registerImportedRoleDetailed(")
        assertTrue(registered > 0)
        assertTrue("复审 #9：元数据只在新建或同源复用时写", controller.indexOf("if (writeMeta) {") > registered)
        assertTrue("安装事务内写归属与标签",
            controller.indexOf("BuiltinVoiceLink.write(installedDir, BuiltinVoiceLink.identityOf(entry))") > registered &&
                controller.indexOf("RoleMetaStore.forFilesDir(appCtx.filesDir).seedTagsIfEmpty(registeredId, entry.tags)") > registered)
        val screen = src("GlassRealModelScreen.kt")
        assertTrue(screen.contains("val installedRole = builtinLinks[entry.id]?.let { roleId -> roles.firstOrNull { it.modelId == roleId } }"))
        assertFalse("不再拿目录 ID 当角色 ID", screen.contains("roles.firstOrNull { it.modelId == entry.id }") || screen.contains("vm.setCurrentRole(entry.id)"))
        assertTrue("点已安装卡片直接切过去试听", screen.contains("else -> togglePreview(installedRole.modelId)"))
        assertTrue(screen.contains("installed = installedRole != null,"))
        assertTrue(screen.contains("if (githubEntries.isNotEmpty()) vm.linkBuiltinCatalog(githubEntries)"))
        assertTrue("真刷新入口", screen.contains("ModelActionPill(if (githubLoading) \"刷新中…\" else \"刷新\", onClick = ::refreshBuiltInModels)"))
        assertTrue("刷新失败保留最近成功的官方列表（复审 #8）", screen.contains("val lastOfficial = official.ifEmpty { view.lastOfficial }") ||
            src("CatalogSources.kt").contains("val lastOfficial = official.ifEmpty { view.lastOfficial }"))
        assertTrue(screen.contains("top = topClearance,"))
        assertTrue(screen.contains("role.modelId in builtinRoleIds -> (listOf(\"内置\") + tags).joinToString(\" · \")"))
        val vm = src("RvcViewModel.kt")
        val link = vm.substringAfter("fun linkBuiltinCatalog(").substringBefore("\n    }\n")
        assertTrue("回填不覆盖用户提取的参考音", link.contains("if (ref != null && RoleReferenceProfiler.read(role.dir) == null)"))
        assertTrue(link.contains("roleMetaStore.seedTagsIfEmpty(role.modelId, entry.tags)"))
        assertTrue(src("GitHubVoiceCatalogClient.kt").contains("useCaches = false"))
    }

    @Test
    fun theLinkFileCarriesTheCatalogCover() {
        val dir = Files.createTempDirectory("builtin-cover").toFile()
        try {
            val cover = "https://raw.githubusercontent.com/weijievpl/whale-vc-models/main/covers/maobailing.png"
            val identity = BuiltinVoiceLink.Identity("maobailing", "猫白灵", "apache-2.0", listOf("女声"), null, cover)
            BuiltinVoiceLink.write(dir, identity)
            assertEquals(cover, BuiltinVoiceLink.read(dir)?.coverUrl)
            assertEquals(cover, BuiltinVoiceLink.coverUrlOf(dir))
            assertNull("旧版关联文件没有封面字段", BuiltinVoiceLink.decode("""{"source":"builtin","catalogId":"rio"}""")?.coverUrl)
            assertNull("非 HTTPS 封面读回即丢弃", BuiltinVoiceLink.decode("""{"source":"builtin","catalogId":"rio","coverUrl":"http://x.com/a.png"}""")?.coverUrl)
            assertNull("内网地址不认", BuiltinVoiceLink.decode("""{"source":"builtin","catalogId":"rio","coverUrl":"https://127.0.0.1/a.png"}""")?.coverUrl)
            assertNull("纯本地导入的模型没有关联文件，照旧走渐变占位", BuiltinVoiceLink.coverUrlOf(File(dir, "科比man")))
            assertNull(BuiltinVoiceLink.coverUrlOf(null))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun coverBackfillOnlyRewritesWhenTheCatalogHasANewValidCover() {
        val old = BuiltinVoiceLink.Identity("rio", "Rio 男声中音", "mit", listOf("男声"), 118f)
        val cover = "https://example.com/covers/rio.webp"
        val filled = BuiltinVoiceLink.coverBackfill(old, cover)
        assertEquals("只补封面，其余字段原样", old.copy(coverUrl = cover), filled)
        assertNull("已是同一张封面不重写", BuiltinVoiceLink.coverBackfill(filled!!, cover))
        assertNull("目录没给封面时不清掉已有封面", BuiltinVoiceLink.coverBackfill(filled, null))
        assertNull("不合法的封面不写", BuiltinVoiceLink.coverBackfill(old, "ftp://example.com/rio.png"))
        assertEquals("目录换图跟着换", "https://example.com/covers/rio-v2.webp",
            BuiltinVoiceLink.coverBackfill(filled, "https://example.com/covers/rio-v2.webp")?.coverUrl)
    }

    @Test
    fun myModelsMiniBarAndBusHeroFallBackToTheLinkedCover() {
        val avatar = src("RoleAvatar.kt").substringAfter("fun RoleCoverView(")
        assertTrue("本地无封面：调用方远程封面 > 关联文件里的目录封面",
            avatar.contains("val url = fallbackCoverUrl ?: withContext(Dispatchers.IO) { BuiltinVoiceLink.coverUrlOf(dir) }"))
        assertTrue("换角色即重新取图", avatar.contains("key1 = listOf(dir?.absolutePath, file?.absolutePath,"))
        assertTrue("迷你条走同一个封面组件", src("GlassModelLibrary.kt").contains("RoleAvatarView(name, role.dir, size = 46.dp, corner = 14.dp, revision = avatarRevision)"))
        assertTrue("「我的模型」卡片走同一个封面组件", src("GlassRealModelScreen.kt").contains("cover = { m -> RoleCoverView(role.name, role.dir, m, corner = 0.dp, revision = avatarRevision) },"))
        val bus = src("GlassBusScreen.kt")
        assertTrue("总线首页 Hero 走同一个封面组件", bus.contains("RoleCoverView(\n                                            name = curRole?.name ?: \"?\",\n                                            dir = curRole?.dir,"))
        val link = src("RvcViewModel.kt").substringAfter("fun linkBuiltinCatalog(").substringBefore("\n    }\n")
        assertTrue("已关联的内置角色补写目录封面", link.contains("BuiltinVoiceLink.coverBackfill(it, entry.coverUrl)"))
        assertTrue("后台静默缓存封面到角色目录，不覆盖用户自己的图",
            link.contains("if (entry.coverUrl == null || RoleAvatar.find(role.dir) != null) continue") &&
                link.contains("CoverImageLoader.saveCoverInto(getApplication<Application>(), entry.coverUrl, role.dir)"))
        assertTrue("封面变化后刷新所有头像", link.contains("if (coverChanged) _avatarRevision.value++") && link.contains("if (saved) withContext(Dispatchers.Main) { _avatarRevision.value++ }"))
        assertTrue("新安装也写封面", src("BuiltinVoiceLink.kt").contains("entry.refF0Hz, CoverImagePolicy.validateUrl(entry.coverUrl))"))
    }
}
