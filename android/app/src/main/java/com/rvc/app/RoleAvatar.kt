package com.rvc.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import java.io.File

/**
 * 角色头像（v0.3.2）。
 *
 * 用户需求原话：
 *   「在模型那里面就是我们给对应的名字就是贴那个角色的图片或者之类的插图之类的」
 *
 * 取图顺序（全部在模型目录内，用户不用额外操作）：
 *   0. cover_custom.webp                        —— 用户在「我的模型 ⋯ → 更换封面」自选的封面（v0.9.6 PR 3）
 *   1. avatar.png / avatar.jpg / avatar.webp   —— 约定的头像文件名
 *   2. cover.png / cover.jpg                   —— 封面图（做头像时居中裁切）
 *   3. 目录内任意第一张 png/jpg/webp            —— 用户随手丢进去的图
 *   4. 内置角色（目录里有 builtin_voice.json 且记录了 coverUrl）→ 走 CoverImageLoader 显示内置封面
 *   5. 都没有 → 用角色名首字生成渐变色块（不是空白，也不是默认灰）
 *
 * 这样"贴图"的操作对用户来说就是：把图丢进 /sdcard/models/胡桃/ 即可。
 */
object RoleAvatar {
    val EXTS = listOf("png", "jpg", "jpeg", "webp")
    val PREFER = listOf("avatar", "cover", "icon", "portrait")

    /** 在模型目录里找头像文件；找不到返回 null。 */
    fun find(dir: File?): File? {
        if (dir == null || !dir.isDirectory) return null
        // ⓪ 用户自选封面压过包内自带图；「恢复默认封面」只删它。
        File(dir, CustomCoverPolicy.FILE_NAME).takeIf { it.isFile }?.let { return it }
        // ① 优先约定名
        for (name in PREFER) {
            for (ext in EXTS) {
                val f = File(dir, "$name.$ext")
                if (f.isFile) return f
            }
        }
        // ② 目录里任意图片（取修改时间最新的那张，通常是用户刚放的）
        return dir.listFiles { f ->
            f.isFile && EXTS.any { f.name.endsWith(".$it", ignoreCase = true) }
        }?.maxByOrNull { it.lastModified() }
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
            var sample = 1
            var w = opts.outWidth
            var h = opts.outHeight
            while (w / 2 >= targetPx && h / 2 >= targetPx) {
                w /= 2; h /= 2; sample *= 2
            }
            val real = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            }
            android.graphics.BitmapFactory.decodeFile(f.absolutePath, real)
        }.getOrNull()
    }

    /** 由名字算一个稳定的渐变色（同一角色每次打开颜色一致）；色板收口在 GlassPalette，深浅色各一套。 */
    fun gradientOf(name: String): Pair<Color, Color> = GlassPalette.coverGradientFor(name)
}

@Composable
fun RoleAvatarView(
    name: String,
    dir: File?,
    size: Dp = 52.dp,
    corner: Dp = 14.dp,
    revision: Long = 0L,
) = RoleCoverView(
    name = name,
    dir = dir,
    modifier = Modifier.size(size),
    corner = corner,
    revision = revision,
    decodeSize = size,
    initialFontSize = (size.value * 0.42f).sp,
)

/**
 * 角色封面（模型库双列大封面与小头像共用）。尺寸由 [modifier] 决定，[decodeSize] 只用于采样解码。
 */
@Composable
fun RoleCoverView(
    name: String,
    dir: File?,
    modifier: Modifier,
    corner: Dp,
    revision: Long = 0L,
    decodeSize: Dp = 220.dp,
    initialFontSize: androidx.compose.ui.unit.TextUnit = 44.sp,
    /** 本地目录里没有任何封面时，回退到该远程封面（内置模型安装早于封面联动时）。 */
    fallbackCoverUrl: String? = null,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    // 【v0.3.4】文件定位在 remember 里做（只是 stat + listFiles，微秒级），
    // 真正的解码交给 produceState 在 IO 线程执行 —— 主线程零解码。
    // key 带上文件修改时间与目标像素：换图或改尺寸都会重新解码。
    val file = remember(dir?.absolutePath, revision) { RoleAvatar.find(dir) }
    val targetPx = with(LocalDensity.current) {
        decodeSize.roundToPx().coerceAtLeast(24)
    }
    val img by produceState<ImageBitmap?>(
        initialValue = null,
        key1 = listOf(dir?.absolutePath, file?.absolutePath, file?.lastModified() ?: 0L, targetPx, revision, fallbackCoverUrl),
    ) {
        if (file == null) {
            // 本地没有封面：调用方给的远程封面 > 内置关联文件里记录的目录封面（「我的模型」/ 迷你条 / 总线首页共用）。
            val url = fallbackCoverUrl ?: withContext(Dispatchers.IO) { BuiltinVoiceLink.coverUrlOf(dir) }
            value = url?.let { CoverImageLoader.load(context, it, targetPx)?.asImageBitmap() }
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            RoleAvatar.decodeScaled(file, targetPx)?.asImageBitmap()
        }
    }
    val shape = RoundedCornerShape(corner)
    val bmp = img
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = name,
            contentScale = ContentScale.Crop,
            modifier = modifier.clip(shape),
        )
    } else {
        val (a, b) = RoleAvatar.gradientOf(name)
        Box(
            modifier = modifier
                .clip(shape)
                .background(Brush.linearGradient(listOf(a, b))),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = name.take(1).uppercase(),
                fontSize = initialFontSize,
                fontWeight = FontWeight.Bold,
                color = GlassPalette.coverInitialInk(),
            )
        }
    }
}
