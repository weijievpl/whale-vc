package com.rvc.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * 只读的 Manifest 安全不变式：
 * - 任何 exported=true 的 activity/service/receiver 必须要么是 launcher，
 *   要么声明了 android:permission（不允许裸导出）。
 * - 唯一的导出 activity 只接受 zip MIME（不额外放行其它类型）。
 * - FileProvider 必须 exported=false。
 */
class ManifestExportedGuardTest {
    private fun manifestFile(): File {
        val candidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
            File("../app/src/main/AndroidManifest.xml"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("找不到 AndroidManifest.xml，cwd=${File(".").absolutePath}")
    }

    private fun parse(): Element {
        val f = manifestFile()
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(f)
        doc.documentElement.normalize()
        return doc.documentElement
    }

    private fun elements(root: Element, tag: String): List<Element> {
        val list = root.getElementsByTagName(tag)
        return (0 until list.length).map { list.item(it) as Element }
    }

    private fun androidAttr(e: Element, name: String): String? =
        e.getAttributeNS("http://schemas.android.com/apk/res/android", name).ifEmpty { null }

    private fun hasLauncher(e: Element): Boolean {
        val filters = e.getElementsByTagName("intent-filter")
        for (i in 0 until filters.length) {
            val f = filters.item(i) as Element
            val actions = f.getElementsByTagName("action")
            val cats = f.getElementsByTagName("category")
            var main = false; var launcher = false
            for (j in 0 until actions.length) {
                if (androidAttr(actions.item(j) as Element, "name") == "android.intent.action.MAIN") main = true
            }
            for (j in 0 until cats.length) {
                if (androidAttr(cats.item(j) as Element, "name") == "android.intent.category.LAUNCHER") launcher = true
            }
            if (main && launcher) return true
        }
        return false
    }

    @Test
    fun `exported components are launcher or permission-protected`() {
        val root = parse()
        val offenders = mutableListOf<String>()
        for (tag in listOf("activity", "service", "receiver")) {
            for (e in elements(root, tag)) {
                if (androidAttr(e, "exported") != "true") continue
                val permitted = !androidAttr(e, "permission").isNullOrBlank()
                if (!hasLauncher(e) && !permitted) {
                    offenders += "${tag}/${androidAttr(e, "name")}"
                }
            }
        }
        assertTrue("裸导出的组件（既非 launcher 又无 permission）: $offenders", offenders.isEmpty())
    }

    @Test
    fun `exported activity only accepts zip mime types`() {
        val root = parse()
        val exportedActivities = elements(root, "activity").filter { androidAttr(it, "exported") == "true" }
        assertEquals("目前应只有一个导出 activity", 1, exportedActivities.size)
        val act = exportedActivities.first()
        val allowed = setOf("application/zip", "application/x-zip-compressed")
        val data = act.getElementsByTagName("data")
        for (i in 0 until data.length) {
            val d = data.item(i) as Element
            val mime = androidAttr(d, "mimeType") ?: continue
            assertTrue("导出 activity 出现非预期 MIME: $mime", mime in allowed)
        }
    }

    @Test
    fun `file provider is not exported`() {
        val root = parse()
        val providers = elements(root, "provider")
            .filter { (androidAttr(it, "name") ?: "").contains("FileProvider") }
        assertFalse("应存在 FileProvider", providers.isEmpty())
        for (p in providers) {
            assertEquals("FileProvider 不得导出", "false", androidAttr(p, "exported"))
        }
    }
}
