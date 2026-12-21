package com.rvc.app

/**
 * 「我的模型」自选封面的尺寸 / 体积策略（纯 JVM，不 import android.*）。
 *
 * - 存成角色目录里单独的 [FILE_NAME]，优先级高于包内自带的 avatar / cover：
 *   「恢复默认封面」只删这一个文件，包里原有的封面、内置目录封面与首字渐变依次回来，绝不误删原图；
 * - 居中裁成正方形，边长不超过 [MAX_PX]，WebP 按 [QUALITIES] 从高到低试压，取第一档 ≤ [MAX_BYTES] 的；
 * - 解码前按 2 的幂次降采样：短边够用即止，**同时**保证整幅解码后的像素不超过内存预算
 *   （[MAX_DECODE_PIXELS]，并按进程堆上限再收紧，见 [decodeBudgetPixels]）——超长截图 / 全景图也不会整幅解进内存；
 *   预算内采样后短边低于 [MIN_SHORT_SIDE] 的极细长图明确拒绝；策略只看宽高乘积与短边，旋转前后结果相同；
 *   原始文件先有界拷贝（[MAX_SOURCE_BYTES]），像素面积超过 [MAX_SOURCE_PIXELS] 直接拒绝。
 */
object CustomCoverPolicy {
    const val FILE_NAME = "cover_custom.webp"
    const val MAX_PX = 512
    const val MAX_BYTES = 300 * 1024
    const val MAX_SOURCE_BYTES = 32L * 1024 * 1024
    const val MAX_SOURCE_PIXELS = 200L * 1000 * 1000
    val QUALITIES = intArrayOf(90, 82, 74, 66, 58, 50, 42, 35)
    /** 复审 #7：整幅解码后的像素上限（ARGB_8888 约 16 MiB）。 */
    const val MAX_DECODE_PIXELS = 4_000_000L
    /** 预算内降采样后短边低于它（极细长图）就拒绝，避免得到糊成一条的封面。 */
    const val MIN_SHORT_SIDE = 64

    data class Crop(val x: Int, val y: Int, val side: Int)

    fun acceptableSource(width: Int, height: Int): Boolean =
        width > 0 && height > 0 && width.toLong() * height <= MAX_SOURCE_PIXELS

    /**
     * 解码降采样倍数（2 的幂）：先按短边——降采样后短边仍 ≥ [target]；再按内存预算——
     * 整幅解码像素 ≤ [maxDecodePixels]。两条取更大的倍数（原图本就很小时为 1）。
     */
    fun sampleSize(width: Int, height: Int, target: Int = MAX_PX, maxDecodePixels: Long = MAX_DECODE_PIXELS): Int {
        require(width > 0 && height > 0 && target > 0 && maxDecodePixels > 0)
        var sample = 1
        val short = minOf(width, height)
        while (short / (sample * 2) >= target) sample *= 2
        while (decodedPixels(width, height, sample) > maxDecodePixels && sample < (1 shl 16)) sample *= 2
        return sample
    }

    /** 按 [sample] 降采样后整幅图的像素数（向上取整，偏保守）。 */
    fun decodedPixels(width: Int, height: Int, sample: Int): Long {
        val w = (width.toLong() + sample - 1) / sample
        val h = (height.toLong() + sample - 1) / sample
        return w * h
    }

    /** 降采样后的短边是否还够做封面（不够就拒绝，而不是硬解）。 */
    fun thickEnough(width: Int, height: Int, sample: Int): Boolean = minOf(width, height) / sample >= MIN_SHORT_SIDE

    /** 低内存设备再收紧：整幅解码最多占进程堆上限的 1/16（ARGB 每像素 4 字节），且不超过 [MAX_DECODE_PIXELS]。 */
    fun decodeBudgetPixels(maxHeapBytes: Long): Long =
        minOf(MAX_DECODE_PIXELS, (maxHeapBytes / 16 / 4).coerceAtLeast(512L * 512L))

    /** 居中正方形裁切区。 */
    fun centerSquare(width: Int, height: Int): Crop {
        require(width > 0 && height > 0)
        val side = minOf(width, height)
        return Crop((width - side) / 2, (height - side) / 2, side)
    }

    /** 输出边长：不放大小图，大图缩到 [MAX_PX]。 */
    fun outputSide(side: Int): Int = side.coerceIn(1, MAX_PX)

    /** 从高到低试压，返回第一档体积达标的质量；都超标返回 null。[encodedSize] 给出某质量下的编码字节数。 */
    fun pickQuality(encodedSize: (Int) -> Int): Int? = QUALITIES.firstOrNull { encodedSize(it) <= MAX_BYTES }
}
