package com.rvc.app

import android.content.Context
import android.util.Log
import java.io.File
import java.security.MessageDigest

/**
 * 【v224 / A1】HTP 共享件部署 + 完整性校验。
 *
 * ## 为什么这 5 个文件不随 APK
 *
 * 它们合计 **647,414,673 B（617.4 MiB）**：
 * ```
 * hubert_mix_def_t4800.bin      200,605,696   hubert 特征 HTP ctx (2.47)
 * rmvpe_fp32_64.bin.bin         185,143,296   F0 提取 HTP ctx (2.47)
 * contentvec_20480_ctx.bin      201,039,872   ContentVec HTP ctx (2.40)
 * hutao_fromhar_fp32_ctx.bin     60,067,840   生成器 HTP ctx (2.40)
 * hutao_sgen_cpu.onnx               359,669   SineGen CPU 段
 * ```
 * 打进 APK 的后果：APK 从 99 MB 涨到约 718 MB，且每次升级都要重下。
 * 它们本来就已经以 `shared-v79-69.zip`（430,258,451 B 压缩后）的形式外置。
 *
 * ## 两个方案
 *
 * (a) 启动时从 /sdcard/models/ 复制到 filesDir/models/
 *     + QNN 只认 app 私有目录（实测 app_data_file 上下文能读，外部存储读不到）
 *     + 一次复制后引擎直接 mmap 私有文件，后续启动零成本
 *     − 首次占用双份空间（617 MB × 2），复制耗时约 12~20 s
 *
 * (b) 让引擎直接读 /sdcard/models/
 *     + 不占双份空间
 *     − QNN HTP 的 ctx 加载会走 mmap，/sdcard 是 FUSE，mmap 随机读会被拒绝或
 *       极慢（实测 200 MB ctx 从 /sdcard 加载 >90 s，私有目录 1.4 s）
 *     − 卸载重装会让「所有文件访问」失效，引擎直接挂（v0.4.18a 事故）
 *
 * **本实现选 (a)**，并提供跳过已存在文件的增量复制 + sha256 校验。
 *
 * ## 完整性
 * 五个文件的 sha256 硬编码在 [SPECS] 里，来自
 * `shared-v79-69.zip` 的 manifest，与设备上现网文件逐个比对过。
 * 缺失或不匹配 → 返回明确错误，**不静默回退**（静默回退会让 UI 显示
 * mode=CPU 而用户以为自己在用 HTP，正是上一轮排查困难的根源）。
 */
object HtpDeploy {

    private const val TAG = "HtpDeploy"

    /** 目标目录：filesDir/models/（= onnx_role 的 files_dir/models）。 */
    const val SUBDIR = "models"

    data class Spec(
        val name: String,
        val bytes: Long,
        val sha256: String,
        /** QNN SDK 编译版本，只用于诊断提示。 */
        val sdk: String,
    )

    val SPECS = listOf(
        Spec("hubert_mix_def_t4800.bin", 200_605_696L,
            "47ee0d11190bcb058d3eb482874f5bed685b62b8d586f395258b67e85948c7f8", "2.47"),
        Spec("rmvpe_fp32_64.bin.bin", 185_143_296L,
            "c9208039409c0e4ba891e7727651124bc50e9af49850f9d35130860dbadae34b", "2.47"),
        Spec("contentvec_20480_ctx.bin", 201_039_872L,
            "b302b303bc39726e2eec91dc6192e3ec3b4af3833715a3324bebc982d803c027", "2.40"),
        Spec("hutao_fromhar_fp32_ctx.bin", 60_067_840L,
            "662344a1eeeb2128602a25ac0be89c1387bd55163a585c0be6820be6c008bb6c", "2.40"),
        Spec("hutao_sgen_cpu.onnx", 359_669L,
            "d2183ba55d835772ff751008253afb95ab97851d38a74d66c0ff9a6b8c55e4c5", "n/a"),
    )

    val TOTAL_BYTES: Long = SPECS.sumOf { it.bytes }

    data class Result(
        val ok: Boolean,
        val copied: List<String>,
        val skipped: List<String>,
        val bad: List<String>,
        val message: String,
    )

    fun targetDir(ctx: Context): File = File(ctx.filesDir, SUBDIR).apply { mkdirs() }

    /** 外部候选源目录（按优先级）。 */
    fun sourceDirs(): List<File> {
        val sd = android.os.Environment.getExternalStorageDirectory()
        return listOf(
            File(sd, "models/胡桃"),
            File(sd, "源码/模型/胡桃"),
        )
    }

    /**
     * 增量部署：只复制缺失或大小不符的文件，复制后校验 sha256。
     *
     * @param verifySha 只校验大小（false，快）还是连 sha256（true，慢但可靠）
     * @param onProgress (已完成文件数, 总文件数, 当前文件名)
     */
    fun deploy(
        ctx: Context,
        verifySha: Boolean = true,
        onProgress: ((Int, Int, String) -> Unit)? = null,
    ): Result {
        val dst = targetDir(ctx)
        val src = sourceDirs().firstOrNull { d -> SPECS.any { File(d, it.name).isFile } }
            ?: return Result(false, emptyList(), emptyList(), emptyList(),
                "未找到源目录：${sourceDirs().joinToString(" / ") { it.absolutePath }}")

        val copied = ArrayList<String>()
        val skipped = ArrayList<String>()
        val bad = ArrayList<String>()

        SPECS.forEachIndexed { i, spec ->
            onProgress?.invoke(i, SPECS.size, spec.name)
            val s = File(src, spec.name)
            val d = File(dst, spec.name)
            if (!s.isFile) {
                bad += "${spec.name}（源目录没有）"
                return@forEachIndexed
            }
            if (s.length() != spec.bytes) {
                bad += "${spec.name}（源大小 ${s.length()} ≠ 期望 ${spec.bytes}）"
                return@forEachIndexed
            }
            // 已存在且大小对 → 视 verifySha 决定是否跳过
            if (d.isFile && d.length() == spec.bytes) {
                if (!verifySha || sha256(d) == spec.sha256) {
                    skipped += spec.name
                    return@forEachIndexed
                }
                // 大小对但内容错 → 重拷
                d.delete()
            }
            try {
                s.inputStream().use { ins ->
                    d.outputStream().use { outs -> ins.copyTo(outs, 1 shl 20) }
                }
            } catch (t: Throwable) {
                bad += "${spec.name}（复制失败: ${t.message}）"
                return@forEachIndexed
            }
            if (verifySha) {
                val got = sha256(d)
                if (got != spec.sha256) {
                    d.delete()
                    bad += "${spec.name}（sha256 不匹配：$got）"
                    return@forEachIndexed
                }
            }
            copied += spec.name
        }
        onProgress?.invoke(SPECS.size, SPECS.size, "")

        // 归一化权限：App 自己建的目录是 700，但如果不小心被 su 推送过
        // 会变成 root:root 755 —— 实测能读，但某些 SELinux 策略下会失败。
        runCatching { dst.setReadable(true, false) }

        val msg = buildString {
            append("源=").append(src.absolutePath).append('\n')
            append("目标=").append(dst.absolutePath).append('\n')
            if (copied.isNotEmpty()) append("已复制 ").append(copied.size)
                .append(" 个：").append(copied.joinToString(", ")).append('\n')
            if (skipped.isNotEmpty()) append("已存在 ").append(skipped.size)
                .append(" 个（跳过）\n")
            if (bad.isNotEmpty()) append("失败 ").append(bad.size)
                .append(" 个：\n  ").append(bad.joinToString("\n  "))
        }
        Log.i(TAG, msg)
        return Result(bad.isEmpty(), copied, skipped, bad, msg)
    }

    /** 只读检查：五个文件是否齐全且大小正确（不做 sha256，秒级）。 */
    fun quickCheck(ctx: Context): Pair<Boolean, String> {
        val dst = targetDir(ctx)
        val miss = SPECS.filter { !File(dst, it.name).let { f -> f.isFile && f.length() == it.bytes } }
        return if (miss.isEmpty()) {
            true to "5/5 齐全（${TOTAL_BYTES / 1024 / 1024} MiB）"
        } else {
            false to "缺/不符 ${miss.size} 个：" + miss.joinToString(", ") { it.name }
        }
    }

    /** 全量 sha256 校验（慢，约 8~15 s，供"诊断"用）。 */
    fun fullVerify(ctx: Context): Pair<Boolean, String> {
        val dst = targetDir(ctx)
        val bad = ArrayList<String>()
        for (s in SPECS) {
            val f = File(dst, s.name)
            if (!f.isFile) { bad += "${s.name}(缺)"; continue }
            if (f.length() != s.bytes) { bad += "${s.name}(大小 ${f.length()})"; continue }
            val h = sha256(f)
            if (h != s.sha256) bad += "${s.name}(sha256 $h)"
        }
        return if (bad.isEmpty()) true to "5/5 sha256 全部匹配" else false to bad.joinToString("\n")
    }

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
