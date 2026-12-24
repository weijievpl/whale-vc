# RVC Mobile — 架构与交接文档

> 给接手这个项目的 AI / 工程师看。读完这一份应该能定位任何一处代码、知道哪些坑已经踩过。
> 最后复核：2026-12-11；当前代码基线 v0.9.0（versionCode 257）

---

## 一、这个项目是什么

Android 上的**实时变声 + 虚拟声卡注入**应用。

- 输入：手机麦克风（48kHz float）
- 处理：RVC（retrieval-based voice conversion）模型，跑在高通 HTP（NPU）上
- 输出：① 本机扬声器/耳机试听 ② 通过 AudioPolicy 注入到其他 App（微信/QQ/游戏）

**硬约束**（用户明确要求，不要违背）：
1. 强制依赖 root（注入通道必须）
2. 不蒸馏模型、不重训模型
3. 不修改 `/system` / `/vendor`

---

## 二、目录与关键文件

```
/workspace/rvc-mobile/rvc-mobile/          # 仓库根（git）
├── android/
│   ├── app/src/main/
│   │   ├── java/com/rvc/app/              # Kotlin（Compose UI + 引擎桥）
│   │   ├── python/                         # Chaquopy 侧的 Python 推理
│   │   ├── cpp/                            # JNI 与 WhaleVC 自研 C++17 DSP（含兼容 JNI 符号名）
│   │   ├── jniLibs/arm64-v8a/              # 预编译 .so（QNN/ORT/RNNoise 等；不含 libech_dsp.so）
│   │   └── assets/vmicinject/              # 注入 helper 的 dex + env.sh
│   └── app/build.gradle.kts                # versionCode/versionName 在这里
├── loop_test/                              # 数值验收脚本（L4/L5/L6）
└── vmic_probe/                             # 注入 helper 的 Java 源码（非 Android 模块）
```

### Kotlin 文件职责（按重要性）

| 文件 | 职责 | 改动风险 |
|---|---|---|
| `RvcViewModel.kt` | 全局状态中枢（50KB，所有 StateFlow） | **高**——改错会导致全工程 Unresolved reference |
| `onnx_role.py` | **推理主逻辑**（分块/特征/f0/gen/OLA/AGC） | **高**——音质命门 |
| `VirtualMicEngine.kt` | 注入通道：拉起 helper、TCP 写数据 | 高——踩过 6 轮坑 |
| `AppAudioPreview.kt` | 采集 → 机架 → Python → 播放/注入 | 中 |
| `RoleManager.kt` | 模型目录扫描与解析 | 中 |
| `BusScreen.kt` | 总线页（主控） | 低（纯 UI） |
| `VoiceScreen.kt` | 模型页（卡片列表） | 低 |
| `SettingsScreen.kt` | 设置页 | 低 |
| `UiPalette.kt` | **唯一配色来源** | 低 |
| `RoleAvatar.kt` | 角色头像/渐变占位 | 低 |

### Python 推理链路（`onnx_role.py`）

```
push(bytes)  ← Kotlin 传来 48k float32
  └─ _push_impl()
       ├─ 量程保护（v0.3.3：pk>1.5 就归一到 0.9）
       ├─ DF3 降噪 或 抗混叠重采样 48k→16k
       ├─ 按 BLK16=10240 分块，块间 HOP_IN=8640（重叠 1600）
       └─ _add_block() → block()
            ├─ SILENCE_RMS 静音判定（带 2 块迟滞）
            ├─ 输入归一（长期 EMA，目标 -18dBFS）
            ├─ ContentVec(HTP 20480) → phone [64,768]
            ├─ rmvpe(HTP) → f0 → 八度跳变抑制
            ├─ gen 64 帧滑窗 × N 窗 → OLA 拼接
            └─ _apply_rms() 包络重建 + AGC + 软膝限幅
       └─ _emit_final()  ← 定稿段做 gamma/EQ，返回 40k float32
```

**关键常量**（改之前务必读旁边注释）：

```python
BLOCK_SEC   = 0.64      # 块长
BLK16       = 10240     # 16k 域每块样本
HOP_IN      = 8640      # 步进（BLK16 - XF_IN）
XF_IN       = 1600      # 交叉淡化 0.1s
OUT_SR      = 40000     # 输出采样率
SILENCE_RMS = 0.030     # -30dBFS，块级静音门
SPEAK_HOLD_BLOCKS = 2   # 说完后继续走模型的块数
```

---

## 三、完整数据流（一帧音频怎么走完全程）

这一节是接手必读。**每一处都可能是"咿呀/听不清"的来源**，改动任何一段都要对照这里看影响范围。

> 行号以 v0.3.5a 为准，代码改动后会漂移。定位时请用函数名 grep，
> 不要直接跳到行号 —— 例：`grep -n "def _push_impl" onnx_role.py`

```
① 麦克风采集                              AppAudioPreview.kt:191
   AudioRecord  VOICE_RECOGNITION  48kHz  PCM_FLOAT
   rec.read(input, 0, 960)   ← INPUT_BLOCK = 960 = 20ms
   ── 这一段输出必须是 [-1,1]。实测异常值 rms 36~51 / pk 128 就是这里或下一段坏的

② RNNoise 轻降噪（可选，默认关）           AppAudioPreview.kt:207 → RNNoiseDenoiser
   480 样本/帧；契约是 int16 量程(±32768)，v0.3.3 起进出做 ×32768 / ÷32768
   若开关打开而量程错 → 放大几百倍 → 后面全程削波

③ 效果机架（兼容名 EchidnaRack，可选）       AppAudioPreview.kt:226 → EchidnaRack
   噪声门/EQ/压缩；底层由 WhaleVC 自研 C++17 libwhale_dsp.so 实现。
   上游 libech_dsp.so 与 Echidna C++ 源码/头文件已移除；仅保留兼容 Kotlin 类名与 JNI 符号名。
   v0.3.3 加自愈：连续 3 块 out_pk > in_pk*2.5 且 >1.0 → 自动旁路并落盘日志

④ 交给 Python                              AppAudioPreview.kt:262 → core.pyOnnxPush(bytes)
   ByteArray = float32 小端，长度 nproc*4

⑤ 48k → 16k 抗混叠抽取                      onnx_role._push_impl:1716
   DF3 降噪路径（_DEN，默认开）内部已含抗混叠抽取
   无 DF3 时走 _rs.downsample_48k_to_16k（流式 FIR，跨块连续）
   v0.3.3 兜底：这里若峰值 >1.5 → 整块归一到 0.9，并落盘 [range] 日志

⑥ 攒块 + 滑窗调度                           _push_impl / _add_block:1585
   BLK16 = 10240 (0.64s)   HOP_IN = 8640    XF_IN = 1600 (0.1s 交叉淡化)

⑦ 单块推理（音质核心）                      onnx_role.block:1086
   ├─ 块级静音门  blk_rms < SILENCE_RMS(0.030) → 直接返回零，不跑模型
   ├─ 输入归一    长期 EMA 电平 → 目标 0.12 rms(-18dBFS)，增益限 [0.5, 12]
   ├─ ContentVec  _hub()  → HTP 20480 (约 73ms) 或 10240 (约 41ms)
   ├─ 音色索引    rvc_index.mix(phone, index_rate=0.2)
   ├─ f0 提取     _f0() → rmvpe HTP (约 40ms)，含跨块八度跳变抑制
   └─ gen         _gen 段：64 帧窗口（0.64s 块恰好 1 个窗）
      ① sgen  CPU/ORT  hutao_sgen_cpu.onnx  → har_pre
      ② fromhar HTP  hutao_fromhar_fp32_ctx.bin → audio[25600] @40k
      （v0.3.4 起这两段分开计时，状态栏显示 gen=N(sgen=X+htp=Y)）

⑧ 逐块音量包络重建                          _apply_rms:446
   帧级 RMS(64帧) + 两次 hanning 平滑 + 软门限 + 低电平自适应混比
   固定拐点软限幅（0.80 以下原样，以上 tanh 压到 0.95，与块 peak 无关）
   AGC 用长期电平参考，不用当前块电平

⑨ OLA 拼接 + 定稿输出                       _emit_final:1611
   权重 <0.2 置零（防除法放大噪声）  0.2~0.6 归一后线性淡出  ≥0.6 正常归一
   再叠 P9 谱域扩张(gamma) + 输出 EQ

⑩ 双路输出
   ├─ 扬声器试听   AppAudioPreview.kt:268  AudioTrack 40kHz float
   └─ 虚拟注入     VirtualMicEngine.writeRvcOutput → 重采样 40k→48k PCM16 → TCP
```

### 排查时的分流原则

| 现象 | 先看哪里 | 判据 |
|---|---|---|
| 全程削波/破音 | ②③⑤ | `rvc_py.log` 的 `[gain-k]` 三段 rms，哪段跳变就是它 |
| 静音时也有声 | ⑦ ContentVec + RVC 后处理 | 块级静音门是否生效（`blk_rms` vs 0.030） |
| 说话听不清/吞字 | ⑦ ContentVec 帧连续性 | 绝不能对 phone 做逐帧乘法门控（已证伪） |
| 音高乱/八度跳 | ⑦ f0 段 | `_f0_interp_cross_block` + 块内比值检查 |
| 块边界咔/周期性起伏 | ⑧⑨ | 软限幅是否与块 peak 相关；WS 低权重区是否被放大 |
| 延迟大 | ⑥⑦ | 块长 + HOP + 推理耗时（当前约 1.30s） |

---

## 四、注入通道（最容易踩坑的部分）

### 架构

```
App(Kotlin)  ──su──>  app_process 启动 VmicInject（uid=0）
                          │
                          ├─ ActivityThread.systemMain() 拿系统 Context
                          ├─ 注册 AudioPolicy（LOOP_BACK 路由）
                          ├─ 6 条 AudioMix → 6 个 AudioTrack
                          └─ TCP ServerSocket（端口写进 inject_status.txt）
App 连 127.0.0.1:<port> → 写 PCM16 @48k → helper 转发给所有 AudioTrack
目标 App 的 AudioRecord(preset=X) 就收到注入的声音
```

### 五条铁律（血泪，别改）

1. **启动必须 `. env.sh`** —— `su -c` 不继承 `BOOTCLASSPATH`，否则 `ClassNotFoundException` → SIGABRT 134
2. **dex 权限必须 `444`** —— ART 拒绝加载可写 dex
3. **状态文件目录必须跟着端口所在目录** —— 不能硬编码 `/data/local/tmp/vmic`
4. **stop 必须独立线程轮询** —— 主泵阻塞在 `read()`
5. **退出必须只删 status，不能"删了又写"** —— 否则下一次读到陈旧状态误判

### 杀进程的正确写法（v0.3.0 修，非常关键）

```sh
# ❌ 错：cmdline 经 tr 后开头带空格，"app_process*VmicInject*" 永远匹配不上
# ❌ 错：只按 cmdline 匹配会把 sh -c 包装层和清理脚本自己一起杀掉
#        → 后面的 rm stop 执行不到 → stop 残留 → 下次 helper 秒退

# ✅ 对：comm==main 是 app_process 改名后的特征，sh 的 comm 是 sh
for p in /proc/[0-9]*; do
  [ "$(cat $p/comm 2>/dev/null)" = main ] || continue
  c=$(tr '\0' ' ' < $p/cmdline 2>/dev/null)
  case "$c" in *VmicInject*) kill -9 ${p#/proc/};; esac
done
```

### AudioPolicy 槽位

- 系统**只允许一个** LOOP_BACK 策略。宿主进程活着就永远不回收。
- 占住后 `registerAudioPolicy` 一律返回 `-1`，且本 ROM 拿不到 `listAudioPolicies`，无法主动清。
- **唯一恢复方式：杀掉那个进程**（或重启手机）。
- 验证：`dumpsys audio | grep -c "AudioMix, reg"`，基线应为 **2**。

### 超时账（v0.3.0 修）

```
helper 注册失败时的退避重试 = 700+1400+2100+2800+3500+4200 = 14.7s
App 旧 deadline             = 12s      ← App 永远先死
现在 helper = 3 次快重试(2.4s) + 2 次清理后重试
现在 App    = 22s deadline，且同时读 status 和 log
```

---

## 五、已证伪 / 不要再试的路线

| 路线 | 为什么不行 |
|---|---|
| 谱平坦度区分噪声/语音 | 真实人声（辅音）平坦度 0.20~0.55，噪声 0.48~0.65，**分布重叠**；阈值 0.40 只能保留 58% 语音 |
| 任何逐帧 `phone *= voice` 门控 | 即使最宽松门限也只保留 78.4% 说话帧 → 模型收到有洞特征 → 自己编音 |
| 纯电平门限区分噪声/轻声 | 实测：说话 -34dBFS 帧 rms 0.0179，空调 -35dBFS 帧 rms 0.0178，**完全重合** |
| 找 RVC v3 模型 | 官方 README 承诺了 3 年，Issue #2013 至今无人回复；2024 那次更新作者明说"底模无变化" |
| 内置 Termux 跑推理 | 拿不到 HTP，退回 CPU 后延迟从 1.3s → 5s+，得不偿失 |
| 用 `/*` 出现在 KDoc 里 | Kotlin 里会提前闭合块注释，吞掉后面整个类（一次报 333 条级联假错） |

---

## 六、音质问题现状（重要）

### 已确认的真问题

`rvc_py.log` 里有这个：

```
[gain] 收到 x48 rms=36.30072 pk=128.00000
[gain] 收到 x48 rms=51.20746 pk=128.00000
```

正常 PCM float 应在 `[-1, 1]`（语音 rms 0.05~0.2）。**放大了 200~500 倍**，
`pk` 恰好收在 128.0 —— 典型的量程错配。

**根因（v0.3.3 判定）**：`RNNoise` 的官方接口契约是 **int16 量程（±32768）**，
之前直接喂 -1~1 的 float，RNNoise 内部按 int16 重建 → 放大几百倍。

**三层防护已落地**：

| 层 | 位置 | 做法 |
|---|---|---|
| ① 上游源头 | `RNNoiseDenoiser.process()` | 进 `×32768` / 出 `÷32768` |
| ② 机架自愈 | `AppAudioPreview` | 连续 3 块输出峰值 > 输入×2.5 且 >1.0 → 自动旁路机架 |
| ③ 最后兜底 | `onnx_role._push_impl()` | 峰值 >1.5 就整块归一到 0.9（并落盘 `[range]` 日志） |

**尚未验证**：真机上这三层是否真的解决了"咿咿呀呀"。需要看新日志里的
`[gain-k] ①read / ②rnnoise / ③rack` 三段数值 + `[range]` 是否触发。

### 已知但未解决

- `gen=122ms`（B 系列实测 HTP 应 19~22ms，差 5 倍）—— 疑似 QNN 图槽切换开销
- CER（字错率）：v9 时 2~3/53，官方 P9 是 0/53
- 块的 `blk_rms` 诊断仍在，仅供参考

---

## 七、验收体系（L0~L6）

```bash
# 构建
export JAVA_HOME=/home/coomi/toolchains/temurin-17
export PATH=$JAVA_HOME/bin:$PATH
cd /workspace/rvc-mobile/rvc-mobile/android && ./gradlew assembleProdDebug --offline

# 静态
python3 -c "import ast; ast.parse(open('android/app/src/main/python/onnx_role.py').read())"

# 音频数值
python3 /workspace/loop_test/l4_full.py     # 三个用户症状
python3 /workspace/loop_test/v25_verify.py  # 真实 wav 文件验收

# 注入链路（真机）
/data/local/tmp/ct.sh                       # 三轮完整启停
```

**L4/L5 的三条硬指标**（不要放宽）：
1. 底噪/环境声 → 必须零输出
2. 说话块内容特征 100% 保留（不许帧级衰减）
3. 相同内容重复 10 块 → 输出跨度 < 0.1dB（不许逐块漂移）

---

## 八、真机信息

```
设备: 小米 15 Pro（SM8750 / HTP v79）
系统: Android 16 / KernelSU
包名: com.rvc.app
模型: /sdcard/models/胡桃/（hutao.onnx 110MB）
共享件: /data/data/com.rvc.app/files/models/
  ├── contentvec_20480_ctx.bin      (HTP, cos 0.99766)
  ├── hutao_fromhar_fp32_ctx.bin    (HTP, cos 0.99971 定版)
  ├── hutao_sgen_cpu.onnx           (CPU 侧 SineGen)
  ├── hubert_mix_def_t4800.bin
  └── rmvpe_fp32_64.bin.bin
诊断日志: /data/data/com.rvc.app/files/rvc_py.log
helper 目录: /data/data/com.rvc.app/files/vmic/
```

### 环境路径陷阱

- Coomi 的 `/workspace` == `/data/data/com.coomi.android/files/home/coomi`
- proot 内**看不到** `/data/data/com.rvc.app`（那是真实 Android 路径）
- termux 的 `pgrep / pkill / pidof` **全坏**（缺 `libprocps.so`）→ 只能用 `/proc` 遍历
- `qnn-net-run` 必须加 `--use_native_input_files`，否则 `[1,25600,1]` 这类形状会被静默弄坏

---

## 九、版本历史（最近的）

| 版本 | 改了什么 |
|---|---|
| **v0.4.7a** | **P1-A2 时间线 C 竞态**：`beginIfNoDiag()` 把「查 diagActive」与「写 ownerSession」合并进同一 gateLock 临界区；`ownerSession` 全部写点统一到 gateLock；诊断租约改带单调令牌 + `py()` 持锁后复核 `ownerSession==0`；`AutoProbe` 处理租约中途失效 |
| **v0.4.6a** | **诊断入口纳入 Python 互斥**（P1-A）：AutoProbe 走诊断租约，不再裸调 create/push/reset；ViewModel 的 pyOnnxInfo 走会话门禁 |
| **v0.4.5a** | **AppAudioPreview 会话生命周期**（P0-03）：session 代际 + Python 全局 pyLock；停止信号与所有权分离；按代际回收 AudioRecord/worker |
| **v0.4.4a** | **helper 生命周期代际门禁**（P0-01）：音频 worker 熔断时的迟到 `release()` 不再误杀新 helper；`release()` 改为一次原子读取 |
| **v0.4.3a** | **Root Shell 环境净化**（P0-02）：统一 `suExec()` 清 `LD_LIBRARY_PATH`/`LD_PRELOAD`，`dumpsys`/`getprop` 恢复可用 |
| **v0.4.2a** | **自检 ANR 闪退** + 麦克风被占死 + 注入状态看门狗 |
| **v0.4.0a** | **注入自举自锁**（一个根因三种表现）+ 输入失效熔断 + 自检换 uid |
| v0.3.9a | 注入起不来真根因：`LD_LIBRARY_PATH` 被 Chaquopy 污染 → app_process 链接失败 |
| v0.3.7a | 音质根因：系统 AGC 从未禁用 + 量程兜底按峰值归一压扁动态范围 |
| v0.3.6c | 麦克风霸占第一轮（onStop 按需让出）+ `_hub()` 崩溃修复 |
| v0.3.5a | UI 精简（假交互/冗余卡片）+ 三处主线程阻塞搬到 IO |
| v0.3.4a | gen 段拆成 sgen(CPU)+fromhar(HTP) 计时（诊断，不改行为） |
| v0.3.3a | 量程保护三层 + 机架自愈 + 修 KDoc `/*` 吞代码 |
| v0.3.2a | UI：root 红绿横条 / 角色头像 / 设置页去过时文案 |
| v0.3.1a | 模型页空列表（两套路径未打通） |
| v0.3.0a | 注入通道闭环（App 比 helper 早死 2.7s） |
| v0.2.9a | 注入真根因（进程没杀到）+ 3 分钟朗读脚本 |
| v0.2.5a | 推翻谱门方案（被真实数据证伪） |

交付目录：`/storage/emulated/0/源码/RVC音质修复/`

---

## 十、接手建议

1. **先跑一遍 L4/L5**，确认基线没坏
2. **看 `rvc_py.log` 的 `[gain-k]` 三段**，确认量程问题是否已解
3. **gen 耗时先看 `gen=N(sgen=X+htp=Y)`** —— 不要笼统地认为"HTP 慢"，
   X 大是 CPU 侧 SineGen，Y 大才是 HTP。v0.3.4 之前就是混在一起无法判断
4. 音频问题优先在 `onnx_role.py` 里找，UI 问题优先在 `BusScreen/VoiceScreen`
5. 改 `RvcViewModel.kt` 后务必 `compileDebugKotlin`，它的错误会级联成全工程 333 条假错
6. 任何"看起来像优化"的改动，先用真实 wav 文件验证，别用合成正弦
   —— 合成正弦曾让我误判"语音谱平坦度 0.0002"，浪费了整整一轮
7. **不要在 KDoc 里写 `/*` 或路径通配**（如 `/sdcard/models/*`）—— 会提前闭合块注释，
   导致后面几百行代码被当注释，报出一堆完全不相干的"未解析引用"
8. 改任何一段音频处理，都回头对照第三节的十步数据流，确认影响范围

### 当前最该做的三件事（按优先级）

| 优先级 | 事 | 为什么 |
|---|---|---|
| 高 | 真机确认量程三层是否生效 | `[gain-k]` 三段 + `[range]` 日志一读就知道；这决定"咿呀"是否已解 |
| 高 | 用拆分后的计时定位那 100ms | 决定优化方向是 CPU 侧还是 HTP 侧，方向错了白干 |
| 中 | CER 自动化 | 现在靠耳朵数错字，同一版本两次测出不同数，决策不可复现 |
