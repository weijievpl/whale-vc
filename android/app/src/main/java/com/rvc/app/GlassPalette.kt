package com.rvc.app

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.lerp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * 【v0.4.20a / 磨砂玻璃 UI】设计 tokens。
 *
 * 依据：`RVC Mobile.html` 原型（用户选定 frost 磨砂皮肤）的 CSS 变量逐条
 * 映射到 Compose。dark 主题数值直接取原型 `:root[data-theme="dark"]`。
 *
 * 还原策略（Compose 侧的能力边界，诚实声明）：
 *   · backdrop-filter blur → Compose 无系统级背景模糊（API 31+ 的
 *     RenderEffect 可对自身内容模糊，不能模糊身后内容）。用
 *     "半透明表面色 + 顶部 1px 高光描边 + 大阴影" 三件套模拟磨砂卡片。
 *     极光背景（bgx 三个 blur(56px) 色球）画在最底层，穿过半透明卡片
 *     时视觉上接近磨砂透光。
 *   · 卡片透明度 46%（color-mix 46%）→ surfaceAlpha = 0.46f。
 */
object GlassPalette {

    /** 全局紧凑几何基线；Hero 与轮播可单独放大，普通控件不再各自漂移。 */
    /** One full capsule shape for every interactive control. */
    val PillShape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(percent = 50)

    object Compact {
        const val PageHorizontal = 16
        const val CardPadding = 16
        const val SectionGap = 10
        const val CardRadius = 16
        const val ButtonRadius = 12
        const val ControlRadius = 10
        const val PageTitle = 28
        const val PrimaryButtonHeight = 48
        const val SecondaryButtonHeight = 44
    }

    // ============ 原型 dark 主题 tokens（data-theme=dark） ============
    // 这些是 var 而非固定 dark val：Shell 会观察 ViewModel 的外观 StateFlow，
    // 每次设置变更都会重组后调用 applySkin，令五页使用同一套真实 token。
    // 所有 token 都必须是 Compose Snapshot 状态。旧版只有 skin/themeMode 是
    // state，Bg/Surface/Ink 等仍是普通全局变量；切换主题后父壳虽然重组，
    // 参数未变的子页可能被 Compose 跳过，从而继续保留上一套白色或旧色。
    var Bg: Color by mutableStateOf(Color(0xFF0D0F13))
        private set
    var Surface: Color by mutableStateOf(Color(0xFF15171C))       // --s1
        private set
    var SurfaceAlt: Color by mutableStateOf(Color(0xFF1D2027))    // --s2
        private set
    var Line: Color by mutableStateOf(Color(0x12FFFFFF))          // rgba(255,255,255,.07)
        private set
    var LineStrong: Color by mutableStateOf(Color(0x21FFFFFF))    // rgba(255,255,255,.13)
        private set
    var Ink: Color by mutableStateOf(Color(0xFFF1F2F5))
        private set
    var Ink2: Color by mutableStateOf(Color(0xFFA6A8B2))
        private set
    var Ink3: Color by mutableStateOf(Color(0xFF727580))
        private set
    var Ok: Color by mutableStateOf(Color(0xFF3DDC84))
        private set
    var Warn: Color by mutableStateOf(Color(0xFFFFB020))
        private set
    var Danger: Color by mutableStateOf(Color(0xFFFF4D4F))
        private set
    /** 全 App 唯一主色：主按钮不再随着模型强调色各自变成不同橙色。 */
    var Primary: Color by mutableStateOf(Color(0xFFEC6A4A))
        private set
    var Info: Color by mutableStateOf(Color(0xFF5B7CF0))
        private set

    /** 当前材料皮肤。仅 Settings 修改；所有 Glass* 组件读取它即时换色。 */
    var skin: String by mutableStateOf("frost")
        private set
    var themeMode: String by mutableStateOf("dark")
        private set
    /** 原网页 `--acc`：随当前使用模型在 700ms 内换色。 */
    var Accent: Color by mutableStateOf(Color(0xFFFF5A3C))
        private set

    fun updateAccent(color: Color) {
        Accent = color
    }

    /** 网页原型 MODELS 的强调色序；索引来自真实角色列表。 */
    fun accentForRole(index: Int): Color = listOf(
        Color(0xFFFF5A3C), Color(0xFF5B8CFF), Color(0xFF2FD3A6),
        Color(0xFFD56BFF), Color(0xFFFFB020),
    )[index.mod(5)]

    /**
     * 当前材质展示的强调色。哑光保留模型换色，但向陶土琥珀收敛，避免在棕色
     * 底材上突然跳出高饱和蓝紫；工程和磨砂保持模型原色。
     */
    /** 角色色仅用于 Aurora/封面；所有可操作控件固定使用珊瑚主色。 */
    fun displayAccent(): Color = Primary

    fun applySkin(s: String, mode: String) {
        // 一个主题切换会同时改十余个 token。若逐项写入，每一次写入都可能
        // 触发读到该 token 的组件重组，形成“先白后恢复”的中间帧；网页 CSS
        // 变量是同一次 style 变更落位的，这里用 mutable snapshot 复刻原子语义。
        Snapshot.withMutableSnapshot {
            skin = s
            themeMode = mode
            val light = mode == "light"
            if (light) {
                Bg = Color(0xFFF6F5F8)
                Surface = Color.White
                SurfaceAlt = Color(0xFFEFEFF2)
                Line = Color(0x12000000)
                LineStrong = Color(0x21000000)
                Ink = Color(0xFF121216)
                Ink2 = Color(0xFF686873)
                Ink3 = Color(0xFFA0A0AA)
                Ok = Color(0xFF16A34A)
                Warn = Color(0xFFE69A00)
                Danger = Color(0xFFDC2626)
                Primary = Color(0xFFEC6A4A); Info = Color(0xFF5B7CF0)
            } else {
                // 深色不是纯黑叠纯白：使用带极轻蓝灰的三级中性色，让实时
                // 音频控制台的卡片、控件槽与页面底能够自然分层。
                Bg = Color(0xFF0D0F13)
                Surface = Color(0xFF15171C)
                SurfaceAlt = Color(0xFF1D2027)
                Line = Color(0x12FFFFFF)
                LineStrong = Color(0x21FFFFFF)
                Ink = Color(0xFFF1F2F5)
                Ink2 = Color(0xFFA6A8B2)
                Ink3 = Color(0xFF727580)
                Ok = Color(0xFF3DDC84)
                Warn = Color(0xFFFFB020)
                Danger = Color(0xFFFF4D4F)
                Primary = Color(0xFFEC6A4A); Info = Color(0xFF5B7CF0)
            }
            // 哑光软质不应只是“工程灰换个名字”：采用低饱和陶土/可可色阶，
            // 同时把边线、文字、轨道全部移到同一暖色系，和 frost 明确区分。
            if (s == "clay") {
                if (light) {
                    Bg = Color(0xFFE9DED4); Surface = Color(0xFFF3E9E1); SurfaceAlt = Color(0xFFE1D0C2)
                    Line = Color(0x292E1B12); LineStrong = Color(0x423D271C)
                    Ink = Color(0xFF34241E); Ink2 = Color(0xFF765D50); Ink3 = Color(0xFFAC9182)
                    Ok = Color(0xFF3C8D63); Warn = Color(0xFFC48135); Danger = Color(0xFFC25045)
                    Primary = Color(0xFFC96749); Info = Color(0xFF6279AF)
                } else {
                    Bg = Color(0xFF201713); Surface = Color(0xFF2B201B); SurfaceAlt = Color(0xFF17100E)
                    Line = Color(0x12FFE9DB); LineStrong = Color(0x24FFE9DB)
                    Ink = Color(0xFFF5E7DE); Ink2 = Color(0xFFC5AAA0); Ink3 = Color(0xFF785D54)
                    Ok = Color(0xFF72C494); Warn = Color(0xFFE4A85D); Danger = Color(0xFFFF8879)
                    Primary = Color(0xFFD98655); Info = Color(0xFF8CA4D4)
                }
            }
        }
    }

    /** frost 卡片表面透明度：原型 color-mix(in srgb, var(--s1) 46%, transparent) */
    const val SurfaceAlpha = 0.46f
    /** hero 卡片 36% */
    const val HeroAlpha = 0.36f
    /** 底部导航 50% */
    const val TabsAlpha = 0.50f

    // ============ 圆角体系（原型 border-radius 实测值） ============
    // 普通 `.pn` 是 20px；只有模型轮播 `.mc` 是 26px。旧版把所有卡片
    // 设为 26dp，造成用户反馈的整体过大。
    const val RSm = 10
    /** All interactive controls share a full capsule silhouette. */
    const val RIc = 50
    const val RBtn = 50
    /** Hero / cover cards remain large rounded rectangles, never capsules. */
    const val RHero = 30
    const val RBig = 24

    // ============ 动画曲线（原型 cubic-bezier 提取） ============
    // spring 弹性（按钮按压 .3,1.5,.5,1 族）—— Compose 用 tween 近似 + scale
    const val DurFast = 120          // 按压反馈
    const val DurMid = 250           // 卡片/开关
    const val DurPage = 500          // 页面切换 .2,.8,.2,1
    const val DurRise = 550          // 内容升入 .55s rise
    /** 页面切换曲线 (.2,.8,.2,1) 近似 */
    const val EasePage = 220

    // ============ frost 极光背景（.bgx 三色球 blur56px + 噪点 7%） ============
    // 原型色值：--acc #ff5a3c / #6a5cff / #12c4b0；运行时 acc 跟随当前角色。
    data class Aurora(
        val c1: Color = Accent,
        val c2: Color = Color(0xFF6A5CFF),
        val c3: Color = Color(0xFF12C4B0),
    )

    /** 磨砂卡片表面：半透明 + 顶部高光描边由 GlassCard 画。 */
    fun cardSurface(): Color = when (skin) {
        "eng" -> Surface
        "clay" -> Surface
        else -> Surface.copy(alpha = SurfaceAlpha)
    }

    fun heroSurface(): Color = when (skin) {
        "eng" -> Surface
        "clay" -> Surface
        else -> Surface.copy(alpha = HeroAlpha)
    }

    /**
     * 极光背景画笔：三个大半径径向渐变叠在 Bg 上。
     * 原型用 blur(56px) 的实色圆；Compose 用 radial gradient 中心到透明
     * 近似（无 blur pass，但视觉等效）。
     */
    fun auroraBrush(a: Aurora = Aurora()): Brush = Brush.radialGradient(
        colors = listOf(a.c1.copy(alpha = 0.55f), Color.Transparent),
        center = Offset(0f, -40f),
        radius = 620f,
        tileMode = TileMode.Decal,
    )

    fun auroraBrush2(a: Aurora = Aurora()): Brush = Brush.radialGradient(
        colors = listOf(a.c2.copy(alpha = 0.42f), Color.Transparent),
        center = Offset(1000f, 700f),
        radius = 560f,
        tileMode = TileMode.Decal,
    )

    fun auroraBrush3(a: Aurora = Aurora()): Brush = Brush.radialGradient(
        colors = listOf(a.c3.copy(alpha = 0.38f), Color.Transparent),
        center = Offset(380f, 2400f),
        radius = 520f,
        tileMode = TileMode.Decal,
    )

    /** 卡片边框：原型 color-mix(ink 12%) → LineStrong */
    val cardBorder: Color = LineStrong

    /** 顶部内描边高光：rgba(255,255,255,.14) */
    val topGloss: Color = Color(0x24FFFFFF)
    val OverlayBlack80: Color = Color(0xCC000000)
    val White72: Color = Color(0xB8FFFFFF)
    val ClayPreviewLight: Color = Color(0xFF5A3526)
    val ClayPreviewDark: Color = Color(0xFF21130E)
    val ClayShadow: Color = Color(0x80301008)
    /** frost 网页规则 --gt：深色磨砂表面的烟熏底。 */
    val FrostSmoke: Color = Color(0x5708080C)
    /** Hero 允许更深的烟熏以保证实时波形/主操作的对比，不靠额外外阴影。 */
    val FrostHeroSmoke: Color = Color(0x6808080C)
    /** 浅色 frost 不是纯白实体卡：用低透明白雾把模糊背景收敛到可读对比。 */
    val FrostLightVeil: Color = Color(0x66FFFFFF)
    /** 浅色 frost 的网页 --gb/--gbt 高光边；避免沿用深色的黑色分隔线。 */
    val FrostLightRim: Color = Color(0xB3FFFFFF)
    val FrostDarkSheenTop: Color = Color(0x24FFFFFF)
    val FrostDarkSheenBottom: Color = Color(0x08FFFFFF)
    val FrostLightSheenTop: Color = Color(0x52FFFFFF)
    val FrostLightSheenBottom: Color = Color(0x12FFFFFF)

    fun frostRim(): Color = if (themeMode == "light") FrostLightRim else cardBorder
    fun frostSheenTop(): Color = if (themeMode == "light") FrostLightSheenTop else FrostDarkSheenTop
    fun frostSheenBottom(): Color = if (themeMode == "light") FrostLightSheenBottom else FrostDarkSheenBottom
    /** Level 1：普通控制不画 rim、不模糊整块背景，只给足够的可读性底色。 */
    fun frostControlSurface(): Color = if (themeMode == "light") Color(0x73FFFFFF) else Color(0x2EFFFFFF)

    /** v208：底栏选中矩形的表面 token；几何由全局 Geometry 固定。 */
    fun bottomNavIndicatorSurface(): Color = when (skin) {
        "clay" -> if (themeMode == "light") glassInsetShade() else Color.White.copy(alpha = .06f)
        "eng" -> if (themeMode == "light") SurfaceAlt else Color.White.copy(alpha = .08f)
        else -> if (themeMode == "light") Color.White.copy(alpha = .75f) else Primary.copy(alpha = .18f)
    }

    /** 仅颜色随材质变化，三种皮肤都画同一条 1dp 轮廓。 */
    fun bottomNavIndicatorRim(): Color = when (skin) {
        "clay" -> Color.Transparent
        "eng" -> LineStrong
        else -> Primary.copy(alpha = if (themeMode == "light") .30f else .40f)
    }

    fun bottomNavSelectedTint(): Color = Primary

    /** 设置页所有“已选中”控件共用克制的强调面，而不是粗橙描边。 */
    fun selectionSurface(): Color = lerp(
        Surface,
        displayAccent(),
        if (themeMode == "light") .10f else .15f,
    )

    fun selectionRim(): Color = displayAccent().copy(alpha = if (themeMode == "light") .48f else .58f)

    /** Switch 轨道以二级表面为基底，避免深色里整块高饱和强调色。 */
    /** 玻璃卡内的文字层级：浅色满足彩色背景上的可读对比，深色保持柔和亮度。 */
    fun glassInkPrimary(): Color = if (themeMode == "light") Color(0xFF14161F) else Color(0xFFF1F2F5)
    fun glassInkSecondary(): Color = if (themeMode == "light") Color(0xC74A5068) else Color.White.copy(alpha = .70f)

    /** V3 inset shade avoids hard-coded colors in drawing code. */
    fun shadowIndigo(): Color = Color(0xFF2B2F6B)
    fun switchThumb(): Color = if (themeMode == "light") Color.White else Color(0xFFE8E8EE)

    fun glassInsetShade(): Color = if (themeMode == "light") Color(0x0F20284A) else Color.White.copy(alpha = .035f)
    fun glassInsetTopShade(): Color = Color(0x1420284A)

    /** V3 selected glass is a clean white surface with a coral precision rim. */
    fun selectedGlassFill(): Color = if (themeMode == "light") Color.White.copy(alpha = .72f)
        else Primary.copy(alpha = .18f)
    fun selectedGlassRim(): Color = if (themeMode == "light") Primary else Primary.copy(alpha = .85f)
    fun selectedGlassText(): Color = if (themeMode == "light") glassInkPrimary() else Color.White

    fun switchTrack(on: Boolean): Color = when {
        // 关闭态必须显式偏浅，不能再让深色拇指/暗轨道反过来像“已开启”。
        !on -> if (themeMode == "light") Color(0xFFD9D9E0) else Color(0xFF3A3D46)
        skin == "clay" -> Primary
        else -> Primary
    }

    /** 深浅主题均可读的滑块拇指；避免深色下纯白大圆点。 */
    fun sliderThumb(): Color = Color.White
}

/** 主题内可换 acc 色（跟随当前角色），默认胡桃橙。 */
data class GlassTheme(val accent: Color = Color(0xFFFF5A3C))

val LocalGlassTheme = staticCompositionLocalOf { GlassTheme() }

/** 设置页“减弱动效”的组合局部状态，供极光、轮播等持续动效统一读取。 */
val LocalGlassReduceMotion = staticCompositionLocalOf { false }
