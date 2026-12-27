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
        assertEquals(index.metadata.path, ModelScopeSelectionPolicy.siblingIndexes(listOf(pth, index), whole = true)[pth.metadata.path]?.metadata?.path)
    }

    @Test fun differentDirectoryAndAmbiguousIndexesStayUnselected() {
        val pth = file("voices/a/model.pth", ModelScopeCatalog.FileKind.PTH)
        val other = file("voices/b/model.index", ModelScopeCatalog.FileKind.INDEX)
        val first = file("voices/a/one.index", ModelScopeCatalog.FileKind.INDEX)
        val second = file("voices/a/two.index", ModelScopeCatalog.FileKind.INDEX)
        assertEquals(emptyMap<String, Any>(), ModelScopeSelectionPolicy.siblingIndexes(listOf(pth, other), whole = true))
        assertEquals(emptyMap<String, Any>(), ModelScopeSelectionPolicy.siblingIndexes(listOf(pth, first, second), whole = true))
    }

    /** 选中 [pick] 时自动勾上的索引；[names] 都在同一个文件夹里。 */
    private fun chosen(pick: String, vararg names: String, whole: Boolean = true): String? {
        val files = names.map { file(it, ModelScopeCatalog.FileKind.of(it)!!) }
        return ModelScopeSelectionPolicy.siblingIndexes(files, whole)[pick]?.metadata?.path
    }

    @Test fun anotherVoicesIndexIsNeverTickedForYou() {
        assertNull("只有一个索引，但它是 Y 的", chosen("X.pth", "X.pth", "Y.pth", "Y.index"))
        assertEquals("Y.index", chosen("Y.pth", "X.pth", "Y.pth", "Y.index"))
        assertNull("两个模型、一个看不出是谁的索引，留给用户自己选", chosen("X.pth", "X.pth", "Y.pth", "added.index"))
        assertNull("两个只有编号的模型", chosen("model_e100.pth", "model_e100.pth", "model_e200.pth", "added_IVF256_Flat_nprobe_1.index"))
        assertNull(chosen("丽莎.pth", "丽莎.pth", "丽莎2.pth", "added_IVF256_Flat_nprobe_1_丽莎2_v2.index"))
    }

    @Test fun theOnlyIndexBesideTheOnlyModelIsTakenWhateverItIsCalled() {
        assertEquals("added_IVF1024_Flat_nprobe_1.index", chosen("feiyu.pth", "feiyu.pth", "added_IVF1024_Flat_nprobe_1.index"))
        assertEquals("压缩包不算模型", "a.index", chosen("x.pth", "x.pth", "x.zip", "a.index"))
    }

    @Test fun aListWithHolesOnlyTrustsNames() {
        // 仓库里其实是 A.pth、B.pth、B.index，B.pth 的大小没写，被挡在了列表外面。
        assertNull("看着是一对一，其实索引是 B 的", chosen("A.pth", "A.pth", "B.index", whole = false))
        assertEquals("列表是全的，那就真的只有一个", "added_IVF9.index", chosen("A.pth", "A.pth", "added_IVF9.index"))
        assertNull(chosen("A.pth", "A.pth", "added_IVF9.index", whole = false))
        assertEquals("同名的照样认", "added_IVF9_Flat_nprobe_1_A.index", chosen("A.pth", "A.pth", "added_IVF9_Flat_nprobe_1_A.index", whole = false))
    }

    @Test fun namesAreComparedWithoutWhatTheTrainerAdds() {
        val mixed = arrayOf("Alice_e200_s3000.pth", "Bob.pth", "added_IVF512_Flat_nprobe_1_Alice_v2.index", "added_IVF256_Flat_nprobe_1_Bob_v2.index")
        assertEquals(mixed[2], chosen("Alice_e200_s3000.pth", *mixed))
        assertEquals(mixed[3], chosen("Bob.pth", *mixed))
        assertEquals("同一份索引的两个阶段，用最后那份", "added_IVF9_Flat_nprobe_1_Bob.index", chosen("Bob.pth", "Bob.pth", "Eve.pth", "trained_IVF9_Flat_nprobe_1_Bob.index", "added_IVF9_Flat_nprobe_1_Bob.index"))
        assertEquals("名字一字不差的优先", "Bob.index", chosen("Bob.pth", "Bob.pth", "Eve.pth", "Bob.index", "added_IVF9_Flat_nprobe_1_Bob.index"))
        assertNull("两份都像、分不出来", chosen("Bob.pth", "Bob.pth", "Eve.pth", "added_IVF9_Flat_nprobe_1_Bob.index", "added_IVF8_Flat_nprobe_1_Bob.index"))
    }
}
