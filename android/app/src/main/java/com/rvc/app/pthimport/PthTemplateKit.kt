package com.rvc.app.pthimport

import android.content.Context
import java.io.File
import java.util.zip.ZipInputStream

/**
 * 模板取用：从 assets/pthkit.zip 按需解出指定 base（v1/v2 × 32/40/48k）的 7 个文件。
 * 逻辑照搬 MicMask PthConvert.kt:30-36；缺失即返回 null 由调用方报错。
 */
object PthTemplateKit {
    /**
     * T-107 F2：附图配方包（`<recipeId>.plan` + `<recipeId>.onnx` 空 initializer 模板）。
     * 只在 pthkit.zip 里确有该配方、且 plan 与模板的完整摘要都与 [RecipeKey] 一致时才给出；
     * 当前 APK 未携带任何附图配方时一律返回 null（调用方保持基础 QDQ，界面不出现对应选项）。
     */
    data class RecipeKit(val key: RecipeKey, val plan: File, val graph: File, val schemaVersion: Int = 1)

    fun extractFor(ctx: Context, key: RecipeKey, tmp: File): RecipeKit? =
        ctx.assets.open("pthkit.zip").use { raw -> extractFor(raw, key, tmp) }

    /** 纯 JVM：从 zip 流里只解出命中的两项并核对摘要；缺项或摘要不符返回 null，并删掉已解出的残留。 */
    fun extractFor(zipStream: java.io.InputStream, key: RecipeKey, tmp: File): RecipeKit? {
        if (key.precision == Precision.QDQ) return null
        tmp.mkdirs()
        val planLeaf = "${key.recipeId}.plan"
        val graphLeaf = "${key.recipeId}.onnx"
        val found = HashMap<String, File>()
        ZipInputStream(zipStream).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                val leaf = e.name.substringAfterLast('/')
                if (!e.isDirectory && (leaf == planLeaf || leaf == graphLeaf) && leaf !in found) {
                    val out = File(tmp, leaf)
                    out.outputStream().use { o -> zin.copyTo(o, 64 * 1024) }
                    found[leaf] = out
                }
                e = zin.nextEntry
            }
        }
        val plan = found[planLeaf]
        val graph = found[graphLeaf]
        if (plan == null || graph == null || sha256Of(plan) != key.planSha256 || sha256Of(graph) != key.templateSha256) {
            found.values.forEach { it.delete() }
            return null
        }
        return RecipeKit(key, plan, graph)
    }

    data class Kit(val calBin: File, val files: Map<String, File>) {
        fun plan(tier: String): File = files["$tier.plan"] ?: error("模板缺失：$tier.plan")
        fun tplF32(tier: String): File = files["$tier.f32"] ?: error("模板缺失：$tier _f32.onnx")
        fun tplQdq(tier: String): File = files["$tier.qdq"] ?: error("模板缺失：$tier _qdq.onnx")
    }

    /**
     * base 如 v2_40k；tier 为 std（L35）/ b50（L55）。
     * 解出的文件名：<base>_L35.plan、<base>_L35_f32.onnx、<base>_L35_qdq.onnx、<base>_L55.*、cal.bin。
     */
    fun extractNeeded(ctx: Context, base: String, tmp: File): Kit? {
        tmp.mkdirs()
        val wanted = setOf(
            "cal.bin",
            "${base}_L35.plan", "${base}_L35_f32.onnx", "${base}_L35_qdq.onnx",
            "${base}_L55.plan", "${base}_L55_f32.onnx", "${base}_L55_qdq.onnx",
        )
        val found = mutableMapOf<String, File>()
        ctx.assets.open("pthkit.zip").use { raw ->
            ZipInputStream(raw).use { zin ->
                var e = zin.nextEntry
                while (e != null) {
                    val leaf = e.name.substringAfterLast('/')
                    if (leaf in wanted) {
                        val out = File(tmp, leaf)
                        out.outputStream().use { o -> zin.copyTo(o, 64 * 1024) }
                        found[leaf] = out
                    }
                    e = zin.nextEntry
                }
            }
        }
        // 任一模板文件缺失 → 返回 null 交由调用方提示，不再用非空断言在半解压状态下抛 NPE。
        val calBin = found["cal.bin"] ?: return null
        val files = listOf(
            "std.plan" to "${base}_L35.plan",
            "std.f32" to "${base}_L35_f32.onnx",
            "std.qdq" to "${base}_L35_qdq.onnx",
            "b50.plan" to "${base}_L55.plan",
            "b50.f32" to "${base}_L55_f32.onnx",
            "b50.qdq" to "${base}_L55_qdq.onnx",
        ).associate { (key, leaf) -> key to (found[leaf] ?: return null) }
        return Kit(calBin = calBin, files = files)
    }
}
