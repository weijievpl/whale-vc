package com.rvc.app

/**
 * 「我的模型」自选封面的尺寸 / 体积策略（纯 JVM，不 import android.*）。
 *
 * - 存成角色目录里单独的 [FILE_NAME]，优先级高于包内自带的 avatar / cover：
 *   「恢复默认封面」只删这一个文件，包里原有的封面、内置目录封面与首字渐变依次回来，绝不误删原图；
 * - 居中裁成正方形，边长不超过 [MAX_PX]，WebP 按 [QUALITIES] 从高到低试压，取第一档 ≤ [MAX_BYTES] 的；
 * - 解码前按 2 的幂次降采样（短边不低于 [MAX_PX]），超大原图也不会整幅解进内存；
 *   原始文件先有界拷贝（[MAX_SOURCE_BYTES]），像素面积超过 [MAX_SOURCE_PIXELS] 直接拒绝。
 */
object CustomCoverPolicy {
    const val FILE_NAME = "cover_custom.webp"
    const val MAX_PX = 512
    const val MAX_BYTES = 300 * 1024
    const val MAX_SOURCE_BYTES = 32L * 1024 * 1024
    const val MAX_SOURCE_PIXELS = 200L * 1000 * 1000
    val QUALITIES = intArrayOf(90, 82, 74, 66, 58, 50, 42, 35)

    data class Crop(val x: Int, val y: Int, val side: Int)

    fun acceptableSource(width: Int, height: Int): Boolean =
        width > 0 && height > 0 && width.toLong() * height <= MAX_SOURCE_PIXELS

    /** 解码降采样倍数：2 的幂，且降采样后短边仍 ≥ [target]（原图本就更小时为 1）。 */
    fun sampleSize(width: Int, height: Int, target: Int = MAX_PX): Int {
        require(width > 0 && height > 0 && target > 0)
        var sample = 1
        val short = minOf(width, height)
        while (short / (sample * 2) >= target) sample *= 2
        return sample
    }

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
