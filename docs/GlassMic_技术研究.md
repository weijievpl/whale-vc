# GlassMic / PhantomMic 技术研究 —— 能否把 RVC 从 AudioPolicy 架构换掉

> 研究时间：2026-11-10
> 研究对象：`lm060719/io.mo.glassmic`（GlassMic，GPL-3.0，main @ 本研究时点）
> 涉及对比：`Mino260806/PhantomMic`（GPL，仅做二手对比，未取源码）
> 结论先行见文末「判断」章节。

---

## 一、结论速览

| 问题 | 答案 |
|---|---|
| GlassMic 真的不占麦克风吗 | **真的**。它完全不碰 AudioPolicy，改为在目标 App 进程内伪造 `AudioRecord.read()` 的返回值 |
| 我们能不能照搬 | **不能直接照搬**。它解决的是「把一段音频喂给别的 App」，我们要的是「把实时推理结果喂给别的 App」+「自己还要采真实麦克风」 |
| 核心差异在哪 | GlassMic 的信号源是**离线文件**，天然非实时；我们的信号源是**活人实时说话**，对延迟极其敏感 |
| 最大的坑 | 目标进程读 pipe 是**阻塞式**的，我们的推理链一旦慢于实时速率，就会在**对方 App 的录音线程里**积压 |
| 值不值得做 | 值得，但必须重写信号源那一层，不能复用它的 Publisher |

---

## 二、GlassMic 到底怎么做到的

### 2.1 整体链路（按数据流）

```
GlassMic App 进程
   ├─ FileAudioSource / LiveCaptureSource / SilenceSource
   │        ↓ 解码成 48kHz 单声道 PCM16（MASTER 时钟）
   └─ SharedPcmPublisher  ← 广播器：1 个源 → N 个 consumer
            ↓ 每个 consumer 一条 pipe（ParcelFileDescriptor.createPipe）
      PcmStreamProvider（ContentProvider，authority = *.provider.pcm）
            │   URI: content://io.mo.glassmic.provider.pcm/stream?sr=&ch=
            ↓ openFile() 返回 pipe 读端
目标 App 进程（已被 LSPosed 注入）
   ├─ AudioRecordHook：hook 全部 8 个 AudioRecord.read() 重载
   │        ↓ 决定要不要替换（XBridge.resolveSource 问 Provider）
   └─ XposedPcmReader：从 pipe 读字节，按目标要求转换后填进 buffer
```

### 2.2 关键设计点（每一条都有源码依据）

**① 完全不注册 AudioPolicy**

全仓搜不到 `registerAudioPolicy` / `AudioMix` / `REMOTE_SUBMIX` 的调用。
它连 SYSTEM 音频权限都不要，只要 LSPosed。

**② hook 覆盖三层，不是只 hook Java**

- `AudioRecordHook.kt` —— Java 层，hook 8 个 `read()` 重载 + `release()`
- `glass_audiorecord.cpp` —— native 层，`shadowhook_hook_sym_name("libaudioclient.so", "_ZN7android11AudioRecord4readEPvmb", ...)`
- `glass_aaudio.cpp` / `glass_opensl.cpp` —— AAudio / OpenSL 原生路径

为什么三层都要：现代 App 可能走 Java `AudioRecord`，也可能走 NDK `AAudio`，
还有玩 OpenSL ES 的老应用。只 hook Java 覆盖率不够 —— PhantomMic 1.x 就栽在这，
2.0 换成 native hook 后自称 95%。

**③ native hook 拿不到格式，靠内存布局硬扫**

`glass_audiorecord.cpp` 里这段是关键：

```cpp
// AudioRecord 的 getSampleRate()/format() 在该平台是 inline、未导出，
// hook read 时拿不到。改为按对象内存布局直接读：
//   [sr_off + 0] uint32  mSampleRate
//   [sr_off + 4] uint32  mFormat
//   [sr_off + 8] uint32  mChannelCount
for (int off = 0; off + 12 <= 768; off += 4) {
    if (is_common_rate(v)) { ... break; }
}
```

前 768 字节按 4 字节步进扫，命中常见采样率就认定 `mSampleRate` 偏移，
再读 +4 / +8。**这是典型的脆弱实现**，ROM 一改 ABI 就废。
它自己也写了「校验失败回退默认值」。

**④ `MediaRecorder` 走不了，得单独劫持**

> `MediaRecorder` recording is captured inside the system media service, not the app process

源码里 `MediaRecorderHook.kt` 的做法非常重：拦截 `MediaRecorder` 全套 setter，
自己用 `AudioRecord`（已被 hook）+ `MediaCodec(AAC)` + `MediaMuxer` 重新编码，
写到 App 原本指定的同一个文件。

它明确写了不支持的场景：视频、Camcorder、AMR、裸 AAC-ADTS、`setMaxDuration` 回调。

**⑤ 舒适噪声而不是纯静音**

`ComfortNoise` —— 输出极低电平本底噪声。原因写得很清楚：

> 避免下游 App（如微信语音输入）把纯 0 判定为"无音频输入"而中断录音

**⑥ SILENCE 路径必须自己节流**

这条最值得抄，因为它踩过坑：

```kotlin
private fun paceSilence(frames: Int, sampleRate: Int) {
    val ms = frames.toLong() * 1000L / sampleRate
    if (ms > 0) runCatching { Thread.sleep(ms) }
}
```

注释说：真麦走 `chain.proceed()` 会阻塞到有数据；FILE 走 pipe 阻塞读；
而舒适噪声是**即时填充、无阻塞**的 —— 不节流的话下游 `read()` 会最快速度空转，
录音循环远超实时速率、时间线错乱 → 最终化时判「语音被其他应用占用/系统错误」。

---

## 三、与我们的架构对照

### 3.1 现状（AudioPolicy 路线）

```
RVC App 进程
   ├─ AudioRecord(VOICE_RECOGNITION) ──> 真实麦克风（我们持有）
   ├─ Python/ONNX 实时推理
   ├─ AudioTrack ──> 本机扬声器试听
   └─ root helper（VmicInject）
        ├─ registerAudioPolicy（6 条 AudioMix，CAPTURE_PRESET）
        └─ 6 × AudioTrack 写进 REMOTE_SUBMIX
                    ↓ 系统把这些音轨混入目标 App 的 MIC 采集
```

### 3.2 差异矩阵

| 维度 | GlassMic | 我们 |
|---|---|---|
| 是否注册 AudioPolicy | 否 | 是（6 条 mix） |
| 是否持有真实麦克风 | 只有 LIVE 抓取源时需要 root | **总是**（引擎采集） |
| 信号源 | 文件 / 合成 / 另一个 App 的播放 | **实时人声 + 推理** |
| 延迟要求 | 宽松（听录音，慢一点无所谓） | **严格**（说话要即时听到） |
| 目标覆盖 | 仅 LSPosed 勾选的 App | 全部 App（按 preset） |
| 权限 | LSPosed | root |
| 需要重启目标 App | 是（首次） | 否 |

### 3.3 最要命的一条差异（必须写清楚）

GlassMic 的 `XposedPcmReader.read()` 在目标 App 的**录音线程**里执行，是**同步阻塞**读 pipe。
pipe 有 32KB 缓冲（`F_SETPIPE_SZ 32768`，约 320ms @48k 单声道 PCM16）。

对 GlassMic 无害：文件解码永远比播放快，pipe 永远是满的。

**对我们致命**：我们的数据源是「真实麦克风 → RVC 推理 → 输出」。
如果推理链的吞吐低于实时（比如 HTP 抖动、模型换块、GC），
pipe 会**变空**，目标 App 的 `read()` 就会阻塞在那里等 ——
表现是对方听到断续、卡顿，严重时微信判定录音异常。

反之如果推理比实时快，`XposedPcmReader` 的 `read()` 会**忙等填满**请求量，
把时间线拉快（这正是 GlassMic 那条 `paceSilence` 注释警告的现象）。

**所以移植的关键不是「接上 pipe」，而是「在 pipe 前面加一个按真实时钟驱动的环形缓冲」。**

GlassMic 其实已经有一个正确的样板：`LiveCaptureSource`。

```kotlin
private val ring = ByteArray(CAPACITY_BYTES)   // 1 秒
const val PRIME_BYTES = 48_000 * 2 * 40 / 1000 // 40ms 预充
const val TARGET_BYTES = ... * 60 / 1000       // 60ms 目标水位
const val HIGH_BYTES  = ... * 200 / 1000       // 200ms 上限，超过丢最旧
```

它的注释直接点出了我们现在会遇到的问题：

> 抓取端按音频 HAL 的节奏推数据，Publisher 按自己的 nanoTime 时钟拉数据，
> 两个时钟会有漂移与抖动，所以中间放一个小环形缓冲：
> 欠载时补静音并进入「预充」状态…积压超过 HIGH_BYTES 时丢掉最旧的数据把延迟钉住。

**这一段就是我们要找的答案。** 而且它可以脱离 GlassMic 独立实现（约 80 行）。

---

## 四、如果要做，具体怎么落地

### 4.1 可以复用的思路（思路不受 GPL 约束，代码受）

| 机制 | 我们怎么用 |
|---|---|
| `AudioRecord.read()` 全重载 hook | 照抄结构（8 个重载 + release） |
| ContentProvider + `createPipe` + `openFileDescriptor` | 照搬协议设计 |
| pipe `F_SETPIPE_SZ` 调 32KB | 直接照抄 |
| 环形缓冲 + 预充 + 水位丢帧 | **最该抄的**，`LiveCaptureSource` 的阈值可参考 |
| 舒适噪声防 VAD 判死 | 直接照抄思路 |
| `SourceType.REAL_MIC` 默认放行 | 安全默认必须照抄 |
| `Application.attach` 时装 hook 拿 Context | 照抄 |
| `WeakHashMap<AudioRecord, Reader>` 防泄漏 | 照抄 |

### 4.2 必须自己写的（不能复用）

| 部分 | 原因 |
|---|---|
| RVC 推理输出 → PCM16 48k | 我们输出是 float32 @ 40000Hz，要重采样 + 量化 |
| 实时节奏控制 | 见 3.3，这是核心难点 |
| 决策通道 | 不要「文件/静音」，要「变声开/关」「角色切换」 |
| native AAudio hook | 我们暂时可以只做 Java 层，先验证微信 |

### 4.3 实施顺序（建议）

1. **最小验证**（不动 RVC 代码）
   写一个独立的 LSPosed 模块，只 hook `AudioRecord.read()`，
   从 ContentProvider 返回**一个固定正弦波**。
   装到微信上验证：按住说话，对面能不能听到 440Hz。
   → 这一步能证明「hook 路线在你机器上可行」，成本约 1 天。

2. **接实时源**
   把正弦波换成「我们 App 采集 → 原样回传」（不做变声）。
   验证延迟、断续、pipe 水位。
   → 这一步暴露所有时钟问题。

3. **接 RVC 输出**
   把第 2 步的直通换成推理输出。
   → 到这一步才真正解决「不占麦克风」。

### 4.4 GPL 风险

GlassMic 是 **GPL-3.0**。

- 抄它的**代码** → 整个项目必须 GPL-3.0 开源。
- 抄它的**架构/思路**（hook 哪些方法、用 pipe、环形缓冲水位）→ 不受限制。

我们现在的 RVC 项目许可状态未知（仓库里没看到 LICENSE）。
**如果不想被 GPL 传染，必须从零写代码，只参考设计。**

---

## 五、PhantomMic 的对比（二手信息，未取源码）

据其 README：
- 早期 Java 层 hook，覆盖率有限
- 2.0 改为 native hook `AudioRecord.cpp`，自称覆盖 95%（WhatsApp / Chrome）

这印证了 GlassMic 的判断：**Java 层不够，native 必须有**。

但它没有 pipe/Provider 这一层 —— 它直接读**音频文件**。
所以它天然没有实时性问题，也就没有 `LiveCaptureSource` 那种环形缓冲设计可参考。

**结论：GlassMic 是我们唯一有价值的参考样本。**

---

## 六、判断（结论先行）

### 6.1 这个技术路线成不成立

**成立**，前提是接受：

1. 目标 App 必须被 LSPosed 勾选 + 完全重启（一次性成本）
2. 必须写 native hook 才能覆盖大部分 App（Java 层只够验证）
3. 必须自己实现实时节奏控制（不能复用它的 Publisher）

### 6.2 它能不能解决你说的问题

| 你报的问题 | LSPosed 路线 |
|---|---|
| 微信报麦克风被占用 | **能解**（我们不注册策略，也不抢它的设备） |
| 通道打不开 | **能解**（没有 AudioPolicy 注册流程了，少一整类失败点） |
| 后台被静音 | **能解**（hook 在目标进程内，用它自己的录音权限） |
| 咿咿呀呀的怪声 | **不能解**（那是推理链问题，跟注入通道无关） |
| 听不见我说话 | **不能解**（同上） |

**必须说清楚：换架构只解决「注入」这一层，变声音质是另一条独立的线。**

### 6.3 为什么不建议立刻全面迁移

1. 你现在的引擎/推理问题还没闭环，这时候换注入架构，等于同时动两条腿。
2. LSPosed 路线的最小验证（4.3 第 1 步）**不需要改我们任何代码**，
   可以先花一天验证「这条路在你机器上成不成」，再决定要不要投入。
3. 现有 AudioPolicy 路线已经有 6 条 mix 跑通的真机证据，
   在它没彻底坏掉之前，贸然替换的收益不确定。

### 6.4 建议

- **短期**：继续用 AudioPolicy，把 defaultOn 里去掉 MIC 这类高冲突源（本次已做）。
- **中期**：花 1 天做 4.3 第 1 步的最小验证。成了再谈迁移。
- **长期**：如果验证通过，按 4.3 的三步走，**从零写代码**避开 GPL。

---

## 七、本次实际改动（路线 B）

已实施并验证：

- `VirtualMicEngine.Target` 增加 `defaultOn` 字段
- `MIC(1)` 的 `defaultOn = false`（默认不覆盖冲突面最大的源）
- `presetList()` 空列表兜底从硬编码 `"1,6,7,9,5,10"` 改为 `DEFAULT_TARGETS`
- `RvcViewModel` 兜底从 `ALL_TARGETS` 改为 `FALLBACK_TARGETS`，并删除 `ALL_TARGETS` 常量
- UI 增加「默认组合（不含普通麦克风）」按钮，并把「全部启用」标注为冲突面最大
- gate 新增 6 条不变量防回归

**保留**：`InjectArbiter` 按 `src:MIC` 自动开 preset=1 —— 这是证据驱动的按需行为，不是默认覆盖。

---

## 八、源码索引（供后续查阅）

GlassMic（`/tmp/gm/io.mo.glassmic-main/`）：

| 文件 | 价值 |
|---|---|
| `xposed/.../AudioRecordHook.kt` | Java 层 8 个重载的完整 hook 写法 |
| `xposed/.../XposedPcmReader.kt` | pipe 读取 + 重试 + 指标上报 |
| `xposed/.../XBridge.kt` | 目标进程 ↔ Provider 的决策查询（含失败退避） |
| `xposed/cpp/glass_audiorecord.cpp` | native hook + 内存布局硬扫格式 |
| `xposed/cpp/glass_aaudio.cpp` | AAudio 路径 |
| `app/.../PcmStreamProvider.kt` | ContentProvider + `createPipe` |
| `app/.../SharedPcmPublisher.kt` | 广播器 + 每 consumer 独立协程 + 重采样 |
| **`app/.../LiveCaptureSource.kt`** | **环形缓冲 / 预充 / 水位丢帧 —— 最该借鉴** |
| `app/.../AudioSourceProvider.kt` | 源抽象 + 舒适噪声 |
| `xposed/.../MediaRecorderHook.kt` | MediaRecorder 劫持（重，但说明了边界） |
