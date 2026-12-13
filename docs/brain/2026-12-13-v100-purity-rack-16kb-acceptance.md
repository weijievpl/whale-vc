# WhaleVC 第二单验收报告：音频纯净、实时 Rack 与 16KB ELF

日期：2026-12-13（Asia/Taipei）
分支：`fix/v100-purity-rack-noisy-16kb`
构建时源码 HEAD：`b4a9d63cfc86dd5151a03f2e01b8344f5ab19e7b`
同步基线：`origin/main`=`4805747f1930402aa92c3b99eb722ec4e47e6e36`（PR #94，合并提交 `2964d92`）

## 结论

音频/DSP/Rack、导入量化、角色删除停机与声明文件的代码工作已完成；全量 JVM 单测和 ProdDebug/ProdRelease 构建通过。但 **16KB ELF 验收失败**：两种 APK 各 22 个 arm64 ELF 中只有 7 个的全部 `PT_LOAD p_align >= 0x4000`，另 15 个仍为 `0x1000`。因此不得宣称该 APK 支持 16KB ELF 页对齐，也不应据此直接发布到 16KB 页面设备。

## 改动与边界

- 音频静音尾部和 VAD 状态切换加平滑淡出/淡入，静音区归零；Rack 配置由最新值 mailbox 在音频块边界更新，启用/旁路与混响参数接线，保留 DSP 历史状态。
- 本地监听处理 AudioFocus 丢失和耳机/蓝牙路线变更静音；只静音本地回放，不停止虚拟麦注入；采集设备选择接入 `AudioRecord.setPreferredDevice()` 并保留失败诊断。
- 注入源增加 DEFAULT preset 与显式目标 UID 路由；非支持 preset 不伪装成可用路由。
- `n.dec.conv_post.weight` 即使 pthkit plan 标为 W/INT8，也走 FP32 输出并排除量化；普通权重仍按 INT8 路径处理。
- 当前角色删除先走统一 `setHalActive(false, forceStop=true)` 生命周期停机、等待 stop job、确认 preview 与 VirtualMic 已停止，再删除角色文件；停机失败则不删除。角色热切换失败/拒绝仍走统一停机回退，现有 `NativeHotSwapFallbackSafetyTest` 覆盖该回退；新增 `RoleDeletionTransactionTest` 覆盖当前角色先停后删、停机失败禁止删除、非当前角色不停止会话。
- 历史退出记录导出移到后台线程；角色扫描本身在 IO dispatcher 下执行并在扫描前做待恢复导入恢复。
- 所有对 `origin/main` 的比较仅包含本分支自己的提交；本分支没有修改 `Glass*.kt`、`OnboardingScreen.kt`、`RvcComposeActivity.kt`、`VoicePlazaController.kt`、`ui/design/*`、`ui/liquid/*`、`island/*`、`hotkey/*` 或 `InjectHotfixPolicies.kt`；未改现有 SharedPreferences 键名。

## 测试、棘轮与构建

JDK 17：`E:/WhaleVC/jdk17`。Java 25.0.1 会让旧 Kotlin DSL 解析器在 Gradle 配置阶段以 `IllegalArgumentException: 25.0.1` 失败，不能用于本次验证。

- `:app:testProdDebugUnitTest`：`BUILD SUCCESSFUL in 45s`。
- JUnit XML：949 tests，0 failures、0 errors、0 skipped；源码 `@Test`=949；下限=949。
- `python3 tools/ci-assert-tests.py`：通过，测试数量与源码、棘轮一致。
- `python3 tools/test-ci-assert-tests.py`：15/15 通过。
- `:app:assembleProdDebug :app:assembleProdRelease`：`BUILD SUCCESSFUL in 2m 48s`。ProdRelease 为**未签名**包（没有提供 release signing secrets）。构建警告：AGP 8.13.0 对 compileSdk 37 的支持超出其测试范围；R8 对较新 Kotlin metadata 有警告。

## APK 证据

文件：
- `android/app/build/outputs/apk/prod/debug/app-prod-debug.apk`
- `android/app/build/outputs/apk/prod/release/app-prod-release-unsigned.apk`

| 变体 | 字节数 | SHA-256 | arm64 `.so` | 禁止项 |
|---|---:|---|---:|---|
| ProdDebug | 66,454,703 | `0efb3d74004abc6f5cf2ca94f7f4c716785e593517cdaa994d8bf54fd67986e3` | 22 | 未发现 `libech_dsp.so` 或 `.onnx` |
| ProdRelease（未签名） | 20,229,662 | `337e2982d596b8074138e46cf58ce1c5a655a7ac54541320092934db4a0aab0c` | 22 | 未发现 `libech_dsp.so` 或 `.onnx` |

两个 APK 中 arm64 `.so` 名称集合相同；以下是 NDK `llvm-readelf -lW/-dW` 对两个 APK 分别解包后逐库得到的读数。每个 `p_align` 序列按 ELF 中 `PT_LOAD` 顺序列出；相同库在两变体的对齐值与 DT_NEEDED 完全一致。`PASS` 表示该库每个 LOAD 都至少 16KB，`FAIL` 表示至少有 LOAD 仅 4KB。表中依赖边为各 ELF 的完整直接 `DT_NEEDED`；对 APK 内节点继续递归即为包内依赖图，Android 平台节点（如 `libc.so`）不在 APK 内。

| APK 内 arm64 `.so` | 各 PT_LOAD `p_align` | 16KB | DT_NEEDED |
|---|---|:---:|---|
| `libandroidx.graphics.path.so` | `0x4000 ×3` | PASS | `libm.so, libdl.so, libc.so` |
| `libbase.so` | `0x1000 ×4` | FAIL | `liblog.so, libc++.so, libc.so, libm.so, libdl.so` |
| `libc++.so` | `0x1000 ×4` | FAIL | `libc.so, libm.so, libdl.so` |
| `libc++_shared.so` | `0x1000 ×4` | FAIL | `libc.so, libm.so, libdl.so` |
| `libcgrouprc.so` | `0x1000 ×4` | FAIL | `libbase.so, libc++.so, libc.so, libm.so, libdl.so` |
| `libcutils.so` | `0x1000 ×4` | FAIL | `liblog.so, libbase.so, libc++.so, libc.so, libm.so, libdl.so` |
| `libdl_android.so` | `0x1000 ×3` | FAIL | — |
| `libdmabufheap.so` | `0x1000 ×4` | FAIL | `liblog.so, libc++.so, libc.so, libm.so, libdl.so` |
| `libhardware.so` | `0x1000 ×3` | FAIL | `libcutils.so, liblog.so, libvndksupport.so, libc++.so, libc.so, libm.so, libdl.so` |
| `libhidlbase.so` | `0x1000 ×4` | FAIL | `libbase.so, liblog.so, libutils.so, libcutils.so, libvndksupport.so, libc++.so, libc.so, libm.so, libdl.so` |
| `libhidltransport.so` | `0x1000 ×3` | FAIL | `libc++.so, libc.so, libm.so, libdl.so` |
| `libhwbinder.so` | `0x1000 ×3` | FAIL | `libc++.so, libc.so, libm.so, libdl.so` |
| `liblog.so` | `0x1000 ×4` | FAIL | `libc++.so, libc.so, libm.so, libdl.so` |
| `liboboe.so` | `0x4000 ×3` | PASS | `liblog.so, libOpenSLES.so, libm.so, libc++_shared.so, libdl.so, libc.so` |
| `liboboe_audio_engine.so` | `0x4000 ×3` | PASS | `liboboe.so, libm.so, libc++_shared.so, libdl.so, libc.so` |
| `libonnxruntime.so` | `0x4000 ×3` | PASS | `libdl.so, liblog.so, libm.so, libc.so` |
| `libonnxruntime4j_jni.so` | `0x4000 ×2` | PASS | `libonnxruntime.so, libm.so, libdl.so, libc.so` |
| `libprocessgroup.so` | `0x1000 ×4` | FAIL | `libbase.so, libcgrouprc.so, libc++.so, libc.so, libm.so, libdl.so` |
| `librnnoise.so` | `0x10000 ×2` | PASS | `libc.so, libm.so, liblog.so, libdl.so` |
| `libutils.so` | `0x1000 ×4` | FAIL | `libcutils.so, liblog.so, libprocessgroup.so, libvndksupport.so, libc++.so, libc.so, libm.so, libdl.so` |
| `libvndksupport.so` | `0x1000 ×4` | FAIL | `libdl_android.so, liblog.so, libc++.so, libc.so, libm.so, libdl.so` |
| `libwhale_dsp.so` | `0x4000 ×3` | PASS | `libm.so, libc++_shared.so, libdl.so, libc.so` |

汇总：每个 APK 7 PASS / 15 FAIL。`libOpenSLES.so`、`libc.so`、`libm.so`、`libdl.so` 是平台库依赖；它们未作为 APK 条目打包。

## `.so` 清理与依赖安全

以 `origin/main` 合并后的 arm64 `jniLibs` Git 树为清理前基线：18 个 `.so` / 26,253,176 B。删除 `log_bridge.so` 后为 17 个 / 26,246,512 B，净减 1 个 / 6,664 B。删除依据：源码无 JNI/`dlopen`/显式装载引用，且 APK ELF 的 `DT_NEEDED` 图中无入边。

保留 `libhidltransport.so`、`libhwbinder.so`：虽未被本 APK 内其他 ELF 的 `DT_NEEDED` 引用，但 QNN/设备端外部动态库的完整依赖闭包不在本仓或本 APK，故无法证明零引用；为避免运行时 `UnsatisfiedLinkError`，不作猜测性删除。其余 AOSP 原生支持库仍保持原状。当前 NDK 26.3.11579264 的 `libc++_shared.so` 也实际为 4KB 对齐。**16KB 对齐修复阻塞点**不是自有 DSP 的链接器设置：`libwhale_dsp.so`、`liboboe_audio_engine.so` 均为 `0x4000 ×3`；失败项集中于 4KB 的 AOSP shim/NDK 预编译 STL。不能通过修改 ELF 数值或盲删依赖绕过。

## 第三方声明核对

`THIRD_PARTY_NOTICES.md` 增补 Capsule、Haze、MaterialKolor、Material3 WindowSizeClass、AndroidX Graphics Path、RNNoise、ONNX Runtime、LLVM libc++、Oboe，以及本次 APK 中的 AOSP 原生支持库和自有 WhaleRack/Oboe bridge 说明。Capsule/Haze/MaterialKolor/WindowSizeClass 的版本与许可证依照其依赖 POM 校核；每个 APK 的 22 个实际 `.so` 名称均可在声明文件中找到，自动集合核对无缺项。

## 未完成验证 / 发布阻塞

- 16KB ELF 验收失败（两变体均 15/22 FAIL），本报告与 PR 不可被理解为完整满足 16KB 要求。
- ProdRelease 未签名。
- 未执行真机听感对照、拔耳机/蓝牙路线切换实测、Android 17 设备测试；相关 JVM 策略测试不替代真机证明。
- PR 创建后须等待远端 CI；本地测试通过不代表远端检查已通过。
