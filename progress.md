## 2026-11-13 / v209 设置选择态与底栏安全区（进行中）
- 用户要求聚焦设置材质卡、主题分段、底部导航图文包裹和手势安全区，禁止仅靠加粗橙边或整栏 bottom padding 修补。
- 源码确认：材质卡选中 border 直接是完整 Accent；clay preview 是两条边线；主题分段用 40dp thumb + 48dp 文本热区 + top padding 对齐，未选标签取 Ink3；v208 底栏 indicator 40dp 高低于图标+标签实际占位，且 shell 未纳入 navigation inset。
- 当前改动：新增 Palette `selectionSurface/selectionRim`，材质卡和主题分段共用克制选择态；clay preview 改暖色圆角哑光块；分段外轨固定48/内行40并文字居中；底栏 indicator 54dp top6，图标/标签上移到9+4节奏；tabs 和页面内容由同一份 navigationBars inset 分层避让。
- 首轮 assemble 暴露该 Compose 版本无 `calculateBottomPadding` 扩展，已更正为 `WindowInsets.navigationBars.getBottom(LocalDensity)`；需要重新 clean build/Gate/diff 后才可交付。没有真机/模拟器链路，六种组合、手势横条距离和像素效果仍必须由真机截图验收。

- 用户明确要求三种皮肤不得再改变底栏的结构、尺寸、选中背景形状或动画，只能改变表面材质。
- 审计确认旧 `GlassBottomTabs` 按 skin 分叉 12/14dp 横向边距、66/68dp 高度、0/10/12dp 上浮量，以及三套 indicator 宽高/圆角；`glassTabsMaterial` 同样使用 0/26/34dp 容器轮廓。这是材质切换后底栏像三套组件的直接原因。
- v208 将结构收敛进 `GlassBottomNavGeometry`：12dp inset、66dp 高、-10dp 上浮、五等分项目、60×40dp/16dp 选中矩形、22dp 图标、11sp 标签与一致的切换/按压动画；Palette 新增底栏表面/rim/前景 token，仅做皮肤与深浅主题颜色分支。
- 普通全局控件已做只读审计：v207 后 Chip、开关 thumb、主题 segmented thumb 的 frost 规则已是 Control；不借本轮改动重写其它已经稳定的结构。
- 已完成一次离线 assembleDebug 验证；待最终 diff、Gate、提交及 clean APK 回验。无模拟器/真机控制链路，六种组合只能静态验证共享几何，视觉仍需用户真机截图。

- 用户指出两项 P0：设置“外观”区域开关/说明/主题 segmented 视觉重叠；frost 下普通控件周围有巨大灰色弧。
- 源码审计确认灰弧不是背景模糊扩散，而是 v206 通用 frost card 对所有表面都使用 18dp 黑色 shadow；连续卡、Chip、开关 thumb、主题 thumb 的额外 shadow 在共享模糊背景上叠加。
- 现已建立 `FrostLevel.Control/Card/Hero`：Control 无 rim/无 sheen/无外投影，Card 单 rim+5dp 轻阴影，Hero 不由通用组件叠阴影；总线 hero、模型展示明确 Hero，普通卡默认 Card，Chip/拇指走轻量路径。
- 设置“外观”改为严格纵向结构：标题 → 独立动效开关卡（文字+说明+右侧开关）→ 独立主题 segmented；不再依赖 Box 提前闭合、offset 或固定高度。Frost 分段 thumb/开关 thumb 去掉外投影。
- 已执行 v207 assembleDebug 与 Gate+diff，均退出 0；仍需提交、clean 验证、APK cmp/hash 交付。真机视觉验证仍待用户截图，不能将构建结果描述为视觉验收。

- 用户真机反馈“仍层叠”，全面检查证实不是单一 blur 问题：frost 共有背景图层已迁入，但 hero、模型轮播、chip、设置分段控件和材质卡仍存在独立 Surface / 双 border 的重复绘制。
- v206 将 frost 渲染收敛为“背景图层 + 单一表面雾层 + 单一 rim”：`frostBackdrop` 支持调用方提供唯一 rim；hero、轮播、chip 进入此路径；设置 segmented 移除无语义 GlassCard，SkinCard 只留一条状态 rim。
- 浅色 frost 新增独立 veil、sheen 和 rim，不能继续让深色透明策略直接穿透极光背景。
- Shell 原本 100dp 底栏 padding 与五页额外 24dp 尾部 padding 重复，统一改为 76dp Shell 安全区并删各页补偿。
- 已执行 assemble/Gate；真机视觉验证尚待用户截图，不能宣称视觉层叠已完全消失。

## 2026-11-13 / v205 参考包磨砂背景迁移
- 已只读审查用户提供的 `rvc-glass-compose-2.zip`（SHA-256：`4175ad48b96e09d40074406f8efee5cdd31107709af913b24a0e1eaea941fe79`），其参考实现的关键差异是：用单次录制/模糊后的共享背景图层为每张 frost 卡按根坐标裁取，而不是只给 Surface 加半透明白色。
- v205 将该机制以最小范围接入现有真实五页：新增 `GlassBackdrop.kt`；Shell 只录制一次 frost 极光+颗粒并提供 CompositionLocal；普通 frost 卡和悬浮底栏从该图层取样，再叠深色烟熏层与单条 rim。业务 ViewModel、音频、注入与三种皮肤的其他分支均不改。
- 首次编译揭示当前 Compose API 的 `IntSize` 与 DrawScope outline helper 所在包不同；已按实际编译器签名更正，未靠猜测提交。
- 已重新执行 clean offline assemble、快速 Gate、diff 检查，均通过；待提交和复制 APK，绝不自动安装。

## 2026-11-13 / v201 真机崩溃与胡桃头像修复（进行中）
- 用户真机实测：声卡页、设置页直接闪退；胡桃相机入口无法导入图片。
- 根因已从源码确认：两个页面都使用 `PaddingValues(bottom = (-2).dp)` 试图复刻网页负 margin，但 Compose 明确禁止负 padding；正好解释只在含 SectionLabel 的声卡/设置页组合时崩溃。
- 头像导入原本仅接受私有角色包目录，而扫描到的胡桃 ID 是 `disk:胡桃`；已改为经 `resolveRoleDir` 支持外部磁盘模型目录，并对图库 MIME 缺失回退扩展名、实际 Bitmap 头校验。
- 当前待完成构建、Gate、diff 与 APK 交付；绝不自动安装。
- 已完成：clean offline assemble、快速 Gate、`git diff --check` 均成功，提交 `bcea740 fix(v0.4.161a): 修复玻璃页崩溃与磁盘模型头像导入`；APK 已复制至 `/storage/emulated/0/源码/RVC音质修复/RVC变声_v201_修复声卡设置闪退与头像导入.apk` 并 `cmp` 回验。未自动安装。

## 2026-11-13 / v204 frost 单边框收敛（进行中）
- 在 v203 后继续对照网页 CSS：frost `.pn` / `.tabs` 都只有一条 1px border（`border-top-color` 只是同一条边的上缘色），Compose 却连续调用两个 `border(1.dp)`，实际会形成约 2dp 白色描边，是磨砂仍显厚的具体来源。
- 已改：通用 frost 卡片和底栏统一只保留一条网页规格边线，阴影继续承担顶面高光/层次；版本升为 `204 / 0.4.164a`。构建/Gate/diff 已完成并提交 `5ff3c09`；APK 已复制至 `/storage/emulated/0/源码/RVC音质修复/RVC变声_v204_收敛磨砂单边框.apk`，`cmp` 回验一致，未自动安装。

## 2026-11-11 / v84 总线页
- 已建立 v84–v100 持久化计划、发现记录和进度日志。
- 只读核对：原型 `.hero` 有运行态 600ms 边框与 `0 26px 70px -34px accent` 环境光；波形有两端透明遮罩。
- 已改：总线 Hero 仅在真实 `halActive` 时增加可动画化的强调边框和柔和环境光；WaveCanvas 增加两侧羽化；状态 2×2 格改为独立的 1dp 横/竖分隔线，去掉原先叠四边 border 造成的双线；去掉 LevelBar 无意义的无限 transition，避免静态电平条持续调度。
- v91 壳层：修正页面横向切换偏移单位。Compose 动画 lambda 接收 px，原来硬写 22 导致 xxhdpi 真机实际只平移约 7dp；现明确转换为 22dp 对应像素。同时去掉按 route 累加的整页入场时延，避免后面的页面总比前面的页面慢。构建、快速 Gate、差异检查均通过，提交 `538eeb8 fix(v0.4.51a): 修正跨页动效物理尺寸`。
- 未打中间 APK；按约定保留 Git 回退点，v100 才聚合最终 APK。
- 未打中间 APK；按约定保留 Git 回退点，v100 才聚合最终 APK。

## 2026-11-11 / v83 后续
- 用户要求持续打磨到 v100，以自己作为实际用户的体验为优先。
- 已将 Loop 恢复为 active，并建立 v84–v100 分阶段计划。
- 已读取并遵循 `planning-with-files-zh`、`executing-plans`、`verification-before-completion` 技能。
- 下一步：重新构建 v84 总线页改动，Gate 通过后提交；随后继续总线状态格、流程与进入动效。

## 已知约束
- 不自动安装 APK；不能用“构建通过”代替真实设备体验结论。
- 只使用真实 ViewModel 状态；视觉层不得伪造运行状态或音频值。

## 2026-11-11 / v92 设置材质预览
- 将设置页三种材质卡 36dp preview 从普通渐变改为实际 Canvas 材质提示：工程网格、磨砂双极光色球、哑光暖棕高低边缘；不改变真实 `glassSkin` 偏好读写。
- 版本升为 `92 / 0.4.52a`。
- 已重新验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0。

## 2026-11-11 / v93–v100 收尾交付
- v93：对齐原型 desktop app canvas（>=520dp 时 440×min(height,860dp)、32dp 圆角、外框与投影）。
- v94：主题分段控件保留网页 40dp 视觉块、扩展到 48dp 可触热区并补 Tab 语义；chip 改回网页 12×7dp padding，OK 状态点补 3dp 外扩光环。
- v95：设置延迟卡从横向 legend 恢复为三条带分隔的全宽 KV 行与圆形色点。
- v96：声卡自检按钮移出诊断卡，步骤默认改为描边空圆，信息卡补网页式分隔线；机架链路分隔改短横线。
- v97：模型轮播容器留足 344dp 避免 max 330dp 卡被裁切；总线角色副标题改为真实 key/idx/rms，移除网页没有的采集源额外卡，运行时流程节点统一强调。
- v98：大标题与导航可访问性收敛，机架副标题回归网页语汇，设置版号不再常驻暴露调试入口。
- v99：注入目标 tags 扩展为 48dp 最小触达并补选择语义。
- v100：完整 clean assemble + Gate + diff 检查通过，APK 已复制并 cmp 回验：`/storage/emulated/0/源码/RVC音质修复/RVC变声_v100_网页细节收敛.apk`。
- 未安装 APK；未做真机 UI/音频通路验证，不把构建验证描述为真机体验结果。

## 2026-11-12 / v102–v200 重开
- 用户指出“按钮、底栏状态栏动画、模型相机”仍不够接近网页，要求持续高保真打磨至 v200；要求相机图标必须具备给模型设置图片的真实功能。
- 本轮先实施模型头像 SAF 选择→复制到角色目录 `avatar.*` 的真实闭环，随后再逐批处理按钮按压/底栏回弹和原型逐项比对。

## 2026-11-11 / v101 继续细节收敛
- 原型复核后收紧总线电平条至网页的 4dp，状态格改为 14×16dp 内边距，流程标签/小字恢复 13/11sp；机架 pills 从 11sp 收敛为网页 13sp。
- 版本升为 `101 / 0.4.61a`，提交 `9e10906 feat(v0.4.61a): 收敛总线与机架排版密度`。
- 验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均通过。

## 2026-11-12 / v102–v104 首批可操作控件收敛
- v102：模型卡右上 34dp 相机图标不再是装饰。点击后由 SAF 选择 PNG/JPEG/WebP，图片被复制到对应角色私有目录 `avatar.*`，轮播以 `avatarRevision` 刷新真实缩略图；失败通过已有 notice 反馈。
- v103：模型“使用”主按钮补网页 `.btn:active { scale(.97) }` 的按压回弹，减弱动效时即时落位。
- v104：底栏每项补网页的按下图标 `.88 → 选中 1.1` 回弹，保留原有 500ms pill 位移与真实 tab 路由。
- 已验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check`。
- v105：总线启动/停止主按钮、机架开关、声卡注入 targets 都补网页定义的 .97/.94/.95 按压缩放和弹性回位；不改变任何真实业务调用。
- Gate 首次因源码模式检查要求保留 `.clickable(enabled = enabled)` 文本而拦截，已在等价的 interactionSource 写法旁标注禁用语义，再构建/Gate/diff 通过。
- v106：模型轮播头像从 AndroidView 主线程 Bitmap 解码改为 `produceState + Dispatchers.IO + RoleAvatar.decodeScaled`，相机换大图时不阻塞轮播、底栏与动画；Compose Image 以 Crop 呈现。
- v107：模型轮播从 LazyRow 默认的“item 起点对齐”改为按 viewport 与 item 实测尺寸居中，对齐网页 `scrollIntoView({inline:'center'})`；初始当前角色与点击卡片均走同一算法。
- 该批首次尝试调用 LazyListState.animateScrollBy，当前 Compose 版本没有该扩展；已改为 `animateScrollToItem(index, offset)` 计算偏移，重新构建/Gate/diff 通过。
- v108：声卡注入 tags 的左侧主题色短标记与文字间距从硬切换改为网页 `.tg button::before` 同类 300ms 0→8dp 过渡，开启/关闭目标时文字不会跳位。
- v109：底栏 tab 图标与文字颜色由即时 if 切换改为网页 `.tabs button { transition:color .3s }` 对应 300ms 色彩过渡，和指示 pill 位移、icon 回弹同步。
- v110：无真实头像时的模型 generated flame 从一次性伸缩改为网页 `.fl` 的 2.2s alternate 呼吸（.90↔1.12）；减弱动效时不创建无限 transition。
- v111：设置页工程/磨砂/哑光三张材质卡补网页 `.sk button:active { transform:scale(.96) }` 的按压反馈，切皮肤仍走真实 glassSkin StateFlow/prefs。
- v112：机架开关的 thumb/按压回弹也接入真实 glassReduceMotion；此前该控件无条件 tween，和“减弱动效”承诺不一致。
- v113：总线 hero 的角色位从音乐符号占位替换为与模型卡一致的 RoleAvatarView；相机导入的 avatar.* 会同时出现在首页与轮播，缺图才使用同一名字渐变回退。

## 2026-11-12 / v114 背景与底栏细节（进行中）
- 网页复核发现工程皮肤应保留 `.app::before` 单束强调色环境光，磨砂则是三色极光叠加 `.bgx::after` 细颗粒；此前 Compose 仅 frost 三色极光，工程缺少可见背景层次。
- 当前实施：工程背景补随真实 `halActive` 在 1s 内增亮的单束环境光；磨砂补稳定细颗粒阵列（不使用随机噪点，避免重组闪烁）；底栏文字/图标的原型 top=12、gap=5 对齐，修正此前整体上浮 4dp。
- 版本升为 `114 / 0.4.74a`；构建验证待完成后提交。

## 2026-11-12 / v115 页面错峰入场
- 按原网页 `.page.on > *` 与 JS `animationDelay = k * .045s`，新增通用 `GlassEntrance(index)`：稳定顶级区块使用 550ms fade + 10px rise，延迟每区块 45ms；减弱动效时改 `snap()`，不保留无限调度。
- 已先覆盖总线（标题、Hero、流程、状态格）与模型（标题、轮播、dots、使用按钮、参数卡），避免把实时 RMS/吞吐子节点包进动画而随重组反复播放。
- 中途 Gate 拦截了 `tween(if (reduceMotion)...)` 的文本规则；已改成 `snap()/tween()` 分支，再次执行构建、Gate、diff 均通过。
- 版本升为 `115 / 0.4.75a`，提交 `7960886 feat(v0.4.75a): 还原页面分区错峰入场`。

## 2026-11-12 / v116 机架分区错峰入场
- 将 v115 的 `GlassEntrance` 扩展到机架页四个稳定顶级分区：标题、总开关、效果链路 pills、连续模块容器，按网页 45ms 节奏依次入场。
- 声卡/设置页本轮仅做结构核查，没有为了凑批次改动；它们的 section label 与卡片需在下一批组合为稳定块后再套错峰，避免列表/自检状态更新误触发动效。
- 版本升为 `116 / 0.4.76a`；`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 已通过，提交 `51d1404 feat(v0.4.76a): 还原机架分区错峰入场`。

## 2026-11-12 / v117 声卡分区错峰入场
- 将网页 45ms 入场节奏扩展到声卡页：标题、采集源+注入目标、注入主开关、状态卡、自检标题+步骤卡+按钮。
- 自检卡和按钮维持同一个 `GlassEntrance` 作用域，因此真实自检状态/文本更新只重组内容，不重新触发入场；AudioPolicy 探测也仅更新状态卡内容。
- 首次编译因自检按钮被提前移出其状态变量的 Compose 作用域失败；已将外层 `GlassEntrance` 的闭合移到按钮之后，再次构建、Gate、diff 通过。
- 版本升为 `117 / 0.4.77a`，提交 `5caf5f0 feat(v0.4.77a): 还原声卡分区错峰入场`。

## 2026-11-12 / v118 设置分区错峰入场
- 将网页的 45ms 分区节奏覆盖设置页五组稳定内容：标题、端到端延迟、三材质选择、外观（主题分段+减弱动效）、设备信息。
- 外观分组把主题分段与动效开关放在同一作用域，主题/偏好 StateFlow 更新只刷新控件状态；设备卡的 5 连击调试入口也保留真实行为。
- 已执行 `assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check`，均通过；版本 `118 / 0.4.78a`，提交 `b6ca47b feat(v0.4.78a): 还原设置分区错峰入场`。

## 2026-11-12 / v119 机架模块展开曲线
- 对照网页 `.mb { transition:grid-template-rows .4s cubic-bezier(.2,.8,.2,1) }`，机架各模块由默认 `animateContentSize()` 弹簧改为 400ms 同曲线，避免参数区展开/关闭时多余回弹。
- 减弱动效走 `snap()`，保持现有真实模块开关、参数 StateFlow 和五段 EQ 完整不变。
- `assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均通过；版本 `119 / 0.4.79a`，提交 `0250e60 feat(v0.4.79a): 对齐机架模块展开曲线`。

## 2026-11-12 / v120 滑块按住反馈
- 对照网页 `input[type=range]:active::-webkit-slider-thumb { transform:scale(1.25) }`，模型页原生 `HtmlRange` 增加拖动状态与 22dp→27.5dp thumb 缩放，250ms `.3,1.6,.5,1` 回弹；现有拖动时数值强调色与离散真实参数写入保持不变。
- 减弱动效走 `snap()`；没有修改模型、音频或推理逻辑。
- `assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均通过；版本 `120 / 0.4.80a`，提交 `25ccb7a feat(v0.4.80a): 还原滑块按住反馈`。

## 2026-11-12 / v121 机架网页规格滑块
- 移除机架参数区与网页规格不一致的 Miuix Slider，换成 Canvas range：30dp 热区、4dp 轨道、22dp 白色 thumb、强调色进度，拖动时放大至 1.25 倍并让数值切强调色。
- 手势输入按宽度映射到 min/max 后继续由既有 `snapRackStep` 离散化，并通过原 `onWrite` 写回真实高通、噪声门、EQ、压缩器参数；不改变业务层。
- 减弱动效使用 `snap()`；构建/Gate/diff 已通过。版本 `121 / 0.4.81a`，提交 `ef8ad0f feat(v0.4.81a): 统一机架网页规格滑块`。

## 2026-11-12 / v122 总线主按钮状态图标
- 对照原型 `#orb` 的 `#i-play/#i-stop`，总线主按钮补原生 Canvas 播放/停止 glyph；图标只由真实 `halActive` 派生，和文字、底色共用同一运行状态。
- 保留已有 58dp 高度、18dp 圆角、.97 按压反馈和真实 `vm.setHalActive(!running)` 操作；不伪造运行时长。
- `assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均通过；版本 `122 / 0.4.82a`，提交 `1376eda feat(v0.4.82a): 对齐总线主按钮状态图标`。

## 2026-11-12 / v123 减弱动效自检旋转修正
- 发现声卡自检 spinner 虽将角度设为 0，却仍会在“减弱动效”下创建 `rememberInfiniteTransition`；与网页全局 motion off 和 App 节能承诺不一致。
- 现将减弱动效分支改为仅画静态 285° 描边并提前返回；只有真实自检进行且动效允许时才创建 800ms 无限旋转。
- `assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均通过；版本 `123 / 0.4.83a`，提交 `7967d91 fix(v0.4.83a): 减弱动效停止自检旋转调度`。

## 2026-11-12 / v124 磨砂卡片悬浮层次
- 对照网页 frost `.pn` 的 `inset 0 1px 0 rgba(...,.14), 0 18px 40px -24px rgba(...,.55)`，发现 Compose 通用 frost card 只有双描边、没有外部软阴影，材料观感偏平。
- 在 `glassMaterialCard` frost 分支补 18dp 软阴影（深色 ambient/spot alpha 近似网页阴影），保留 46% 半透明表面、顶部高光与边线；工程和暖棕哑光分支不变。
- 构建/Gate/diff 通过；版本 `124 / 0.4.84a`，提交 `53f5b66 feat(v0.4.84a): 细化磨砂卡片悬浮层次`。

## 2026-11-12 / v125 状态颜色过渡
- 对照网页 `.st b` 与 `.kv > span:last-child` 的 `transition:color .3s`，总线 2×2 状态格和声卡信息卡原本会在真实引擎/AudioPolicy 状态变化时瞬间跳色。
- 现使用 300ms `animateColorAsState` 平滑过渡到 ok/secondary/disabled 色；减弱动效直接 snap，真实状态值和信息探测来源不变。
- 首次编译漏引 `animateColorAsState`，已补入后重跑构建/Gate/diff 通过；版本 `125 / 0.4.85a`，提交 `9e8dc4f feat(v0.4.85a): 平滑状态值颜色反馈`。

## 2026-11-12 / v126 模型使用徽标色彩
- 对照网页 `.bd` 与根 `--acc` 颜色过渡，模型卡“使用中”徽标此前直接取当前 accent，在模型切换期间会比 Shell 的 700ms 主题色过渡更早跳色。
- 徽标改为单独 300ms 颜色过渡；出现/回弹仍保留既有 400ms .8→1 动效，减弱动效 snap，实际使用状态仍只来自 `currentRoleId`。
- 首次构建缺 `animateColorAsState` import，补齐后构建/Gate/diff 通过；版本 `126 / 0.4.86a`，提交 `ab9de01 feat(v0.4.86a): 平滑模型使用徽标色彩`。

## 2026-11-12 / v127 模型状态过渡
- 对照网页 `.dots i { transition: width .4s, background .3s }` 和 `.btn { transition: background .3s, color .3s }`：模型轮播指示点此前仅宽度回弹、背景会硬切；“使用模型”按钮在真实 `currentRoleId` 回调到达时也会突然变为当前态。
- 现为 dots 补 300ms 背景色过渡，为使用按钮补 300ms 背景/文字色过渡；减弱动效使用 snap，点击、角色设置与真实状态来源均未改动。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `127 / 0.4.87a`。

## 2026-11-12 / v128 底栏状态栏细节
- 对照网页 `.tabs .pl` 与 `.tabs button`：pill 的主题色来自 CSS `--acc`，网页在角色/强调色变化时自然连续过渡；选中 tab 本身只改变颜色，不改变字重。
- 现为 Compose 底栏 pill 补 300ms 强调色过渡，并把选中标签字重固定为原型的 500，消除选中切换时的文字宽度/基线跳动；路由、press 回弹、语义和原 500ms pill 位移保持不变。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `128 / 0.4.88a`。

## 2026-11-12 / v129 机架状态微动效
- 对照网页 `.sw { transition: background .3s }` 与 `.fp { transition: .35s }`：机架开关轨道和效果链路 pills 仍会在真实参数开关变化时瞬间跳色。
- 现为开关轨道补 300ms 色彩过渡，为链路 pills 的前景/背景补 350ms 色彩过渡；thumb 的既有 450ms 位移与真实 rack 状态/参数写入保持不变，减弱动效仍走 snap。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `129 / 0.4.89a`。

## 2026-11-12 / v130 设置主题与材质选择过渡
- 对照网页 `.seg button { transition: color .3s }`、`.sk button { transition: .3s }`：主题分段文字与材质选择卡边框/底材此前会在真实 prefs 状态写回后硬切。
- 现为主题分段文字补 300ms 色彩过渡；为三种真实材质选择卡补 300ms 背景/描边过渡，并保留已有 .96 按压、真实 `glassSkin` 写入、减弱动效 snap。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `130 / 0.4.90a`。

## 2026-11-12 / v131 总线主按钮状态反馈
- 对照网页 `.go { transition: background .35s, color .35s, transform .25s }`：总线启停按钮已有按压缩放，但真实引擎启停回调到达后，背景/图标/文字此前硬切；且减弱动效未覆盖该按压动画。
- 现为背景与前景补 350ms 过渡，并使按压缩放在 `glassReduceMotion` 下使用 snap；启停仍直接调用既有 `vm.setHalActive(!running)`，无业务层变动。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `131 / 0.4.91a`。

## 2026-11-12 / v132 暖棕哑光开关材质
- 对照网页 clay `.sw`：关闭态应为 s2 的内凹轨道，开启态是 `75% accent + s2`，thumb 应使用 s1 软质表面而非 frost/工程通用纯白。
- 现让 Compose 开关在 clay 皮肤下按该层次计算轨道色，并将 thumb 改为真实 `Surface`；非 clay 皮肤保持原白色 thumb。既有开关状态、按压、位移动效、无障碍与真实 ViewModel 写入不变。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `132 / 0.4.92a`。

## 2026-11-12 / v133 声卡注入标签状态过渡
- 对照网页 `.tg button { transition: .3s }`：注入目标标签已有左侧标记宽度过渡，但按压、边框、底色和文字仍有硬切；“减弱动效”也未覆盖 tag 动画。
- 现补 tag 的 300ms 边框/底色/文字过渡，并让按压/短标记在减弱动效下走 snap；目标集合仍只经 `vm.setInjectTargets` 真实写入。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `133 / 0.4.93a`。

## 2026-11-12 / v134 声卡自检反馈细化
- 对照网页 `.s` / `.msg` / `.btn`：自检三步的文字、圆环、完成填充、消息色和开始按钮应随真实状态以 .3s 或按压 .25s 连续反馈。此前 Compose 仅边框卡片有过渡，步骤与操作按钮仍显突兀。
- 现为三步圆环填充/描边/文字、消息补 300ms 色彩过渡；开始/重新自检按钮补 .97 按压回弹，所有动画受 `glassReduceMotion` 约束。自检命令、成功判定和失败文案未改。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `134 / 0.4.94a`。

## 2026-11-12 / v135 总线流程节点状态层次
- 对照网页 `.ic { transition:.5s }` / `body.run .ic`：流程节点在真实引擎状态变化时应同时过渡边框、图标和轻铺强调色背景；此前 Compose 只有边框/图标硬切，节点容器底材保持不变。
- 现将节点边框、背景和 glyph 统一改为 500ms 状态过渡；运行态背景采用 13% accent 混入 Surface，对齐网页 `color-mix(in srgb, accent 13%, s1)`，减弱动效 snap。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `135 / 0.4.95a`。

## 2026-11-12 / v136 总线电平条量程语义
- 对照网页 `.bar` / `.bar i`：底层应始终是绿→黄→红安全量程，实时电平只通过 s2 覆盖层以 90ms linear 从右侧收缩；此前 Compose 画成单色填充，丢失原型的削顶风险语义。
- 现改为固定安全色带 + `SurfaceAlt` 右侧遮罩，遮罩宽度仅由真实 RMS level 派生；减弱动效使用 snap。没有改变采样、RMS、引擎或波形数据。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `136 / 0.4.96a`。

## 2026-11-12 / v137 总线流程扫光时序
- 对照网页 `.ln:nth-child(4/6)::after`：三段流程连线都按 1.4s 扫光，但第二、三段分别延后 200ms/400ms，形成从采集到注入的方向感。Compose 之前三束光同相运动，视觉上像同步闪烁。
- 现为 `FlowConnector` 增加真实仅视觉的 delay 参数，并在总线三段连线传入 0/200/400ms；运行态仍只由真实 halActive 决定，减弱动效仍不创建无限 transition。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `137 / 0.4.97a`。

## 2026-11-12 / v138 模型调校入口按钮
- 对照网页 `.btn`：模型页“按我的声音调校”入口是实际可操作按钮，需具备同类 .97 按压回弹及 disabled 的边框/文字反馈。此前它能打开真实 VoiceProfileDialog，但视觉上像静态信息条。
- 现补 InteractionSource 按压回弹、禁用/可用的 300ms 边框和文字色过渡；点击仍只打开既有真实 3 分钟录音→分析→预设写回流程，减弱动效 snap。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `138 / 0.4.98a`。

## 2026-11-12 / v139 机架旁路淡出
- 对照网页 `#mods { transition: opacity .3s } #mods.off { opacity:.35 }`：总机架关闭后参数区应保留但以 300ms 渐隐，之前 Compose 直接把 alpha 设为 .35，视觉是闪断。
- 现将连续模块容器透明度改为真实 `rackEnabled` 派生的 300ms 过渡；禁用交互、参数保留及所有真实 StateFlow 写入逻辑不变，减弱动效 snap。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `139 / 0.4.99a`。

## 2026-11-12 / v140 模型相机入口按压反馈
- 对照网页 `.cam`：相机是独立的模型图片导入按钮。虽已接通 SAF→avatar.* 导入，但此前点击反馈依赖整张模型卡的外层 clickable，用户难以区分“选模型”和“改图片”。
- 现把相机按钮抽为显式 onClick，保留同一真实导入链路，并补 .92 按压回弹；减弱动效 snap。模型卡点击选中/居中行为未改。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `140 / 0.4.100a`。

## 2026-11-12 / v141 模型轮播浮层层次
- 对照网页 `.mc { box-shadow:0 22px 40px -22px #000 }`：模型轮播卡此前只有边框和缩放/透明度，缺少选中卡抬起的投影层次，视觉中心不够明确。
- 现为卡片补 22dp 软阴影，选中/相邻预览间以 400ms 同步过渡阴影强度；轮播尺寸、居中算法、头像与角色选择业务逻辑不变，减弱动效 snap。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `141 / 0.4.101a`。

## 2026-11-12 / v142 滑块读数反馈
- 对照网页 `.sl output { transition: color .2s } .sl.d output { color:accent }`：模型与机架滑块读数在真实拖动开始/结束时此前硬切强调色。
- 现为两类 Canvas slider 的等宽数值补 200ms 色彩过渡；值仍经原来的离散步进写回真实 ViewModel，减弱动效 snap。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `142 / 0.4.102a`。

## 2026-11-12 / v143 减弱动效强调色门禁
- 审计发现 Shell 的根 `--acc` 色彩仍使用 `tween(if (reduceMotion) 1 else 700)`；视觉上接近静止但依然创建动画，与其它已改为 snap 的减弱动效控件不一致。
- 现改为减弱动效分支直接 `snap()`；模型切换正常时仍按网页 700ms 过渡，强调色的真实来源仍是 currentRoleId 对应角色序号。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `143 / 0.4.103a`。

## 2026-11-12 / v144 总线连线基线反馈
- 对照网页 `.ln` / `.ln::after`：运行态流程连线不仅有扫光，2px 基线也从 ln2 过渡为低透明强调色；此前 Compose 只有短扫光，扫光经过后链路仍偏灰。
- 现为三段流程基线补 300ms 色彩过渡，并保留既有 0/200/400ms 扫光时序；真实运行态仍由 halActive 驱动，减弱动效不创建扫光且基线 snap。
- 本轮验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；版本升为 `144 / 0.4.104a`。

## 2026-11-12 / v145 按钮状态与底栏减弱动效
- 对照网页 `.btn.pri.cur`，模型页“当前使用中”由 `SurfaceAlt` 改为 `Surface(s1)` 实底，并补 `LineStrong(ln2)` 轮廓的 300ms 过渡；保留既有真实 `currentRoleId` 逻辑、按压和禁用规则。
- 对照网页底栏的 pill / 色彩 / 图标三层状态，统一将“减弱动效”分支由 1ms tween 改为真正 `snap()`，正常模式仍是网页对应的 500ms pill、300ms 色彩与 450ms 图标回弹。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v146 暖棕开关开启层次
- 对照网页 clay `.sw::after`：关闭 thumb 保持 `s1` 暖棕软质面，开启 thumb 变为白色。此前 Compose 两态皆为 `Surface`，使开关开启时缺少抬起高光。
- 只修改真实 `on` 状态派生的 thumb 表面；实际注入、机架、设置开关写入和 48×28/22dp 尺寸未改。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v147 暖棕开关实体阴影
- 对照网页 clay `sh2`，暖棕开关 thumb 从通用 2dp 阴影改为紧凑的独立 4dp 软阴影；关闭态暖棕实体、开启态白色高光维持 v146 的状态层次。
- 非 clay 皮肤仍保持原有阴影；不改变真实开关写入、点击范围或动画状态。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v148 暖棕悬浮底栏材质
- 对照网页 clay tabs 的 14dp 边距、12dp 底距、68dp 高/34dp 圆角胶囊，移除外层的提前裁剪，并让 shadow、clip、背景与边框共用 34dp shape，修正暖棕底栏外阴影被裁切、轮廓仍显直角的问题。
- 不改变 tab 路由、真实选中状态、pill 位置或无障碍语义。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v149 模型调校按钮材质
- 对照网页普通 `.btn`，模型“按我的声音调校”按钮由 frost 下过透的 30% Surface 改为启用时 s1 实底；未选择模型的禁用态维持较低透明度。
- 保留真实 VoiceProfileDialog 启动、按压回弹、禁用条件及颜色/边框过渡。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v150 模型相机焦点层
- 对照网页 `.cam` 的半透明/blur 浮层，在原生 Compose 中为真实头像导入按钮补低透明白色边缘环：常态 24%，按压 48%，解决明亮头像上相机入口轮廓消失的问题。
- 相机仍直接走 SAF → `avatar.*` → 缩略图刷新链路；未改变模型选中手势或轮播。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v151 声卡注入标签紧凑化
- 将声卡注入 tag 的 48dp 无障碍触控热区与网页的紧凑视觉实体拆分：外层保持 48dp，内层恢复 `.tg button` 的 9dp 垂直 padding，按压缩放只作用于视觉 pill。
- 真实目标集合仍只通过 `vm.setInjectTargets` 修改；标签语义、状态色、短标记动画均保留。
- 初次构建因外层 Row 参数缺逗号失败，已按报错修复后重新构建；最终 `assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0。

## 2026-11-12 / v152 声卡自检按钮材质
- 对照网页独立 `.btn`，声卡“开始自检/重新自检”从 frost 下过透的 30% Surface 改为空闲时 s1 实底，真实 selfTesting 时降为低对比 Surface；文字与背景均 300ms 过渡。
- 保留真实自检命令、失败提示、按压反馈和 `selfTesting` 禁用语义。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v153 暖棕机架链路 pills
- 对照网页 clay `.fp` / `.fp.on`，暖棕机架链路 pill 改为未激活 s1 软质实体、激活时 13% accent 混入 Surface，并分别补紧凑软阴影，避免沿用 frost/engineering 的扁平 s2 观感。
- 真实 rackEnabled 与各模块状态、350ms 状态色过渡、布局和触控行为均不变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v154 磨砂顶栏 chip
- 对照网页 frost `.chip`，为 Root/模型数量等真实状态 chip 补紧凑软阴影、顶部高光与第二层边线；透明底仍是 46% Surface，不改变状态文本或点击行为。
- 工程、暖棕材质不套 frost 的玻璃阴影，保持三种材质明确分层。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v155 暖棕主题分段控件
- 对照网页 clay `.seg` / `::before`，为主题分段的 s2 轨道及 s1 选中滑块分别补软质阴影层，消除仅换色但结构扁平的问题。
- 主题 StateFlow、450ms 位置动画、48dp 触控热区与 Tab 语义均不变；非 clay 保持普通网页阴影。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v156 暖棕总线主按钮
- 对照网页 clay `.go`，总线停止态由 Ink 改为 Surface(s1) 暖棕实体，文字改为 Ink；运行态仍由真实 halActive 驱动 accent，并增加随运行态过渡的强调色软投影。
- 非 clay 继续使用网页深色主按钮；真实启停、图标、按压回弹和状态色过渡均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v157 暖棕材质选择卡
- 对照网页 clay `.sk button` / `.on`，材质选择卡在暖棕主题下补 16dp 软质实体阴影；选中态补随真实 `glassSkin` 300ms 过渡的 accent inset ring。
- 三个材质真实 prefs 写入、按压 .96、预览 Canvas 与非 clay 的卡片逻辑保持不变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v158 暖棕总线流程节点
- 对照网页 clay `.ic`，总线四个 44dp 流程节点在暖棕下由 s2 改为 s1 浮起实体，并补常态/运行态的紧凑软影；运行态保留真实链路 accent 与既有 500ms 过渡。
- 节点图标、流程连线、真实 halActive/rack/inject 状态判断均未修改。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v159 暖棕模型使用按钮
- 对照网页 clay `.btn:active`，模型“使用/当前使用中”按钮在暖棕下改为 6dp 实体阴影；按下时取消缩放、阴影归零，当前态 Surface 同时下压到 SurfaceAlt。
- 工程/磨砂仍保持 `.97` 按压回弹；真实模型切换、`currentRoleId` 状态和按钮禁用规则不变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v160 暖棕模型调校按压
- 对照网页 clay 普通 `.btn`，模型“按我的声音调校”在暖棕下补 6dp 实体阴影；按下取消缩放、阴影归零、可用态 Surface 下压到 SurfaceAlt。
- 工程/磨砂的原 `.97` 回弹、真实 VoiceProfileDialog、禁用条件及文本/边框过渡均保留。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v161 暖棕声卡自检按压
- 对照网页 clay 普通 `.btn`，声卡自检按钮在暖棕下补 6dp 实体阴影；按下取消缩放、阴影归零、可用态 Surface 下压到 SurfaceAlt。真实 selfTesting 时仍优先展示禁用低对比状态。
- 初次构建遗漏 `shadow` import 报错，已补入后重跑；工程/磨砂 `.97` 回弹、真实自检和失败提示都未改变。
- 最终 `assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v162 暖棕注入标签
- 对照网页 clay `.tg button/.on`，声卡标签在暖棕下改为未选 Surface(s1) 浮起、选中 SurfaceAlt 内凹；按下/选中阴影收至 0，并取消非 clay 的 .95 缩放。
- 主题色 marker、300ms 状态过渡、48dp 外层热区和真实 `vm.setInjectTargets` 写入均保留。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v163 暖棕底栏选中凹槽
- 对照网页 clay `.tabs .pl`，底栏选中 pill 从 SurfaceAlt 改为 Bg，并补低透明 ClayShadow 槽边界，避免在暖棕悬浮底座上被错误渲染为浮亮块。
- 底栏真实 tab 路由、500ms pill 位移、300ms 色彩变化、图标按压与无障碍语义均未修改。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v164 暖棕总线 Hero 层次
- 对照网页 clay `.pn/.hero`，总线 Hero 在暖棕停止态也保留 10dp 实体阴影；真实运行时平滑升至 18dp 并切换到 accent 环境光，避免停机后整块 Hero 变平。
- Hero 的真实 halActive、边框色、角色、波形、按钮与布局均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v165 暖棕模型与机架滑块
- 对照网页 clay range，模型页与机架页 Canvas slider 在暖棕下由 4dp 改为 8dp SurfaceAlt 内凹槽，强调色进度改圆头，thumb 从白色改为 Surface(s1)；非 clay 继续保持 4dp 白色 thumb。
- 滑块拖动、1.25 倍 thumb、离散步进、真实参数写回与减弱动效逻辑均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v166 暖棕顶栏状态 chip
- 对照网页 clay `.chip`，Root/模型数量等 chip 在暖棕下改为 3dp 紧凑软质阴影且移除通用双描边；保留 Surface(s1) 实体和真实状态点/文本。
- frost 仍保留玻璃高光+阴影，工程仍保留细线，三种材质不再共用错误轮廓。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v167 暖棕主题滑块阴影顺序
- 修复 Compose Modifier 顺序：主题分段的 clay 选中滑块现在先绘制软影、再裁切和绘制 s1 背景，阴影不再被自身裁掉；凸起层次与网页 `sh2` 一致。
- 主题 StateFlow、450ms 位移、48dp 热区和普通皮肤的 2dp 阴影均不变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v168 设置设备信息行
- 对照网页 `.kv`，设置页 SoC/Root/版本行从 8dp/13sp 无分隔调整为 14dp 垂直、15sp 标签、13sp 等宽值，非末行补 1dp 分隔线。
- 设备真实数据来源、版本行 5 连击调试入口及材质卡层次均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v169 减弱动效 Hero 边框
- 总线 Hero 边框从 `1ms tween` 改为减弱动效下真正 `snap()`，正常模式仍按网页 600ms 过渡 accent border。
- 真实 `halActive`、Hero 阴影、角色/波形和其它 UI 状态均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v170 减弱动效遗留收敛
- 全局扫描并修复两个残留的 1ms tween：壳层 GlassPageRise 的 fade/slide 和模型使用徽标的 fade；减弱动效现在使用真正 snap。
- 正常模式保留网页的 250ms fade、500ms/10px rise 以及模型徽标 180ms fade；路由、角色状态和布局不变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v171 减弱动效页面切换
- 将 AnimatedContent 的 enter/exit fade 与横向 slide 从 1ms tween 改为明确 snap 分支；正常模式保留网页 250ms fade、500ms 方向位移与原始 easing。
- 首次重构因 TransitionSpec 泛型无法推断构建失败，已将 fade/slide transition 各自构造后再合成，重新构建通过；tab 路由和页面内容均未改动。
- 最终 `assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v172 声卡状态信息行
- 对照网页声卡 `.kv`，root/引擎/AudioPolicy/采集源/注入目标行统一为 14dp 垂直、15sp 标签、13sp Mono 值，保留 1dp 行分隔和状态色过渡。
- 真实 `probeVirtualMic` 数据、注入开关及自检逻辑均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v173 设置延迟明细行
- 对照网页延迟卡 `.kv`，块长/步进/推理三项改为完整 14dp 信息行和 1dp 分隔线，修正此前过密行高与无效 padding 分隔。
- 真实 latency、块长/步进常量、推理时间、圆形色点和入场 grow 动画均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v174 信息卡首尾节奏
- 移除声卡状态卡和设置设备卡的额外 8dp 垂直容器留白，避免 `.kv` 行本身 14dp 后首尾变为 22dp；保留 16dp 水平边距和所有真实数据。
- 状态色、分隔线、版本调试入口、注入探测和设备信息均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v175 声卡自检步骤卡内边距
- 对照网页 `#chkc/.steps/.s/.msg`，自检卡由统一 16dp 改为卡顶6dp、步骤 h16/v9、消息 h16/b16，恢复首步、步骤间和消息的原型节奏。
- 真实 selfTestInject、三步状态、spinner、失败文案和按钮均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v176 开关行垂直节奏
- 对照网页 `.mh`，机架总开关、声卡注入通道、设置减弱动效三张卡从 16dp 四边内边距改为 h16/v14，减少原型之外的 4dp 纵向膨胀。
- 右侧 48dp Switch 热区、真实 rack/inject/motion StateFlow 写入、文本与材质样式均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v177 模型参数卡内边距
- 对照网页模型 `.pn/.ph`，参数卡从统一16dp改为 start/end16/bottom8，标题行自身 t14/b4；收紧顶部并恢复 slider 前的原型节奏。
- 首次编译错误使用了不存在的 `padding(horizontal,bottom)` 重载，已改为 `start/end/bottom` 并重新构建通过；四个真实参数、恢复预设和 slider 行为均未改变。
- 最终 `assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v178 模型与机架滑块行节奏
- 对照网页 `.sl`，模型与机架参数行统一为 8dp 垂直、14sp label；模型 key/rms 等子标识间距由4dp恢复到6dp。
- Canvas slider、真实参数写入、1.25× thumb、离散步进、数值拖动色彩过渡均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v179 机架模块紧凑节奏
- 对照网页 `.mod .mh/.mb .in > div`，机架四个模块头统一为 h16/v14，展开参数区底部由12dp收紧至8dp。
- 真实 rackEnabled、每个模块开关、400ms 展开曲线、滑块和参数写入均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v180 模型参数标题层级
- 对照网页 `.ph b`，参数标题由14sp普通字改为16sp/600，标题行垂直居中；删除标题后的多余10dp Spacer，让首条 slider 按原型紧接 header。
- 恢复预设、四个真实参数和 slider 行为均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v181 机架效果链容器节奏
- 对照网页 `.pills`，效果链 FlowRow 从12×12 内边距改为 h16/v14，与机架总开关和模块头统一留白。
- 真实模块状态、短横线、pill 350ms 状态色与暖棕材质均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v182 暖棕通用卡片去边框
- 对照网页 clay `.pn`，移除 `glassMaterialCard` 暖棕分支遗留的1dp Line 描边，仅保留 Surface(s1) 与 ClayShadow 双向软影，避免暖棕卡混入工程式轮廓。
- 工程/磨砂的原有描边、高光与透明材质均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v183 暖棕总线 Hero 去轮廓
- 对照网页 clay `.pn border:0`，总线 Hero 的独立 heroBorder 在暖棕下改为透明，避免通用卡去边框后又被运行态 accent / 停止态 Line 重新套上轮廓。
- 真实 halActive 仍通过 Hero 软影、主按钮、流程与状态格表现；工程/磨砂 600ms border 逻辑保持不变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v184 暖棕自检状态轮廓
- 对照网页 clay `.pn border:0`，自检卡在暖棕常态不再叠加 diagBorder；真实 PASS/FAIL 时仍用更清晰的绿色/红色环表达结果。
- 自检命令、步骤、spinner、消息和工程/磨砂诊断边框均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v185 模型相机入口触控
- 模型相机维持网页34dp 黑色半透明圆钮与 top/right=10dp 视觉位置，但外层扩为48dp无形可点击区；真实 SAF 图片导入更易点中。
- 相机按压焦点、头像导入/刷新、轮播选中均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v186 总线角色入口按压
- 总线 Hero 的角色行仍直接跳转模型页，现在补无波纹 .98 按压回弹，减弱动效下 snap；强化它作为真实入口的可发现性而不改变网页紧凑布局。
- 角色头像、真实 key/idx/rms、模型页跳转和 Hero 状态均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v187 模型恢复预设入口反馈
- 对照网页 `.lk.on`，恢复预设在真实 dirty 状态下补300ms alpha 与无波纹 .94 按压反馈；点击仍同步写回 key/rms/idx/prot 四项真实参数。
- 模型参数卡布局、dirty 判定和 slider 行为均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v188 模型相机入口语义
- 模型相机真实导入入口新增 `Role.Button` 和“为<模型名>设置图片”contentDescription；48dp热区内视觉仍是网页34dp圆钮。
- SAF 图片导入、avatar刷新、按压与卡片选择均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v189 分区标签节奏
- 对照网页 `.lb`，设置和声卡分区标签从单纯h4调整为h6/t8/b-2，恢复标签与上一段/下一张卡的紧凑留白关系。
- 标签文案、卡片布局、注入/设置真实操作均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v190 材质选择卡字级
- 对照网页 `.sk button/small`，三张材质卡标题由14sp升为15sp，副标题由11sp升为12sp，恢复与其它网页15px控件同级的信息层次。
- 预览 Canvas、真实 glassSkin 写入、材质卡按压与选中环均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v191 顶栏状态点过渡
- 对照网页 `.dot/.dot.ok`，状态点改为真实 ok 驱动的300ms ring尺寸、实点色和光环色过渡，避免7dp灰点与13dp绿环硬切推挤 chip 文本。
- 减弱动效走snap；未增加任何循环动画，Root/模型数量等真实状态来源不变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v192 总线状态格内部间距
- 对照网页 `.st > div { gap:6px }`，总线2×2状态格标题与值的间距由3dp恢复为6dp，保留14×16卡格内边距、分隔线和真实状态色过渡。
- 引擎/注入真实状态、值文案与卡格结构均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v193 状态点布局回归修复
- 修正 v191 对网页 `.dot.ok` 的错误建模：状态点本体固定7dp，ok光环改为不占布局的 drawBehind 外扩，而非13dp真实布局节点，避免状态切换推挤 chip 文本。
- 真实ok状态、300ms颜色/半径过渡和减弱动效snap均保留。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v194 总线流程节点标签间距
- 对照网页 `.nd gap:7px`，FlowNode 图标到标题的间距由4dp恢复为7dp，标题/副值仍为13sp/11sp。
- 真实运行态、流程图标、扫光、连线和暖棕节点材质均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v195 声卡注入标签字级
- 对照网页 `.tg button font-size:14px`，注入标签文字由13sp恢复14sp；视觉pill仍是网页9dp padding，外层48dp热区不变。
- 真实目标集合、主题marker、300ms状态过渡和暖棕内凹反馈均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v196 总线流程容器内边距
- 对照网页 `.flow padding:16px 14px 14px`，总线流程卡从对称14dp改为top16/h14/bottom14，恢复节点与卡面之间的原型顶部呼吸。
- 真实流程状态、节点、扫光、连线与材质均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v197 声卡注入标签容器内边距
- 对照网页 `.tg padding:14px 16px`，注入标签容器从对称14dp改为h16/v14，与InfoCard和开关卡对齐。
- 真实目标选择、48dp热区、tag材质、marker与动画均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v198 设置延迟数字区节奏
- 对照网页 `.big/.lat/.pn`，延迟卡改为h16/b6，46sp数字行top16，数字到三段色条间距14dp，修正通用v14带来的顶端不足和底部过松。
- 真实 latency、推理时间、三段比例、kv明细与进入动画均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v199 总线流程节点固定宽度
- 对照网页 `.nd width:56px`，FlowNode 固定56dp宽，避免中文标签/副值参与测量后压缩三根connector，恢复四段流程的均匀节奏。
- 节点图标、gap7、真实运行态、扫光和连线均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0；下一步提交此批次。

## 2026-11-12 / v199 总线流程节点固定宽度
- 对照网页 `.nd width:56px`，FlowNode 固定56dp宽，避免中文标签/副值参与测量后压缩三根connector，恢复四段流程的均匀节奏。
- 节点图标、gap7、真实运行态、扫光和连线均未改变。
- 新鲜验证：`assembleDebug --offline -q`、`python3 tools/gate.py --fast`、`git diff --check` 均退出 0。

## 2026-11-12 / v200 发布构建
- versionCode=200 / versionName=0.4.160a，提交 `1178fa6 release(v0.4.160a): 交付 v200 网页细节收敛`。
- 新鲜完整构建：`./gradlew clean assembleDebug --offline -q` 退出0；快速 Gate 与 `git diff --check` 退出0。
- APK 复制到 `/storage/emulated/0/源码/RVC音质修复/RVC变声_v200_网页细节收敛.apk`，已 `cmp` 回验与构建产物一致；SHA-256 `2ef98b2b6cd4a2f4973d51d15061ab40e02d176b7ff41ff484e26666350cfb40`，MD5 `e6593860b341a482cb30bdf07643ccdf`，97863758 bytes。
- 未自动安装；真机体验/音频通路验证仍待用户执行。

## 2026-11-13 / v210 紧凑化与深色控制台（进行中）
- 用户要求：全局底栏文字不能再被选中框压住；深色分段与主按钮不能出现大白块；压缩五页无效留白而不伤及48dp开关热区/30dp滑块命中；模型卡消除重复“使用中”。
- 源码实施：全局页面间距 12→10、标题 top/bottom 20/4→16/2；总线 Hero 12dp 内边距、104dp 波形、52dp Accent CTA；模型/机架可见 slider thumb 22→18dp，机架开关视觉 48×28→46×26、thumb22→20，热区不变；模型底部重复状态改为 modelId；深色 token 改为蓝灰三级表面；底栏 indicator 56dp/top5 覆盖图文。
- 已启动 clean offline assembleDebug；后续必须继续执行 Gate/diff、提交和 APK cmp/hash。无真机/模拟器链路，不能声称视觉验收结束。

## 2026-11-13 / v211 全局紧凑控制台（进行中）
- 已从 v210 HEAD `fc9183d` 重新核对分支、版本和五页/公共组件；未沿用早期版本假设。
- P0 实施：新增 `GlassPalette.Compact`，全局圆角/标题/按钮高度以 token 收敛；模型轮播 264×330 max→248×310、圆角26→22、阴影22→18；底栏在唯一 Geometry 中 66/56/top5→64/54/top7，仍保留五等分和同一 inset 结构；主题 segmented 48/40→44/36；延迟数据锚点 46sp→40sp；开关轨道改低饱和混色，滑块/开关拇指改 Palette token；模型第二行在与显示名一致时显示“已导入角色”。
- 未修改任何推理、音频、Root/注入、模型切换或参数映射。下一步：clean build、Gate、Git 检查、提交与 APK hash/cmp；无真机链路不宣称视觉验收完成。
