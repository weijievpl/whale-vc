# WhaleVC DPDF 48 kHz 流式一致性与 ProdRelease 基线验收（2026-12-12）

## 基线与范围
- 分支：`chore/v100-dpdf-parity-and-release-check`
- 基于最新上游 `main`：`1cfe0360b67f0cde85749155764d2a660b8a011d`；最终复核时 `origin/main` 未前进，仍为该提交。
- 该 main 已含 Capsule 2.1.3、Haze 1.5.3、MaterialKolor 2.1.1、Material3 WindowSizeClass 1.4.0。
- 源码改动限于 `android/app/src/main/java/com/rvc/app/nativeengine/DpdfDenoiser.kt` 与新增的 `android/app/src/test/java/com/rvc/app/nativeengine/DpdfStreamingParityTest.kt`；本验收报告位于 `docs/brain/`。未改其他生产/构建/门禁文件。

## 任务一：最新 main 的干净 Release 体积
在 DPDF 源码改动前，以最新 main 执行 `:app:clean :app:assembleProdRelease`，成功（3 分 18 秒）。产物：
- 路径：`android/app/build/outputs/apk/prod/release/app-prod-release-unsigned.apk`
- 字节数：20,125,835
- SHA-256：`1094d226a5ce75aab76eb08484c9e1648760fb540f078d26837576993bd368d6`
- v0.9.0 正式版基准：19,795,483 bytes；净增 **330,352 bytes**。
- ZIP 核验：23 个 `.so`，全部位于 `lib/arm64-v8a/`；包含 `libwhale_dsp.so`；无 `libech_dsp.so`、无 `.onnx`。

最终 DPDF 分支产物（完整验收构建后复核）：
- ProdRelease：20,127,123 bytes；SHA-256 `d2363b1509ff207cad1e5a6965b10dec38949fd662a8d0318af3ceab983ded27`；相对 v0.9.0 **+331,640 bytes（+1.675332%）**。
- ProdDebug：64,283,173 bytes；SHA-256 `a60aa3ff42b2ca05811ac21ebf2d632eed81718f6dea9ba6208adba09b7f6654`。
- 两个最终 APK 均为 23 个 arm64 `.so`、无其他 ABI `.so`；含 `libwhale_dsp.so`，无 `.onnx` / `libech_dsp.so`。

## 任务二：DPDF 分段流式与 flush 测试
- `DpdfDenoiser.kt` 增加内部 `DpdfFrameInference` 测试注入点；生产公开构造 `DpdfDenoiser(model: File)` 仍创建并运行 ORT Session。确定性 JVM 测试覆盖 Kotlin 分帧、FFT、窗函数、OLA、延迟线及状态传播。
- `flush()` 修复为任意非空输入都严格排出 960 样本（48 kHz 下 20 ms）延迟尾；末尾不满 480 样本 hop 时补零完成因果 look-ahead，并在 flush 后清除 padding 带来的残留状态。
- 额外补上短流边界修复：不足 960 样本时，零预滚动可能已填满延迟环，旧判断会跳过实际信号尾帧。现在始终处理 framer 中待处理的末帧；新增 479 样本脉冲回归，验证脉冲不会被预滚动零吞掉。
- 新增 5 项确定性 JVM 测试：
  1. 静音/脉冲/正弦混合输入使用不同 chunk 切分，输出逐样本一致；flush 计数为 `[960, 0, 0]`，流长度为输入 + 960。
  2. 479 样本短流中的脉冲在 960 样本延迟后保留，幅度与窗函数平方 oracle 相符，容差 `2e-4`。
  3. 输入长度 1、479、480、481、959、960、961、8173 均验证精确 flush 长度、总长度、有限值且绝对值不超过 1。
  4. 固定增益谱域 oracle 的 steady-state 输出与延迟输入逐样本比较，容差 `2e-4`。
  5. 多帧状态按固定步长传播；reset 后同一输入输出逐样本严格一致（容差 0），覆盖模型状态、OLA、延迟线及 partial-hop 状态。
- **真实模型边界：**`E:/WhaleVC/` 内没有固定 DPDF ONNX 模型文件。因此这些可重复测试通过内部确定性注入 oracle 验证流式适配器与数值路径，不能替代真实 ONNX/ORT 模型输出的一致性实测。

## 验收读数
- 最终完整命令：`:app:testProdDebugUnitTest :app:assembleProdDebug :app:assembleProdRelease`；短流修复后的当前源码构建 `BUILD SUCCESSFUL in 2m 56s`（102 actionable；21 executed、81 up-to-date）。
- JUnit XML：**890 tests**，97 个 XML；failures=0、errors=0、skipped=0。
- 源码 `@Test`：890；最新 main 基线 885，本分支净增 5；测试护栏下限 872。
- `tools/test-ci-assert-tests.py`：**15/15** 正反例通过。
- APK ZIP 核验、大小和哈希见上文；`git diff --check`（CRLF-aware）通过，变更路径符合限定边界。
- 构建有非阻断工具链告警：AGP 8.13.0 对 compile SDK 37.0 的支持提示、R8 Kotlin metadata 提示及 Kotlin `lateinit` 冗余提示；构建成功，未修改禁改 Gradle 文件。

## 交付
- 初始 DPDF 流式实现与测试提交：`47081ce4947752fef03776f36bc071509952af5f`（`测试：补齐 DPDF 流式一致性边界`）。
- 短流尾帧修复及回归测试提交：`30724ab77f47cd3d6a066ed0a2a5f59ca0e7fd40`（`修复：补齐 DPDF 短流 flush`）。
- PR：[#91](https://github.com/weijievpl/whale-vc/pull/91)，目标 `main`；GitHub 回读状态为 `OPEN`，fork 分支与 PR head 一致，base 为 `1cfe0360b67f0cde85749155764d2a660b8a011d`。

## 文件系统边界说明
Gradle、Python、APK、测试结果及显式临时日志均使用 `E:/WhaleVC/...`。一次 CRLF 检查命令输出过长，终端工具自动把截断输出缓存到 `C:\Users\Administrator\AppData\Local\hermes\cache\terminal-output\out-1797027651-58008-2520.log`；这是工具自动行为，未读取或删除该文件。因此不能宣称本轮绝对没有任何 C 盘写入。后续输出已控制为短结果。
