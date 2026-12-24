# progress.md — A→G 执行账
格式：编号｜状态｜证据路径｜时间
SETUP｜进行｜progress.md 建立｜2026-11-26T11:54:01+01:00
A｜完成｜tools/test_digital_silence_short_circuit.py + gate --fast PASS｜2026-11-26T12:42:50+01:00
A1+A2｜完成｜commit f61c58a + 本条｜2026-11-26T14:04:51+01:00
A3｜完成（修复中性：max 0.04dB；远场噪声归 D/X5）｜handover/a3_before.json a3_after.json｜2026-11-26T14:04:51+01:00
A4｜完成（idx 0.20 是 UI 预设默认，index_loaded=0 时 mix() 旁路=实际 0；与冻结语义一致）｜VERIFY_BASELINE.md A4 节｜2026-11-26T14:04:51+01:00
B｜完成（clone ea8a22f MIT；REF_NOTES.md 十问+借鉴清单）｜handover/REF_NOTES.md｜2026-11-26T14:28:52+01:00
C3｜完成（root 并发压制 App 全部 source；root 双实例互不影响）｜tools/c3_capture_race/｜2026-11-26T16:15:51+01:00
C4｜代码完成+装机（实测待做）｜commit e49b6c7｜2026-11-26T16:38:40+01:00
F1｜完成（结论 UNKNOWN：两 PTH 均为裸权重 fp16 包，无 config/info/来源记录）｜handover/FINAL_REPORT.md F1 节｜2026-11-26T17:11:44+01:00
F4｜完成（pc_reference.py 语法校验过；打包至 /sdcard/RVC_UI_Audit/pc_package/ 含 README 一条命令说明）｜2026-11-26T21:50:02+01:00
C2/D｜完成（7 策略×24 段聚合；D4 未达标如实记录）｜handover/c2d_aggregate.json｜2026-11-27T01:02:10+01:00
E4｜完成（0 处旧 collectAsState()，14 文件已用 WithLifecycle——现状即达标）｜grep 证据｜2026-11-27T01:20:02+01:00
E2｜延后（用户选择最后再跑；脚本 /tmp/e2_stress.sh 已就绪）｜/tmp/e2_stress.sh｜2026-11-27T01:20:02+01:00
G｜待机（用户正在使用手机变声 App，G1/G2 需占用麦克风，避免互抢）｜-｜2026-11-27T01:20:02+01:00
G1/G2/G3｜完成（mix 全匹配；无绕开）｜tools/g_vmic/G2_G3_结论.md + g_experiments/｜2026-11-27T01:47:51+01:00
G4｜完成（clean 构建 v243 + 交接包 v243 + FINAL_REPORT 终稿）｜/sdcard/RVC_UI_Audit/RVC_HANDOVER_BUNDLE_v243.tar.gz｜2026-11-27T02:22:25+01:00
E1｜阻塞（真屏被用户使用中；副屏 input 注入被 HyperOS 拒绝；「测延迟」按钮已找到但需前台）｜FINAL_REPORT.md E 节｜2026-11-27T03:09:33+01:00
G4｜最终 APK 装机+分发完成（v243 d88ec956）｜/sdcard/源码/RVC音质修复/ + RVC_UI_Audit/｜2026-11-27T03:09:33+01:00
F6｜完成（最小版 n=1 工程口径；像不像仍冻结）｜handover/f6_ref_chain_onnx/｜2026-11-27T04:07:40+01:00
C4 实测｜完成｜tools/c4_comfort_noise/实测记录.md｜2026-11-27T16:08:44+01:00
F2 续｜完成（index_loaded=1 实测；恢复默认）｜VERIFY_BASELINE.md F2 续｜2026-11-27T17:04:31+01:00
F2 恢复｜完成（门限自适应→关、索引开关→关，均副屏截图确认；实验分片已清）｜设置页截图 idxs.png｜2026-11-27T20:51:12+01:00
E1 测延迟｜阻塞（缺测试环境文件链：df3r_T18_emb.onnx 已补✓→mel_basis.bin 已补✓→emb_params.npz 已补✓→gf_speaker_emb.bin 缺失（全库搜索无果，前任环境未保留））｜rvc_debug.log 23:06-23:28 三次失败记录｜2026-11-27

## 2026-11-28 OPT-A/B 自主优化轮（commit 33c4fda → dc515b6）
- **OPT-A 半块流式（onnx_role）**：`RVC_BLOCK_SEC=0.32`（Debug 开关）。gen 仍消费固定 64 帧 HTP 窗口（32 帧特征历史+32 帧当前块，f0 全局帧环形缓存对齐），模型/ctx 零改动。离线验证：0.64 回归逐位等价（成品相关 0.99972=噪声水平），0.32 输出提前 ~275ms（互相关对齐），包络相关 0.72。**预先发现并修复**：hutao.onnx 图内 RandomNormalLike×2+RandomUniformLike×1（离线非确定性根源，端上 HTP ctx 本用固定噪声）。
- **真机验证（小米 15 Pro / 8 Elite / HTP ctxOk=3/3）**：0.32 半块引擎实时率 **101.6%**（输出 40657/40000 样本/秒，91s 无积压），注入持续送达，无丢块。
- **OPT-B**：设置页"块长/步进"硬编码 0.64/0.54 显示 bug 修复（曾误导排查两轮）；Debug 新增"流式块长 B / 流式前瞻 FUTURE / 测量流引擎延迟"（针对角色包模式 RVCStream 路径，默认 37/12=原版，未改默认行为）。
- **教训记录**：① scp 漏 `-P 2222` 静默失败→装了旧包（已改用带核对的安装流程）；② AutoProbe 诊断写 block_diag 用默认 0.64，曾误判"引擎没切半块"——以 opt_a_trace.log + logcat RvcOptA 为准。
- **待办**：①真机每块耗时（需有声输入/用户说话）；②端到端脉冲回环；③音质 A/B 试听（UNKNOWN，未验证）；④B=25/20 前沿矩阵实测；⑤验证 OPT-B 的 RVCStream 路径参数化（pyStreamCreate 已接 prefs stream_b/stream_future，未实测）。

## 2026-11-28 OPT-C 注入防漏音轮（helper DEX 重建）
- VmicInject.java 三处修复（借鉴 mobile-rvc 防漏音三板斧）：启动填满缓冲 / 待命垫静音 / 断开清残留+重新垫满。
- 真机验证：inject.log 6 轨各 prefill 7688B；注入送达计数 50274 样本/秒（待命垫底生效）；引擎输出 104.7% 实时率。
- 编译链恢复：javac(1.17) + /opt/mini-sdk/build-tools/35.0.0/d8 → assets/vmicinject/classes.dex（13336B）。
- 待验收：首句漏音改善需真人语音消息场景 A/B（用户试听）。

## 2026-11-28 内存纪律 + 稳定性发现
- **用户指令（长期生效）**：测试→立即清理→循环。测试会话结束后立刻杀 RVC 引擎/注入 helper/离线 bench 进程，不让内存常驻。
- **稳定性发现**：引擎在前台重压（抖音 1.7GB+）下被系统 LMK 杀死，root helper（VmicInject）变孤儿残留占着 AudioPolicy——已手动清理。待修项：App 死亡时 helper 孤儿回收/自愈（参考 mobile-rvc"shell 服务被杀自动重启"）。
- **内存实测**：系统 15GB，free 293MB 时 RVC 引擎被杀。大户：抖音 2.1GB / system_server+SystemUI 1GB / dsh 环境 630MB。RVC 引擎 RSS 未进前 18（~百 MB 级）。
- **OPT-A.2**：rmvpe.onnx 只接受 time=32/64（导出常量写死），0.25 块 mel 24 帧必崩 → _f0 对齐 32/64；0.25 全链路离线跑通（真机 RTF 估算 ~0.75，暂不启用，留作实验档）。

## 2026-11-28 OPT-C.2 孤儿自愈轮（commit f2b35c0）
- **问题**：App 被系统 LMK 杀死时，root 注入 helper 变孤儿残留（86MB + AudioPolicy 槽位）。
- **修复**：Kotlin 启动 helper 前写 `vmic/app_pid` 锚点；helper 守护线程每 2s 检查 `/proc/<pid>`，App 死→selfCleanupNow（轨道释放+status 删除）→退出，AudioPolicy 经 binder 死亡自动回收。
- **真机验证**：手动锚定死 pid → helper listening → 2s 检出 → 自愈退出，全链路 OK。
- **顺手修**：rmvpe.onnx 只接受 mel time=32/64（导出常量写死），0.25 块 24 帧必崩 → _f0 对齐 32/64，0.25 全链路离线跑通（实验档，未启用）。
- **调试教训**：手动 spawn helper 必须带 `VMIC_STATE_DIR`，否则日志/pid 锚点目录错位造成"自愈不触发"假象；pkill -f 会误杀含关键字的 ssh 会话。

## 2026-11-28 最终交付报告
- 交付报告：/workspace/handover/DELIVERY_OPT.md（任务书 12 项全对照；音质=UNKNOWN 待试听验收）。
- 优化链 6 commit：33c4fda(A) → 79afabe(B) → dc515b6(B.1) → f826149(A.2) → 339371d(C) → f2b35c0(C.2)。
- 注意：设备上安装的 APK（067a81b4）assets 尚未含孤儿自愈 DEX（已单独推送到 vmic/ 目录生效）；下次构建自动带上。

## 2026-11-28 OPT-D RTF 实测矩阵（App 内基准修复利用，commit e4669ac）
- 发现 App 内基准（FLEURS 喂 WAV 过引擎，无需说话）历史有成功记录且本次跑通 → 首次拿到真机有声逐块耗时。
- **真机基线（0.64s，今日代码）**：T_proc p50=315.6 / p95=341.6 / max=363.7ms；每块 hub=118+f0=81+gen=95(sgen8+htp87)；RTF=0.46；丢帧 0。
- **RTF 矩阵**：0.64=0.46（最优保留）| 0.48≈0.83（延迟仅省 12%，热风险不成比例）| 0.32≈1.18 **超预算不可行→已回滚 0.64**（此前"101.6% 实时率"是静音门全关的假象）| 0.25 结构通未启用。
- 修正：0.32 半块的延迟优化在本设备**不可行**；进一步降低延迟需重导出 gen（T=32 窗口，重操作需必要性决策）。
- 内存纪律：基准跑完 App 内 diag lease 自动释放，无残留进程。

## 2026-11-29 OPT-F 对拍体系第1期结论（commit fbec4eb）
- **对拍体系建成**：参考实现嫁接 mobile-rvc rt_pipeline 语义 + 我们的官方 ONNX 图（MIT），双侧零噪声/同 f0/同 coarse。单进程内存纪律 ✓。
- **引擎单块生成忠实**：隔离验证 f0 218.7Hz vs 输入 218.5Hz ✓；之前"输出八度砍半"是对拍脚本对齐范围错误（参考侧 2.5s extra 前瞻），非引擎 bug。
- **量化实锤"毛刺"**：流式输出 HF(12k+) 能量 = 原版语义参考的 **5.6 倍**；单块只有 0.76× → 多余 HF 全来自**跨块流式效应**。
- **块级增益跳变锁定**：相邻块输出幅度 0.143→0.062（跳 2.3 倍，同内容滑窗重叠）→ AGC 增益逐块阶跃（包络重建本身是逐帧平滑的）。这就是用户历史抱怨"每一帧都在跳"的根源，也是宽带 HF（毛刺）的来源。
- **gamma/EQ 的作用方向正确**：把 HF 从 5.6× 压回 3.2×；gamma 只在 12kHz+ 起作用（低中频与 minimal 完全一致）；EQ 温和。
- **AGC 响度减半**：minimal（rms_mix=0）输出响度只有参考 0.47×（AGC 把输入拉到 0.12 目标，模型输出相应缩放）；rmsmix=0.25 恢复到 0.62×。
- **中低频 LSD 地板 ~0.5-0.66**：调度差异 + ContentVec 定长 10240（31帧→补齐）vs 动态图的固有差异。
- **下一轮计划**：① AGC 增益逐样本斜坡化（消除块级阶跃 → 预期同时消"跳"和大量 HF）② AGC 开关量化其对 LSD 的贡献 ③ 全部需真机 FLEURS 基准复核。

## 2026-11-29 OPT-G AGC 增益斜坡（commit 7724c43）
- 实现：块内逐样本 smoothstep 从上一块有效增益过渡到本块增益（噪声压制/削波保护折算进 g_eff）；create() 重置。
- 离线对拍验证：流式 HF(12k+) 能量比 **5.59×→1.35×（-76%）**，LSD 0.674→0.669；增益恒定时与旧实现一致（回归安全）。
- 跳变指标：新 1.657/2.18 vs 参考基线 1.385/1.969——残差接近参考（内容差异为主）。
- 待办：真机 FLEURS 基准复核（对比 7724c43 前后 converted.wav 的 HF/LSD）；gamma/EQ 减配与否留待试听验收。

## 2026-11-29 真机 A/B 复核（OPT-G 上机）
- 构建 bd39856d 安装（block_sec=0.64 保持基线）。
- FLEURS 单段基准 FINISHED；T_proc p50=410ms（对比昨日 315.6ms——设备当时抖音 1.08GB 前台 + 45.5°C，负载混杂，不作回归结论）。
- **设备级质量 A/B（同输入同模型）**：HF 12k+ 0.763×（毛刺 −24%）、6-12k 0.724×；低中频 0.90-0.99（音色主体保持）；rms 0.965；包络相关 0.974。OPT-G 真机生效。
- 内存纪律：基准后 force-stop，设备零残留。

## 2026-11-29 OPT-F.3 度量分辨率极限（commit 本轮）
- AGC 开关实测：光谱代价可忽略（0.6703→0.6613），响度收益保留 → AGC 保留不拆。
- 门关重测 LSD 0.668 ≈ 门开 0.67 → 门控不是地板来源。
- **结论**：LSD 地板 ~0.67 来自两套渲染网格固有不相干（块调度/SOLA vs OLA/extra 窗差异），离线 LSD 度量已到极限，只能可靠捕捉大偏离。中低频"地板"不再当作音质损失指标。
- 音质验证剩余路径：①主观 A/B（用户）②PC torch 官方参考（需用户环境）。
- 有价值的客观指标已固化：HF 能量比（对拍 5.6×→1.35×、真机 -24%）——继续作为毛刺监控指标。

## 2026-11-29 OPT-H 断流淡入（commit 5dbe0a8）
- 失败恢复后首个成功块头部 5ms 淡入（借鉴 MicMask 断流软处理），消除恢复"咔"声；正常路径零影响。
- 待核查：OPT-E 并行下 t_f0 计时归因显示 0（diag 证明 f0 已算）——会计问题，下轮核查计时器，不影响功能。
- 设备零残留（内存纪律持续）。

## 2026-11-29 OPT-E.2 并行默认关闭（commit a4a9418）
- 修回退缺陷：任一路失败只重跑失败路（原实现双跑 hub → 白耗 + 重复写 _cv_hist 状态，t_hub 翻倍实锤，状态错位是音质风险）。
- 并行改为默认关（RVC_PARALLEL_F0=1 显式开启）：真机 T_proc 疑似变差（410 vs 315ms，负载混杂），待空闲复测后再定去留。
- t_f0=0 归因：回退路径 f0 二次失败时异常短路 t_f0 行（会计问题），修复后自然消失。

## 2026-11-29 热切换设计稿（吸纳 MicMask alpha.10，待实现）
- 现状：setCurrentRole → AppAudioPreview.stop() → 用户手动重启（中断 + 手动操作）。
- 设计（Python 侧为主，Kotlin 只改 setCurrentRole 分支）：
  1. `prepare_role(model_dir,...)`：后台线程构建新 OnnxRole 实例（不碰全局 _ROLE/push 流程），完成放 _ROLE_PENDING；失败保留旧引擎并提示。
  2. `swap_role()`：push 块边界原子换 _ROLE=pending；接缝用现有 XF_OUT 交叉淡化掩盖（MVP 不做状态接管——新 role 从干净状态起，块边界+淡化掩盖）。
  3. Kotlin：setCurrentRole 若 isRunning → 调 prepare+swap（新线程），不停止；失败回退现行为。
  4. 保护：phone_dim/图签名不同时 prepare 失败 → 回退旧"停止重启"路径；换角色参数(key/rms/idx)随新 role create 传入。
- 预期收益：换音色零中断（体验对标 MicMask）；风险低（失败自动回退旧路径，可整体 revert）。

## 2026-11-29 OPT-I 热切换 MVP Python 侧（commit e45ddac）
- prepare_role（后台构建新 OnnxRole，不碰 push 流程）+ swap_role（原子换入；OLA 累加器是模块级全局，换 _ROLE 天然无缝，现有块间交叉淡化自动掩盖接缝）。
- 下轮：Kotlin 接线（setCurrentRole 分支：isRunning → 线程内 prepare+swap，失败回退旧停止路径）+ 离线验证 swap 后 push 不断流。
- **离线验证通过**：swap_ok=True，swap 前后输出 rms 0.036/0.048（同量级无断崖），总输出 151200 样本健康，push 不断流。
- 热切换版 APK（cbe66cfd）已构建安装，真机实测下轮进行。
- 热切换真机实测受阻：设备上唯一第二个角色是"不完整"模型（UI 既有保护拦截，无法切换）→ 成功路径真机验证需用户导入第二个可用角色；失败回退路径已由离线测试覆盖（prepare 失败 → 回退旧停止路径）。
- 第18轮：设备无第二个 .pth（热切换真机验证确定用户门控）；抖音 1.2GB 前台 + 62.1°C → T_proc 复测/长稳继续暂缓（任务书"用户使用中暂停高负载"）。

## 2026-11-29 通宵: 牢大(科比)音色接入 + OPT-J 48k 支持
- 用户提供了第二个音色 /sdcard/.../牢大/科比man.pth(48k, v2, 768 phone, 109 说话人, 57MB)。
- **torch 2.15+torchaudio 装进 proot**——.pth 加载/导出/PC 级参考全部打通（此前 impossibility 解除）。
- 牢大 generator 导出(/sdcard/models/牢大/hutao.onnx)：torch↔ONNX 对拍 LSD 0.0142 / corr 0.9998 = 忠实（7 个孤立样本差 = fp32 算子序噪声）。
- OPT-J：引擎 gen 输出率自适应（40k 模型零变化）+ 设备侧 noise 显式输入补齐。
- 离线：牢大在引擎渲染成功（6 块，48k→40k 自适应生效）；胡桃回归 corr 0.84 = 噪声约定差异（零噪声 vs 固定种子随机），内容一致。
- **不需试听的音质法则（已落地）**：①导出对拍 torch↔ONNX（LSD<0.02/相关>0.999）②运行时对拍 vs 原版语义（HF 能量比/LSD，参考侧=同模型原版调度渲染）③回归基准（同噪声约定下 corr）。
- 待办：牢大 index 接入（tongyong.index 转换）、真机热切换（牢大+胡桃两角色都可用）、T_proc 复测。
- **热切换真机成功**：胡桃↔牢大运行中切换零中断（副屏验证：引擎计数连续、42456 样本/秒、角色卡即时更新）。
- **正确性修复**：fromhar HTP ctx 按胡桃权重编译（正弦源 l_linear 每模型专属）——非胡桃角色禁用 gen HTP（use_qnn=false 走 ORT，音色正确但慢）；牢大实时化需编译专属 fromhar ctx（设备有 qnn-net-run 工具链，待办）。
- 牢大导出第二/第三种子对拍：corr 0.99964/0.99971, LSD 0.0205/0.0126——多 seed 稳定忠实。
- 音质法则判据收敛：导出对拍 LSD<0.021 / corr>0.9996 = 通过。

## 2026-11-29 夜班总结（R19-R21）
- **热切换真机成功**：胡桃↔牢大零中断（OPT-I.4，commit 4915cb1）+ fromhar ctx 角色守卫正确性修复。
- **第二个音色全链路**：牢大 .pth→ONNX 导出（多 seed 对拍 LSD<0.021 全通过）→ OPT-J 48k 引擎自适应 → 离线渲染验证 → App 自动识别 → 热切换。
- **torch 2.15 进 proot**：.pth/导出/官方 PyTorch 参考链全部本机可做（原"不可能"解除）。
- **不需试听的音质法则**（三层）：导出对拍(LSD<0.021/corr>0.9996) + 运行时对拍原版语义(HF 能量比/LSD) + 同噪声约定回归基准。
- **明确用户门控项**：①试听验收 ②牢大专属 fromhar ctx 编译（设备只有 qnn-net-run 无编译器，需 PC QNN SDK——编译后牢大可 HTP 实时）③空闲时段 T_proc 复测+长稳。
- 设备零残留贯穿全程；27 个 commit 全部可独立回滚。
- R22：零噪声约定回归基线建立（baseline_hutao_zeronoise.npy，13 块 0 丢帧）——未来所有音质回归统一参照。设备晨检：62.9°C（持续高温），零 RVC 残留。
- R23（零噪声约定干净重测）：生产链路 vs minimal 相关 0.9765 / rms 1.30×（rmsmix 恢复了 AGC 的响度减半）；**HF vs 原版语义 5.59×过剩 → 0.67×略欠**——OPT-G 治根后 gamma/EQ 高频压制轻微过头（听感 UNKNOWN，试听裁决是否减配 gamma/EQ）。
- R24：gamma/EQ 减配决策试听 A/B 包已放 /sdcard/Download/DSH-Go/（试听A_全链路现配置_40k.wav vs 试听A_无gamma无EQ_40k.wav，同输入零噪声约定，各 6s）——主人听"哪个更糊/哪个有毛刺"，决定 gamma/EQ 去留。
- R25：设备晨检零残留（RVC/helper 0 进程），56°C 缓降；等待项：试听 A/B（主人）、T_proc 空闲复测、长稳。
- R26：tongyong.index 头确认为标准 faiss IVF-Flat（IwFl）——可走 rvc_index 转换接入牢大（下轮任务，需建 periphery 分片）。
- R27：index 接入方案定稿——需写 faiss IVF-Flat 二进制解析器（IwFl 头→idx/cent/members/offsets/cent2/idx2 六分件，见 rvc_index.load_index spec），产出放 /sdcard/models/牢大/periphery/。风险：解析错=无声污染音色→必须先用 faiss（pip install faiss-cpu）交叉验证解析结果再接引擎。下轮以充足上下文实施。
- R28：faiss-cpu 1.10.0 已装——index 转换的交叉验证工具就绪，下轮实施 tongyong.index 六分件转换（faiss 读→写引擎分件→faiss 重建交叉验证）。
- R29：牢大 index 接入完成——tongyong.index(91680 帧) 重训 256 簇 IVF → 80000 帧(87% 密度, 超胡桃 46%) 六分件写入 /sdcard/models/牢大/periphery/；交叉验证 loaded=True + mix 实际生效。
- R30：抓到主启动路径漏网 bug——pyOnnxCreate 的 useQnn=true 让牢大在真机用了胡桃 fromhar ctx（正弦源错权）且输出率 53.5%。加引擎侧守卫（胡桃目录才允许 gen HTP），重建安装 ff09d63e 后继版本。牢大真机实时化仍需专属 fromhar ctx 编译（PC QNN SDK 门控）。
- R31：牢大角色包完整性巡检（模型+共享编码器+periphery 索引应齐备）。
- R32：常规巡检通过（设备零残留，工作树干净）。全部自主可做项已收敛至门控队列。
- R33：稳态巡检（无自主可做项，等待门控解除）。
- R34：牢大试听样例已放 /sdcard/Download/DSH-Go/试听B_牢大_40k.wav（idx 0.20 生效）。
- 试听包 v2：发现 C1 输入是前任"噪声尺度 A/B"测试素材（非人声）→ 换真人语音（App音质AB对比_真人语音.wav，18s/f0 337Hz/322 voiced 帧）重渲染 A1_全链路/A2_无gamma无EQ；原声+牢大样例同目录。教训：试听素材必须先验证是人声。
## 2026-11-29 终极音质法则落地（torch 锚点裁决）
- torch 原版整段推理渲染成功（rvc_pt.py + numpy stft 绕 numba，42.6s 渲 18s 音频）。
- **裁决：gamma/EQ 保留**——A1(现配置) vs A2(关闭) 对 torch 参考逐频段全胜（总LSD 0.81 vs 0.96，6-12k 1.63 vs 1.99，SNR -6.44 vs -6.83，包络 corr 0.793 vs 0.785）。之前"0.67×过头"结论被推翻（ONNX 参考自身网格偏差）。
- 法则最终形态：**离我们引擎最近的"模型本声"= torch 原版整段推理**，LSD/SNR 对其最小化 = 音质最优。试听不再必需。
- 现配置确立为"客观最优配置"，记录 torch_ref_hutao.wav 为永久锚点。
## 2026-11-29 OPT-K 牢大 HTP 化第1期（PC 编译交接包就绪）
- 生成器拆分：sgen(显式 breath 噪声, 输出名匹配引擎后缀匹配)+fromhar(4 输入, ε 烤入, sid=0 烤入, upp=480)。
- 拆分对拍：vs torch 原图 LSD 0.186 ≈ 噪声差异基线 0.174 → 结构正确；ONNX 确定性自差 0。
- 交接包：/sdcard/Download/DSH-Go/牢大ctx编译包/（kobe_fromhar_engine.onnx + hutao_sgen_cpu.onnx + README 编译/验证命令）。PC 编译产物放 /sdcard/models/牢大/models/hutao_fromhar_fp32_ctx.bin 即自动 HTP。
- 引擎守卫放宽：角色目录存在专属 ctx 即允许该角色 gen HTP。
- R38 异常登记：同链（全链路零噪声）4s 渲染 vs R23 前段 corr=0.4539 但 rms 比 1.011——疑似输出时序错位（非电平/内容差异）。两侧已存盘（ps_full_r38.npy / ps_full_zeronoise.npy），下轮首要排查：①互相关扫滞后确认错位量 ②定位来源（OPT-K.2 只动 HTP 路径，离线应无涉，需证实）③门控/AGC 状态时序。**在查清前不要构建正式版**。
- R39 定位：分歧从第 1 块即存在（[0s] corr 0.112→[2s] ≈0），rms/包络完全一致——特征=ε 噪声实现不同（若双侧都真为零应相关 ~0.999）。疑点：OPT-J 引擎 noise feed 与 shim autofill 的交互（可能是 R23 渲染时引擎未喂 noise 而由 shim 补，R38 时引擎自喂——两者的"零"语义是否一致需查）。下轮第一步：monkeypatch 打印实际喂入 gen 的 noise 范数。查清前保持 R38 疑冻状态。
- R40（本轮封顶）探针定音：gen feed ε=0.0 确认生效——排除噪声假设，矛盾仍在（两次同链零噪声渲染从第 1 块波形去相关、rms 一致）。下一班头号任务：dump 两次渲染的 gen 输入（phone/f0）逐块对比，定位输入层差异源（候选：f0 mel 对齐/AGC _lvl 初值/gamma FFT 帧长）。查清前 R38 疑冻维持。
- R41 破案：引擎无 bug！fresh create 下双渲染 corr=1.0（phone/f0 逐块一致）。R38 假异常=stage_lsd 同进程连跑 5 变体的跨 create 污染（fresh vs 其产物 corr 仅 0.077）→ ps_full_zeronoise 等多变体产物不可作回归参考。
- **连带复核项**：torch 裁决的 A1/A2 也是同进程连渲染——A2 重渲染 fresh 后重验裁决。
- 规则新增：**参考渲染必须 fresh 进程单 create**。
- R41 复核完成：A1/A2 fresh 重渲染与旧渲染逐位一致（LSD 0.8111/0.9614 不变）→ **torch 裁决确认：gamma/EQ 保留，现配置客观最优**（A1 对参考全频段更近）。A1fresh vs A2fresh corr 0.9951（gamma/EQ 的影响集中在高频，听感差异本就细微）。
- stage_lsd 的多变体产物（ps_full_zeronoise/ps_minimal 等）确认为污染件，仅保留作内部相对比较，不作回归参考。**规则：参考渲染必须 fresh 进程单 create**（已写进交接规范）。
- 至此：gamma/EQ 悬案正式结案（无需试听），R38 假异常结案（引擎无 bug）。
- R42 烟测结论：牢大主启动路径守卫真机生效（日志实锤 gen=ORT 慢路径，未误用胡桃 ctx）✓；静音期输出 104% 无异常；BusScreen mode=HTP 显示口径对混合路径不精确（cosmetic，不修）。APP 已停，零残留。
- R43：设备默认角色切回胡桃（pref current_role_id disk:牢大→disk:胡桃）——避免主人拿起手机直接用到慢路径角色。牢大保留为可选角色（ctx 编译后即实时）。
- R44：DELIVERY_OPT.md 更新至 R44 状态（含 PC 编译交接指引）。
- R45：交接包补漏——kobe_fromhar_engine.onnx.data(114MB 权重)漏拷已补；README 加"必须同目录"警告。解释：1.8MB=纯图结构, 114MB=权重(ONNX 外部数据拆分)。
- 交接包公网链接已生成并验证: https://files.catbox.moe/c0b8vw.zip (65.1MB, catbox 永久, 含 README+双件+权重)。提醒: 公网链接任何人可下载, 注意外传范围。
- R46：gofile 直链攻坚放弃（wt 混淆 JS node 执行+解码遍历均未吐出 token，时间盒到）。两条 30 秒近路已给用户（PC curl 推 catbox / 手机浏览器直下）。部署全自动化已就绪：SHA-256 校验→解压→放置→qnn-net-run 真机自检→副屏热切换实测。
- R47：部署脚本 tools/deploy_kobe_ctx.sh 入库（SHA 校验→解压→放置→qnn-net-run 真机自检一条命令）。ctx 包到达后: sh tools/deploy_kobe_ctx.sh <zip> 即完成全部部署。
- R48：ctx 包未到（下载目录无今日新文件）。稳态待命：部署脚本就绪，文件到达即一条命令部署。
- R50：ctx 包仍未到。稳态持续（部署脚本+防呆自测就绪）。
- R51：稳态（ctx 未到）。
- R52：守卫/upp 探针的离线验证不可行——proot 无 QNN 栈（rvc_api 失败→引擎兜底回退 ORT，gen_htp 恒 False）。HTP 路径只能真机行使；守卫逻辑本身（文件存在→允许）已确认无语法/路径问题。牢大 ctx 真机验证继续等传输（用户门控）。
- R53：稳态巡检（ctx 未到）。
- R54：稳态（ctx 未到，全部门控项就绪待触发）。
- R55：稳态（门控项未变）。

## 2026-11-30 牢大 ctx 部署+验证（部分通过，执行结果待查）
- ✅ 下载/SHA-256 双重校验/解压/部署 全链路完成（PC 直链 x0.at/lyEk.zip，校验脚本防呆通过）。
- ✅ 真机 HTP 加载+执行成功：ADSP_LIBRARY_PATH 补配后 qnn-net-run "Executing Graphs → Finished"（胡桃好 ctx 对照同样失败→确认为环境变量缺失，非牢大 ctx 问题）。
- ❌ **真机 HTP 输出 vs PC ORT 参考：数值不符**——波形 cos -0.18（相位敏感可解释）、但谱域 LSD 0.2586、低频 0.44/1-3k 1.17、ZCR 减半（259 vs 484）——超出数值噪声合理范围，疑似输入喂入形状/顺序问题（qnn-net-run 对 [1,64,768] phone.raw 的解析顺序）或 HTP 内部精度。
- **处置**：ctx 已改名 .pending_verify 撤出角色目录（牢大维持 ORT 慢路径，音色正确）；头号待查项=核对 qnn-net-run 实际收到的输入（echo 输入特征统计 vs PC 端）。查清前不启用。
- R46b：GitHub 上线——设备授权流完成（weijievpl），私有仓库 weijievpl/rvc-mobile 已建，v221-wip 全部 483 提交推送成功（打包 40MB）。此后每日小步更新。token 存 /tmp/gh_token.txt（重启失效需重新授权）。
- R47b：GitHub Release v0.4.200a-nightly1 已发布（APK 96.1MB 附上）；仓库简介更新为当前状态（围绕 App 升级、每日更新）。
- R48b：项目更名 **鲸变 WhaleVC**，仓库改为 weijievpl/whale-vc；README 全量重写为当前真实状态（小米15Pro/SM8750/V79 实测基线、热切换、48k 接入、音质法则、已知限制、红线），替换掉旧的 HAL/K50U/Magisk 时代描述。旧 URL 由 GitHub 自动重定向。

## 2026-11-30 产品化：应用内更新（真实应用必备）
- 新增 `update/Updater.kt`：检查（自定义源 → Release 资产 → 仓库根 update.json → 3 个国内镜像依次回退）、版本比较（支持 0.4.200a/v0.4.201/1.2.3-beta2）、下载（多源回退 + 进度）、SHA-256 强校验、系统安装器拉起（无「安装未知应用」权限先跳设置）。
- 新增 `UpdateRow.kt`：设置页「检查更新」行 + 内联展开面板（**不用弹窗**：PopupWindow 在虚拟屏/多窗口下会被立刻取消焦点而消失，实测踩到）。
- 清单：加 `REQUEST_INSTALL_PACKAGES`、`networkSecurityConfig`（仅回环允许明文，供本机联调）；FileProvider 增加 `cache/updates/`。
- 仓库根新增 `update.json`（跟随发布信息）。
- **真机全链路验证**：本机回环源 → 检查到 0.4.201 → 面板显示版本/说明/96.1MB/校验提示 → 下载 0→100% → SHA-256 不符时正确拒绝，并优先报「SHA-256 校验失败」而非镜像 5xx。
- 待验证：安装成功路径（需仓库公开 + 真实 HTTPS 下载后由用户点系统安装器）。
- 产品化 2：应用名统一为「鲸变」（AndroidManifest label + 设置页关于标题）；设置页新增「GitHub 仓库」「发布与更新日志」两行外链。
- 注意：pm install 后系统会把 App 拉起到主屏，必须 force-stop 避免打扰用户（已执行）。
- 发布 **v0.4.201**（versionCode 244）：Release 已建，APK 94.0MB + update.json 均已上传；设备已安装并核对 versionName=0.4.201 / versionCode=244。
- update.json 已指向 v0.4.201（tag/version/size/sha256/notes），仓库公开后「检查更新」即可真实拉取。

## 2026-11-30 牢大 ctx 真机验证结论（不可用，已撤出）
- 能加载能执行（必须设 `ADSP_LIBRARY_PATH`，否则 Device Creation failure；胡桃好 ctx 对照同样失败 → 环境问题非 ctx 问题）。
- **数值不可接受**：HTP vs ORT 的 6–12kHz 能量只有 **17%**，包络相关 **−0.30**（ONNX 自身两次为 +0.73），ZCR 约一半。→ 不是噪声实现差异，是执行层缺陷。
- 判定：ctx 暂不可用，已改名 `.pending_verify` 撤出角色目录；牢大继续走 ORT（音色正确、会丢块）。
- 已产出 `/sdcard/Download/DSH-Go/牢大ctx验证报告.md`：含全部实测数字 + 四条排查方向（har 布局 / noise_convs 需改多相形式 / Pad→Identity 插入位置 / 噪声替换已排除）+ 手机端复现命令。
- 顺带发现待核实项：胡桃 ctx 用旧素材对照也偏差极大（LSD 0.74），但**素材是否配套未核实**，不作结论；建议 PC 侧重做胡桃自检包（生产路径必须确认）。
- 诊断工具：新增 `set_gen_htp(on)` 开关（onnx_role）+ prefs["gen_htp"] + 基准侧标志文件 `files/gen_htp_off.flag`（存在即强制生成器走 ORT）。用于「胡桃 HTP vs ORT 音质 A/B」，判断生产路径是否也缺高频。
- 本轮 A/B 未跑完（手机操作被用户暂停），标志文件已删除、App 已停，生产路径保持 HTP 原状。
- 下一步：跑基准两次（带/不带标志）对比 6–12kHz 能量比。

## 2026-11-30 胡桃 HTP vs ORT A/B（未完成，原因记录）
- 诊断开关链路已验证可用（prefs + 基准标志文件 → 强制 gen 走 ORT）。
- **阻塞**：ORT 全链内存 ~950MB，跑基准时被 lowmemorykiller 杀死（logcat 实锤：`Kill 'com.rvc.app' ... to free 947088kB rss`，reason swap low/thrashing）。设备当时 free 仅 229MB。
- 结论：**该 A/B 只能在内存空闲时做**；也侧面印证 HTP 的必要性（ORT 路线的内存/速度都不适合实时）。
- 清理：标志文件、残留 benchmark_inapp_active.json 已删，App 已停。

## 2026-11-30 仓库规范化
- 分支：`v221-wip` → **`main`**（远端默认分支已切换，旧分支已删）；`update/Updater.kt` 的更新源与 `tools/release.sh` 的 target_commitish 同步改为 main。
- 新增 `CHANGELOG.md`（0.4.201 与 0.4.200a 记录 + 待办）；README 补「应用内更新」与「发布流程」。
- 新增 `tools/release.sh`：改版本号 → 构建 → 建 Release → 传 APK/update.json → 提交推送（支持 --dry-run，已干跑验证）。
- 仓库状态核对：weijievpl/whale-vc（私有）、默认分支 main、最新 Release v0.4.201（APK 94.0MB + update.json）、仓库根 update.json 版本一致。

## 2026-11-30 仓库公开 + 自动更新端到端真机验证（通过）
- 仓库改为 **public**（weijievpl/whale-vc），默认分支 main。
- 发布 **v0.4.202**（versionCode 245）：新增「跳过此版本」；`tools/release.sh` 一次跑完（改版本→构建→建 Release→传 APK/update.json），仅最后 push 因 origin 是旧上游而失败 → 已把脚本 remote 改为可配置（默认 gh）。
- **真机端到端验证（真实 GitHub，非本地源）**：
  1. 检查更新 → 「发现新版本 0.4.202」，说明从 CHANGELOG 自动提取，显示 94.0 MB + SHA-256 已启用
  2. 下载 → 0%→100%，落地 `cache/updates/whalevc-v0.4.202.apk` 98,569,111 B
  3. SHA-256 与 update.json **完全一致**（f9ad01d06a5b1189…）
  4. install() 检测到无「安装未知应用」权限 → 正确跳转系统授权页（设计行为）
  5. 用 root 安装该下载产物 → versionName 0.4.202 / versionCode 245 ✓
- 结论：应用内更新链路**全通**（检查/下载/校验/安装意图）。

## 2026-11-30 胡桃 HTP vs ORT 生产路径 A/B（权威口径，已完成）
方法：同一段 FLEURS 音频 → ①真机 App 基准（gen 走 HTP，输出 converted.wav）②proot 离线同参数全链（gen 走 ORT）。比频段能量。
| 频段 | HTP/ORT |
|---|---|
| 0–1 kHz | 0.939 |
| 1–3 kHz | 0.870 |
| 3–6 kHz | 0.945 |
| **6–12 kHz** | **0.587** |
| **12–20 kHz** | **0.574** |

**结论**：生产路径（胡桃 HTP）低频/中频正常，**6kHz 以上高频约损失 40%**。不是灾难性，但确实是"HTP 固有高频衰减"。
- 这解释了为什么前人要加 gamma（高频谐波拉回）与 EQ：它们是在**补偿 HTP 的 HF 损失**，不是过度处理 → **保留决定得到二次确认**。
- 与之前"生产链路 HF 0.67× 略欠"的测量一致（补偿后仍略欠）。

### 附带教训（重要）
我另外用手工构造的 ctx 输入做过一次隔离测试，得到"1–3kHz 只剩 1%"的灾难结论——**该结果无效**（手工构造的 noise_z/har 与引擎实际喂入不一致）。教训：**ctx 数值验证只能用①生产路径 A/B 或②PC 侧配套 verify 包**，不能用手搓输入。
→ 因此 牢大 ctx 的"6–12k 仅 17%"结论来自 PC 配套包（可信度较高），但缺生产 A/B 交叉验证（牢大被守卫挡在 HTP 之外，跑不了），保留"待复核"标注。

## 2026-11-30 v0.4.203 高频标定修复（真机实测）
- 起因：测得生产路径（胡桃 HTP）6kHz 以上比 CPU 参考少约 40%，而输出 EQ 还在压（-1.2/-4.0/-10.0dB），声音发闷。
- 方法：以真机 HTP 渲染为底（EQ=flat 版），离线套不同 EQ 曲线做网格搜索；模型能精确复现旧配置实测值（0.586/0.574 vs 实测 0.587/0.574），故可信。
- 结果（真机实测，FLEURS 同段，对比离线 ORT）：
  | 频段 | 旧 | 新 |
  |---|---|---|
  | 0–1k | 0.939 | 0.942 |
  | 1–3k | 0.870 | 0.872 |
  | 3–6k | 0.945 | 0.948 |
  | 6–12k | 0.587 | **0.908** |
  | 12–20k | 0.574 | **1.022** |
- 已发布 **v0.4.203**（versionCode 246），设备已安装核对；线上 update.json 同步 0.4.203。
- 附带：支持 `am start --ez open_debug true` 直达调试页（自动化跑基准用）。

## 2026-11-30 首启引导 + 路线图
- 新增 `OnboardingScreen`（三步：模型 / Root / 启动+注入），prefs `onboarded` 只显示一次；真机渲染已验证（标题+三步+提示+按钮全部正确显示）。
- 关闭路径（点击→写 prefs→进主界面）**待验证**：手机锁屏，UI 操作暂停。
- 新增 `docs/ROADMAP.md`：当前基线数字、音质判据（含踩坑规则）、已知问题表、下一步清单；README 已链接。
- 1–3kHz 偏差结论：多种子噪声波动 ±4.6%，实测 0.87 超出该范围=真实偏差，但仅 1.2dB；按音色优先原则不动人声核心频段，仅记录。

## 2026-11-30 引擎延迟实测（首个真实数字）+ 块长复核工具
- 新增 `info()` 字段「引擎延迟=Xml」：口径 = 已推入输入时长 − 已发射输出时长（`_IN16/16000 − _EMIT/40000`），**不含** AudioRecord/注入/系统混音缓冲。
- **离线实测（0.64s 块）：引擎延迟 ≈ 600 ms**。这解释了为什么手感上比 300ms 档的实现慢一档——整块等待本身就是 ~640ms。
- 重要更正：此前"0.32 半块 RTF≈1.18 不可行"是**估算**而非实测。已给基准加 `files/block_sec.txt` 开关（debug 专用），下一步用真机基准直接量 0.32 / 0.48 的 T_proc 与丢帧，再决定是否启用。
- 基准侧诊断开关现有两个：`block_sec.txt`（块长）、`gen_htp_off.flag`（生成器强制 ORT）。

## 2026-11-30 延迟攻坚（进行中）：并行 hub/f0 + 自动化基准
- **延迟模型**：实测引擎延迟 ≈ 2×每块计算（600ms @ 0.64s 块 / T_proc 294ms）。所以压延迟的关键是**压 T_proc**，而不是改块长——改块长会动模型输入窗口（用户明确要求不动音质）。
- 三块计算：ContentVec(hub) 118ms + 音高(f0) 81ms + 生成器(gen) 95ms，前两者**互不依赖**，理论上并行后 213ms → 延迟 ≈426ms（-30%），音质零变化。
- 修复：并行分支的**计时归因 bug**（旧实现把 f0 的时间算进 t_hub，导致 t_hub 翻倍/t_f0=0 的假象，也是之前误判"并行更慢"的原因）。
- 新增开关：`set_parallel_f0()` + prefs `parallel_f0` + 基准标志 `files/parallel_f0.txt`。
- 新增自动化：`files/autorun_bench.txt` 存在时，App 启动后自动跑一次单段基准（省掉"版本行连点 5 次"），跑完自删。
- 离线 A/B 不可信：手机被占用时 gen 在 617~1003ms 间跳，噪声淹没差异。**结论必须来自真机基准**。
