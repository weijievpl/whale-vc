/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-135：仓库根目录只放门面文件；过程记录进 docs/archive/，App 按网址读的两个文件不许挪走。 */
class RepositoryLayoutTest {
    private val root = File("../..").takeIf { File(it, "README.md").exists() } ?: File(".")
    private fun text(rel: String) = File(root, rel).readText().replace("\r\n", "\n")

    /** 只看进了版本库的文件，本机没提交的草稿不算。 */
    private val tracked: List<String> by lazy {
        val process = ProcessBuilder("git", "-c", "core.quotepath=off", "ls-files").directory(root).start()
        val files = process.inputStream.bufferedReader().readLines()
        assertEquals("git ls-files 没跑起来", 0, process.waitFor())
        files
    }

    @Test fun theRootHoldsOnlyTheFrontDoor() {
        val expected = setOf(
            ".gitignore", "CHANGELOG.md", "CLAUDE.md", "LICENSE", "NOTICE", "README.md", "README_EN.md",
            "THIRD_PARTY_NOTICES.md", "update.json",
        )
        assertEquals("新的过程记录请放 docs/，别放根目录", expected, tracked.filter { '/' !in it }.toSet())
    }

    @Test fun everyArchivedFileIsListedAndEveryLinkResolves() {
        val index = text("docs/archive/README.md")
        val archived = tracked.filter { it.startsWith("docs/archive/") }.map { it.removePrefix("docs/archive/") } - "README.md"
        assertTrue(archived.size >= 14)
        for (name in archived) assertTrue("$name 没写进归档索引", index.contains("]($name)"))
        for (page in listOf("README.md", "README_EN.md", "docs/ENGINEERING.md", "docs/ENGINEERING_EN.md", "docs/archive/README.md", "docs/HANDOVER_0.5.0.md")) {
            val folder = File(root, page).absoluteFile.parentFile
            val links = Regex("]\\(([^)\\s#]+)[^)]*\\)").findAll(text(page)).map { it.groupValues[1] }.filter { "://" !in it }.toList()
            for (link in links) assertTrue("$page 里的链接 $link 打不开", File(folder, link).exists())
        }
    }

    /** 装在用户手机上的版本照旧按这些网址来取：挪走或改名，更新检查和音色目录就断了。 */
    @Test fun filesTheAppFetchesFromMainStayWhereTheyAre() {
        val updater = File("src/main/java/com/rvc/app/update/Updater.kt").readText()
        val plaza = File("src/main/java/com/rvc/app/VoicePlazaController.kt").readText()
        val base = "https://raw.githubusercontent.com/"
        val fetched = listOf(
            updater.substringAfter("$base\$OWNER/\$REPO/\$BRANCH/").substringBefore('"'),
            plaza.substringAfter("${base}weijievpl/whale-vc/main/").substringBefore('"'),
        )
        assertEquals(listOf("update.json", "docs/catalog/catalog_v2_apache2.json"), fetched)
        for (path in fetched) assertTrue("$path 不在仓库里了", path in tracked)
    }
}
