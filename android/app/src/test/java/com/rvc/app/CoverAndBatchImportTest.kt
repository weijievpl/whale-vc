package com.rvc.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.9.6 PR 3：「我的模型」自选封面（居中裁方 / ≤512px / WebP ≤300 KB / 可恢复默认）与批量导入排队。
 */
class CoverAndBatchImportTest {
    private fun src(rel: String): String = File("src/main/java/com/rvc/app/$rel").readText().replace("\r\n", "\n")

    @Test fun centerSquareCropsTheMiddleOfAnyAspect() {
        assertEquals(CustomCoverPolicy.Crop(200, 0, 600), CustomCoverPolicy.centerSquare(1000, 600))
        assertEquals(CustomCoverPolicy.Crop(0, 150, 300), CustomCoverPolicy.centerSquare(300, 601))
        assertEquals(CustomCoverPolicy.Crop(0, 0, 512), CustomCoverPolicy.centerSquare(512, 512))
    }

    @Test fun sampleSizeKeepsShortSideAtLeastTheTarget() {
        assertEquals(1, CustomCoverPolicy.sampleSize(400, 300))
        assertEquals(1, CustomCoverPolicy.sampleSize(1023, 2000))
        assertEquals(2, CustomCoverPolicy.sampleSize(1024, 2000))
        assertEquals(4, CustomCoverPolicy.sampleSize(4000, 6000))
        for ((w, h) in listOf(4000 to 3000, 12_000 to 9_000, 600 to 6_000)) {
            val s = CustomCoverPolicy.sampleSize(w, h)
            assertTrue("$w×$h 降采样后短边仍 ≥512", minOf(w, h) / s >= CustomCoverPolicy.MAX_PX)
            assertTrue("$w×$h 不多解一倍", minOf(w, h) / (s * 2) < CustomCoverPolicy.MAX_PX)
        }
    }

    /** 复审 #7：32,400×960 超长截图不得按 1 倍整幅解码（约 118.65 MiB）；预算内采样，旋转前后一致。 */
    @Test fun veryLongScreenshotsAreSampledWithinTheMemoryBudget() {
        val w = 32_400
        val h = 960
        val s = CustomCoverPolicy.sampleSize(w, h)
        assertTrue("旧逻辑只看短边会得 1", s > 1)
        assertTrue(CustomCoverPolicy.decodedPixels(w, h, s) <= CustomCoverPolicy.MAX_DECODE_PIXELS)
        assertTrue("整幅解码 ≤ 16 MiB", CustomCoverPolicy.decodedPixels(w, h, s) * 4 <= 16L * 1024 * 1024)
        assertEquals("旋转（宽高互换）结果相同", s, CustomCoverPolicy.sampleSize(h, w))
        assertTrue("仍够做封面", CustomCoverPolicy.thickEnough(w, h, s))
        for ((a, b) in listOf(8_000 to 600, 20_000 to 9_000, 14_000 to 14_000, 100_000 to 1_000)) {
            val k = CustomCoverPolicy.sampleSize(a, b)
            assertTrue("$a×$b 在预算内", CustomCoverPolicy.decodedPixels(a, b, k) <= CustomCoverPolicy.MAX_DECODE_PIXELS)
            assertEquals(k, CustomCoverPolicy.sampleSize(b, a))
        }
        assertFalse("预算内采样后短边过细：拒绝", CustomCoverPolicy.thickEnough(600_000, 300, CustomCoverPolicy.sampleSize(600_000, 300)))
    }

    @Test fun lowMemoryDevicesTightenTheDecodeBudget() {
        assertEquals(CustomCoverPolicy.MAX_DECODE_PIXELS, CustomCoverPolicy.decodeBudgetPixels(512L * 1024 * 1024))
        val small = CustomCoverPolicy.decodeBudgetPixels(64L * 1024 * 1024)
        assertEquals("64 MiB 堆：最多 1/16 给整幅解码", 64L * 1024 * 1024 / 16 / 4, small)
        val s = CustomCoverPolicy.sampleSize(4000, 3000, maxDecodePixels = small)
        assertTrue(CustomCoverPolicy.decodedPixels(4000, 3000, s) <= small)
        assertTrue("预算再小也保留 512×512", CustomCoverPolicy.decodeBudgetPixels(1L) >= 512L * 512L)
    }

    @Test fun outputNeverUpscalesAndCapsAt512AndHugeSourcesAreRejected() {
        assertEquals(300, CustomCoverPolicy.outputSide(300))
        assertEquals(512, CustomCoverPolicy.outputSide(3000))
        assertTrue(CustomCoverPolicy.acceptableSource(12_000, 9_000))
        assertFalse("超过 2 亿像素直接拒绝（防 OOM）", CustomCoverPolicy.acceptableSource(20_000, 20_000))
        assertFalse(CustomCoverPolicy.acceptableSource(0, 10))
    }

    @Test fun qualityLadderPicksTheFirstThatFitsUnder300KB() {
        assertEquals(90, CustomCoverPolicy.pickQuality { 120_000 })
        assertEquals(58, CustomCoverPolicy.pickQuality { q -> q * 5_200 })
        assertNull(CustomCoverPolicy.pickQuality { 400_000 })
        assertTrue(CustomCoverPolicy.QUALITIES.toList() == CustomCoverPolicy.QUALITIES.sortedDescending())
    }

    @Test fun customCoverWinsAndRestoringDefaultBringsThePackCoverBack() {
        val dir = Files.createTempDirectory("role").toFile()
        try {
            File(dir, "cover.png").writeBytes(byteArrayOf(1))
            assertEquals("cover.png", RoleAvatar.find(dir)?.name)
            File(dir, CustomCoverPolicy.FILE_NAME).writeBytes(byteArrayOf(2))
            assertEquals("自选封面压过包内封面", CustomCoverPolicy.FILE_NAME, RoleAvatar.find(dir)?.name)
            assertTrue(RoleManager.hasCustomCover(dir))
            File(dir, CustomCoverPolicy.FILE_NAME).delete()
            assertEquals("恢复默认：包内原图仍在", "cover.png", RoleAvatar.find(dir)?.name)
            assertFalse(RoleManager.hasCustomCover(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun coverImportIsBoundedOrientedAndNeverDeletesThePackArt() {
        val rm = src("RoleManager.kt")
        val body = rm.substringAfter("fun importCustomCover(").substringBefore("fun restoreDefaultCover(")
        assertTrue("原文件有界拷贝", body.contains("BoundedStreams.copyBounded(input, output, CustomCoverPolicy.MAX_SOURCE_BYTES"))
        assertTrue("ImageDecoder 降采样（并自动应用 EXIF 方向）", body.contains("decoder.setTargetSampleSize(sample)"))
        assertTrue("复审 #7：采样同时受内存预算约束", body.contains("maxDecodePixels = CustomCoverPolicy.decodeBudgetPixels(Runtime.getRuntime().maxMemory())"))
        assertTrue("极细长图明确拒绝", body.contains("CustomCoverPolicy.thickEnough(w, h, sample)"))
        assertTrue(body.contains("CustomCoverPolicy.centerSquare(bmp.width, bmp.height)"))
        assertTrue(body.contains("Bitmap.CompressFormat.WEBP_LOSSY"))
        assertTrue("先写临时文件再原子替换", body.contains("StandardCopyOption.ATOMIC_MOVE"))
        assertTrue("临时文件不用图片后缀，不会被兜底捡到", body.contains(".cover-src-") && body.contains(".tmp\")"))
        assertFalse("不再删除包内 avatar / cover", body.contains(".delete()") && body.contains("RoleAvatar.PREFER"))
        assertTrue(body.contains("decoded?.recycle()"))
        val restore = rm.substringAfter("fun restoreDefaultCover(").substringBefore("fun hasCustomCover(")
        assertTrue("恢复默认只删自选封面", restore.contains("File(dir, CustomCoverPolicy.FILE_NAME)") && !restore.contains("deleteRecursively"))
    }

    @Test fun coverChangesRefreshEveryCoverSurfaceThroughOneRevision() {
        val vm = src("RvcViewModel.kt")
        val set = vm.substringAfter("fun setCustomCover(modelId: String, uri: Uri) {").substringBefore("fun restoreDefaultCover(")
        assertTrue(set.contains("_avatarRevision.value++"))
        val restore = vm.substringAfter("fun restoreDefaultCover(modelId: String) {").substringBefore("\n    }\n")
        assertTrue(restore.contains("if (removed) _avatarRevision.value++"))
        // 我的模型卡片 / 迷你条 / 总线首页 Hero 都按同一个 avatarRevision 重新取图。
        assertTrue(src("GlassRealModelScreen.kt").contains("RoleCoverView(role.name, role.dir, m, corner = 0.dp, revision = avatarRevision)"))
        assertTrue(src("GlassModelLibrary.kt").contains("revision = avatarRevision)"))
        assertEquals(2, Regex("revision = avatarRevision,").findAll(src("GlassBusScreen.kt")).count())
    }

    @Test fun menuUsesTheSystemPhotoPickerAndOnlyOffersRestoreWhenThereIsACustomCover() {
        val screen = src("GlassRealModelScreen.kt")
        assertTrue(screen.contains("rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia())"))
        assertTrue(screen.contains("avatarPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))"))
        assertTrue(screen.contains("hasCustomCover = remember(role.dir, avatarRevision) { RoleManager.hasCustomCover(role.dir) },"))
        assertTrue(screen.contains("onRestoreCover = { vm.restoreDefaultCover(role.modelId) },"))
        val menu = src("GlassModelLibrary.kt").substringAfter("internal fun RoleCardMenuDialog(")
        val restore = menu.substringAfter("if (hasCustomCover) {").substringBefore("\n        }\n")
        assertTrue("零假按钮：没有自选封面时不显示", restore.contains("\"恢复默认封面\""))
        assertTrue(restore.contains("tier = WhaleButtonTier.LARGE"))
    }

    @Test fun batchKindsCapsAndProgressText() {
        assertEquals(BatchImportPlan.Kind.PTH, BatchImportPlan.kindOf("胡桃 v2.PTH"))
        assertEquals(BatchImportPlan.Kind.ZIP, BatchImportPlan.kindOf("pack.zip "))
        assertEquals(BatchImportPlan.Kind.SKIP, BatchImportPlan.kindOf("voice.index"))
        val plan = BatchImportPlan(List(52) { BatchImportPlan.Item("k$it", "v$it.pth") })
        assertTrue(plan.isPending(49))
        assertEquals("超出上限的直接跳过", BatchImportPlan.Outcome.SKIPPED, plan.outcome(50))
        val three = BatchImportPlan(List(3) { BatchImportPlan.Item("k$it", "v$it.pth") })
        assertEquals("第 2/3 个 · v1.pth · 转换中", three.stageText(1, "v1.pth", "转换中"))
        assertEquals(0, three.overallPercent(0, 0))
        assertEquals(50, three.overallPercent(1, 50))
        assertEquals(100, three.overallPercent(2, 100))
        assertEquals(100, three.overallPercent(9, 300))
    }

    @Test fun oneFailureDoesNotBlockAndCancelMarksTheRest() {
        val plan = BatchImportPlan(List(5) { BatchImportPlan.Item("k$it", "v$it." + if (it == 2) "txt" else "pth") })
        plan.ok(0)
        plan.fail(1, "生成器 dry-run 失败")
        plan.skip(2, "不是 .pth / .zip")
        plan.ok(3)
        plan.ok(3)
        plan.fail(3, "迟到的失败不得覆盖已成功")
        assertEquals(BatchImportPlan.Outcome.OK, plan.outcome(3))
        plan.cancelRemaining()
        assertEquals(BatchImportPlan.Outcome.CANCELLED, plan.outcome(4))
        val text = plan.summary()
        assertTrue(text.startsWith("批量导入结束：成功 2/5 个"))
        assertTrue(text.contains("失败 1 个：v1.pth（生成器 dry-run 失败）"))
        assertTrue(text.contains("跳过 1 个：v2.txt"))
        assertTrue(text.contains("已取消 1 个"))
    }

    @Test fun successWithARemarkIsStillSuccessButGetsMentioned() {
        val plan = BatchImportPlan(List(3) { BatchImportPlan.Item("k$it", "v$it.pth") })
        plan.ok(0)
        plan.ok(1, "索引未关联：索引是空的")
        plan.ok(2)
        assertEquals("批量导入结束：成功 3/3 个\n提醒 1 个：v1.pth（索引未关联：索引是空的）", plan.summary())
        assertEquals(listOf("提醒 1 个：v1.pth（索引未关联：索引是空的）"), plan.remarks())
        assertEquals(listOf(null, "索引未关联：索引是空的"), listOf(plan.reason(0), plan.reason(1)))
        val fine = BatchImportPlan(listOf(BatchImportPlan.Item("k", "v.pth"))).apply { ok(0) }
        assertEquals("都顺利就不多说", emptyList<String>(), fine.remarks())
    }

    @Test fun batchImportRunsOneAtATimeKeepsGoingOnFailureAndIsCancellable() {
        val vm = src("RvcViewModel.kt")
        val batch = vm.substringAfter("fun importBatch(uris: List<Uri>) {").substringBefore("private fun displayNameOf(")
        assertTrue("与单个导入互斥", batch.contains("if (_downloading.value) {"))
        assertTrue("顺序排队", batch.contains("for ((i, item) in plan.items.withIndex()) {"))
        assertTrue("每个失败单独记录", batch.contains("plan.fail(i, e.message ?: e.javaClass.simpleName)"))
        assertTrue("取消：当前 .pth 转换立即停", batch.contains("isCancelled = { cancel.get() || batchJob?.isActive == false },"))
        assertTrue("取消只吞自己发起的", batch.contains("if (!cancel.get()) throw c"))
        assertTrue("收尾一定复位任务条", batch.substringAfter("} finally {").contains("_downloading.value = false"))
        val cancel = vm.substringAfter("fun cancelPthImport() {").substringBefore("\n    }\n")
        assertTrue(cancel.contains("batch.set(true)"))
        val single = vm.substringAfter("fun importPth(uri: Uri, indexUri: Uri?, displayName: String) {").substringBefore("fun cancelPthImport()")
        assertTrue("单个与批量共用同一条转换 + 注册路径", single.contains("convertAndRegisterPth(") && batch.contains("convertAndRegisterPth("))
        val chooser = src("GlassModelLibrary.kt").substringAfter("internal fun ImportChooserDialog(").substringBefore("internal fun RoleCardMenuDialog(")
        assertTrue(chooser.contains("onClick = { onDismiss(); onBatch() }"))
        assertTrue(src("GlassRealModelScreen.kt").contains("rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments())"))
    }
}
