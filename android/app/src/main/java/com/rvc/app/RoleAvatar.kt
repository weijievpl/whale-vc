package com.rvc.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text
import java.io.File

/**
 * 角色头像（v0.3.2）。
 *
 * 用户需求原话：
 *   「在模型那里面就是我们给对应的名字就是贴那个角色的图片或者之类的插图之类的」
 *
 * 取图顺序（全部在模型目录内，用户不用额外操作）：
 *   1. avatar.png / avatar.jpg / avatar.webp   —— 约定的头像文件名
 *   2. cover.png / cover.jpg                   —— 封面图（做头像时居中裁切）
 *   3. 目录内任意第一张 png/jpg/webp            —— 用户随手丢进去的图
 *   4. 都没有 → 用角色名首字生成渐变色块（不是空白，也不是默认灰）
 *
 * 这样"贴图"的操作对用户来说就是：把图丢进 /sdcard/models/胡桃/ 即可。
 */
object RoleAvatar {
    private val EXTS = listOf("png", "jpg", "jpeg", "webp")
    private val PREFER = listOf("avatar", "cover", "icon", "portrait")

    /** 在模型目录里找头像文件；找不到返回 null。 */
    fun find(dir: File?): File? {
        if (dir == null || !dir.isDirectory) return null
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

    /** 由名字算一个稳定的渐变色（同一角色每次打开颜色一致）。 */
    fun gradientOf(name: String): Pair<Color, Color> {
        val palette = listOf(
            0xFFFF6B6B to 0xFFFFA36C,   // 珊瑚
            0xFF4FACFE to 0xFF00F2FE,   // 冰蓝
            0xFF43E97B to 0xFF38F9D7,   // 青绿
            0xFFFA709A to 0xFFFEE140,   // 蜜桃
            0xFFA18CD1 to 0xFFFBC2EB,   // 紫粉
            0xFF30CFD0 to 0xFF330867,   // 深海
            0xFFFF9A9E to 0xFFFECFEF,   // 樱粉
        )
        val h = (name.hashCode() and 0x7fffffff)
        val p = palette[h % palette.size]
        return Color(p.first) to Color(p.second)
    }
}

@Composable
fun RoleAvatarView(
    name: String,
    dir: File?,
    size: Dp = 52.dp,
    corner: Dp = 14.dp,
) {
    val img = remember(dir?.absolutePath, dir?.lastModified()) {
        runCatching {
            val f = RoleAvatar.find(dir) ?: return@runCatching null
            android.graphics.BitmapFactory.decodeFile(f.absolutePath)?.asImageBitmap()
        }.getOrNull()
    }
    val shape = RoundedCornerShape(corner)
    if (img != null) {
        Image(
            bitmap = img,
            contentDescription = name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(shape),
        )
    } else {
        val (a, b) = RoleAvatar.gradientOf(name)
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .background(Brush.linearGradient(listOf(a, b))),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = name.take(1).uppercase(),
                fontSize = (size.value * 0.42f).sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
        }
    }
}
