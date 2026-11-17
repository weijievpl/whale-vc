# 第七轮 D1：自激熔断机制的完整说明

代码位置：`android/app/src/main/java/com/rvc/app/AppAudioPreview.kt`

---

## 一、它分两部分，不是一件事

| 部分 | 位置 | 作用 |
|---|---|---|
| **① 按路由开 AEC** | `AppAudioPreview.kt:552-575` | 预防：外放时启用系统回声消除 |
| **② 自激检测 + 音量熔断** | `AppAudioPreview.kt:750-782` | 兜底：AEC 没挡住时压音量断环 |

---

## 二、① 按路由开 AEC

### 触发条件

```kotlin
val outDevType = track.routedDevice?.type ?: -1
val speakerLike = outDevType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                  outDevType == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
aec?.enabled = speakerLike
```

| 输出路由 | `speakerLike` | AEC 状态 |
|---|---|---|
| `TYPE_BUILTIN_SPEAKER`（外放，2）| true | **开启** |
| `TYPE_BUILTIN_EARPIECE`（听筒，1）| true | **开启** |
| 有线耳机 / 蓝牙 A2DP / BLE | false | 关闭（拿原始信号）|
| 未就绪（null → -1）| false | 关闭 |

NS（降噪）和 AGC（自动增益）**一律关闭**，不按路由变 —— 它们会改变语音的自然动态，
对 RVC 输入有害。

### 为什么改成这样

v234 之前的代码是**无条件关掉 AEC**，理由是"保留原始麦克风信号"。这个理由在耳机场景成立，
但实测（v233，2026-11-16 22:05）出现了这个组合：

```
rec_dev = 15 = AUDIO_DEVICE_IN_BUILTIN_MIC （底部麦克风）
track_dev = 2 = AUDIO_DEVICE_OUT_SPEAKER    （外放）
```

采集与播放是"同一台手机的底部麦克风 + 外放"。此时关掉 AEC = 亲手拆掉唯一的回环抑制。
采集波形的时间轴证实了这一点：0.28 s（引擎开始出声）之前全零，之后**瞬间**跳到
`rms 0.245`，全程恒定在 0.29~0.34、无一帧静音、平坦度 0.750、峰度 2.65 ——
这是自激，不是说话。

---

## 三、② 自激检测 + 音量熔断

### 判据（三个同时成立）

```kotlin
val echoLike = r in 0.18..0.45 && zcr > 0.10 && silFrac < 0.02
if (echoLike) echoScore++ else if (echoScore > 0) echoScore--
if (!echoWarned && echoScore >= 8 && speakerLike) { ... }
```

| 判据 | 阈值 | 依据 |
|---|---|---|
| 块 RMS | `0.18 ~ 0.45` | 自激实测恒定 0.29~0.34；真人说话 0.037~0.071（见下方实测）|
| 过零率 `zcr` | `> 0.10` | 自激是宽带噪声，zcr 高；浊音语音 zcr 低 |
| 静音帧占比 | `< 2%` | 说话必有词间停顿；自激没有 |
| 累计分数 | `echoScore >= 8` | 8 个 20ms 块 = 160 ms 连续满足，防止瞬时抖动 |
| 附加条件 | `speakerLike == true` | 耳机不可能有物理回环，不参与 |

### 触发后的行为

```kotlin
runCatching { track.setVolume(0.25f) }     // 把本地播放音量压到 25%
onStatus("检测到外放声音被麦克风录回（自激）。已自动降低播放音量。建议改用耳机…")
```

- **只降本地播放音量**，不动注入通道（`VirtualMicEngine.writeRvcOutput` 不受影响）
- 一次性触发（`echoWarned = true` 后不再重复），避免反复弹提示
- 写日志 `[echo] 检测到自激回灌（echoScore=… rms=… zcr=… sil=…）`

---

## 四、误触发风险评估（用真实数据算过）

我用 v235 的真实麦克风采集（`in_raw_1794867334251.f32`，7.68 s）逐块复算了这三个判据：

```
blk1  rms=0.0512 zcr=0.0809 sil=0.500  → echoLike=False
blk2  rms=0.0710 zcr=0.0496 sil=0.125  → echoLike=False
blk3  rms=0.0365 zcr=0.0803 sil=0.438  → echoLike=False
blk4  rms=0.0016 zcr=0.1657 sil=0.984  → echoLike=False
blk5  rms=0.0009 zcr=0.1568 sil=0.984  → echoLike=False
blk6  rms=0.0455 zcr=0.1290 sil=0.609  → echoLike=False
blk7  rms=0.0460 zcr=0.0789 sil=0.406  → echoLike=False
blk8  rms=0.0009 zcr=0.1624 sil=0.984  → echoLike=False
```

**8/8 块全部 False。**

关键数字：真实说话时**块 RMS 最高只有 0.071**，而熔断下限是 0.18 —— 差 2.5 倍。
即使用户大声喊（把 RMS 翻 2 倍到 0.14）也仍在阈值以下。

### 已知的误触发场景（诚实列出）

| 场景 | 会不会触发 | 说明 |
|---|---|---|
| 正常说话（任何音量）| ❌ 不会 | RMS 差 2.5 倍以上 |
| 大声喊叫（外放）| ⚠️ 理论可能 | 需同时满足"RMS>0.18 + zcr>0.10 + 无静音帧"。真人喊叫一般仍有换气停顿，sil<2% 很难成立 |
| 对着风扇/吹风机说话 | ⚠️ 可能 | 稳态噪声会同时抬高 RMS 与 zcr、并填满静音帧。但此时降音量是**正确**反应 |
| 耳机输出 | ❌ 不会 | `speakerLike=false`，整个熔断被跳过 |
| 外放 + 安静环境 + 正常音量 | ❌ 不会 | 见上方实测 |

### 误触发的后果（为什么不严重）

即使误触发，动作只有"本地试听音量降到 25%"，用户能自己调回去，
且注入通道（对方听到的声音）完全不受影响。**没有不可逆的副作用。**

---

## 五、这套机制现在还有用吗

有，但**优先级下降了**。

B1-b 已经证明：v235 之后输入链路正常，用户戴耳机时
`rec_dev=15(built_in_mic) / track_dev=8(OPPO Enco Free4 蓝牙)`，
`speakerLike=false`，AEC 关闭，`e4_corr` 全 0（无回灌）。

也就是说：**用户当前的使用场景（耳机）下，这套机制完全不参与。**
它只在"必须外放"时才有意义，而外放本身就不可能得到好的变声质量
（物理回环无法靠软件完全消除）。文档里保留它，作为外放场景的兜底。
