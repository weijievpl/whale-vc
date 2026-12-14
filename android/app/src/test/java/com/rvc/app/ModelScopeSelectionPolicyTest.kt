package com.rvc.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelScopeSelectionPolicyTest {
    private fun file(path: String, kind: ModelScopeCatalog.FileKind) = ModelHubNetwork.ModelScopeFile(
        metadata = ModelScopeCatalog.ModelFile(path, path.substringAfterLast('/'), 1L, "a".repeat(64), kind, "https://modelscope.cn/file"),
        sha256 = "a".repeat(64),
    )

    @Test fun directoryKeepsNestedPathsSeparate() {
        assertEquals("voices/a", ModelScopeSelectionPolicy.directory("voices/a/model.pth"))
        assertEquals("", ModelScopeSelectionPolicy.directory("root.pth"))
    }

    @Test fun uniqueSameDirectoryIndexAutoLinks() {
        val pth = file("voices/a/model.pth", ModelScopeCatalog.FileKind.PTH)
        val index = file("voices/a/model.index", ModelScopeCatalog.FileKind.INDEX)
        assertEquals(index.metadata.path, ModelScopeSelectionPolicy.uniqueSiblingIndex(pth, listOf(pth, index))?.metadata?.path)
    }

    @Test fun differentDirectoryAndAmbiguousIndexesStayUnselected() {
        val pth = file("voices/a/model.pth", ModelScopeCatalog.FileKind.PTH)
        val other = file("voices/b/model.index", ModelScopeCatalog.FileKind.INDEX)
        val first = file("voices/a/one.index", ModelScopeCatalog.FileKind.INDEX)
        val second = file("voices/a/two.index", ModelScopeCatalog.FileKind.INDEX)
        assertNull(ModelScopeSelectionPolicy.uniqueSiblingIndex(pth, listOf(pth, other)))
        assertNull(ModelScopeSelectionPolicy.uniqueSiblingIndex(pth, listOf(pth, first, second)))
    }
}
