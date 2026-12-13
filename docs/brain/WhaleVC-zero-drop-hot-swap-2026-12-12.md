# WhaleVC v1.0 开麦不断流热切音色验收报告

- 验收日期：2026-12-12
- 仓库：`E:/WhaleVC/repo`
- 分支：`feat/v100-zero-drop-hot-swap`
- 上游基线：`1cfe0360b67f0cde85749155764d2a660b8a011d`
- 功能实现提交：`39da2acbd3756fc771eca8db52ffc14942ccae07`
- PR：[#88 feat: 开麦不断流热切音色（Zero-Drop Hot-Swap）](https://github.com/weijievpl/whale-vc/pull/88)，状态 OPEN
- 竞态修复 PR：[#85 fix: 修复 Root/Shizuku helper 启动停止竞态](https://github.com/weijievpl/whale-vc/pull/85)，状态 MERGED；远端确认 head `7b4877dd9fbd6fc5a4b80a796496b70ffac202e9`。

## 实现范围

代码与单测变更仅涉及以下四个允许路径：

- `android/app/src/main/java/com/rvc/app/nativeengine/NativeRvcEngine.kt`
- `android/app/src/main/java/com/rvc/app/AppAudioPreview.kt`
- `android/app/src/main/java/com/rvc/app/RvcViewModel.kt`
- `android/app/src/test/java/com/rvc/app/nativeengine/NativeHotSwapTest.kt`

另按要求新增本验收报告：`docs/brain/WhaleVC-zero-drop-hot-swap-2026-12-12.md`。PR 文件清单只有上述四个代码/测试文件及该报告；未修改 `Glass*.kt`、`island/*`、`ui/liquid/*`、`pthimport/*`、`tools/gate.py`、`build.gradle.kts` 或旧 HomeScreen/ModelPackScreen/UiPalette 文件。

## 功能与安全边界

- 引擎运行期间，对采样率、角色版本及声明/实测 embedding 维度兼容的角色，在单线程后台影子加载 generator 与可选 FAISS 索引；单调 generation token 使排队过期请求跳过、过期结果关闭且不覆盖较新请求。
- 在合成线程帧边界发布新 GeneratorSession；特征与合成共享同一代际快照，旧 ORT/QNN session 在后台退役并等待已有使用租约释放。
- 兼容切换不重建 AudioRecord/AudioTrack、HuBERT、F0（FCPE/RMVPE）或虚拟麦注入链。可选索引读取失败时降级；目标 QNN 不可用时走 ORT。
- 保留已有 50 ms SOLA/固定淡化；另加 48 kHz 下 30 ms（1,440 样本）等功率过渡，验证有限值并限制交叉淡化块幅度。运行时状态以只读 `StateFlow` 暴露 `Idle`、`Loading`、`Applied`、`Fallback`。
- 不兼容、引擎未运行或影子加载失败时保留既有停止/重启回退；过期失败回调不会停止更新的请求。

## 当前快照验证

验证针对上游 `1cfe0360b67f0cde85749155764d2a660b8a011d` 上的当前功能树执行；随后只增加本报告及其文档提交，不改动代码树。

- Gradle：`:app:testProdDebugUnitTest :app:assembleProdDebug :app:assembleProdRelease` → `BUILD SUCCESSFUL`，102 actionable tasks（31 executed、71 up-to-date），2m45s。
- 测试计数护栏：JUnit XML `893`，`failures=0`、`errors=0`、`skipped=0`，97 个 XML 文件；源码 `@Test=893`，下限 872；通过。
- 护栏自测：15/15 通过，覆盖 XML 结构、隐藏失败/跳过、计数一致性和下限反例。
- PR #88 远端 Actions（head `b2084628a51ee999eb63f6f3cf5ec041654eda79`）：密钥扫描、单测+双变体构建、护栏脚本正反自测均 `pass`；CodeRabbit 状态 `skipping`。
- ProdDebug APK：`E:/WhaleVC/repo/android/app/build/outputs/apk/prod/debug/app-prod-debug.apk`，61,500,821 bytes，SHA-256 `acd02b4c584b2f73f844877a2d874b85e3f6f9cb4255c361bb2837125b249939`；23 个 `.so`，含 `libwhale_dsp.so`，无 `libech_dsp.so` 或 `.onnx`。
- unsigned ProdRelease APK：`E:/WhaleVC/repo/android/app/build/outputs/apk/prod/release/app-prod-release-unsigned.apk`，20,148,939 bytes，SHA-256 `1de60b6c4a4e5182d0a1c5d307b433e19634ade183863cccc1805f4b8f6e7c14`；23 个 `.so`，含 `libwhale_dsp.so`，无 `libech_dsp.so` 或 `.onnx`。
- 构建仍有现存 AGP 对 compileSdk 37 的兼容性提示及 R8 Kotlin metadata 解析警告；本次均非致命，构建退出码为 0。

## 未覆盖项

未在 Android 真机/真实语音链路上做持续开麦的物理零掉帧验收；当前证据为 JVM 单测、Gradle 构建和 APK 结构检查。同一 `NativeRvcEngine` 实例在 stop 后重启仍不支持；现有 `AppAudioPreview` 每次启动会创建新引擎实例，因此该路径未由本功能改造。

## 2026-12-13 红队 BLOCK 修补（PR #88）

- 基线：将 `feat/v100-zero-drop-hot-swap` rebase 到上游 `main` 的 `75cc55b821592c9089a7b5d2cebd1cc47ab2d039`；Git 自动识别一条功能提交已在上游，安全跳过，剩余热切提交保留。PR #88 仍为原 OPEN PR。
- 特征竞态：`NativeRvcEngine.kt` 现在在 `generatorLeaseLock` 内读取 `activeGenerator` 并取 lease；若旧 session 已退役且引擎仍运行，会立即重读已发布的生成器并重试。新增确定性并发窗口测试，验证 old lease 失败后会拿到 new lease，而不是走特征失败补静音。
- 回退停机：异步热切失败回调与同步拒绝均改走 `setHalActive(false, forceStop = true)`。强制路径绕过“试听已停且注入忙状态暂不可见”的幂等早退，复用 `StatusSnapshot.runTeardownIfCurrent(stopGen)` 事务内的 `stopArbiter()`、`VirtualMicEngine.release()`、`AppAudioPreview.stop()`、`RvcAudioService.stop()`；当前世代停机成功后同步清 `_injectRunning` / `_injectOpening`。新增源码回归护栏锁住两个入口及完整清理链。
- 验证：`:app:testProdDebugUnitTest :app:assembleProdDebug :app:assembleProdRelease` 同一 Gradle 调用退出码 0；JUnit `925` tests、`0` failures、`0` errors、`0` skipped（101 XML）；`ci-assert-tests.py` 门槛提升并通过 `925`；护栏自测 `15/15` 通过。仅有 SDK XML v4 与当前处理器仅支持到 v3 的兼容性警告，未阻断构建。
- 提交：`4221317`（特征租约竞态）、`ab8eded`（回退统一停机）；均为独立中文短提交。此 addendum 单独提交。
- 未覆盖：未在真机上实测切换时的实际音频零丢帧，也未实测注入服务关闭的设备侧时序；本次验证为 JVM 全量测试和双变体构建。
