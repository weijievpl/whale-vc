package com.rvc.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.io.File

/**
 * 音色旁边的小图。
 *
 * 应用自己不给音色配图，画的是按名字算出来的声纹记号（[VoiceMark]），内置的、魔搭来的、自己导入的都一样。
 * 只有两种图片会显示：用户在「⋯ → 放一张自己的图片」里亲手放的；导入 .zip 时作者自己放在包里的封面（只在还没有图片时放一次）。
 * 鲸变角色包里夹带的图、旧版下载的内置封面都不显示；文件原样留着，不删。
 */
object RoleAvatar {
    /** 用户亲手放的，或者导入时作者带的那张图片；没有返回 null。 */
    fun find(dir: File?): File? = dir?.let { File(it, CustomCoverPolicy.FILE_NAME) }?.takeIf { it.isFile }

    /** 解码时缩到几分之一：短边不小于 [targetPx] 的前提下能缩多少缩多少，只能是 2 的几次方。 */
    fun sampleSize(width: Int, height: Int, targetPx: Int): Int {
        val side = targetPx.coerceAtLeast(1)
        var sample = 1
        while (minOf(width, height) / (sample * 2) >= side) sample *= 2
        return sample
    }

    /**
     * 按目标尺寸采样解码。
     *
     * 【v0.3.4 修：主线程解码导致滑动卡顿】
     * 旧实现直接 BitmapFactory.decodeFile，两个问题：
     *   ① 解码是重 IO，放在 Composable 的 remember 里 = 主线程解码
     *   ② 没有 inSampleSize —— 用户丢一张 4000×3000 的图进来，
     *      会解出 48MB 的 Bitmap，缩到 52dp 显示，纯浪费且可能 OOM
     * 这里先只读图头拿尺寸，按 2 的幂次降到不小于目标尺寸，再解码。
     */
    fun decodeScaled(f: File, targetPx: Int): android.graphics.Bitmap? {
        return runCatching {
            val opts = android.graphics.BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            android.graphics.BitmapFactory.decodeFile(f.absolutePath, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return@runCatching null
            val real = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sampleSize(opts.outWidth, opts.outHeight, targetPx)
                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            }
            android.graphics.BitmapFactory.decodeFile(f.absolutePath, real)
        }.getOrNull()
    }
}

/**
 * 音色的小图：声纹记号，或者用户自己放的图片。名字旁边都写着，这里不重复朗读。
 * [rim] 只描在图片上，颜色会渐变，只在绘制阶段读。
 */
@Composable
fun RoleAvatarView(
    name: String,
    dir: File?,
    size: Dp = 52.dp,
    corner: Dp = 14.dp,
    revision: Long = 0L,
    rim: State<Color>? = null,
) {
    val shape = RoundedCornerShape(corner)
    val photo = observePhoto(name, dir, revision, size)
    val image = photo.image
    if (image != null) {
        Image(
            bitmap = image,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(shape).then(rim?.let { Modifier.fadingRim(shape, BusHomeGeometry.HERO_COVER_HALO_DP.dp, it) } ?: Modifier),
        )
    } else if (photo.done) {
        VoiceMark(name, Modifier.size(size), shape)
    } else {
        Spacer(Modifier.size(size).clip(shape).background(GlassPalette.voiceMarkBg()))
    }
}

/** 卡片播放键底下垫的那张图片；没放过就是 null。 */
@Composable
internal fun voicePhoto(photo: VoicePhoto, size: Dp): ImageBitmap? = observePhoto("", photo.dir, photo.revision, size).image

/** 找文件、解码都在后台，取过的留在内存里（[RoleCovers]）。换了音色就从头取：上一个音色的图片不会在新名字旁边多留一会儿。 */
@Composable
private fun observePhoto(name: String, dir: File?, revision: Long, size: Dp): CoverLoad<ImageBitmap> {
    val targetPx = with(LocalDensity.current) { size.roundToPx().coerceAtLeast(24) }
    val request = remember(dir, targetPx) { CoverRequest(dir?.absolutePath, targetPx) }
    val load by key(dir?.absolutePath, name) { RoleCovers.observe(request, revision) }
    return load
}
