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

    // ---- 列表不全的大仓库。文件名照 aihobbyist/RVC_Model_Collection 里真有的写：3,000 个文件就断，一个文件夹放一个角色 ----

    private val unnamed = "added_IVF3206_Flat_nprobe_1_default_exp_name_v2.index"

    private fun paired(vararg paths: String, holes: Set<String> = emptySet()): Map<String, String> =
        ModelScopeSelectionPolicy.siblingIndexes(paths.map { file(it, ModelScopeCatalog.FileKind.of(it)!!) }, whole = false, holes).mapValues { it.value.metadata.path }

    @Test fun aFolderOfItsOwnIsPairedEvenWhenTheListIsCut() {
        val yunjin = "48k（新版）/原神/中文/云堇"
        val suxi = "40k（旧版）/绝区零（已更新1.0）/苏茜"
        assertEquals(
            mapOf("$yunjin/云堇.pth" to "$yunjin/$unnamed", "$suxi/suxi.pth" to "$suxi/added_IVF124_Flat_nprobe_1_suxi_v2.index"),
            paired("$yunjin/$unnamed", "$yunjin/云堇.pth", "$suxi/added_IVF124_Flat_nprobe_1_suxi_v2.index", "$suxi/suxi.pth"),
        )
        for (plain in listOf("added_IVF256_Flat_nprobe_1.index", "added_IVF256_Flat_nprobe_1_mi-test.index", "trained_IVF512_Flat_nprobe_1_v2.index")) {
            assertEquals("没写名字的都算：$plain", mapOf("voices/七七/qiqi.pth" to "voices/七七/$plain"), paired("voices/七七/qiqi.pth", "voices/七七/$plain"))
        }
    }

    @Test fun aCutListStillNeverPairsAStranger() {
        assertEquals("索引上写着别人的名字", emptyMap<String, String>(), paired("a/云堇/云堇.pth", "a/云堇/added_IVF9_Flat_nprobe_1_七七_v2.index"))
        assertEquals("两个音色、一个没写名字的索引", emptyMap<String, String>(), paired("a/云堇/云堇.pth", "a/云堇/云堇2.pth", "a/云堇/$unnamed"))
        assertEquals("两个没写名字的索引", emptyMap<String, String>(), paired("a/云堇/云堇.pth", "a/云堇/$unnamed", "a/云堇/added_IVF9.index"))
        assertEquals("散放在最外面", emptyMap<String, String>(), paired("云堇.pth", unnamed))
        assertEquals("里面还有别人的文件夹，外面这一对就不一定是一对", emptyMap<String, String>(), paired("a/云堇.pth", "a/$unnamed", "a/七七/qiqi.pth"))
    }

    /** 列到一半断在哪个文件夹，那里面可能还有一个 .pth 没露面。 */
    @Test fun aFolderWithAHoleOnlyTrustsTheVeryName() {
        val holes = setOf("a/合集", "a/云堇")
        val none = emptyMap<String, String>()
        assertEquals("可能还有别的音色没列出来", none, paired("a/合集/qiqi.pth", "a/合集/$unnamed", holes = holes))
        assertEquals("文件夹叫这个名字也不行：里面还可能有别人", none, paired("a/云堇/云堇.pth", "a/云堇/$unnamed", holes = holes))
        assertEquals("名字只是沾边的不认", none, paired("a/云堇/云堇.pth", "a/云堇/云堇新.index", holes = holes))
        assertEquals("名字一字不差的照样配", mapOf("a/云堇/云堇.pth" to "a/云堇/added_IVF9_Flat_nprobe_1_云堇_v2.index"), paired("a/云堇/云堇.pth", "a/云堇/added_IVF9_Flat_nprobe_1_云堇_v2.index", holes = holes))
        assertEquals("别的文件夹是列全了的，不受牵连", mapOf("a/七七/qiqi.pth" to "a/七七/$unnamed"), paired("a/七七/qiqi.pth", "a/七七/$unnamed", "a/云堇/云堇.pth", "a/云堇/$unnamed", holes = holes))
    }

    @Test fun holesAreWhereSomethingMayBeMissing() {
        val files = listOf("a/1.pth", "b/2.pth").map { file(it, ModelScopeCatalog.FileKind.PTH) }
        fun result(rejected: List<String> = emptyList(), truncated: Boolean = false) = ModelHubNetwork.ModelScopeFilesResult(files, rejected, emptyList(), truncated = truncated)
        assertEquals(emptySet<String>(), result().holes)
        assertEquals("断在最后一个文件夹", setOf("b"), result(truncated = true).holes)
        assertEquals("有文件被挡下的", setOf("40k（旧版）/苏茜", ""), result(listOf("40k（旧版）/苏茜/suxi.pth (size缺失、无效或超过2GiB)", "x.pth（缺少可验证SHA-256，保留显示但禁用下载）")).holes)
    }

    /** 第几代写得明明白白、又对不上的，不是一对。列全了的文件夹里也一样。 */
    @Test fun anotherGenerationsIndexIsNotTaken() {
        val second = "added_IVF9_Flat_nprobe_1_Alice_v2.index"
        assertNull(chosen("Alice_v1.pth", "Alice_v1.pth", "Alice_v2.pth", second))
        assertEquals(second, chosen("Alice_v2.pth", "Alice_v1.pth", "Alice_v2.pth", second))
        val first = "added_IVF9_Flat_nprobe_1_Alice_v1.index"
        assertEquals("两份都在，各拿各的", listOf(first, second), listOf("Alice_v1.pth", "Alice_v2.pth").map { chosen(it, "Alice_v1.pth", "Alice_v2.pth", first, second) })
        assertNull("没写第几代的，两份都像", chosen("Alice.pth", "Alice.pth", "Bob.pth", first, second))
        val both = "added_IVF9_Flat_nprobe_1_Alice_v1_v2.index"
        assertEquals("训练工具在最后又加了一个第几代", both, chosen("Alice_v1.pth", "Alice_v1.pth", "Bob.pth", both))
        assertEquals("同一个人的几个轮次，列全了的文件夹里照旧共用", listOf(second, second), listOf("Alice_e100.pth", "Alice_e200.pth").map { chosen(it, "Alice_e100.pth", "Alice_e200.pth", second) })
    }

    /** T-172 P2-1：就一个模型、一个索引，也得先看第几代。以前这一条是直通的。 */
    @Test fun theOnlyPairStillHasToBeOfOneGeneration() {
        for ((voice, index) in listOf(
            "Alice_v1.pth" to "Alice_v2.index", "Alice_v2.pth" to "added_IVF9_Flat_nprobe_1_Alice_v1.index", "Alice_v1.pth" to unnamed, "ALICE-V1.pth" to "Alice V2.index", "Alice (v1).pth" to "Alice_v2.index",
            "Alice_RVCv1.pth" to "Alice_v2.index", "Alice_RVC1.pth" to "Alice_v2.index", "AliceV1.pth" to "AliceV2.index", "爱丽丝v1.pth" to "爱丽丝v2.index",
        )) {
            assertNull("$voice 配 $index", chosen(voice, voice, index))
            assertEquals("列表不全的时候一样", emptyMap<String, String>(), paired("a/Alice/$voice", "a/Alice/$index"))
        }
        for ((voice, index) in listOf(
            "Alice_v2.pth" to "Alice_v2.index", "Alice.pth" to "Alice_v2.index", "Alice_v1.pth" to "Alice.index", "Alice_v1.pth" to "added_IVF9_Flat_nprobe_1_Alice_v1_v2.index",
            "AliceV1.pth" to "added_IVF9_Flat_nprobe_1_AliceV1_v2.index", "tv1.pth" to "tv_v2.index",
        )) assertEquals("$voice 配 $index", index, chosen(voice, voice, index))
        assertEquals("RVC 没有第三代，v3 是作者自己编的第几版", "Alice_v2.index", chosen("Alice_v3.pth", "Alice_v3.pth", "Alice_v2.index"))
    }

    /** T-172 P2-1：说不准的文件夹，列表全不全都是同一条规矩。 */
    @Test fun aFolderWithAHoleHasNoShortcutWhateverTheListSays() {
        val hole = "a/Alice"
        val none = emptyMap<String, String>()
        for ((names, wanted) in listOf(
            listOf("model.pth", "model.index") to none,
            listOf("default_exp_name.pth", "default_exp_name.index") to none,
            listOf("1.pth", "1.index") to none,
            listOf("Alice.pth", unnamed) to none,
            listOf("Alice.pth", "Bob.index") to none,
            listOf("Alice.pth", "AliceBob.index") to none,
            listOf("Alice_v1.pth", "Alice_v2.index") to none,
            listOf("Alice_e100.pth", "Alice_e200.pth", "Alice.index") to none,
            listOf("Alice.pth", "Alice.index") to mapOf("Alice.pth" to "Alice.index"),
            listOf("Alice_e200.pth", "added_IVF9_Flat_nprobe_1_Alice_v2.index") to mapOf("Alice_e200.pth" to "added_IVF9_Flat_nprobe_1_Alice_v2.index"),
        )) for (whole in listOf(true, false)) {
            val files = (names.map { "$hole/$it" } + "a/Bob/Bob.pth" + "a/Bob/$unnamed").map { file(it, ModelScopeCatalog.FileKind.of(it)!!) }
            val got = ModelScopeSelectionPolicy.siblingIndexes(files, whole, holes = setOf(hole)).mapValues { it.value.metadata.path }
            assertEquals("whole=$whole $names", wanted.map { (voice, index) -> "$hole/$voice" to "$hole/$index" }.toMap() + ("a/Bob/Bob.pth" to "a/Bob/$unnamed"), got)
        }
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
