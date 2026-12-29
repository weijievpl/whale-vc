/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app.pthimport

import com.rvc.app.RoleManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-133：网上各种打包方式都要能找出模型、配对索引；配不准的、打不开的照实说。 */
class VoicePackageTest {
    private val root = createTempDirectory("voice-package").toFile()
    private val inner = File(root, "inner")

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    private fun zip(vararg entries: Pair<String, ByteArray>, charset: Charset = Charsets.UTF_8): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out, charset).use { z ->
            for ((name, bytes) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /** 扫描只看名字和索引开头，模型内容随便写一点，好核对读出来的是不是它。 */
    private fun model(text: String): ByteArray = "model:$text".toByteArray()

    private fun <T> open(bytes: ByteArray, name: String = "合集.zip", isCancelled: () -> Boolean = { false }, block: (VoicePackage) -> T): T {
        inner.deleteRecursively()
        inner.mkdirs()
        val file = File(root, "incoming").apply { writeBytes(bytes) }
        return VoicePackage.open(file, name, inner, isCancelled).use(block)
    }

    private fun refusal(bytes: ByteArray, name: String = "合集.zip"): String? =
        assertThrows(IllegalArgumentException::class.java) { open(bytes, name) { } }.message

    private val VoicePackage.voices: List<VoicePackage.Voice> get() = items.filterIsInstance<VoicePackage.Voice>()
    private fun VoicePackage.table(): Map<String, List<String>> = voices.associate { v -> v.name to v.indexes.map { it.path } }

    private val added = FaissFixture.iwFl(d = 768, vectors = 4)
    private val trained = FaissFixture.iwFl(d = 768, vectors = 0)

    // ---- 名字 ----

    @Test fun aVoiceIsNamedAfterItsFileThenItsFolderThenThePackage() {
        fun named(pack: String, vararg paths: String) = VoiceNames.unique(VoiceNames.plain(paths.toList(), pack), paths.toList())
        assertEquals(listOf("胡桃"), named("pack.zip", "weights/胡桃.pth"))
        assertEquals("叫 model.pth 的看压缩包", listOf("胡桃"), named("胡桃.zip", "weights/model.pth"))
        assertEquals("文件夹比压缩包更近", listOf("胡桃 v2.0"), named("合集.zip", "胡桃 v2.0/final_48k.pth"))
        assertEquals("轮次留着，和单独导入时一样", listOf("Hutao_e200_s3400"), named("x.zip", "Hutao_e200_s3400.pth"))
        assertEquals(listOf("甲", "乙"), named("合集.zip", "甲/model.pth", "乙/model.pth"))
        assertEquals("重名的用文件夹区分", listOf("胡桃 甲", "胡桃 乙"), named("合集.zip", "甲/胡桃.pth", "乙/胡桃.pth"))
        assertEquals(listOf("女声包 1", "女声包 2"), named("女声包.zip", "1.pth", "2.pth"))
        assertEquals("空格和下划线会变成同一个角色名", listOf("胡桃 v2", "胡桃_v2 2"), named("x.zip", "胡桃 v2.pth", "胡桃_v2.pth"))
        assertEquals("实在没有就照抄", listOf("model"), named("model.zip", "model.pth"))
        val long = named("x.zip", "a/${"很".repeat(90)}.pth", "b/${"很".repeat(90)}.pth")
        assertEquals("再长也不会装成同一个角色", 2, long.map { PthConvert.cleanVoiceId("$it.pth") }.distinct().size)
    }

    @Test fun leftoversAndTrainingCheckpointsAreNotVoices() {
        assertEquals("胡桃/模型/胡桃.pth", VoiceNames.tidy("胡桃\\模型\\胡桃.pth"))
        assertEquals("a/b.pth", VoiceNames.tidy("./a//b.pth"))
        assertEquals("苹果电脑拆开写的字合回来", "\u304C.pth", VoiceNames.tidy("\u304B\u3099.pth"))
        for (junk in listOf("__MACOSX/a/._a.pth", "a/._a.pth", "a/.DS_Store", "a/", "a\\")) assertNull(junk, VoiceNames.tidy(junk))
        for (name in listOf("G_2333333.pth", "logs/D_0.pth", "f0G40k.pth", "G48k.pth", "G_latest.pth")) assertTrue(name, VoiceNames.checkpoint(name))
        for (name in listOf("G.pth", "Gura.pth", "胡桃_G_100.pth", "D_100.zip")) assertFalse(name, VoiceNames.checkpoint(name))
        open(zip("logs/G_233.pth" to model("g"), "logs/D_233.pth" to model("d"), "胡桃.pth" to model("胡桃"))) { assertEquals(setOf("胡桃"), it.table().keys) }
        open(zip("G_233.pth" to model("g"), "D_233.pth" to model("d"))) { assertEquals("只有存档时留一个去说明原因", setOf("G_233"), it.table().keys) }
    }

    /** T-197：包里的每一个都照自己的名字再认一遍；说不通的不装，也说一声。 */
    @Test fun aMixedPackageKeepsOnlyWhatLooksRight() {
        open(zip("so-vits-svc/胡桃.pth" to model("胡桃"), "demo-vits.pth" to model("v"), "加密_甘雨.pth" to model("l"), "G_9.pth" to model("g"))) { pack ->
            assertEquals("文件夹叫什么不算", setOf("胡桃"), pack.table().keys)
            assertEquals(
                "训练存档常常一起打包，不提；别的说清楚为什么",
                listOf("demo-vits" to FileRefusal.OTHER_ENGINE.note, "加密_甘雨" to FileRefusal.LOCKED.note),
                pack.items.filterIsInstance<VoicePackage.Broken>().map { it.name to it.reason },
            )
        }
        open(zip("a-vits.pth" to model("a"), "b-vits.pth" to model("b"))) { pack ->
            assertEquals("一个名字干净的都没有，就让内容说话", setOf("a-vits", "b-vits"), pack.table().keys)
            assertEquals(2, pack.items.size)
        }
    }

    // ---- 配对 ----

    private fun pairs(pack: String, models: List<String>, indexes: List<String>): List<List<String>> =
        VoiceNames.pair(models, VoiceNames.plain(models, pack), indexes).map { mine -> mine.map { indexes[it] } }

    @Test fun anIndexGoesToTheVoiceItIsNamedAfter() {
        val byName = listOf("added_IVF1_Flat_nprobe_1_mira_blue_v2.index", "added_IVF1_Flat_nprobe_1_MIRA_v2.index")
        assertEquals("名字一长一短也不串", listOf(listOf(byName[1]), listOf(byName[0])), pairs("x.zip", listOf("mira.pth", "mira_blue.pth"), byName))
        val digits = listOf("added_IVF1_Flat_nprobe_1_9S_v2.index", "added_IVF1_Flat_nprobe_1_2B_v2.index")
        assertEquals(digits.map { listOf(it) }, pairs("nier.zip", listOf("9S.pth", "2B.pth"), digits))
        val stranger = listOf("added_IVF1_Flat_nprobe_1_神里_v2.index")
        assertEquals("放在外面也认得出是里面那个的", listOf(emptyList<String>(), stranger), pairs("x.zip", listOf("胡桃.pth", "神里/神里.pth"), stranger))
        val epochs = listOf("added_IVF_Flat_nprobe_1_ayaka_v2.index")
        assertEquals("同一个音色的不同轮次共用", listOf(epochs, epochs), pairs("x.zip", listOf("ayaka_e100.pth", "ayaka_e200.pth"), epochs))
        assertEquals("同名的先用同一个文件夹里的", listOf(listOf("甲/胡桃.index"), listOf("乙/胡桃.index")), pairs("x.zip", listOf("甲/胡桃.pth", "乙/胡桃.pth"), listOf("乙/胡桃.index", "甲/胡桃.index")))
    }

    @Test fun anIndexWithoutANameGoesToItsNeighbour() {
        val plain = "added_IVF1024_Flat_nprobe_1_v2.index"
        assertEquals("只有一个模型，就是它的", listOf(listOf("logs/$plain")), pairs("x.zip", listOf("weights/胡桃.pth"), listOf("logs/$plain")))
        assertEquals(listOf(listOf("甲/$plain"), listOf("乙/$plain")), pairs("x.zip", listOf("甲/model.pth", "乙/model.pth"), listOf("甲/$plain", "乙/$plain")))
        assertEquals("训练目录的结构", listOf(listOf("logs/胡桃/$plain"), listOf("logs/神里/$plain")), pairs("x.zip", listOf("weights/胡桃.pth", "weights/神里.pth"), listOf("logs/胡桃/$plain", "logs/神里/$plain")))
        val nobody = List(2) { emptyList<String>() }
        assertEquals("看不出是谁的就不配，宁可没有也不能配错人", nobody, pairs("x.zip", listOf("胡桃.pth", "神里.pth"), listOf("1.index", "2.index")))
        assertEquals("只有编号，不知道是不是同一个人", nobody, pairs("女声包.zip", listOf("1.pth", "2.pth"), listOf(plain)))
        assertEquals(listOf(listOf("1.index"), emptyList<String>()), pairs("女声包.zip", listOf("1.pth", "2.pth"), listOf("1.index")))
        assertEquals("没有模型时也不崩溃", emptyList<List<String>>(), pairs("x.zip", emptyList(), listOf(plain)))
    }

    @Test fun looseFilesPickedTogetherArePairedToo() {
        assertEquals(mapOf(1 to 0, 2 to 3), VoiceNames.pairFiles(listOf("added_IVF1_Flat_nprobe_1_胡桃_v2.index", "胡桃.pth", "Mira.PTH ", "mira.index", "说明.txt", "神里.zip")))
        assertEquals("一个模型一个索引，不管叫什么", mapOf(0 to 1), VoiceNames.pairFiles(listOf("胡桃.pth", "file(1).index")))
        assertEquals(emptyMap<Int, Int>(), VoiceNames.pairFiles(listOf("胡桃.pth", "神里.pth", "1.index")))
        assertEquals(emptyMap<Int, Int>(), VoiceNames.pairFiles(listOf("胡桃.index")))
    }

    // ---- 真的压缩包 ----

    @Test fun foldersAreSearchedAndNothingIsUnpacked() {
        val bytes = zip(
            "readme.txt" to ByteArray(3),
            "weights/胡桃.pth" to model("胡桃"),
            "weights/神里.pth" to model("神里"),
            "logs/胡桃/trained_IVF9_Flat_nprobe_1_v2.index" to trained,
            "logs/胡桃/added_IVF9_Flat_nprobe_1_v2.index" to added,
            "logs/神里/added_IVF7_Flat_nprobe_1_v2.index" to added,
            "__MACOSX/weights/._胡桃.pth" to ByteArray(4),
        )
        open(bytes) { pack ->
            assertEquals(
                mapOf(
                    "胡桃" to listOf("logs/胡桃/added_IVF9_Flat_nprobe_1_v2.index", "logs/胡桃/trained_IVF9_Flat_nprobe_1_v2.index"),
                    "神里" to listOf("logs/神里/added_IVF7_Flat_nprobe_1_v2.index"),
                ),
                pack.table(),
            )
            for (v in pack.voices) {
                assertArrayEquals(model(v.name), v.open().use { it.readBytes() })
                assertNull(v.indexNote)
            }
            val index = pack.voices[0].indexFor(768)
            assertEquals(added.size.toLong(), index.size)
            assertArrayEquals("能反复打开", added, repeatRead(index))
            assertEquals("直接从包里读，不占存储空间", 0, inner.list()?.size)
        }
    }

    private fun repeatRead(index: VoicePackage.Index): ByteArray {
        index.open().use { it.read() }
        return index.open().use { it.readBytes() }
    }

    @Test fun packagesInsidePackagesAndOldChineseNames() {
        val gbk = Charset.forName("GBK")
        val deep = zip("最里面/x.pth" to model("深"), "最里面/x.index" to added)
        val bytes = zip(
            "胡桃/胡桃.pth" to model("胡桃"),
            "神里.zip" to zip("model.pth" to model("神里"), "added_IVF1_Flat_nprobe_1_v2.index" to added, charset = gbk),
            "更多/第二层.ZIP" to zip("第三层.zip" to deep, charset = gbk),
            charset = gbk,
        )
        open(bytes) { pack ->
            assertEquals(
                mapOf("胡桃" to emptyList<String>(), "神里" to listOf("神里.zip/added_IVF1_Flat_nprobe_1_v2.index"), "x" to listOf("更多/第二层.ZIP/第三层.zip/最里面/x.index")),
                pack.table(),
            )
            assertEquals("模型内容原样", listOf("胡桃", "神里", "深"), pack.voices.map { v -> v.open().use { String(it.readBytes()) }.removePrefix("model:") })
            assertEquals("取出来的只用自己起的英文名", listOf("z1.zip", "z2.zip", "z3.zip"), inner.list()?.sorted())
        }
    }

    @Test fun aModelRenamedToZipIsStillTheModel() {
        val file = PthFixture.write(File(root, "real.pth"), mapOf("weight" to mapOf("a" to PthFixture.noise(2, 3)), "f0" to 1))
        val bytes = file.readBytes()
        open(bytes, "胡桃.zip") { pack ->
            assertEquals(listOf("胡桃"), pack.voices.map { it.name })
            assertArrayEquals(bytes, pack.voices[0].open().use { it.readBytes() })
        }
        open(zip("神里.zip" to bytes, "神里.index" to added), "外面.zip") { pack ->
            assertEquals(mapOf("神里" to listOf("神里.index")), pack.table())
            assertArrayEquals(bytes, pack.voices[0].open().use { it.readBytes() })
        }
    }

    @Test fun rolePackagesKeepTheirOldRoute() {
        val role = zip("manifest.json" to "{}".toByteArray(), "a.onnx" to ByteArray(9))
        val file = File(root, "pack.zip")
        assertTrue(RoleManager.isRolePackage(file.apply { writeBytes(role) }))
        assertFalse(RoleManager.isRolePackage(file.apply { writeBytes(zip("胡桃.pth" to model("a"), "sub/manifest.json" to ByteArray(2))) }))
        assertFalse("坏文件交给后面去报原因", RoleManager.isRolePackage(file.apply { writeBytes(ByteArray(50)) }))
        open(zip("旧的/角色.zip" to role, "胡桃.pth" to model("胡桃"), "x.index" to added)) { pack ->
            val inside = pack.items.filterIsInstance<VoicePackage.Pack>().single()
            assertEquals("角色", inside.name)
            assertArrayEquals(role, inside.file.readBytes())
            assertEquals(mapOf("胡桃" to listOf("x.index")), pack.table())
        }
        open(zip("角色.zip" to role, "x.index" to added)) { assertEquals("只有角色包也行", 1, it.items.size) }
    }

    // ---- 不行的时候 ----

    @Test fun whateverCannotBeOpenedIsReported() {
        val nested = (1..4).fold(zip("a.pth" to model("a"))) { bytes, level -> zip("第${level}层.zip" to bytes) }
        open(zip("坏的.zip" to ByteArray(99), "太深.zip" to nested, "胡桃.pth" to model("胡桃"))) { pack ->
            assertEquals(setOf("胡桃"), pack.table().keys)
            val broken = pack.items.filterIsInstance<VoicePackage.Broken>().associate { it.name to it.reason }
            assertEquals(2, broken.size)
            assertTrue("$broken", broken.getValue("坏的.zip").contains("不是 zip"))
            assertTrue("$broken", broken.values.any { it.contains("套得太深") })
        }
        val only = refusal(zip("坏的.zip" to ByteArray(99)))
        assertTrue(only, only!!.startsWith("里面的「坏的.zip」没能打开："))
    }

    @Test fun nothingToImportSaysWhatIsMissing() {
        assertEquals("压缩包里只有索引（.index），没有模型（.pth）", refusal(zip("胡桃.index" to added)))
        assertEquals("压缩包里是 .onnx，要用原版的 .pth 模型", refusal(zip("胡桃.onnx" to ByteArray(3), "config.json" to ByteArray(3))))
        assertEquals("压缩包里套着 RAR / 7z，请先解开再导入", refusal(zip("胡桃.rar" to ByteArray(3))))
        assertEquals("压缩包里没有找到模型（.pth）", refusal(zip("说明.txt" to ByteArray(3))))
        assertEquals("压缩包里没有找到模型（.pth）", refusal(zip("空文件夹/" to ByteArray(0))))
    }

    @Test fun aLockedPackageSaysSo() {
        val bytes = zip("胡桃.pth" to model("胡桃"), "胡桃.index" to added, "里面.zip" to zip("b.pth" to model("b")))
        val le = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var entries = 0
        for (at in 0..bytes.size - 46) if (le.getInt(at) == 0x02014b50) {
            val flags = at + 8
            le.putShort(flags, (le.getShort(flags).toInt() or 1).toShort())
            entries++
        }
        assertTrue(entries >= 3)
        open(bytes) { pack ->
            val voice = pack.voices.single()
            val reason = "压缩包有密码，请先解开再导入"
            assertEquals(reason, assertThrows(IllegalArgumentException::class.java) { voice.open() }.message)
            assertEquals(reason, assertThrows(IllegalArgumentException::class.java) { voice.indexFor(768).open() }.message)
            assertEquals(listOf(reason), pack.items.filterIsInstance<VoicePackage.Broken>().map { it.reason })
        }
    }

    @Test fun theIndexMustSuitTheModel() {
        val v1 = FaissFixture.iwFl(d = 256, vectors = 4)
        open(zip("胡桃.pth" to model("胡桃"), "trained_a.index" to trained, "added_b_v1.index" to v1, "added_c_v2.index" to added)) { pack ->
            val voice = pack.voices.single()
            assertEquals("added_b_v1.index", voice.indexFor(256).path)
            assertEquals("added_c_v2.index", voice.indexFor(768).path)
            assertEquals("空的排最后", "trained_a.index", voice.indexes.last().path)
        }
        open(zip("胡桃.pth" to model("胡桃"), "trained_a.index" to trained)) { pack ->
            assertEquals("都不合适也给一个，好说明原因", "trained_a.index", pack.voices.single().indexFor(768).path)
        }
        open(zip("胡桃.pth" to model("胡桃"), "神里.pth" to model("神里"), "1.index" to added, "2.index" to added)) { pack ->
            for (v in pack.voices) {
                assertEquals(0, v.indexes.size)
                assertEquals("压缩包里有 2 个索引，看不出哪个是它的", v.indexNote)
            }
        }
    }

    @Test fun cancellingStopsTheScan() {
        val bytes = zip("胡桃.pth" to model("胡桃"), "里面.zip" to zip("b.pth" to model("b")))
        assertThrows(PthImportCancelled::class.java) { open(bytes, isCancelled = { true }) { } }
        var asked = 0
        assertThrows("取内层压缩包时也能停", PthImportCancelled::class.java) { open(bytes, isCancelled = { ++asked > 2 }) { } }
    }

    // ---- 接线 ----

    private fun src(name: String): String =
        listOf(File("src/main/java/com/rvc/app", name), File("android/app/src/main/java/com/rvc/app", name)).first { it.isFile }.readText().replace("\r\n", "\n")

    @Test fun everyEntranceTakesTheSameRoad() {
        val vm = src("RvcViewModel.kt")
        fun body(start: String) = vm.substringAfter(start).substringBefore("\n    }\n")
        assertTrue(body("fun importRole(uri: Uri) {").contains("importZip(uri, outside = false)"))
        assertTrue(body("fun importExternalZip(uri: Uri) {").contains("importZip(uri, outside = true)"))
        assertTrue("批量里的压缩包也一样", body("fun importBatch(uris: List<Uri>) {").contains("installZip(task, uri, item.name, stage)"))
        assertTrue("多选时一起选上的索引自动配对", body("fun importBatch(uris: List<Uri>) {").contains("VoiceNames.pairFiles(names)"))
        val zip = body("private fun installZip(")
        assertTrue("角色包照旧", zip.indexOf("RoleManager.isRolePackage(zip)") in 0 until zip.indexOf("RoleManager.importZipFile(zip, core.filesDir)"))
        assertTrue("临时文件一定清掉", zip.substringAfter("VoicePackage.open(").substringAfter("} finally {").contains("work.deleteRecursively()"))
        val convert = body("private fun convertAndRegisterPth(")
        assertTrue("重名的不用等转换完才知道", convert.indexOf("PthImportErrors.ERR_VOICE_EXISTS") in 0 until convert.indexOf("PthConvert.run("))
        assertTrue("索引没用上的原因跟着角色走", convert.contains("converted.info, indexNote)"))
        assertTrue(src("VoicePlazaController.kt").contains("indexNote = result.indexNote,") && src("ModelHubNetwork.kt").contains("indexNote = converted.indexNote,"))
        assertTrue("分享来的 .pth 也收", src("RvcComposeActivity.kt").contains("!name.endsWith(\".pth\", ignoreCase = true)"))
    }
}
