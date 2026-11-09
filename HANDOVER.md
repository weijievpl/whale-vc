# RVC Mobile — 架构与交接文档

> 给接手这个项目的 AI / 工程师看。读完这一份应该能定位任何一处代码、知道哪些坑已经踩过。
> 最后更新：v0.3.3a（versionCode 29）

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
│   │   ├── cpp/                            # JNI（rnnoise / echidna）
│   │   ├── jniLibs/arm64-v8a/              # 预编译 .so（QNN/ORT/ech_dsp/rnnoise）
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

## 三、注入通道（最容易踩坑的部分）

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

## 四、已证伪 / 不要再试的路线

| 路线 | 为什么不行 |
|---|---|
| 谱平坦度区分噪声/语音 | 真实人声（辅音）平坦度 0.20~0.55，噪声 0.48~0.65，**分布重叠**；阈值 0.40 只能保留 58% 语音 |
| 任何逐帧 `phone *= voice` 门控 | 即使最宽松门限也只保留 78.4% 说话帧 → 模型收到有洞特征 → 自己编音 |
| 纯电平门限区分噪声/轻声 | 实测：说话 -34dBFS 帧 rms 0.0179，空调 -35dBFS 帧 rms 0.0178，**完全重合** |
| 找 RVC v3 模型 | 官方 README 承诺了 3 年，Issue #2013 至今无人回复；2024 那次更新作者明说"底模无变化" |
| 内置 Termux 跑推理 | 拿不到 HTP，退回 CPU 后延迟从 1.3s → 5s+，得不偿失 |
| 用 `/*` 出现在 KDoc 里 | Kotlin 里会提前闭合块注释，吞掉后面整个类（一次报 333 条级联假错） |

---

## 五、音质问题现状（重要）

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

## 六、验收体系（L0~L6）

```bash
# 构建
export JAVA_HOME=/home/coomi/toolchains/temurin-17
export PATH=$JAVA_HOME/bin:$PATH
cd /workspace/rvc-mobile/rvc-mobile/android && ./gradlew assembleDebug --offline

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

## 七、真机信息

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

## 八、版本历史（最近的）

| 版本 | 改了什么 |
|---|---|
| v0.3.3a | 量程保护三层 + 机架自愈 + 修 KDoc `/*` 吞代码 |
| v0.3.2a | UI：root 红绿横条 / 角色头像 / 设置页去过时文案 |
| v0.3.1a | 模型页空列表（两套路径未打通） |
| v0.3.0a | 注入通道闭环（App 比 helper 早死 2.7s） |
| v0.2.9a | 注入真根因（进程没杀到）+ 3 分钟朗读脚本 |
| v0.2.5a | 推翻谱门方案（被真实数据证伪） |

交付目录：`/storage/emulated/0/源码/RVC音质修复/`

---

## 九、接手建议

1. **先跑一遍 L4/L5**，确认基线没坏
2. **看 `rvc_py.log` 的 `[gain-k]` 三段**，确认量程问题是否已解
3. 音频问题优先在 `onnx_role.py` 里找，UI 问题优先在 `BusScreen/VoiceScreen`
4. 改 `RvcViewModel.kt` 后务必 `compileDebugKotlin`，它的错误会级联成全工程 333 条假错
5. 任何"看起来像优化"的改动，先用真实 wav 文件验证，别用合成正弦
   —— 合成正弦曾让我误判"语音谱平坦度 0.0002"，浪费了整整一轮
