# 原型对照发现

## 可直接量化的 CSS 基准
- 内容最大宽度：440px；页面 padding `6px 16px 100px`；区块 gap 12px。
- 模型 `.mc`：78% 宽、4:5、max-height 330、26px 圆角、相邻卡 scale .92 / opacity .55。
- `.mi`：底部 56px 上内边距，渐变到 `rgba(0,0,0,.8)`；标题 24px/600。
- `.bd`：12px 顶左；12px 字号、5×10 padding，激活时 scale(.8) → 1，400ms 回弹。
- `.cam`：34px；右上 10px；半透明黑+8px backdrop blur；图标17px。
- `.dots`：gap6；未选 6x6；选中 20x6，400ms 宽度回弹。
- range：30px 高、4px 轨、22px白 thumb，拖动 thumb 1.25 倍、数值变 accent。
- `.seg`：4px padding、14px 圆角，滑块 1/3 宽、11px 圆角、450ms cubic-bezier。
- `.tabs`：66px；选中 pill 56x30，上8px；选中 icon scale 1.1。

## 长期对照原则
- 保留三种已选材质（工程 / 磨砂 / 暖棕哑光）；原网页 liquid 被用户明确排除。
- 业务数据、模型导入、参数、机架、注入和音频状态必须来自真实 `RvcViewModel`，视觉层不得伪造运行数据。
- 静态构建/Gate/diff 只能证明工程不变量；最终视觉验收仍需要真机截图/录屏。

## v206 全面材质与空间审计（真机截图 2026-11-13）

### P0：磨砂层叠 / 伪白色子卡
- **证据**：v205 已有共享 `frostBackdrop`，但总线 hero、模型轮播、顶栏 chip 仍各自先绘制 `background(Surface...)` 后再叠 border；设置的主题 segmented 外还套 `glassMaterialCard`，设置材质卡选中态有两条连续 border。
- **根因**：同一视觉元素同时由通用玻璃、局部实色 Surface 和额外 rim 三个路径绘制，导致“卡内白矩形”和厚边。
- **v206 收敛**：所有 frost 普通卡、hero、模型轮播和 chip 统一走 `frostBackdrop(shape, rim)`；每个表面只允许一条 rim。segmented 去掉无语义外部 Card，SkinCard 删除第二条 inset border。

### P0：浅色 frost 缺少独立表面逻辑
- **证据**：旧 `frostBackdrop` 在浅色仅裸露模糊极光，未叠表面雾层；深色 smoke 也没有浅色等价物。
- **根因**：将深色的透明策略错误复用给浅色，色球、纯白 thumb 和 Surface 容易叠成突兀白块。
- **v206 收敛**：新增轻量 `FrostLightVeil`、深浅两套 sheen 与 light rim，浅色在模糊底图上有可读的白雾而非不透明白卡；颜色仍集中在 `GlassPalette`。

### P1：底部有效空间浪费
- **证据**：Shell `pagePadding.bottom=100dp`，五页各自又追加 `padding(bottom=24dp)`，等效留白 124dp；底栏可见本体为 66dp，上浮 10dp。
- **根因**：外壳和每页同时为同一底栏预留安全距离。
- **v206 收敛**：底栏安全空间统一由 Shell 提供 76dp，五页删去额外 24dp 尾部 padding。内容仍不会被 66dp 悬浮底栏遮挡。

### P2：性能和动效边界
- 真正的背景模糊继续只在 Shell 录制一次并作为共享图层裁取；卡片不再各自开启模糊。
- `减弱动效` 已统一使用 `snap` / 静态背景，避免保留无限 transition；实时 RMS 的波形仍仅由真实状态驱动。
- 本轮不触碰 RVC、HTP、采样、模型加载、注入和业务 StateFlow。

## v207 第二批专项：设置外观重叠与 Frost 灰色弧边

### P0：设置“外观”分组布局重叠
- **根因**：旧代码把主题分段控件和“减弱动效”开关行拆在不清晰的 Column/Box 作用域中；两块内容虽然没有业务依赖，却共享了入场和测量边界，真机小屏/字体变化时视觉上挤压、重叠。
- **修复**：外观固定为一个纵向组：section 标题 → 带说明与右侧开关的独立 Card → 独立主题 segmented。未用 offset、负间距、固定父高度或 zIndex 掩盖问题；文字行可自然扩高。

### P0：Frost 普通控件出现巨大灰色弧
- **根因**：v206 的通用 `glassMaterialCard` 使所有 frost 表面（包括连续信息卡、导航、普通控件）都继承 18dp 深色外投影；Chip、开关 thumb、分段 thumb 又追加局部 shadow。在共享模糊背景上叠加后，会形成远大于控件本体的灰色圆弧。
- **修复**：建立三层 Frost：
  - Control：无 shadow、无 rim、无 sheen，仅轻量表面色；用于 Chip、普通按钮/分段 thumb。
  - Card：单 rim + 5dp 轻分离阴影；用于信息/参数分组和悬浮底栏。
  - Hero：由页面自身运行态光决定；通用材质不再追加第二层外阴影；用于总线 Hero 与模型展示。
  同时移除 frost 开关 thumb、主题 segmented thumb 的 2dp 外投影。

### 影响范围与边界
- 已在总线、模型、机架、声卡、设置页扫描 `glassMaterialCard`/`frostBackdrop`/Chip/slider/switch 入口；普通卡默认走 Card，Hero 明确标注 Hero，顶栏 Chip 与控件走轻量路径。
- 未修改 RVC、HTP/QNN、模型加载/切换、音频、Root/注入、参数计算或导航业务逻辑。
- 构建/Gate/diff 可验证工程完整性，仍需真机在五页、深浅主题及三种皮肤下确认视觉结果。

## v208 底部导航栏结构统一

- **旧根因**：`GlassBottomTabs` 直接按 `skin` 分叉外边距（12/14dp）、高度（66/68dp）、上浮量（0/10/12dp），并分别定义选中背景的 56×30/15dp、60×52/19dp、62×56/28dp 几何；`glassTabsMaterial` 也额外给工程、磨砂、哑光三套不同外轮廓。因此切皮肤时不是只换材质，而是换了一整套导航布局。
- **v208 结构层**：新增唯一 `GlassBottomNavGeometry`：12dp 横向 inset、66dp 高度、-10dp 底偏移、五等分槽位、60×40dp 选中矩形、16dp 圆角、22dp 图标、11sp 标签及同一 500ms 位移 / 300ms 颜色 / 450ms 按压反馈。
- **v208 材质层**：`glassTabsMaterial` 统一使用 20dp 容器圆角；`GlassPalette.bottomNavIndicatorSurface/Rim/SelectedTint` 只按工程/磨砂/哑光与深浅主题改变颜色、透明度、边线、阴影，绝不改变几何。
- **关联组件审计**：顶栏 Chip、开关 thumb、主题 segmented thumb 已在 v207 走轻量 Control；普通卡走 Card、总线 Hero/模型展示走 Hero。其皮肤差异仅影响材质而非导航结构；本轮未扩大改动到它们，避免破坏已验收的业务控件。
- **验证边界**：代码检查可静态证明六种 skin×theme 组合共用同一 Geometry 和一套动画，但深浅主题下的视觉对比、系统安全区和触控体验仍需真机截图/录屏确认。

## v209 设置选择态与底栏安全区校正

- **材质卡根因**：三张卡片虽然同为 1dp border，但选中态直接使用不透明高饱和 Accent，缺少同色系的背景过渡；哑光 preview 用两根边线表达材质，语义不清。
- **修复**：新增 `selectionSurface/selectionRim` token。材质卡与主题分段都使用低饱和强调面 + 半透明 1dp rim；选择不会改变外部尺寸或边框厚度。哑光 preview 改为统一比例的暖色圆角实体，保留极轻上亮/下暗层表现低光泽。
- **主题分段根因**：外层依赖内容高度，视觉滑块 40dp 但点击 Text 高 48dp、靠 top padding 对齐，造成轨道、滑块和文字三套高度混用；未选项使用 `Ink3`，这是说明文字层级而不是可操作标签层级。
- **修复**：外轨显式 48dp、4dp inset，滑块与 label 行统一为 40dp；标签置于居中 Box，未选文字改 `Ink2`，选中滑块共用 selection token。
- **底栏根因**：v208 指示框仅 40dp 高，而图文实际高度约 22+4+13dp；末项“设置”更容易显出底框压字。Shell 没有把系统 navigation bar inset 和悬浮 tabs 作为两层空间处理。
- **修复**：indicator 改为 54dp / top 6dp，完整覆盖图标与标签且上下缓冲均衡；图文节奏调整到 top 9 + gap 4；tabs 使用 `navigationBarsPadding()` 让本体停在系统手势区上方，页面 `contentPadding` 用同一 navigation inset 补偿，避免遮挡且不把 66dp 本体扩张。
- **全局检查**：Chip、开关 thumb、主题 thumb 已有 v207 Frost Control 规则；模型卡、参数与普通卡未见底栏同类皮肤分叉。本轮只统一选择 token 与底栏安全区，不重写业务控件。

- 五页 Tab 的深色/浅色、三种材质、系统手势导航、页面滚动尾部、模型头像、机架开关与声卡自检仍需真机截图或录屏确认。
- 不能仅凭构建成功宣称视觉问题已完全消失。

## v210 紧凑化、深色控制台与底栏文字裁切

- **底栏文字裁切根因**：v208 的 indicator 40dp、v209 的 54dp 均接近或小于图标 22dp + gap 4dp + 11sp 标签的实际绘制高度；在字体的实际 ascent/descent 下，最右“设置”首先暴露背景未完整覆盖文字。v210 将唯一 Geometry 收敛为 56dp 高 / top 5dp，五个 Tab 继续共用同一位置公式，没有对单项 offset 补丁。
- **深色重量根因**：旧深色是近纯黑背景、白色滑块和大面积白 CTA 的直接对撞，卡片层级不足、控件视觉重量过高。v210 采用蓝灰三级 `Bg #0D0F13 / Surface #15171C / SurfaceAlt #1D2027`，未运行主按钮换为低透明强调色而非 `Ink` 白块，滑块和开关 thumb 改为 88% Ink 的中性亮面。
- **紧凑化规则**：五个主页面统一顶栏 top/bottom 为 16/2dp、主区块 gap 为 10dp；总线 Hero 内边距 12dp、波形 104dp，CTA 52dp。点击热区（底栏五等分、开关48dp、滑块30dp）不随视觉尺寸缩小。
- **模型重复状态**：卡片左上 badge 是唯一模型“使用中”状态；底部副标题只显示真实 modelId。下方“当前使用中”按钮仍是操作状态，不应删除。
- 以上为代码和构建可验证改动；三种材质、深浅主题、手势安全区和视觉密度仍需真机截图验收，不能仅由静态检查声明像素级通过。

## v211 全局紧凑控制台重构

### P0 根因
- **尺寸体系缺失**：虽然 v210 已收紧页面 gap，但标题、圆角、按钮、轮播、分段控件仍以各页历史常量为主，造成同一屏里存在 30sp 标题、46sp 数字、50/52dp 按钮与 20/26dp 圆角并存的“放大版设置页”观感。
- **控件亮度不统一**：开关启用态直接使用完整 Accent，深色模式会出现高饱和橙色轨道；滑块和开关拇指各自硬编码白色，浅深主题无法共同收敛。
- **模型信息冗余**：卡片下方第二行直接显示 modelId；当它等于角色显示名时，视觉上会变成重复模型名。
- **底栏裁切风险**：选中几何必须同时满足图标、标签和系统手势区；不可只改变某一个 tab 的 offset。v211 保持唯一 Geometry 和五等分，只收紧本体 66→64、indicator 56→54、图文起点 8→7，使图文总高仍在 indicator 内而容器上下留白一致。

### v211 统一规范
- 页面左右 16dp；区块 gap 10dp；普通卡圆角 16dp；按钮圆角 12dp；小控件 10dp。
- 页面标题 28sp；卡片标题维持 15–16sp；正文 13–14sp；说明 11–12sp；数据继续使用等宽字体。
- 主操作 48dp；次操作 44dp；开关外部热区仍 48dp；滑块 Canvas 命中层仍 30dp。
- 模型轮播最大 248×310dp、22dp 圆角、18dp 阴影；模型名与同值 modelId 不再重复显示。
- 主题分段 44dp 外轨 / 36dp 滑块；选中面继续使用低饱和 selection token，未选项保留 Ink2 可读性。
- 开关轨道改为 `SurfaceAlt → Accent` 的受控混色，拇指统一使用 Palette token，不再使用深色纯白大块。

### 验证边界
- 上述为源代码、构建与 Gate 可验证的结构修改。没有真机/模拟器控制链路，因此三种材质 × 深浅主题、系统手势区、字体缩放以及真实视觉密度仍需设备截图验收。
