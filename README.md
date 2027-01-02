# 鲸变 · WhaleVC

[English](README_EN.md) · [更新记录](CHANGELOG.md) · [工程说明](docs/ENGINEERING.md)

**手机上的实时变声器，免费开源。** 你说话，微信、QQ、抖音或游戏里的对方听到的是另一个人的声音。

- 声音全在手机上处理，不上传，也不用注册。
- 自带一女一男两个试机音色，下载前能先听一段；更多音色可以在应用里的「社区广场」同时搜魔搭、HuggingFace 和 VoiceModels，也可以导入自己的 RVC 音色（`.pth` 或 `.zip`）。
- 说几秒就能对比原声和变声，满意了再拿去用。

## 先看你的手机行不行

| 你想做什么 | 需要什么 |
|---|---|
| 听自己变声后的样子 | Android 10 以上、64 位手机。第一次用要下载约 212 MB 的必备资源，之后不用联网 |
| 让微信、QQ、游戏里的人听到变声 | 再加一个免费工具 [Shizuku](https://shizuku.rikka.app/)，不用 Root；手机有 Root 的不用装它 |

- **Android 11 以上**：在手机上打开「无线调试」就能启动 Shizuku，不用电脑。
- **Android 10**：系统没有无线调试，要用电脑连数据线启动 Shizuku，或者用 Root。
- 不管哪个版本，用 Shizuku 的话**手机每次重启后都要再启动一次**，Root 不用。
- 变声很吃性能，老手机可能跟不上。对方听到的声音会晚大约半秒（按小米 15 Pro 上的各段耗时估算）。
- 目前主要在小米 15 Pro 上测试，别的手机和应用还没逐一试过。

## 怎么开始

1. **安装**：从 [Releases](https://github.com/weijievpl/whale-vc/releases/latest) 下载 `app-release.apk`，现在是 v1.0.1，约 17 MB。
2. **补齐必备资源**：打开鲸变，按提示一键下载。
3. **选音色**：在「音色」页试听，挑一个下载。
4. **点「一键变声」**：先戴耳机听听自己。
5. **给别人听**：装好 Shizuku，在里面允许鲸变使用，再点「一键变声」，然后去微信或游戏里说话。

> 第一次打开会先让你按住说 5 秒，下好必备资源后就能对比原声和变声。到这一步只用给麦克风权限。

## v1.0.1 修了什么

- **Root 通道**：修好在 Android 17 上打不开的问题。启动用的系统路径改成照你这台手机自己的写，不再用写死的旧路径。
- **停止变声**：点了先停声音，再关通道，不用再等十来秒。
- **开发者选项**：撤掉 20 个已经定下来的老开关，剩下的分成三组。

这个正式包发布前没有在手机上跑过，Root 用户遇到问题欢迎反馈。

## v1.0.0 新在哪

- **流式新耳朵**（试用，默认关）：鲸变自己训练的模型，用来听懂你在说什么，每段只算新听到的声音。在「设置 → 引擎与资源」下载后打开，用不上时自动用原来的。
- **免夹嗓**：不用捏着嗓子说话。先录一次自己的音高，再选「飒爽御姐」或「活力少女」，就会把你说话本来就有的起伏放大。平着说还是平的。
- **防串麦**：录 7 秒认出你，旁人说话时压低他们。声纹加密存在手机里，不上传，默认关。
- **参考音高和配方码**：测出音色平常多高，给出建议音调；整套调音能变成一串字符发给别人。
- **更清爽的界面**：机架分成三段，全站尺寸收小一档。

这些新功能还没在手机上逐项测完，遇到问题欢迎反馈。完整清单见[更新记录](CHANGELOG.md)。

## 对方到底听没听到变声

开着变声时，「变声」页会一直写着现在是哪一种，灵动岛和通知栏也跟着说：

- 🟢 **正向微信送声**：微信正在录音，变声后的声音刚刚真的送了进去。只有这一种情况是绿的，点名的都是真接上的应用。
- 🟡 **还没送到**：通道没接通、还没有应用在录音，或者有应用录到的是原声。先等它变绿再开口；只在本机试听时也是黄的。
- ⚪ **正在检查**：刚开始变声，或者通道还在打开，先别下结论。
- 🔴 **对方听不到变声**：写明哪里断了，并给一个按钮去修，比如重连 Shizuku、检查蓝牙麦、重载模型。

第一次用之前，先给自己发一条语音，听一下再说。

## 常见问题

- **对方听到的还是我的原声**：多半是手机重启后 Shizuku 没再启动。打开 Shizuku 启动一次，再回鲸变重新开启变声。
- **连着蓝牙耳机时没有声音**：手机的麦克风可能被蓝牙占着。断开蓝牙，或在系统蓝牙设置里关掉它的通话音频。
- **中文音色听着有点平**：自带的两个试机音色是用合成语音训练的，语气不如真人录音训练的丰富。
- **不好用怎么反馈**：在「设置 → 诊断」导出诊断报告，发到 [Issues](https://github.com/weijievpl/whale-vc/issues)。

请不要用它冒充他人或诈骗。

---

想看实现细节、性能数据、已知边界和怎么自己编译，见 [工程说明](docs/ENGINEERING.md)。

## 开源协议与红线

- App 源码以 **GPL-3.0** 开源（[`LICENSE`](LICENSE)）；第三方组件保留各自许可，详见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) 与 [`NOTICE`](NOTICE)。
- 项目不收录、不传播任何未经授权的音源或模型；音色模型由用户自行提供，或来自明确标注许可的官方目录 / 公开社区。
- 不修改系统分区 / 内核 / Boot；不内置第三方平台账号登录；不虚标未验证的延迟或性能数据。
- 请勿用于冒充他人、诈骗等违法用途。

## 致谢

- **蓝色大肥鱼（DeepSeek）**：早期大量代码、调试与验证工作。
- [RVC-Project](https://github.com/RVC-Project/Retrieval-based-Voice-Conversion-WebUI)（MIT）：RVC 推理 / 训练架构。
- [MicMask](https://github.com/Taocrypt/MicMask)（GPL-3.0）：Shizuku 免 Root `TX_LIVE_PUSH` 注入子集与端上 `.pth` 直导链的移植来源；[Shizuku](https://github.com/RikkaApps/Shizuku)（Apache-2.0）提供免 Root shell 身份；直导思路借鉴 [mobile-rvc](https://github.com/nasuiyile/mobile-rvc)（MIT）。
- [Xiph.Org RNNoise](https://github.com/xiph/rnnoise)（BSD-3-Clause）：v0.2 源码经 CMake 编译。
- 交互参考：[Sonic-Keyframe](https://github.com/uninitd/Sonic-Keyframe)、[rvc-ui-](https://github.com/Mavic-png/rvc-ui-)、[SukiSU-Nova](https://github.com/SukiSU-Nova/SukiSU-Nova)（GPL-3.0）、[AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass)（Apache-2.0）；组件库 Miuix（Apache-2.0）。
- Whale DSP 混响仅以 [Airwindows Galactic](https://github.com/airwindows/airwindows) 为拓扑参考，未移植上游代码。

完整版本演进见 [`CHANGELOG.md`](CHANGELOG.md)。
