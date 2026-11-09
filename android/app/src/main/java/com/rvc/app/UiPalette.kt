package com.rvc.app

import androidx.compose.ui.graphics.Color

/**
 * 统一配色与状态语义（v0.3.2）。
 *
 * 用户需求原话：
 *   「什么颜色之类的，你看之前我发给你那个截图吗？
 *     他在未授权的时候是红色，然后授权的时候是绿色 root 之后」
 *
 * 设计原则：
 *   1. **颜色只表达状态，不表达装饰** —— 红=不可用/危险，绿=已就绪，
 *      黄=进行中/降级，灰=未启用。任何页面看到同一个状态必须是同一个颜色。
 *   2. **root 是前置条件，必须一眼可见** —— 没 root 时整个注入链是废的，
 *      所以未授权用醒目的红，已授权用绿，并且在总线页顶部常驻一条横条。
 *   3. 不硬编码到各处 —— 全部收在这一处，改一次全局生效。
 */
object UiPalette {

    // ---------- 语义色 ----------
    /** 已授权 / 运行中 / 就绪 */
    val Ok = Color(0xFF34C759)
    /** 未授权 / 失败 / 危险 */
    val Danger = Color(0xFFFF3B30)
    /** 进行中 / 部分可用 / 需要留意 */
    val Warn = Color(0xFFFF9500)
    /** 未启用 / 未配置（中性） */
    val Idle = Color(0xFF8E8E93)
    /** 强调色（信息、可点击） */
    val Accent = Color(0xFF0A84FF)

    /** 分隔线（列表行之间，要与 Miuix 的暗/亮背景都兼容，所以用低透明度中性色） */
    val Divider = Color(0x148E8E93)

    /** 状态底色（浅色背景上的柔和提示条） */
    val OkBg = Color(0x1A34C759)
    val DangerBg = Color(0x1AFF3B30)
    val WarnBg = Color(0x1AFF9500)
    val AccentBg = Color(0x140A84FF)
    /** 未启用态铺底（比纯背景略深一点点，让卡片仍有"可点"的存在感） */
    val IdleBg = Color(0x0F8E8E93)
    /** 主文字色（与 Miuix 主题正文一致；用于需要显式着色的按钮标题） */
    val OnSurface = Color(0xFF1C1C1E)

    /** root 状态 → 颜色。null=检测中（灰）。 */
    fun rootColor(rootType: String?): Color = when {
        rootType == null -> Idle
        rootType == "none" || rootType.isBlank() -> Danger
        else -> Ok          // magisk / ksu / su 都算已授权
    }

    fun rootLabel(rootType: String?): String = when (rootType) {
        null -> "检测中…"
        "none" -> "未授权"
        "ksu" -> "KernelSU"
        "magisk" -> "Magisk"
        "" -> "未授权"
        else -> rootType
    }

    fun rootHint(rootType: String?): String = when {
        rootType == null -> "正在检查 root 权限"
        rootType == "none" || rootType.isBlank() ->
            "注入通道需要 root。请在 KernelSU / Magisk 里给本应用授权后重新打开"
        else -> "已获得 root，注入通道可用"
    }

    /** 布尔状态 → 颜色。 */
    fun onOff(on: Boolean): Color = if (on) Ok else Idle
}
