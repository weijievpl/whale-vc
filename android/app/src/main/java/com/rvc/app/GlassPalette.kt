package com.rvc.app

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import com.rvc.app.theme.AccentHue
import com.rvc.app.ui.design.WhaleDynamicPalettePolicy
import com.rvc.app.ui.design.WhaleTone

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
        const val PageHorizontal = 14
        const val CardPadding = 14
        const val SectionGap = 10
        const val CardRadius = 12
        const val ButtonRadius = 10
        const val ControlRadius = 8
        const val PageTitle = 24
        const val PrimaryButtonHeight = 44
        const val SecondaryButtonHeight = 40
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
    var Primary: Color by mutableStateOf(Color(0xFFEC6A4A))
        private set
    var Info: Color by mutableStateOf(Color(0xFF5B7CF0))
        private set

    /**
     * 【T-111】写小字专用的「字色」：由主色 / 语义色按当前皮肤推导（[WhaleDynamicPalettePolicy.readableInkArgb]），
     * 在卡片底、页面底（含雾面柔光）、同色柔底与按钮的中性底上都 ≥ 4.5:1，用户自选的浅黄、薄荷等主色也一样。
     * 图标、圆点、描边、进度条仍用上面的原色，原色本身从不改写。
     */
    var PrimaryInk: Color by mutableStateOf(Color(0xFFEC6A4A))
        private set
    var OkInk: Color by mutableStateOf(Color(0xFF3DDC84))
        private set
    var WarnInk: Color by mutableStateOf(Color(0xFFFFB020))
        private set
    var DangerInk: Color by mutableStateOf(Color(0xFFFF4D4F))
        private set
    var InfoInk: Color by mutableStateOf(Color(0xFF5B7CF0))
        private set
    /** 【T-120】底栏选中项的字色：胶囊微透，按「背后正好穿过纯黑 / 纯白内容」这个最坏情况推导，仍 ≥ 4.5:1。 */
    var BarInk: Color by mutableStateOf(Color(0xFFEC6A4A))
        private set

    /** 当前材料皮肤。仅 Settings 修改；所有 Glass* 组件读取它即时换色。 */
    var skin: String by mutableStateOf("frost")
        private set
    var themeMode: String by mutableStateOf("dark")
        private set
    /** 【T-121】当前材质档与原因（[MaterialTierPolicy]），由 [applyTheme] 和皮肤、深浅一起写入。 */
    var material: MaterialDecision by mutableStateOf(MaterialDecision(MaterialTier.BALANCED, MaterialTierReason.DEVICE))
        private set
    /** 主色上的文字/图标色：由 [ThemeAccentResolver] 按对比度推导，主色本身永不被改写。 */
    var OnPrimary: Color by mutableStateOf(Color(0xFFFFFFFF))
        private set
    /** 用户的背景照片里最暗和最亮的颜色；没有照片为 null。只由 [applyBackdrop] 写入。 */
    internal var photoTones: PhotoTones? by mutableStateOf(null)
        private set
    /** 照片至少要向页面底色淡去多少，直接写在上面的正文才有 4.5:1；没有照片为 0。 */
    var photoVeilFloor: Float by mutableStateOf(0f)
        private set
    /** 照片上的磨砂卡片有多厚，见 [solvePhotoPane]。 */
    private var photoPane: Float by mutableStateOf(.78f)
    /** 正穿着的强调色：换背景照片时照原样再推导一遍字色，换颜色时从它过渡。 */
    internal var worn: ThemeAccentTokens? = null
        private set
    /**
     * 当前材质展示的强调色。哑光保留模型换色，但向陶土琥珀收敛，避免在棕色
     * 底材上突然跳出高饱和蓝紫；工程和磨砂保持模型原色。
     */
    fun displayAccent(): Color = Primary

    /**
     * 主题唯一写入口（PR-D2a）：只由 GlassAppShell 在子页面读取 token 之前调用一次。
     * 皮肤底色、深浅、材质档与强调色在同一个快照里落位，不存在“先重置成珊瑚再改回”的中间帧。
     * 已经是这一身了就不再写一遍：颜色由 [tint] 过渡到位以后，界面不用为同样的颜色再排一次。
     */
    fun applyTheme(s: String, mode: String, accent: ThemeAccentTokens, decision: MaterialDecision) {
        if (accent != worn || s != skin || mode != themeMode || decision != material) dress(s, mode, accent, decision)
    }

    private fun dress(s: String, mode: String, accent: ThemeAccentTokens, decision: MaterialDecision) {
        // 一个主题切换会同时改十余个 token。若逐项写入，每一次写入都可能
        // 触发读到该 token 的组件重组，形成“先白后恢复”的中间帧；网页 CSS
        // 变量是同一次 style 变更落位的，这里用 mutable snapshot 复刻原子语义。
        Snapshot.withMutableSnapshot {
            skin = s
            themeMode = mode
            material = decision
            worn = accent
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
                Ink3 = Color(0xFF929AAE)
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
                    Ink = Color(0xFFF2F4F8); Ink2 = Color(0xFFA4AAB8); Ink3 = Color(0xFF828A9D)
                }
            }
            if (s == "clay") {
                if (light) {
                    Bg = Color(0xFFE8DDD2); Surface = Color(0xFFF4EBE3); SurfaceAlt = Color(0xFFDFCEBF)
                    Line = Color(0x223B2418); LineStrong = Color(0x3843281A)
                    Ink = Color(0xFF2B1D18); Ink2 = Color(0xFF5D463B); Ink3 = Color(0xFF6A554B)
                    Ok = Color(0xFF2C754F); Warn = Color(0xFF965918); Danger = Color(0xFFB4463B)
                    Info = Color(0xFF5269A0)
                } else {
                    Bg = Color(0xFF1C1410); Surface = Color(0xFF2B201A); SurfaceAlt = Color(0xFF140E0B)
                    Line = Color(0x1AFFE8DA); LineStrong = Color(0x30FFE8DA)
                    Ink = Color(0xFFF6EAE1); Ink2 = Color(0xFFD0B6AA); Ink3 = Color(0xFFA18679)
                    Ok = Color(0xFF72C494); Warn = Color(0xFFE4A85D); Danger = Color(0xFFFF8879)
                    Info = Color(0xFF8CA4D4)
                }
            }
            Primary = Color(accent.primary)
            OnPrimary = Color(accent.onPrimary)
            photoVeilFloor = photoTones?.let { BackdropPolicy.veilFloor(Ink.toArgb(), Bg.toArgb(), it) } ?: 0f
            // 照片上的磨砂卡片深浅不匀，三级灰再淡就看不清了：和二级灰用同一个颜色。
            if (layeredGlass() && photoTones != null) {
                Ink3 = Ink2
                photoPane = solvePhotoPane()
            }
            // 字色随底色与主色在同一个快照里落位，不会出现「新底配旧字」的中间帧。
            val surfaces = inkSurfaces()
            val plain = inkPlain()
            val panes = paneBackArgbs()
            fun inkOf(tone: Color): Color = readableInk(tone, surfaces, plain, panes)
            OkInk = inkOf(Ok)
            WarnInk = inkOf(Warn)
            DangerInk = inkOf(Danger)
            InfoInk = inkOf(Info)
            inkFromPrimary(surfaces, plain, panes)
        }
    }

    /** 由主色推导的三种字色。 */
    private fun inkFromPrimary(surfaces: IntArray, plain: IntArray, panes: IntArray) {
        PrimaryInk = readableInk(Primary, surfaces, plain, panes)
        val light = isLight()
        val behindBar = capsuleTop().copy(alpha = FloatingBarGeometry.capsuleAlpha(light)).compositeOver(if (light) Color.Black else Color.White)
        BarInk = Color(WhaleDynamicPalettePolicy.readableInkArgb(Primary.toArgb(), surfaces + behindBar.toArgb(), plain))
        IslandAccentInk = islandAccentInk(Primary)
    }

    /**
     * 只换强调色，别的都不动（T-173）：跟着手指变色时一秒要换几十次，只写主色和由它推导的几种字色，
     * 没用到强调色的地方一处都不重排。结果和用同一个颜色 [applyTheme] 一遍完全一样。只由外壳的 [AccentTide] 调用。
     */
    internal fun tint(accent: ThemeAccentTokens) {
        if (accent == worn) return
        Snapshot.withMutableSnapshot {
            worn = accent
            Primary = Color(accent.primary)
            OnPrimary = Color(accent.onPrimary)
            inkFromPrimary(inkSurfaces(), inkPlain(), paneBackArgbs())
        }
    }

    /**
     * 换了背景照片（或者把它移除）：重新算照片要淡多少，字色也跟着照片上的磨砂卡片重新推导。
     * 和 [applyTheme] 一样只由 GlassAppShell 在子页面读取之前调用，一次换齐。
     */
    internal fun applyBackdrop(tones: PhotoTones?) {
        if (tones == photoTones) return
        Snapshot.withMutableSnapshot {
            photoTones = tones
            worn?.let { dress(skin, themeMode, it, material) }
        }
    }

    /** 照片上盖的那层页面底色。[chosen] 是用户在设置里选的浓度，再淡也不低于 [photoVeilFloor]。 */
    fun photoVeil(chosen: Float): Color = Bg.copy(alpha = chosen.coerceIn(photoVeilFloor, 1f))

    /** 直接写在页面上的字：底下是照片时一律换成正文色，灰的和彩的在照片上都读不清。 */
    fun onPage(ink: Color): Color = if (photoTones == null) ink else Ink
    fun pageInk2(): Color = onPage(Ink2)

    /**
     * 推导字色时要照顾到的底，会叠一层同色柔底的那几种。
     * T-119：总线主卡上也写状态标签，所以主卡文字区的底色与卡片底、页面底一起参与推导。
     */
    private fun inkSurfaces(): IntArray = intArrayOf(Surface.toArgb(), Bg.toArgb()) + heroTextBacks().map { it.toArgb() }

    /** T-163：磨砂卡片和选中的实心卡片上也写状态标签，字色推导时一起算；底栏自己有底，不受卡片影响。不是磨砂卡片时为空。 */
    private fun paneBackArgbs(): IntArray =
        if (layeredGlass()) (paneBacks() + activeCardSurface()).map { it.toArgb() }.toIntArray() else IntArray(0)

    /** 字色的推导只有这一处。磨砂卡片叠了三层半透明，每一层都要取整，多留 .05 才不会差在末位上。 */
    private fun readableInk(tone: Color, surfaces: IntArray, plain: IntArray, panes: IntArray): Color = Color(
        WhaleDynamicPalettePolicy.readableInkArgb(
            tone.toArgb(), surfaces + panes, plain,
            minimum = WhaleDynamicPalettePolicy.TEXT_CONTRAST + if (panes.isEmpty()) .0 else .05,
        ),
    )

    /**
     * 只会直接写字、不再叠同色柔底的几种底：按钮的中性底，以及液态玻璃雾面里四团柔光最浓的圆心；
     * T-119 再加上启动失败恢复卡的底色，和它上面按钮的中性底。
     */
    private fun inkPlain(): IntArray {
        val failure = failureSurface()
        return intArrayOf(
            neutralFill().compositeOver(Surface).toArgb(),
            failure.toArgb(),
            neutralFill().compositeOver(failure).toArgb(),
        ) + (if (skin == "frost") FrostFogTokens.peakArgbs(isLight(), Bg.toArgb()) else IntArray(0))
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
    const val RSm = 8
    /** All interactive controls share a full capsule silhouette. */
    const val RIc = 50
    const val RBtn = 50
    /** Hero / cover cards remain large rounded rectangles, never capsules. */
    const val RHero = 24
    const val RBig = 20

    // ============ 动画曲线（原型 cubic-bezier 提取） ============
    // spring 弹性（按钮按压 .3,1.5,.5,1 族）—— Compose 用 tween 近似 + scale
    const val DurFast = 120          // 按压反馈
    const val DurMid = 250           // 卡片/开关
    const val DurPage = 500          // 页面切换 .2,.8,.2,1
    const val DurRise = 550          // 内容升入 .55s rise
    /** 页面切换曲线 (.2,.8,.2,1) 近似 */
    const val EasePage = 220

    // ===================== T-119：主卡光晕、波形、插画与失败恢复卡 =====================

    /** 鲸尾标志与输入波形的两种蓝绿，与桌面图标同一组；不随强调色变化。 */
    fun brandBlue(): Color = if (themeMode == "light") Color(0xFF1859FF) else Color(0xFF5BDCFF)
    fun brandTeal(): Color = if (themeMode == "light") Color(0xFF078D98) else Color(0xFF3FE7B2)
    /** 波形：输入是青绿，输出从当前强调色过渡到藤紫（珊瑚 → 紫像晚霞，换成海蓝就是海面）。 */
    fun waveInput(): Color = brandTeal()
    fun waveOutputEnd(): Color = if (themeMode == "light") Color(0xFF744AF6) else Color(0xFFBC97FF)

    /** 主卡文字区里允许剩下的光晕浓度。改它必须重跑 ThemeInkContrastTest。 */
    const val HERO_GLOW_SOFT_ALPHA = .10f
    /** 主卡右上角的光晕：最亮处取当前强调色，只落在插画后面；哑光与工程更克制，文字区完全不染色。 */
    fun heroGlowPeak(): Color = Primary.copy(
        alpha = if (skin == "frost") (if (themeMode == "light") .34f else .38f) else (if (themeMode == "light") .16f else .22f),
    )
    fun heroGlowSoft(): Color = waveOutputEnd().copy(alpha = if (skin == "frost") HERO_GLOW_SOFT_ALPHA else 0f)
    /** 主卡上写字的地方可能遇到的底色：液态玻璃是卡片底叠一层淡光，哑光 / 工程是它们自己的立体渐变。 */
    fun heroTextBacks(): List<Color> = when (skin) {
        "clay" -> claySurfaceColors()
        "eng" -> engSurfaceColors()
        else -> listOf(heroGlowSoft().compositeOver(Surface))
    }

    /** 启动失败恢复卡：卡片底上叠一点危险色，不透明，不会透出后面的内容。 */
    fun failureSurface(): Color = Danger.copy(alpha = .07f).compositeOver(Surface)

    // ===================== T-119：设置页日夜海景；T-129：强调色渐变条 =====================

    /** 海景卡的天空（上 → 海平线）、海水与日月。画的是「选了会怎样」，所以不随当前深浅变化。 */
    fun sceneSky(day: Boolean): Pair<Color, Color> =
        if (day) Color(0xFF81D0FD) to Color(0xFFE8EEFF) else Color(0xFF162047) to Color(0xFF625CD5)
    fun sceneSea(day: Boolean): Color = if (day) Color(0xFF4070EC) else Color(0xFF2438A0)
    fun sceneSun(day: Boolean): Color = if (day) Color(0xFFFFF2B7) else Color(0xFFFDFAFF)

    /** 渐变条内缘那圈 1dp 高光；色带本身的颜色由 [com.rvc.app.theme.AccentHue] 算出，深浅通用。 */
    fun accentBandRim(): Color = Color.White.copy(alpha = if (isLight()) .34f else .20f)
    /** 圆钮外那圈光，由里到外第 [ring] 层（0..2）的浓度：深色底上要亮一点才看得见。 */
    fun accentGlowAlpha(ring: Int): Float = (if (isLight()) .15f else .22f) / (1 + ring)
    /** 还在手指底下、没有选定的强调色写成小字时的字色，与 [PrimaryInk] 同一个推导、同一组底。 */
    fun accentInk(accent: Color): Color = readableInk(accent, inkSurfaces(), inkPlain(), paneBackArgbs())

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

    /** 卡片边框：原型 color-mix(ink 12%) → LineStrong（必须动态读取，否则切浅色会滞留深色白边） */
    val cardBorder: Color get() = LineStrong

    /** 顶部内描边高光：rgba(255,255,255,.14) */
    val topGloss: Color = Color(0x24FFFFFF)
    val White72: Color = Color(0xB8FFFFFF)
    val ClayPreviewLight: Color = Color(0xFF5A3526)
    val ClayPreviewDark: Color = Color(0xFF21130E)
    val ClayShadow: Color = Color(0x80301008)
    /** 浅色 frost 不是纯白实体卡：用足够清晰的柔白雾保证文字对比。 */
    val FrostLightVeil: Color = Color(0x9EFFFFFF)
    /** 浅色 frost 的高光玻璃边；避免沿用深色的黑色分隔线。 */
    val FrostLightRim: Color = Color(0xE8FFFFFF)
    val FrostDarkSheenTop: Color = Color(0x2EFFFFFF)
    val FrostDarkSheenBottom: Color = Color(0x0AFFFFFF)
    val FrostLightSheenTop: Color = Color(0x70FFFFFF)
    val FrostLightSheenBottom: Color = Color(0x1EFFFFFF)

    /**
     * 灵动岛悬浮工作台语义色（收敛全部岛内硬编码色）。
     * 控制台是微透的深色玻璃（T-129）：三段同一个不透明度，背后只透出一点影子；后面正好是一页白时小字也 ≥ 4.5:1。
     */
    val IslandDarkTop: Color = Color(0xE0141822)
    val IslandDarkMid: Color = Color(0xE00F121A)
    val IslandDarkBottom: Color = Color(0xE00B0D14)
    /** 玻璃内缘那圈 1dp 高光：上沿迎光，往下隐去。 */
    val IslandEdgeLit: Color = Color(0x73FFFFFF)
    val IslandEdgeDim: Color = Color(0x1FFFFFFF)
    val IslandLightTop: Color = Color(0xFAFFFFFF)
    val IslandLightMid: Color = Color(0xF5F7F9FD)
    val IslandLightBottom: Color = Color(0xF5F0F3F9)
    val IslandCollapsedBg: Color = Color(0xF50E1015)
    val IslandConsoleText: Color = Color(0xFFF4F6FA)
    /** 岛上的次要文字（状态行、说明）：岛恒为深色，不随浅 / 深主题翻转。 */
    val IslandConsoleText2: Color = Color(0xFFB6BCCA)
    /** 岛的描边，以及拖动手柄平时 / 按住时的圆点。 */
    val IslandRim: Color = Color(0x33FFFFFF)
    val IslandHandle: Color = Color(0x8CFFFFFF)
    val IslandHandleHeld: Color = Color(0xFFF4F6FA)
    val IslandConsolePillBg: Color = Color(0x1AFFFFFF)
    val IslandConsolePillBorder: Color = Color(0x2EFFFFFF)
    val IslandDotBypass: Color = Color(0xFFFFA43A)
    val IslandDotLive: Color = Color(0xFF58D68D)
    /** 「原声保命」开着时，琥珀圆盘上的图标。 */
    val IslandOnBypass: Color = Color(0xFF241505)
    /** 岛上的字下面，同色柔光最浓只到这里。 */
    const val ISLAND_WASH_ALPHA = 0.24f
    /** 亮着的圆盘向外透的光：贴着圆盘边最浓，往外匀着淡掉（T-129）。 */
    const val ISLAND_GLOW_ALPHA = 0.28f
    /** 变声运行中，启停圆盘里垫的那层淡绿。 */
    const val ISLAND_RUNNING_ALPHA = 0.18f
    /** 岛上的主色字与图形：按岛自己的深色底推导，压在同色柔底上也 ≥ 4.5:1。 */
    var IslandAccentInk: Color by mutableStateOf(islandAccentInk(Primary))
        private set

    /** 岛的底留了一点点透明：按后面正好是一页白的最坏情况算；选中的音色压在胶囊底上，那一层也算进去。 */
    private fun islandAccentInk(accent: Color): Color {
        val shells = listOf(IslandDarkTop, IslandDarkMid, IslandDarkBottom, IslandCollapsedBg).map { it.compositeOver(Color.White) }
        return Color(
            WhaleDynamicPalettePolicy.readableInkArgb(
                accent.toArgb(),
                shells.map { it.toArgb() }.toIntArray(),
                shells.map { IslandConsolePillBg.compositeOver(it).toArgb() }.toIntArray(),
                washAlpha = ISLAND_WASH_ALPHA,
            ),
        )
    }

    /** 岛上压在主色圆盘上的图标（≥ 3:1）：主色上白图标够清楚就用白，浅色系主色改用深色。 */
    fun islandOnAccent(): Color = busCtaInk(running = false)

    fun frostRim(): Color = if (themeMode == "light") FrostLightRim else Color(0x3DFFFFFF)
    fun frostHeroRim(): Color = if (themeMode == "light") Color(0xF5FFFFFF) else Color(0x4DFFFFFF)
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
    fun primarySoft(): Color = Primary.copy(alpha = if (themeMode == "light") .12f else .18f)
    fun primaryRim(): Color = Primary.copy(alpha = if (themeMode == "light") .38f else .48f)

    /** 【T-111】状态标签（就绪 / 运行 / 警告 / 失败…）全站一套：字色 ≥ 4.5:1，底是同色柔底，不描边。 */
    fun toneInk(tone: WhaleTone): Color = when (tone) {
        WhaleTone.OK -> OkInk
        WhaleTone.INFO -> InfoInk
        WhaleTone.WARN -> WarnInk
        WhaleTone.DANGER -> DangerInk
        WhaleTone.ACCENT -> PrimaryInk
        WhaleTone.NEUTRAL -> Ink2
    }
    fun toneSoft(tone: WhaleTone): Color = when (tone) {
        WhaleTone.OK -> okSoft()
        WhaleTone.INFO -> Info.copy(alpha = if (themeMode == "light") .11f else .18f)
        WhaleTone.WARN -> warnSoft()
        WhaleTone.DANGER -> dangerSoft()
        WhaleTone.ACCENT -> primarySoft()
        WhaleTone.NEUTRAL -> neutralFill()
    }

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

    /** Hero 启停主按钮的双态高对比渐变 token。顶端就是主色本身：再提亮，白字就不够清楚了。 */
    fun heroStartTop(): Color = Primary
    fun heroStartBottom(): Color = lerp(Primary, Color(0xFF7A1E0A), .18f)
    fun heroStopTop(): Color = when {
        skin == "clay" && themeMode == "light" -> Color(0xFF3E2921)
        skin == "clay" -> Color(0xFF432820)
        themeMode == "light" -> Color(0xFF1F2330)
        else -> Color(0xFF282026)
    }
    fun heroStopBottom(): Color = when {
        skin == "clay" && themeMode == "light" -> Color(0xFF281A14)
        skin == "clay" -> Color(0xFF2B1813)
        themeMode == "light" -> Color(0xFF12151E)
        else -> Color(0xFF191419)
    }
    fun heroStopRim(): Color = if (themeMode == "light") Color(0x2EFFFFFF) else Primary.copy(alpha = .58f)

    /** 三材质独立圆角语言：工程采用精密仪器收紧圆角，磨砂与哑光保留柔和圆润 */
    fun heroRadius(): Int = if (skin == "eng") 16 else RHero
    fun cardRadius(): Int = if (skin == "eng") 12 else RBig
    fun wellRadius(): Int = if (skin == "eng") 8 else 12
    /** 音色卡与图片的圆角：默认取模型库几何（20 / 12），工程皮肤两者一起收紧。 */
    fun coverCardRadius(): Float = minOf(ModelLibraryGeometry.CARD_CORNER_DP, cardRadius().toFloat())
    fun coverRadius(): Float = if (skin == "eng") 8f else ModelLibraryGeometry.COVER_CORNER_DP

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

    fun bottomNavSelectedTint(): Color = BarInk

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

    /** 内凹槽底高光 */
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

    // ===================== T-121：三档硬件材质 =====================
    /** 旗舰档：液态玻璃卡片带内缘高光与按压微光。 */
    fun richMaterial(): Boolean = material.tier == MaterialTier.HIGH
    /** 纯平档：卡片、胶囊与主按钮都是纯色，不投影，页面不铺雾面。 */
    fun flatMaterial(): Boolean = material.tier == MaterialTier.LOW
    /** 液态玻璃的渐变卡面、提亮顶沿与镜面描边，纯平档不用。 */
    fun layeredGlass(): Boolean = isLiquidGlass() && !flatMaterial()

    /** 内缘高光：左上迎光处最亮；右下收回的那一点，浅色是极淡的墨线（白卡片上才看得出厚度），深色是反光。 */
    fun materialEdgeBright(): Color = Color.White.copy(alpha = if (isLight()) .95f else .40f)
    fun materialEdgeDim(): Color = if (isLight()) Ink.copy(alpha = .08f) else Color.White.copy(alpha = .14f)
    /**
     * 上沿往里渗的提亮、下沿往里渗的压暗，都只有 [MaterialTierPolicy.SHEEN_DP] 高，落在卡片内边距里；
     * 就算字正好压在最浓的那一行，三级灰也还有 4.5:1（见 MaterialSurfaceTest）。
     */
    fun materialSheen(): Color = Color.White.copy(alpha = if (isLight()) .55f else .045f)
    fun materialShade(): Color = if (isLight()) Ink.copy(alpha = .03f) else Color.Black.copy(alpha = .16f)
    /** 按住整张卡片时亮起的那一圈：浅色用主色，深色用白光。 */
    fun materialPressGlow(): Color = if (isLight()) Primary.copy(alpha = .60f) else Color.White.copy(alpha = .55f)

    /**
     * 轻磨砂卡片的上、下两种颜色（T-163）。模糊只在背景上做一次（雾面本来就柔，照片先磨柔一遍），卡片自己只是一层半透明的雾：
     * 浅色是白雾，深色是比页面亮一点的夜色。照片上的雾有多厚由 [solvePhotoPane] 按那张照片定。
     */
    private fun paneStops(onPhoto: Float = photoPane): List<Color> {
        val photo = photoTones != null
        return when {
            isLight() && photo -> listOf(Color.White.copy(alpha = onPhoto), Color.White.copy(alpha = onPhoto - .06f))
            isLight() -> listOf(Color.White.copy(alpha = FrostFogTokens.LIGHT_CARD_ALPHA_TOP), Color.White.copy(alpha = FrostFogTokens.LIGHT_CARD_ALPHA_BOTTOM))
            photo -> listOf(lerp(Surface, Color.White, .04f).copy(alpha = onPhoto), lerp(Surface, Color.White, .02f).copy(alpha = onPhoto))
            else -> listOf(lerp(Surface, Color.White, .06f).copy(alpha = .78f), lerp(Surface, Color.White, .03f).copy(alpha = .82f))
        }
    }

    /** 照片上的卡片从薄往厚试，第一个让灰标签和彩标签都读得清的就是它：柔和的照片透得多，刺眼的照片雾就厚一点。 */
    private fun solvePhotoPane(): Float {
        val tries = if (isLight()) 76..92 step 2 else 78..94 step 2
        return (tries.firstOrNull { percent -> paneBacks(percent / 100f).all(::tagsRead) } ?: tries.last) / 100f
    }

    /** 底色 [back] 上的灰标签和六种彩标签是不是都 ≥ 4.5:1。标签垫着一层淡底，比直接写字更难读清。 */
    internal fun tagsRead(back: Color): Boolean {
        fun reads(ink: Color, soft: Color) =
            WhaleDynamicPalettePolicy.contrastRatio(ink.toArgb(), soft.compositeOver(back).toArgb()) >= WhaleDynamicPalettePolicy.TEXT_CONTRAST
        return reads(Ink2, neutralFill()) && CommunityHue.entries.all { reads(communityInk(it), communitySoft(it)) }
    }

    /**
     * 磨砂卡片上，字底下真正可能出现的颜色：隔着卡片最薄的两头，看页面上最浓、最淡的地方。
     * 字色按这些颜色推导，MaterialSurfaceTest 也按它们验对比度。不是磨砂卡片时为空。旗舰档顶边那条柔光落在内边距里，不写标签，不算在内。
     */
    internal fun paneBacks(onPhoto: Float = photoPane): List<Color> {
        if (!layeredGlass()) return emptyList()
        val page = photoTones?.let { tones -> listOf(tones.darkest, tones.lightest).map { photoVeil(0f).compositeOver(Color(it)) } }
            ?: (listOf(Bg) + FrostFogTokens.peakArgbs(isLight(), Bg.toArgb()).map { Color(it) })
        val (top, foot) = paneStops(onPhoto)
        return page.flatMap { back -> listOf(top.compositeOver(back), foot.compositeOver(back)) }
    }

    /** 磨砂卡片的底：上面迎光、下面收住。只是一层半透明渐变，不采样背景、不模糊、不离屏。 */
    fun liquidGlassCardBrush(): Brush = Brush.verticalGradient(colors = paneStops())

    /** 磨砂卡片的 1dp 描边：最上沿是一线镜面高光，往下很快隐去；浅色在底边留一丝墨线，白卡片在雾面上才有轮廓。 */
    fun liquidGlassRimBrush(): Brush = if (isLight()) {
        Brush.verticalGradient(0f to Color(0xFAFFFFFF), .45f to Color(0x8CFFFFFF), 1f to Color(0x1F18223C))
    } else {
        Brush.verticalGradient(0f to Color(0x66FFFFFF), .45f to Color(0x24FFFFFF), 1f to Color(0x17FFFFFF))
    }

    /** 正在用、已选中的那张卡：不透，比旁边的磨砂卡片实一层。 */
    fun activeCardSurface(): Color = if (!layeredGlass() || isLight()) Surface else lerp(Surface, Color.White, .08f)

    /** 胶囊顶端的提亮高光；哑光 / 工程与纯平档没有高光，上下同色。 */
    private fun capsuleTop(): Color = when {
        !layeredGlass() -> Surface
        isLight() -> Color.White
        else -> lerp(Surface, Color.White, 0.10f)
    }

    /**
     * 悬浮底栏胶囊底色。【T-120】三套材质同一层微透（[FloatingBarGeometry.capsuleAlpha]）：页面内容从胶囊背后穿过时
     * 隐约透过来，图标与文字始终压得住；胶囊以外不再画任何底色。
     */
    fun liquidCapsuleBaseBrush(): Brush {
        val alpha = FloatingBarGeometry.capsuleAlpha(isLight())
        return Brush.verticalGradient(colors = listOf(capsuleTop().copy(alpha = alpha), Surface.copy(alpha = alpha)))
    }

    /** 真折射底栏的底色：和微透胶囊同一个颜色；中间一样厚，靠边变薄（见 [com.rvc.app.ui.liquid.BarLensPolicy]）。 */
    fun barLensTint(): Color = capsuleTop()
    fun barLensVeil(): Float = FloatingBarGeometry.capsuleAlpha(isLight())

    /** 胶囊描边：浅色液态玻璃用一圈极淡墨线，叠在白卡片上也看得清轮廓；其余沿用各自的描边。 */
    fun liquidCapsuleRimBrush(): Brush = when {
        !layeredGlass() -> SolidColor(LineStrong)
        isLight() -> Brush.verticalGradient(colors = listOf(Ink.copy(alpha = .08f), Ink.copy(alpha = .14f)))
        else -> Brush.linearGradient(colors = listOf(Color(0x58FFFFFF), Color(0x20FFFFFF), Color(0x32FFFFFF)))
    }

    /** 悬浮底栏胶囊的柔和投影：没有收边带以后，靠它与描边把胶囊从内容上托起来。 */
    fun floatingBarShadow(): Color = Color.Black.copy(alpha = if (isLight()) .55f else .70f)

    // ===== 【去 AI 味 G1】分组列表与层级（深浅色都由皮肤基础色派生，不新增裸 ARGB） =====
    /** 分组底面：液态玻璃沿用卡片渐变，其余皮肤与纯平档为实色 Surface。 */
    fun groupSurfaceBrush(): Brush = if (layeredGlass()) liquidGlassCardBrush() else SolidColor(Surface)
    /** 浅色不描边、只靠底色分层；深色留极弱描边。 */
    fun groupRim(): Color = if (WhaleGroupPolicy.drawsRim(isLight())) Line else Color.Transparent
    fun rowDivider(): Color = Line
    /** 行内的值用正文黑，不再一律灰。 */
    fun rowValueInk(): Color = Ink
    fun groupFooterInk(): Color = pageInk2()
    /** 次要 / 强调按钮的中性底：不再铺主色粉底。 */
    fun neutralFill(): Color = Ink.copy(alpha = if (isLight()) .06f else .10f)

    /** 录音机：录制键实底（红）与字色、波形柱、播放头与时间刻度（只从皮肤基础色派生，深浅两套随之切换）。 */
    fun recordButtonFill(): Color = Danger
    fun recordButtonInk(): Color = OnPrimary
    fun waveformBar(): Color = Ink.copy(alpha = if (isLight()) .55f else .62f)
    fun waveformPlayhead(): Color = Danger
    fun waveformTick(): Color = Ink3

    /** 底部滑动液态水滴内层高光渐变。 */
    fun liquidLensFillBrush(): Brush = if (themeMode == "light") {
        Brush.verticalGradient(
            colors = listOf(Color(0xB8FFFFFF), Primary.copy(alpha = 0.18f), primarySoft()),
        )
    } else {
        Brush.verticalGradient(
            colors = listOf(Color(0x38FFFFFF), Primary.copy(alpha = WhaleDynamicPalettePolicy.INK_WASH_ALPHA), primarySoft()),
        )
    }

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

    // ===================== 液态玻璃多彩雾面背景（无自定义照片时）=====================
    /** 雾面底色即当前 Bg（浅色为暖雾白，深色为夜幕底）。 */
    fun frostFogBase(): Color = Bg
    /** 四团柔光：浅色 珊瑚桃 / 天空冰蓝 / 薰衣草 / 薄荷；深色为深邃微极光。 */
    fun frostFogBlobs(): List<FrostFogTokens.Blob> =
        if (themeMode == "light") FrostFogTokens.LIGHT_BLOBS else FrostFogTokens.DARK_BLOBS
    fun frostFogColor(blob: FrostFogTokens.Blob): Color = Color(blob.argb).copy(alpha = blob.alpha)

    // ===================== 模型库（PR-D2b）：浅色/深色各一套 =====================
    // 全部是纯色/半透明色，不使用任何离屏模糊（120Hz 红线）。

    private fun isLight(): Boolean = themeMode == "light"

    /** 用户自己的图片垫在播放键底下时压暗的浓度（纯白图片是最坏情况，由 ThemeInkContrastTest 校验）。 */
    const val COVER_MENU_ALPHA = .46f

    /** 音色卡底色与常态描边；选中时换主色描边。 */
    fun libraryCardSurface(): Color = Surface
    fun libraryCardRim(): Color = LineStrong
    fun librarySelectedRim(): Color = Primary
    /** 音色卡、社区卡、仓库里一条条音色的底与描边：液态玻璃是磨砂卡片，选中的那张换成实心；其余皮肤和纯平档照旧是实色。 */
    fun libraryCardBrush(selected: Boolean = false): Brush =
        if (layeredGlass() && !selected) liquidGlassCardBrush() else SolidColor(if (selected) activeCardSurface() else libraryCardSurface())
    fun libraryCardRimBrush(selected: Boolean = false): Brush = when {
        selected -> SolidColor(librarySelectedRim())
        layeredGlass() -> liquidGlassRimBrush()
        else -> SolidColor(libraryCardRim())
    }
    fun libraryMenuButtonBg(): Color = Color.Black.copy(alpha = COVER_MENU_ALPHA)
    fun libraryCoverButtonInk(): Color = Color.White
    fun libraryPlayingButtonBg(): Color = Primary
    fun libraryPlayingButtonInk(): Color = OnPrimary
    /** 声纹线：静止时是安静的灰，放着的时候换主色。 */
    fun voiceLineRest(): Color = Ink3.copy(alpha = .55f)
    fun voiceLineLive(): Color = Primary
    /** 音色小记号：凹槽底色上几根二级灰的声纹，不挑主色也不挑深浅。 */
    /** T-239 调色盘上第 [slot] 个音色的颜色；同一个位置浅色、深色下是同一个色相。 */
    fun blendHue(slot: Int): Color = (if (isLight()) BLEND_LIGHT else BLEND_DARK).let { it[Math.floorMod(slot, it.size)] }
    /** 调出来的音色的头像用的颜色：图片只做一份，不跟着浅色深色变。 */
    fun blendCover(slot: Int): Color = BLEND_LIGHT[Math.floorMod(slot, BLEND_LIGHT.size)]
    private val BLEND_LIGHT = listOf(Color(0xFFE8674C), Color(0xFF3E8FE0), Color(0xFF35A373), Color(0xFFE0A02E), Color(0xFF8B6BE0), Color(0xFFD95C98))
    private val BLEND_DARK = listOf(Color(0xFFF08A73), Color(0xFF6BAEF0), Color(0xFF5CC296), Color(0xFFEDBB5E), Color(0xFFA78FF0), Color(0xFFE984B4))

    fun voiceMarkBg(): Color = SurfaceAlt
    fun voiceMarkInk(): Color = Ink2
    /** 「＋ 导入模型」虚线卡。 */
    fun libraryImportTileBg(): Color = Primary.copy(alpha = if (isLight()) .05f else .07f)
    fun libraryImportTileDash(): Color = Ink3.copy(alpha = if (isLight()) .55f else .45f)
    fun libraryImportTileInk(): Color = PrimaryInk
    /**
     * 分类筛选 / 首页音色速切胶囊。选中只铺一层柔底加细边，不与「一键变声」抢主色；
     * 液态玻璃的卡片是半透明的，柔底压在上面分不出来，选中的换成实心胶囊：正文色作底、卡片色写字。
     */
    fun filterChipBg(): Color = SurfaceAlt
    fun filterChipRim(): Color = Line
    fun filterChipSelectedBg(): Color = if (layeredGlass()) Ink else primarySoft()
    fun filterChipSelectedRim(): Color = if (layeredGlass()) Ink else Primary.copy(alpha = if (isLight()) .30f else .36f)
    fun filterChipSelectedInk(): Color = if (layeredGlass()) Surface else PrimaryInk
    /**
     * 社区卡片的低饱和色，浅 / 深各一套：小标签按含义挑一种。
     * 字压在自己的淡底上，六套外观都 ≥ 4.5:1（CommunityCardTest 按这里的真实取值算）。
     */
    fun communityInk(hue: CommunityHue): Color = when (hue) {
        CommunityHue.SLATE -> if (isLight()) Color(0xFF475672) else Color(0xFFB3C0DA)
        CommunityHue.TEAL -> if (isLight()) Color(0xFF1F655C) else Color(0xFF8FCFC3)
        CommunityHue.AMBER -> if (isLight()) Color(0xFF7E4E16) else Color(0xFFE6BE8C)
        CommunityHue.VIOLET -> if (isLight()) Color(0xFF5F4A96) else Color(0xFFC6B6F0)
        CommunityHue.ROSE -> if (isLight()) Color(0xFF8E3F5E) else Color(0xFFEBB0C6)
        CommunityHue.OLIVE -> if (isLight()) Color(0xFF4C6128) else Color(0xFFBDD196)
    }
    fun communitySoft(hue: CommunityHue): Color = communityInk(hue).copy(alpha = if (isLight()) .12f else .18f)
    /**
     * 徽章与声纹环的颜色（T-163）：强调色带上 [at]（0..1，走过一圈接着往下数）那一格，压淡一点；[deep] 是渐变暗的那一头。
     * 色带的亮度是锁住的，所以 [badgeInk] 压在哪一格上都 ≥ 3:1，不用给每一种单独配色。
     */
    fun badgeTone(at: Float, deep: Boolean = false): Color {
        val calm = lerp(Color(AccentHue.argbAt(at - kotlin.math.floor(at))), Color(0xFF87898F), if (isLight()) .16f else .26f)
        return if (deep) lerp(calm, Color(0xFF10131C), .26f) else calm
    }
    fun badgeInk(): Color = Color.White
    /** 徽章内缘的一线高光。 */
    fun badgeRim(): Color = Color.White.copy(alpha = .34f)
    /**
     * 【T-111】分段控件（机架分段 / 音色来源 / 录音方式 / 注入方式）共用一套：
     * 中性槽里浮一枚滑块，选中靠明度与字重，不靠主色。槽用半透明中性底，放在页面、卡片、抽屉上都比底色深一档。
     */
    fun segmentTrackBg(): Color = neutralFill()
    /** 深色由卡片底提亮而来，不用 SurfaceAlt：哑光深色的 SurfaceAlt 比卡片还暗，滑块会陷进槽里。 */
    fun segmentSelectedBg(): Color = if (isLight()) Surface else Ink.copy(alpha = .22f).compositeOver(Surface)
    fun segmentSelectedRim(): Color = if (isLight()) Line else LineStrong
    fun segmentSelectedShadow(): Color = Color.Black.copy(alpha = if (isLight()) .10f else .28f)
    fun segmentInk(selected: Boolean): Color = if (selected) Ink else Ink2
    /** 圆角搜索框。 */
    fun searchFieldBg(): Color = SurfaceAlt
    fun searchFieldRim(): Color = Line
    /** 底部悬浮「当前音色」迷你条：半透明实色 + 描边 + 阴影，无模糊。 */
    fun miniBarBg(): Color = Surface.copy(alpha = if (isLight()) .95f else .92f)
    fun miniBarRim(): Color = LineStrong
    fun miniBarShadow(): Color = Color.Black.copy(alpha = if (isLight()) .14f else .45f)
    /** 音色参数底部弹层。 */
    fun sheetSurface(): Color = Surface
    /** 分组列表式抽屉（虚拟麦通道）：抽屉铺页面底色，里面的分组卡与各页面同一套深浅层次。 */
    fun sheetGroupedSurface(): Color = Bg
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
    // ===================== 总线首页（阶段 2-3）：与模型库同一套卡片语言 =====================
    // 全部派生自皮肤相关的基础 token（Surface / Line / Primary…），浅深色与三套皮肤自动适配；无模糊。

    /** 一键变声主按钮上的文字 / 图标：运行条恒为深色，用白；待命时压在主色上，自选的浅色系主色改用深字。 */
    fun busCtaInk(running: Boolean): Color =
        if (running) Color.White else Color(WhaleDynamicPalettePolicy.largeTextOnAccentArgb(Primary.toArgb(), OnPrimary.toArgb()))
    /** 主按钮左侧图标托底：待命态白色微透，运行 / 故障态取对应语义色。 */
    fun busCtaGlyphWell(running: Boolean, fault: Boolean): Color = when {
        fault -> Danger.copy(alpha = .24f)
        running -> Primary.copy(alpha = .24f)
        else -> Color.White.copy(alpha = .22f)
    }
    fun busCtaGlyphInk(running: Boolean, fault: Boolean): Color = when {
        fault -> Danger
        running -> Primary
        else -> busCtaInk(running = false)
    }
    /** 当前音色大图的状态光晕：故障红 / 运行绿 / 待命同模型库常态描边。 */
    fun busCoverHalo(running: Boolean, fault: Boolean): Color = when {
        fault -> Danger
        running -> Ok
        else -> libraryCardRim()
    }
    /** 耳返开关行：与下面几张卡同一层分组底；开启只多一圈极淡的主色边，状态由右侧开关说明。 */
    fun busToggleRowSurface(): Brush = groupSurfaceBrush()
    fun busToggleRowRim(on: Boolean): Color = if (on) Primary.copy(alpha = if (isLight()) .20f else .28f) else groupRim()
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
    /** 【T-120】滑杆的空槽、效果链的连线：全站同一种，压在卡片与中性槽上都看得出槽在哪里。 */
    fun sliderGroove(): Color = Ink.copy(alpha = if (isLight()) .12f else .18f)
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

/** “减弱动效”存在主偏好里的键：灵动岛的窗口不在主界面的组合树里，挂窗口时自己读一次。 */
internal const val REDUCE_MOTION_KEY = "glass_reduce_motion"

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
    const val DEFAULT_PRIMARY_ARGB: Int = 0xFFEC6A4A.toInt()
    const val CLAY_LIGHT_PRIMARY_ARGB: Int = 0xFFC96749.toInt()
    const val CLAY_DARK_PRIMARY_ARGB: Int = 0xFFDF8556.toInt()
    private const val OPAQUE: Int = 0xFF000000.toInt()

    fun skinDefaultPrimary(skin: String, light: Boolean): Int = when {
        skin == "clay" && light -> CLAY_LIGHT_PRIMARY_ARGB
        skin == "clay" -> CLAY_DARK_PRIMARY_ARGB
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
        val onPrimary = com.rvc.app.ui.design.WhaleDynamicPalettePolicy.bestOnColorArgb(primary)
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

    /** 每团柔光圆心处叠在页面底色上的实际颜色：文字直接写在页面上时，最难看清的就是这几个点。 */
    fun peakArgbs(light: Boolean, baseArgb: Int): IntArray =
        (if (light) LIGHT_BLOBS else DARK_BLOBS)
            .map { WhaleDynamicPalettePolicy.blendArgb(baseArgb, it.argb.toInt(), it.alpha) }
            .toIntArray()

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