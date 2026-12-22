package com.rvc.app

import androidx.compose.ui.graphics.toArgb
import com.rvc.app.ui.design.WhaleDynamicPalettePolicy

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.SolidColor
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
    // 每次设置变更都会重组后调用 applyTheme，令五页使用同一套真实 token。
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
    var Primary: Color by mutableStateOf(Color(ThemeAccentResolver.SEA_DARK_PRIMARY_ARGB))
        private set
    var Info: Color by mutableStateOf(Color(0xFF5B7CF0))
        private set

    /** 当前材料皮肤。所有 Glass* 组件读取它即时换色。 */
    var skin: String by mutableStateOf("frost")
        private set
    var themeMode: String by mutableStateOf("dark")
        private set
    /** 主色上的文字/图标色：由 [ThemeAccentResolver] 按对比度推导，主色本身永不被改写。 */
    var OnPrimary: Color by mutableStateOf(Color(0xFFFFFFFF))
        private set
    /** 原网页 `--acc`：角色封面/极光色，随当前模型 700ms 过渡；只给封面与极光，绝不进入 Primary。 */
    var CoverAccent: Color by mutableStateOf(Color(0xFFFF5A3C))
        private set

    /** 仅由 Shell 在 SideEffect 中写入（角色过渡动画），不影响任何可操作控件的主色。 */
    fun updateCoverAccent(color: Color) {
        CoverAccent = color
    }

    /** 网页原型 MODELS 的强调色序；索引来自真实角色列表。 */
    fun accentForRole(index: Int): Color = listOf(
        Color(0xFFFF5A3C), Color(0xFF5B8CFF), Color(0xFF2FD3A6),
        Color(0xFFD56BFF), Color(0xFFFFB020),
    )[index.mod(5)]

    /** 角色色只给封面与背景。操作色始终按设置和当前主题解析。 */
    fun displayAccent(): Color = Primary

    /** Primary remains the user's exact swatch. Small text gets a separate, contrast-tested ink. */
    var PrimaryInk: Color by mutableStateOf(Ink)
        private set
    private var seaDefault by mutableStateOf(false)
    val ActionTop: Color get() = if (!seaDefault) Primary else if (isLight()) Color(0xFF285DEA) else Color(0xFF96E3FF)
    val ActionBottom: Color get() = if (!seaDefault) Primary else if (isLight()) Color(0xFF084CD0) else Color(0xFF87B7FF)
    val ActionInk: Color get() = if (!seaDefault) OnPrimary else if (isLight()) Color.White else Color(0xFF081F43)
    val HeroBase: Color get() = if (skin != "frost") Surface else if (isLight()) Color(0xFFE8F4FF) else Color(0xFF142C53)
    val HeroArc: Color get() = if (skin != "frost") SurfaceAlt else if (isLight()) Color(0xFFB2E2FF) else Color(0xFF11549A)
    val HeroLake: Color get() = if (skin != "frost") SurfaceAlt else if (isLight()) Color(0xFFDDDFFF) else Color(0xFF332B70)
    val WaveInput: Color get() = if (isLight()) Color(0xFF078D98) else Color(0xFF3FE7B2)
    val WaveOutput: Color get() = if (isLight()) Color(0xFF1859FF) else Color(0xFF5BDCFF)
    val WaveEnd: Color get() = if (isLight()) Color(0xFF744AF6) else Color(0xFFBC97FF)
    val SkyTop: Color get() = if (isLight()) Color(0xFFDFF6FF) else Color(0xFF174073)
    val GlassEdge: Color get() = Color.White.copy(alpha = if (isLight()) .76f else .24f)
    val ArtShadow: Color get() = if (isLight()) Color(0x39254998) else Color(0x7703132B)
    // A swatch records a single explicit sRGB value. The adaptive default lives in the resolver.
    fun buttonSwatches(): List<Color> = listOf(
        Color(ThemeAccentResolver.DEFAULT_PRIMARY_ARGB), accentForRole(0), accentForRole(2),
        accentForRole(3), accentForRole(4), ThemeSwatchRose,
    )
    fun swatchInk(color: Color): Color = Color(SeaLegibility.onFill(color.toArgb()))
    val CalmSurface: Color get() = Color(WhaleDynamicPalettePolicy.blendArgb(Surface.toArgb(), Primary.toArgb(), .12f))
    val ErrorSurface: Color get() = lerp(Surface, Danger, .07f)
    val ReadySurface: Color get() = lerp(Surface, Ok, .09f)
    val ButtonAlertInk: Color get() = Color(SeaLegibility.onFill(Danger.toArgb()))

    /** Static art is separate from semantic status colors and custom role photos. */
    fun sculptureColors(index: Int): Pair<Color, Color> {
        val light = isLight()
        return when (index) {
            1 -> if (light) Color(0xFFF6EEFF) to Color(0xFFC6BBFF) else Color(0xFF423478) to Color(0xFF6C4195)
            2 -> if (light) Color(0xFFFFF2E4) to Color(0xFFFFC2AC) else Color(0xFF63364A) to Color(0xFF905036)
            3 -> if (light) Color(0xFFFFF1F4) to Color(0xFFFFBDD4) else Color(0xFF6E305B) to Color(0xFF903D6A)
            4 -> if (light) Color(0xFFDDFAFF) to Color(0xFFB5BCFA) else Color(0xFF1A566C) to Color(0xFF2D3D90)
            5 -> if (light) Color(0xFFEEFFF6) to Color(0xFFA8EADF) else Color(0xFF144F5F) to Color(0xFF126775)
            else -> if (light) SkyTop to Color(0xFFB5CEFF) else SkyTop to Color(0xFF403989)
        }
    }

    fun sky(day: Boolean) = if (day) Color(0xFF81D0FD) to Color(0xFFE8EEFF)
        else Color(0xFF162047) to Color(0xFF625CD5)
    fun ocean(day: Boolean) = if (day) Color(0xFF4070EC) else Color(0xFF2438A0)
    fun sun(day: Boolean) = if (day) Color(0xFFFFF2B7) else Color(0xFFFDFAFF)


    /**
     * 主题唯一写入口（PR-D2a）：只由 GlassAppShell 在子页面读取 token 之前调用一次。
     * 皮肤底色、深浅与强调色在同一个快照里落位，不存在“先重置成珊瑚再改回”的中间帧。
     */
    fun applyTheme(s: String, mode: String, accent: ThemeAccentTokens) {
        // 一个主题切换会同时改十余个 token。若逐项写入，每一次写入都可能
        // 触发读到该 token 的组件重组，形成“先白后恢复”的中间帧；网页 CSS
        // 变量是同一次 style 变更落位的，这里用 mutable snapshot 复刻原子语义。
        Snapshot.withMutableSnapshot {
            skin = s
            themeMode = mode
            val light = mode == "light"
            if (light) {
                Bg = Color(0xFFEEF3FA)
                Surface = Color.White
                SurfaceAlt = Color(0xFFEAEFF8)
                Line = Color(0x16162038)
                LineStrong = Color(0x28162038)
                Ink = Color(0xFF111521)
                Ink2 = Color(0xFF475066)
                Ink3 = Color(0xFF636D82)
                Ok = Color(0xFF15803D)
                Warn = Color(0xFFB45309)
                Danger = Color(0xFFDC2626)
                Info = Color(0xFF4F6CE0)
            } else {
                Bg = Color(0xFF0A0D16)
                Surface = Color(0xFF141824)
                SurfaceAlt = Color(0xFF1C2232)
                Line = Color(0x14FFFFFF)
                LineStrong = Color(0x26FFFFFF)
                Ink = Color(0xFFF3F5FA)
                Ink2 = Color(0xFFAAB0C0)
                Ink3 = Color(0xFF7D8599)
                Ok = Color(0xFF3DDC84)
                Warn = Color(0xFFFFB020)
                Danger = Color(0xFFFF4D4F)
                Info = Color(0xFF5B7CF0)
            }
            if (s == "frost" && light) {
                // 液态玻璃浅色：暖雾白底，与多彩雾面背景、状态栏 / 底栏渐隐同色，不出色带。
                Bg = Color(FrostFogTokens.LIGHT_BASE_ARGB)
            }
            if (s == "eng") {
                if (light) {
                    Bg = Color(0xFFEEEFF4); Surface = Color(0xFFFFFFFF); SurfaceAlt = Color(0xFFE5E7F0)
                    Line = Color(0x18141A29); LineStrong = Color(0x2E141A29)
                    Ink = Color(0xFF11131A); Ink2 = Color(0xFF434A5C); Ink3 = Color(0xFF60677A)
                } else {
                    Bg = Color(0xFF0A0C10); Surface = Color(0xFF13161E); SurfaceAlt = Color(0xFF1C202B)
                    Line = Color(0x16FFFFFF); LineStrong = Color(0x2AFFFFFF)
                    Ink = Color(0xFFF2F4F8); Ink2 = Color(0xFFA4AAB8); Ink3 = Color(0xFF777E90)
                }
            }
            if (s == "clay") {
                if (light) {
                    Bg = Color(0xFFE8DDD2); Surface = Color(0xFFF4EBE3); SurfaceAlt = Color(0xFFDFCEBF)
                    Line = Color(0x223B2418); LineStrong = Color(0x3843281A)
                    Ink = Color(0xFF2B1D18); Ink2 = Color(0xFF5D463B); Ink3 = Color(0xFF7B6357)
                    Ok = Color(0xFF2F7A53); Warn = Color(0xFFA8651E); Danger = Color(0xFFC25045)
                    Info = Color(0xFF5269A0)
                } else {
                    Bg = Color(0xFF1C1410); Surface = Color(0xFF2B201A); SurfaceAlt = Color(0xFF140E0B)
                    Line = Color(0x1AFFE8DA); LineStrong = Color(0x30FFE8DA)
                    Ink = Color(0xFFF6EAE1); Ink2 = Color(0xFFD0B6AA); Ink3 = Color(0xFF9C8175)
                    Ok = Color(0xFF72C494); Warn = Color(0xFFE4A85D); Danger = Color(0xFFFF8879)
                    Info = Color(0xFF8CA4D4)
                }
            }
            if (s == "frost") {
                Surface = if (light) Color.White else Color(0xFF12223A)
                SurfaceAlt = if (light) Color(0xFFEAF0F8) else Color(0xFF1C304C)
                Ink = if (light) Color(0xFF101F39) else Color(0xFFF4F8FF)
                Ink2 = if (light) Color(0xFF354766) else Color(0xFFD9E6FF)
                Ink3 = if (light) Color(0xFF516381) else Color(0xFFB3C5E1)
                Line = if (light) Color(0xFFDCE5F0) else Color(0xFF2C4363)
                LineStrong = if (light) Color(0xFFDCE5F2) else Color(0xFF334D6E)
                Danger = if (light) Color(0xFF9B2539) else Color(0xFFFFB7C1)
                Ok = if (light) Color(0xFF00624C) else Color(0xFF82F6D2)
                Bg = if (light) Color(0xFFF1F5FB) else Color(0xFF081425)
            }
            Primary = Color(accent.primary)
            OnPrimary = Color(accent.onPrimary)
            seaDefault = s != "clay" && accent.source == ThemeAccentTokens.Source.SKIN_DEFAULT
            // Compute once per theme, never in the meter draw path.
            val backgrounds = intArrayOf(Bg.toArgb(), Surface.toArgb(), SurfaceAlt.toArgb(), HeroBase.toArgb())
            val baseInk = Ink.toArgb()
            fun readable(color: Color) = Color(SeaLegibility.onCards(color.toArgb(), baseInk, backgrounds))
            PrimaryInk = readable(Primary)
            Ink3 = readable(Ink3)
            Ink2 = readable(Ink2)
            Danger = readable(Danger)
            Ok = readable(Ok)
            Warn = readable(Warn)
            Info = readable(Info)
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
    const val RHero = 28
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
        val c1: Color = CoverAccent,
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

    /** 卡片边框：原型 color-mix(ink 12%) → LineStrong（必须动态读取，否则切浅色会滞留深色白边） */
    val cardBorder: Color get() = LineStrong

    /** 顶部内描边高光：rgba(255,255,255,.14) */
    val topGloss: Color = Color(0x24FFFFFF)
    val OverlayBlack80: Color = Color(0xCC000000)
    val White72: Color = Color(0xB8FFFFFF)
    val ClayPreviewLight: Color = Color(0xFF5A3526)
    val ClayPreviewDark: Color = Color(0xFF21130E)
    val ClayShadow: Color = Color(0x80301008)
    /** frost 网页规则 --gt：深色磨砂玻璃的通透烟熏底（允许极光柔和透色）。 */
    val FrostSmoke: Color = Color(0x68121724)
    /** Hero 与底栏采用稍稳的烟熏玻璃，保证波形与按钮高可读同时保留玻璃通透感。 */
    val FrostHeroSmoke: Color = Color(0x82131927)
    val FrostBarSmoke: Color = Color(0x9C141A28)
    /** 浅色 frost 不是纯白实体卡：用足够清晰的柔白雾保证文字对比。 */
    val FrostLightVeil: Color = Color(0x9EFFFFFF)
    /** 浅色 frost 的高光玻璃边；避免沿用深色的黑色分隔线。 */
    val FrostLightRim: Color = Color(0xE8FFFFFF)
    val FrostDarkSheenTop: Color = Color(0x2EFFFFFF)
    val FrostDarkSheenBottom: Color = Color(0x0AFFFFFF)
    val FrostLightSheenTop: Color = Color(0x70FFFFFF)
    val FrostLightSheenBottom: Color = Color(0x1EFFFFFF)

    /** 灵动岛悬浮工作台语义色（收敛全部岛内硬编码色） */
    val IslandDarkTop: Color = Color(0xFA1B1F2A)
    val IslandDarkMid: Color = Color(0xF7141720)
    val IslandDarkBottom: Color = Color(0xF80F121A)
    val IslandLightTop: Color = Color(0xFAFFFFFF)
    val IslandLightMid: Color = Color(0xF5F7F9FD)
    val IslandLightBottom: Color = Color(0xF5F0F3F9)
    val IslandCollapsedBg: Color = Color(0xF50E1015)
    val ThemeSwatchRose: Color = Color(0xFFE84C88)
    val IslandConsoleText: Color = Color(0xFFF4F6FA)
    val IslandConsolePillBg: Color = Color(0x1EFFFFFF)
    val IslandConsolePillBorder: Color = Color(0x2EFFFFFF)
    val IslandDotBypass: Color = Color(0xFFFFA43A)
    val IslandDotLive: Color = Color(0xFF58D68D)

    fun frostRim(): Color = if (themeMode == "light") FrostLightRim else Color(0x3DFFFFFF)
    fun frostHeroRim(): Color = if (themeMode == "light") Color(0xF5FFFFFF) else Color(0x4DFFFFFF)
    fun frostOuterOutline(): Color = if (themeMode == "light") Color(0x1618223C) else Color(0x22FFFFFF)
    fun frostSheenTop(): Color = if (themeMode == "light") FrostLightSheenTop else FrostDarkSheenTop
    fun frostSheenBottom(): Color = if (themeMode == "light") FrostLightSheenBottom else FrostDarkSheenBottom
    /** Level 1：普通控制不画 rim、不模糊整块背景，只给足够的可读性底色。 */
    fun frostControlSurface(): Color = if (themeMode == "light") Color(0x88FFFFFF) else Color(0x26FFFFFF)

    /** 语义柔底与细边 token：用于状态卡、链路节点徽标与微标签。 */
    fun okSoft(): Color = Ok.copy(alpha = if (themeMode == "light") .11f else .16f)
    fun okRim(): Color = Ok.copy(alpha = if (themeMode == "light") .36f else .46f)
    fun warnSoft(): Color = Warn.copy(alpha = if (themeMode == "light") .12f else .16f)
    fun warnRim(): Color = Warn.copy(alpha = if (themeMode == "light") .38f else .48f)
    fun dangerSoft(): Color = Danger.copy(alpha = if (themeMode == "light") .11f else .17f)
    fun dangerRim(): Color = Danger.copy(alpha = if (themeMode == "light") .40f else .52f)
    fun primarySoft(): Color = Primary.copy(alpha = if (themeMode == "light") .12f else .16f)
    fun primaryRim(): Color = Primary.copy(alpha = if (themeMode == "light") .38f else .48f)

    /** 内凹仪器槽（WaveScope / DSP 曲线 / 参数微芯片 / 延迟时间轴） */
    fun wellBackground(): Color = when {
        skin == "clay" && themeMode == "light" -> Color(0xFFE0D1C4)
        skin == "clay" -> Color(0xFF16100D)
        skin == "eng" && themeMode == "light" -> Color(0xFFF0F1F5)
        skin == "eng" -> Color(0xFF0E1016)
        themeMode == "light" -> Color(0x1218223C)
        else -> Color(0x66080A10)
    }

    fun wellBorder(): Color = when {
        skin == "clay" && themeMode == "light" -> Color(0x243B2318)
        skin == "clay" -> Color(0x1FFFE8DA)
        themeMode == "light" -> Color(0x1818223C)
        else -> Color(0x1CFFFFFF)
    }

    fun wellTopShade(): Color = if (themeMode == "light") Color(0x161B2340) else Color(0x52000000)

    /** Hero 启停主按钮的双态高对比渐变 token */
    fun heroStartTop(): Color = ActionTop
    fun heroStartBottom(): Color = ActionBottom
    fun heroStopTop(): Color = ActionTop
    fun heroStopBottom(): Color = ActionBottom
    fun heroStopRim(): Color = if (themeMode == "light") Color(0x2EFFFFFF) else Primary.copy(alpha = .58f)

    /** 三材质独立圆角语言：工程采用精密仪器收紧圆角，磨砂与哑光保留柔和圆润 */
    fun heroRadius(): Int = if (skin == "eng") 18 else RHero
    fun cardRadius(): Int = if (skin == "eng") 14 else RBig
    fun wellRadius(): Int = if (skin == "eng") 10 else 16

    /** 浮起胶囊底色（WaveScope 待命胶囊、角色区圆形箭头等），杜绝冷白色渗入暖陶土 */
    fun pillFloatingSurface(): Color = when {
        skin == "clay" && themeMode == "light" -> Color(0xFFFAF3EC)
        skin == "clay" -> Color(0xFF342620)
        skin == "eng" && themeMode == "light" -> Color.White
        skin == "eng" -> Color(0xFF1E222C)
        themeMode == "light" -> Color.White.copy(alpha = .82f)
        else -> Color(0xCC181C26)
    }

    /** 哑光软质顶边暖陶高光倒角 */
    fun clayBevelTop(): Color = if (themeMode == "light") Color(0xCCFFFBF6) else Color(0x24FFE8DA)
    fun clayBevelBottom(): Color = if (themeMode == "light") Color(0x1E462718) else Color(0x40090504)

    /** v208：底栏选中矩形的表面 token；几何由全局 Geometry 固定。 */
    fun bottomNavIndicatorSurface(): Color = when (skin) {
        "clay" -> if (themeMode == "light") Color(0xFFDFCEBF) else Color(0xFF3A2B24)
        "eng" -> if (themeMode == "light") Color(0xFFE9EBF2) else Color(0xFF1E232F)
        else -> if (themeMode == "light") Color.White.copy(alpha = .86f) else Primary.copy(alpha = .22f)
    }

    /** 仅颜色随材质变化，三种皮肤都画同一条 1dp 轮廓。 */
    fun bottomNavIndicatorRim(): Color = when (skin) {
        "clay" -> Primary.copy(alpha = if (themeMode == "light") .32f else .44f)
        "eng" -> Primary.copy(alpha = if (themeMode == "light") .42f else .55f)
        else -> Primary.copy(alpha = if (themeMode == "light") .34f else .46f)
    }

    fun bottomNavSelectedTint(): Color = PrimaryInk

    /** 底栏「总线」运行点的描边：与底栏底色拉开一圈，浅色白边、深色取页面底色。 */
    fun bottomNavDotRim(): Color = if (themeMode == "light") Color.White else Bg

    /** 设置页所有“已选中”控件共用克制的强调面，而不是粗橙描边。 */
    fun selectionSurface(): Color = lerp(
        Surface,
        displayAccent(),
        if (themeMode == "light") .10f else .15f,
    )

    fun selectionRim(): Color = displayAccent().copy(alpha = if (themeMode == "light") .48f else .58f)

    /** 玻璃卡内的文字层级：浅色满足彩色背景上的可读对比，深色保持柔和亮度。 */
    fun glassInkPrimary(): Color = if (themeMode == "light") Ink else Color(0xFFF1F2F5)
    fun glassInkSecondary(): Color = if (themeMode == "light") Ink2 else Color.White.copy(alpha = .70f)

    /** V3 inset shade avoids hard-coded colors in drawing code. */
    fun shadowIndigo(): Color = Color(0xFF2B2F6B)
    fun switchThumb(): Color = when {
        skin == "clay" && themeMode == "light" -> Color(0xFFFFFBF7)
        skin == "clay" -> Color(0xFFF4E6DC)
        themeMode == "light" -> Color.White
        else -> Color(0xFFF3F4F8)
    }

    fun glassInsetShade(): Color = if (themeMode == "light") Color(0x0F20284A) else Color.White.copy(alpha = .045f)
    fun glassInsetTopShade(): Color = Color(0x1420284A)

    /** 选中态填充：按三种材质独立调色，哑光绝不出现刺眼冷白。 */
    fun selectedGlassFill(): Color = when {
        skin == "clay" && themeMode == "light" -> Color(0xFFFAF3EC)
        skin == "clay" -> Color(0xFF3A2A22)
        skin == "eng" && themeMode == "light" -> Color.White
        skin == "eng" -> Color(0xFF1E2330)
        themeMode == "light" -> Color.White.copy(alpha = .82f)
        else -> Primary.copy(alpha = .20f)
    }
    fun selectedGlassRim(): Color = if (themeMode == "light") Primary else Primary.copy(alpha = .85f)
    fun selectedGlassText(): Color = if (themeMode == "light") Ink else Color.White

    fun switchTrack(on: Boolean): Color = when {
        !on && skin == "clay" -> if (themeMode == "light") Color(0xFFD5C3B4) else Color(0xFF3C2D26)
        !on -> if (themeMode == "light") Color(0xFFD4D7E2) else Color(0xFF323642)
        else -> Primary
    }

    /** 深浅主题均可读的滑块拇指；哑光同步暖象牙色。 */
    fun sliderThumb(): Color = when {
        skin == "clay" && themeMode == "light" -> Color(0xFFFFFBF7)
        skin == "clay" -> Color(0xFFF4E6DC)
        themeMode == "light" -> Color.White
        else -> Color(0xFFF5F6FA)
    }

    /** 次级/默认玻璃胶囊按钮语义色 */
    fun actionButtonFill(): Color = if (themeMode != "light") Color(0xCC242731) else Color(0xDDF7F8FC)
    fun actionButtonInk(): Color = if (themeMode != "light") Color(0xFFF2F4FA) else Color(0xFF252A35)
    fun actionButtonStroke(): Color = if (themeMode != "light") Color(0x66FFFFFF) else Color(0x55343A48)

    /** Frost 磨砂中段透光色与内凹槽底高光 */
    fun frostFillMid(fillTop: Float, fillBottom: Float): Color =
        if (themeMode == "light") Color(0xFFF6FAFF).copy(alpha = (fillTop + fillBottom) * .5f)
        else Color(0xFF9CB4FF).copy(alpha = .035f)

    fun wellBottomHighlight(): Color = when {
        skin == "clay" && themeMode == "light" -> Color(0x88FFFBF6)
        skin == "clay" -> Color(0x18FFE8DA)
        themeMode == "light" -> Color.White.copy(alpha = .58f)
        else -> Color.White.copy(alpha = .12f)
    }

    /** 哑光陶土立体表面与工程面板表面渐变色 */
    fun claySurfaceColors(): List<Color> = if (themeMode == "light") {
        listOf(Color(0xFFFAF3EC), Color(0xFFF3E9DF), Color(0xFFECE0D4))
    } else {
        listOf(Color(0xFF322620), Color(0xFF2B201A), Color(0xFF231914))
    }

    fun engSurfaceColors(): List<Color> = if (themeMode == "light") {
        listOf(Color.White, Color(0xFFFAFBFD))
    } else {
        listOf(Color(0xFF161A24), Color(0xFF12151D))
    }

    val EngLightShadow: Color = Color(0x18141A29)
    val VinylDiscBase: Color = Color(0xFF10131A)

    /** 无图音色海报渐变底端深色 */
    fun posterArtBaseEnd(): Color = if (themeMode == "light") Color(0xFF282C3C) else Color(0xFF10131C)

    /** 模态弹层背景色 */
    fun modalDialogSurface(): Color = when (skin) {
        "frost" -> if (themeMode == "light") Color(0xF6F7FAFF) else Color(0xF5151B28)
        "clay" -> Surface
        else -> if (themeMode == "light") Color(0xFAF8FAFD) else Color(0xFA131720)
    }

    /** 开关关闭态指示环 */
    fun switchOffRing(): Color = if (themeMode == "light") Color(0x4518223C) else Color(0x52FFFFFF)

    /** 工程点阵背景、电平表槽与信号节点待命边框 */
    fun engGridDot(): Color = if (themeMode == "light") Color(0x17141A29) else Color(0x16FFFFFF)
    fun engGridCross(): Color = if (themeMode == "light") Color(0x1C141A29) else Color(0x1BFFFFFF)

    fun meterGrooveBg(): Color = when {
        skin == "clay" && themeMode == "light" -> Color(0xFFDFCFC1)
        skin == "clay" -> Color(0xFF17100D)
        themeMode == "light" -> Color(0x1018223C)
        else -> Color(0x4207090F)
    }

    fun meterUnlitSegment(): Color = when {
        skin == "clay" && themeMode == "light" -> Color(0x28462A1B)
        skin == "clay" -> Color(0x24FFE8DA)
        themeMode == "light" -> Color(0x1618223C)
        else -> Color(0x1CFFFFFF)
    }

    fun flowNodeIdleBorder(): Color = when {
        skin == "clay" -> clayBevelBottom()
        themeMode == "light" -> Color(0x2218223C)
        else -> Color(0x28FFFFFF)
    }

    /** 设置页皮肤缩略预览卡片语义色 */
    fun skinPreviewFrostBg(): Color = if (themeMode == "light") Color(0xFFEFF4FB) else Color(0xFF141824)
    val SkinPreviewFrostMint: Color = Color(0xFF2FD3A6)
    val SkinPreviewFrostViolet: Color = Color(0xFF8E7CFF)
    fun skinPreviewClayBg(): Color = if (themeMode == "light") Color(0xFFE5D7C9) else Color(0xFF211712)
    fun skinPreviewClayCard(): Color = if (themeMode == "light") Color(0xFFF8F0E8) else Color(0xFF33251E)
    fun skinPreviewClayAccent(): Color = if (themeMode == "light") Color(0xFFC96749).copy(alpha = .45f) else Color(0xFFDF8556).copy(alpha = .55f)
    fun skinPreviewEngBg(): Color = if (themeMode == "light") Color(0xFFEEEFF4) else Color(0xFF0E1118)

    /** 液态玻璃模式判断（与皮肤 key `frost` 保持兼容）。 */
    fun isLiquidGlass(): Boolean = skin == "frost"

    /**
     * 液态玻璃卡片表面：轻度顶光通透渐变，零离屏模糊。
     * 浅色是半透明白（顶 0.76 → 底 0.68），让多彩雾面柔和透出；正文对比度见 FrostFogTokensTest。
     */
    fun liquidGlassCardBrush(): Brush = if (themeMode == "light") {
        Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = FrostFogTokens.LIGHT_CARD_ALPHA_TOP),
                Color.White.copy(alpha = FrostFogTokens.LIGHT_CARD_ALPHA_BOTTOM),
            ),
        )
    } else {
        Brush.verticalGradient(
            colors = listOf(Color(0x22FFFFFF), Surface.copy(alpha = 0.86f), Surface.copy(alpha = 0.94f)),
        )
    }

    /**
     * 液态玻璃描边。浅色：顶部柔白高光 → 中段淡白 → 底部极淡墨线（雾面上仍有轮廓）；
     * 深色：斜向镜面高光（左上亮光 → 中段柔边 → 右下微光）。
     */
    fun liquidGlassRimBrush(): Brush = if (themeMode == "light") {
        Brush.verticalGradient(
            colors = listOf(Color(0xF2FFFFFF), Color(0x8CFFFFFF), Color(0x1F18223C)),
        )
    } else {
        Brush.linearGradient(
            colors = listOf(Color(0x58FFFFFF), Color(0x20FFFFFF), Color(0x32FFFFFF)),
        )
    }

    /**
     * 悬浮底栏胶囊底色。【镂空悬浮底栏】页面内容会从胶囊背后穿过，所以浅 / 深色两端都不低于
     * [FloatingBarGeometry.CAPSULE_SURFACE_ALPHA]：顶端只保留一点提亮的高光层次，图标与文字始终压得住。
     * 旧版深色顶端只有 17% 白，内容穿过时会透出来与图标打架。
     */
    fun liquidCapsuleBaseBrush(): Brush = if (themeMode == "light") {
        Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = FloatingBarGeometry.CAPSULE_SURFACE_ALPHA),
                Surface.copy(alpha = FloatingBarGeometry.CAPSULE_SURFACE_ALPHA),
            ),
        )
    } else {
        Brush.verticalGradient(
            colors = listOf(
                SurfaceAlt.copy(alpha = FloatingBarGeometry.CAPSULE_SURFACE_ALPHA),
                Surface.copy(alpha = FloatingBarGeometry.CAPSULE_SURFACE_ALPHA),
            ),
        )
    }

    /** 悬浮底栏胶囊的轻阴影：去掉底部遮罩后靠它与穿透内容分层（与迷你条同一套阴影）。 */
    fun floatingBarShadow(): Color = miniBarShadow()

    // ===== 【去 AI 味 G1】分组列表与层级（深浅色都由皮肤基础色派生，不新增裸 ARGB） =====
    /** 分组底面使用实色，始终隔离用户照片与滚动内容。 */
    fun groupSurfaceBrush(): Brush = SolidColor(Surface)
    /** 浅色不描边、只靠底色分层；深色留极弱描边。 */
    fun groupRim(): Color = if (WhaleGroupPolicy.drawsRim(isLight())) Line else Color.Transparent
    fun rowDivider(): Color = Line
    /** 行内的值用正文黑，不再一律灰。 */
    fun rowValueInk(): Color = Ink
    fun groupFooterInk(): Color = Ink2
    /** 次要 / 强调按钮的中性底：不再铺主色粉底。 */
    fun neutralFill(): Color = Ink.copy(alpha = if (isLight()) .06f else .10f)

    /** 录音机：录制键实底（红）与字色、波形柱、播放头与时间刻度（只从皮肤基础色派生，深浅两套随之切换）。 */
    fun recordButtonFill(): Color = Danger
    fun recordButtonInk(): Color = ButtonAlertInk
    fun waveformBar(): Color = Ink.copy(alpha = if (isLight()) .55f else .62f)
    fun waveformPlayhead(): Color = Danger
    fun waveformTick(): Color = Ink3

    /** 音色库顶部安全区遮罩：页面底色实铺到 [solidFraction]，其下渐隐到透明（纯色渐变，零模糊）。 */
    fun libraryTopScrim(solidFraction: Float): Brush = Brush.verticalGradient(
        0f to Bg,
        solidFraction.coerceIn(0f, 1f) to Bg,
        1f to Bg.copy(alpha = 0f),
    )

    /** 底部滑动液态水滴内层高光渐变。 */
    fun liquidLensFillBrush(): Brush = Brush.verticalGradient(
        listOf(Surface, CalmSurface, Primary.copy(alpha = .15f)),
    )

    /** 底部滑动液态水滴镜面光边。 */
    fun liquidLensRimBrush(): Brush = if (themeMode == "light") {
        Brush.linearGradient(
            colors = listOf(Color(0xF2FFFFFF), primaryRim(), Primary.copy(alpha = 0.28f)),
        )
    } else {
        Brush.linearGradient(
            colors = listOf(Color(0x78FFFFFF), primaryRim(), Color(0x2EFFFFFF)),
        )
    }

    /** 主题切换圆形水波纹扩散时的前缘高光色。 */
    fun themeRevealRimColor(alpha: Float): Color = Primary.copy(alpha = alpha)

    // ===================== 液态玻璃多彩雾面背景（无自定义照片时）=====================
    /** 雾面底色即当前 Bg（浅色为暖雾白，深色为夜幕底）。 */
    fun frostFogBase(): Color = Bg
    /** 四团柔光：浅色 珊瑚桃 / 天空冰蓝 / 薰衣草 / 薄荷；深色为深邃微极光。 */
    fun frostFogBlobs(): List<FrostFogTokens.Blob> =
        if (themeMode == "light") FrostFogTokens.LIGHT_BLOBS else FrostFogTokens.DARK_BLOBS
    fun frostFogColor(blob: FrostFogTokens.Blob): Color = Color(blob.argb).copy(alpha = blob.alpha * .26f)

    // ===================== 模型库（PR-D2b）：浅色/深色各一套 =====================
    // 全部是纯色/半透明色，不使用任何离屏模糊（120Hz 红线）。

    private fun isLight(): Boolean = themeMode == "light"

    /** 封面卡底色与常态描边。 */
    fun libraryCardSurface(): Color = Surface
    fun libraryCardRim(): Color = LineStrong
    /** 选中态：主色描边 + 左上角勾选徽标。 */
    fun librarySelectedRim(): Color = PrimaryInk
    fun librarySelectedBadgeBg(): Color = Primary
    fun librarySelectedBadgeInk(): Color = OnPrimary
    /** 封面上 ⋯ / ▶ 的半透明托底与前景（白字压在黑托底上，深浅色对比都足够）。 */
    fun libraryMenuButtonBg(): Color = Color.Black.copy(alpha = .64f)
    fun libraryPlayButtonBg(): Color = Color.Black.copy(alpha = .64f)
    fun libraryPlayingButtonBg(): Color = Primary
    fun libraryCoverButtonInk(): Color = Color.White
    fun libraryPlayingButtonInk(): Color = OnPrimary
    /** 【第二波 5b】下载中封面压暗遮罩与进度环轨道（环与百分比用 libraryCoverButtonInk）。 */
    fun libraryCoverDim(): Color = Color.Black.copy(alpha = .64f)
    fun libraryProgressTrack(): Color = Color.White.copy(alpha = .28f)
    /** 「＋ 导入模型」虚线卡。 */
    fun libraryImportTileBg(): Color = Primary.copy(alpha = if (isLight()) .05f else .07f)
    fun libraryImportTileDash(): Color = Ink3.copy(alpha = if (isLight()) .55f else .45f)
    fun libraryImportTileInk(): Color = PrimaryInk
    /** 分类筛选胶囊。 */
    fun filterChipBg(): Color = SurfaceAlt
    fun filterChipRim(): Color = Line
    fun filterChipSelectedBg(): Color = Primary.copy(alpha = if (isLight()) .13f else .16f)
    fun filterChipSelectedRim(): Color = Primary.copy(alpha = .70f)
    fun filterChipSelectedInk(): Color = PrimaryInk
    /** 三段来源切换的选中块。 */
    fun segmentTrackBg(): Color = SurfaceAlt
    fun segmentSelectedBg(): Color = Primary.copy(alpha = if (isLight()) .16f else .22f)
    /** 圆角搜索框。 */
    fun searchFieldBg(): Color = SurfaceAlt
    fun searchFieldRim(): Color = Line
    /** 底部悬浮「当前音色」迷你条：半透明实色 + 描边 + 阴影，无模糊。 */
    fun miniBarBg(): Color = Surface
    fun miniBarRim(): Color = LineStrong
    fun miniBarShadow(): Color = Color.Black.copy(alpha = if (isLight()) .14f else .45f)
    /** 音色参数底部弹层。 */
    fun sheetSurface(): Color = Surface
    fun sheetRim(): Color = LineStrong
    fun sheetHandle(): Color = Ink3.copy(alpha = .55f)
    fun sheetScrimTapTarget(): Color = Color.Transparent
    /** 顶部全局提示胶囊（第一波 1a）：实色表面 + 语义色图标，只复用既有语义 token，不新增色值。 */
    fun noticeSurface(): Color = Surface
    fun noticeShadow(): Color = miniBarShadow()
    fun noticeToneInk(tone: NoticeTone): Color = when (tone) {
        NoticeTone.SUCCESS -> Ok
        NoticeTone.WARN -> Warn
        NoticeTone.ERROR -> Danger
        NoticeTone.INFO -> Info
    }
    fun noticeToneSoft(tone: NoticeTone): Color = noticeToneInk(tone).copy(alpha = if (isLight()) .13f else .20f)
    /** 只有警告 / 失败的描边带语义色；信息 / 成功保持中性描边，避免满屏彩边。 */
    fun noticeRim(tone: NoticeTone): Color = when (tone) {
        NoticeTone.WARN, NoticeTone.ERROR -> noticeToneInk(tone).copy(alpha = if (isLight()) .42f else .52f)
        NoticeTone.INFO, NoticeTone.SUCCESS -> LineStrong
    }
    /** 无封面时首字占位的文字色。 */
    fun coverInitialInk(): Color = Color.White

    private val coverGradientsDark: List<Pair<Color, Color>> = listOf(
        Color(0xFF2FBF9B) to Color(0xFF1B6E8C),   // 薄荷
        Color(0xFFB57BE8) to Color(0xFFE77BB0),   // 粉紫
        Color(0xFFF08A4B) to Color(0xFFE85A5A),   // 橙珊瑚
        Color(0xFF5B6CF0) to Color(0xFF3A3FB8),   // 靛蓝
        Color(0xFF39B6E8) to Color(0xFF2E7BD6),   // 冰蓝
        Color(0xFFE0A93C) to Color(0xFFD9683A),   // 琥珀
    )
    private val coverGradientsLight: List<Pair<Color, Color>> = listOf(
        Color(0xFF5AD6B4) to Color(0xFF3B92B0),
        Color(0xFFC79AF0) to Color(0xFFF09BC4),
        Color(0xFFF6A36E) to Color(0xFFF07A7A),
        Color(0xFF7D8BF6) to Color(0xFF5A5FD0),
        Color(0xFF65C9F0) to Color(0xFF5296E2),
        Color(0xFFEDC060) to Color(0xFFE88A5C),
    )

    /** 无封面占位渐变：按名字稳定取色，同一角色每次一致。 */
    fun coverGradientFor(seed: String): Pair<Color, Color> {
        val list = if (isLight()) coverGradientsLight else coverGradientsDark
        return list[(seed.hashCode() and 0x7fffffff) % list.size]
    }

    // ===================== 总线首页（阶段 2-3）：与模型库同一套卡片语言 =====================
    // 全部派生自皮肤相关的基础 token（Surface / Line / Primary…），浅深色与三套皮肤自动适配；无模糊。

    /** 主按钮前景在渐变的两端都要清楚。热态用停止图标，不用低对比的同色圆点。 */
    fun busCtaInk(): Color = ActionInk
    fun busCtaGlyphWell(running: Boolean, fault: Boolean): Color =
        ActionInk.copy(alpha = if (fault) .20f else if (running) .14f else .10f)
    fun busCtaGlyphInk(running: Boolean, fault: Boolean): Color = ActionInk
    /** 当前音色大封面的状态光晕：故障红 / 运行绿 / 待命同模型库常态描边。 */
    fun busCoverHalo(running: Boolean, fault: Boolean): Color = when {
        fault -> Danger
        running -> Ok
        else -> libraryCardRim()
    }
    /** 耳返开关行：模型库卡片底 + 描边，开启时用筛选胶囊的选中描边。 */
    fun busToggleRowSurface(): Color = libraryCardSurface()
    fun busToggleRowRim(on: Boolean): Color = if (on) filterChipSelectedRim() else libraryCardRim()
    fun busToggleStateBg(on: Boolean): Color = if (on) filterChipSelectedBg() else filterChipBg()
    fun busToggleStateInk(on: Boolean): Color = if (on) filterChipSelectedInk() else Ink2
    /** 首页音色速切胶囊：与模型库分类筛选胶囊同一套。 */
    fun busRoleChipBg(selected: Boolean): Color = if (selected) filterChipSelectedBg() else filterChipBg()
    fun busRoleChipRim(selected: Boolean): Color = if (selected) filterChipSelectedRim() else filterChipRim()
    fun busRoleChipInk(selected: Boolean): Color = if (selected) filterChipSelectedInk() else Ink

    // ===================== 机架页（阶段 2-3 第 2 页）=====================
    // 开关 / 滑杆 / 曲线预览 / 黑胶盘的装饰色，全部派生自皮肤基础色或按深浅色给定透明度；无模糊。

    /** GlassSwitch 关闭态轨道下沿：在关闭轨道色上压一点暗，形成内凹感（浅色更轻）。 */
    fun switchTrackOffBottom(): Color = androidx.compose.ui.graphics.lerp(switchTrack(false), Color.Black, if (isLight()) .06f else .14f)
    /** GlassSwitch 开启态轨道左端的「I」标记（压在主色渐变上）。 */
    fun switchOnMark(): Color = Color.White.copy(alpha = .72f)
    /** GlassSwitch 拇指投影（非黏土皮肤）。 */
    fun switchThumbShadowAmbient(): Color = Color.Black.copy(alpha = if (isLight()) .20f else .24f)
    fun switchThumbShadowSpot(): Color = Color.Black.copy(alpha = if (isLight()) .24f else .28f)
    /** 机架曲线预览上的关键点高光（高通拐点 / 门限点 / EQ 频点 / 压缩拐点）。 */
    fun rackCurveKnot(): Color = Color.White
    /** 机架滑杆拇指下的接触阴影。 */
    fun rackSliderThumbShadow(): Color = Color.Black.copy(alpha = if (isLight()) .10f else .14f)
    /** 黑胶伴奏转盘的纹路与中心轴。 */
    fun vinylGroove(): Color = Color.White.copy(alpha = .14f)
    fun vinylSpindle(): Color = Color.White

    // ===================== 设置页（阶段 2-3 第 3 页）=====================
    /** 皮肤卡选中徽标里的对勾（压在主色圆底上）。 */
    fun skinCardCheckInk(): Color = OnPrimary
    /** 「液态玻璃」皮肤缩略图里的半透明面板与描边（浅色更实、深色更透）。 */
    fun skinPreviewFrostPane(): Color = Color.White.copy(alpha = if (isLight()) .66f else .16f)
    fun skinPreviewFrostPaneRim(): Color = Color.White.copy(alpha = if (isLight()) .9f else .35f)
}

/** 主题内可换 acc 色（跟随当前角色），默认胡桃橙。 */
data class GlassTheme(val accent: Color = Color(0xFFFF5A3C))

val LocalGlassTheme = staticCompositionLocalOf { GlassTheme() }

/** 设置页“减弱动效”的组合局部状态，供极光、轮播等持续动效统一读取。 */
val LocalGlassReduceMotion = staticCompositionLocalOf { false }

/** 全应用统一的 120Hz 物理弹簧曲线，确保切页、开关、胶囊滑动可打断且零生硬感。 */
object GlassMotion {
    fun <T> snappy(reduceMotion: Boolean): androidx.compose.animation.core.FiniteAnimationSpec<T> =
        if (reduceMotion) androidx.compose.animation.core.snap()
        else androidx.compose.animation.core.spring(dampingRatio = 0.80f, stiffness = 540f)

    fun <T> soft(reduceMotion: Boolean): androidx.compose.animation.core.FiniteAnimationSpec<T> =
        if (reduceMotion) androidx.compose.animation.core.snap()
        else androidx.compose.animation.core.spring(dampingRatio = 0.88f, stiffness = 430f)

    fun <T> press(reduceMotion: Boolean): androidx.compose.animation.core.FiniteAnimationSpec<T> =
        if (reduceMotion) androidx.compose.animation.core.snap()
        else androidx.compose.animation.core.spring(dampingRatio = 0.68f, stiffness = 680f)
}

/** 主题强调色的全部输入（PR-D2a 主题单一真相源）。mode 为已解析的 "light" / "dark"。 */
data class ThemeAccentInputs(
    val skin: String,
    val mode: String,
    val explicitAccent: Int?,
    val photoColor: Int?,
)

/** 解析结果：primary 为写入 GlassPalette.Primary 的 ARGB，onPrimary 为其上的文字色。 */
data class ThemeAccentTokens(val primary: Int, val onPrimary: Int, val source: Source) {
    enum class Source { EXPLICIT, PHOTO, SKIN_DEFAULT }
}

/**
 * 主题强调色唯一决策点（纯 JVM，可单测）。
 *
 * 优先级：用户显式选色 > 照片取色 > 皮肤默认。显式选色**原样**作为主色（只补满 alpha），
 * 对比度不足时只换 onPrimary，不改写用户点的颜色；照片取色是推断值，才做亮度协调。
 */
object ThemeAccentResolver {
    const val DEFAULT_PRIMARY_ARGB: Int = 0xFF235BE1.toInt()
    const val SEA_DARK_PRIMARY_ARGB: Int = 0xFF98D8FF.toInt()
    const val CLAY_LIGHT_PRIMARY_ARGB: Int = 0xFFC96749.toInt()
    const val CLAY_DARK_PRIMARY_ARGB: Int = 0xFFDF8556.toInt()
    private const val OPAQUE: Int = 0xFF000000.toInt()

    fun skinDefaultPrimary(skin: String, light: Boolean): Int = when {
        skin == "clay" && light -> CLAY_LIGHT_PRIMARY_ARGB
        skin == "clay" -> CLAY_DARK_PRIMARY_ARGB
        !light -> SEA_DARK_PRIMARY_ARGB
        else -> DEFAULT_PRIMARY_ARGB
    }

    fun resolve(inputs: ThemeAccentInputs): ThemeAccentTokens {
        val light = inputs.mode == "light"
        val explicit = inputs.explicitAccent?.takeIf { (it ushr 24) != 0 }
        val photo = inputs.photoColor?.takeIf { (it ushr 24) != 0 }
        val primary: Int
        val source: ThemeAccentTokens.Source
        when {
            explicit != null -> {
                primary = explicit or OPAQUE
                source = ThemeAccentTokens.Source.EXPLICIT
            }
            photo != null -> {
                primary = com.rvc.app.ui.design.WhaleDynamicPalettePolicy.harmonizeAccentArgb(photo or OPAQUE, darkTheme = !light)
                source = ThemeAccentTokens.Source.PHOTO
            }
            else -> {
                primary = skinDefaultPrimary(inputs.skin, light)
                source = ThemeAccentTokens.Source.SKIN_DEFAULT
            }
        }
        val onPrimary = SeaLegibility.onFill(primary)
        return ThemeAccentTokens(primary, onPrimary, source)
    }
}

/**
 * 液态玻璃（frost）静态多彩雾面背景的纯数值 token：ARGB 色相 + 几何比例，无 Compose 依赖，JVM 单测直接校验。
 * 颜色仍然只定义在本文件（GlassPalette.kt，红线 3）；绘制见 GlassBackdrop.frostFogBackground（drawWithCache，零动画）。
 */
object FrostFogTokens {
    /**
     * 一团柔光。
     * @param argb   色相（不透明 ARGB）
     * @param alpha  圆心处峰值透明度，向外柔和衰减到 0
     * @param cx     圆心 x（相对画布宽）
     * @param cy     圆心 y（相对画布高）
     * @param radius 半径（相对画布长边）
     */
    data class Blob(val argb: Long, val alpha: Float, val cx: Float, val cy: Float, val radius: Float)

    /** 浅色暖雾白底。 */
    const val LIGHT_BASE_ARGB = 0xFFF6F2EE

    /** 浅色四团柔光：珊瑚桃（左上）/ 天空冰蓝（右上）/ 薰衣草（左下）/ 薄荷（右下）。 */
    val LIGHT_BLOBS: List<Blob> = listOf(
        Blob(0xFFFFB199, alpha = 0.50f, cx = 0.10f, cy = 0.08f, radius = 0.46f),
        Blob(0xFF9CD3FF, alpha = 0.46f, cx = 0.94f, cy = 0.30f, radius = 0.42f),
        Blob(0xFFC9B8FF, alpha = 0.42f, cx = 0.06f, cy = 0.70f, radius = 0.44f),
        Blob(0xFFA8EBD4, alpha = 0.40f, cx = 0.90f, cy = 0.94f, radius = 0.42f),
    )

    /** 深色深邃微极光：深青 / 靛蓝 / 暗紫 / 暗玫瑰，低透明度不抢文字对比。 */
    val DARK_BLOBS: List<Blob> = listOf(
        Blob(0xFF0F7C7A, alpha = 0.26f, cx = 0.12f, cy = 0.10f, radius = 0.46f),
        Blob(0xFF3B47C8, alpha = 0.24f, cx = 0.92f, cy = 0.32f, radius = 0.42f),
        Blob(0xFF6B3FB0, alpha = 0.20f, cx = 0.08f, cy = 0.72f, radius = 0.44f),
        Blob(0xFF9A3A64, alpha = 0.14f, cx = 0.88f, cy = 0.95f, radius = 0.40f),
    )

    /** 浅色 frost 卡片：半透明白，顶 0.76 → 底 0.68。 */
    const val LIGHT_CARD_ALPHA_TOP = 0.76f
    const val LIGHT_CARD_ALPHA_BOTTOM = 0.68f

    /** 只有液态玻璃皮肤、且没有自定义背景照片时才铺雾面背景。 */
    fun enabled(skin: String, hasCustomPhoto: Boolean): Boolean = skin == "frost" && !hasCustomPhoto

    /** 烘焙位图短边像素：96 px 双线性放大铺满全屏，渐变天然柔和，单次纹理采样。 */
    const val BAKE_SHORT_SIDE_PX = 96
    /** 烘焙位图长边上限（超长屏 / 横向分屏时封顶，位图 ≤ 96×256×4 ≈ 96 KB）。 */
    const val BAKE_MAX_LONG_SIDE_PX = 256

    /**
     * 按画布宽高比算烘焙位图尺寸（宽, 高）：短边固定 [BAKE_SHORT_SIDE_PX]（画布更小时取画布本身），
     * 长边按比例四舍五入并封顶 [BAKE_MAX_LONG_SIDE_PX]；任一维 ≤0 时按 1 处理，结果每维 ≥1。
     */
    fun bakeSize(widthPx: Int, heightPx: Int): Pair<Int, Int> {
        val w = widthPx.coerceAtLeast(1)
        val h = heightPx.coerceAtLeast(1)
        val shortSrc = minOf(w, h)
        val longSrc = maxOf(w, h)
        val shortDst = minOf(BAKE_SHORT_SIDE_PX, shortSrc)
        val longDst = Math.round(longSrc.toDouble() * shortDst / shortSrc).toInt()
            .coerceIn(shortDst, BAKE_MAX_LONG_SIDE_PX.coerceAtLeast(shortDst))
        return if (w <= h) shortDst to longDst else longDst to shortDst
    }
}
/** All inputs are opaque sRGB ARGB. Shared by theme application and local JVM guards. */
internal object SeaLegibility {
    private const val DARK = 0xFF000000.toInt()
    private const val LIGHT = 0xFFFFFFFF.toInt()

    fun onFill(fill: Int): Int = WhaleDynamicPalettePolicy.bestOnColorArgb(fill, DARK, LIGHT)

    fun onCards(seed: Int, ink: Int, surfaces: IntArray): Int {
        val policy = WhaleDynamicPalettePolicy
        val checks = surfaces.flatMap { listOf(it, policy.blendArgb(it, seed, .16f)) }
        for (i in 0..32) {
            val value = policy.blendArgb(seed, ink, i / 32f)
            if (checks.all { policy.contrastRatio(value, it) >= 4.55 }) return value
        }
        return ink
    }
}
