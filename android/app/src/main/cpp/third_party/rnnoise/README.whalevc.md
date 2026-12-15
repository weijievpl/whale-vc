# RNNoise v0.2（官方 Xiph 源码，供可复现构建）

| 项 | 值 |
|---|---|
| 上游 | https://github.com/xiph/rnnoise |
| 版本 | v0.2（tag 对象 `c9137adac37fe21ede831f8a0aa31c17560c01e7`） |
| 源码 commit | `904a876dce1f9ab8860c0a5000ed151f9f6eef58`（2024-04-15） |
| 取自 | 官方 release 包 `rnnoise-0.2.tar.gz`（https://github.com/xiph/rnnoise/releases/download/v0.2/rnnoise-0.2.tar.gz） |
| release 包 SHA-256 | `90fce4b00b9ff24c08dbfe31b82ffd43bae383d85c5535676d28b0a2b11c0d37` |
| 上游修复 | `372f7b4b76cde4ca1ec4605353dd17898a99de38`「Fix compilation errors.」（2024-04-16，父提交即 v0.2） |
| 许可 | BSD-3-Clause（见同目录 `COPYING`） |

**为什么叠加 372f7b4b**：v0.2 release 包的 `vec_neon.h` / `vec.h` 无条件 `#include "os_support.h"`，
但该文件既不在 release 包里也不在 v0.2 的 git 树里，arm64（NEON）路径无法编译。上游在发布次日用 372f7b4b
修复（改用 `common.h` / `RNN_CLEAR`，并补 `OPUS_GNUC_PREREQ`），只涉及编译，不改算法与模型。
本目录中以下 5 个文件取自该提交，git blob SHA 与上游逐一核对一致：
`src/common.h`、`src/vec.h`、`src/vec_avx.h`、`src/vec_neon.h`、`src/x86/x86cpu.h`。

## 收录范围

其余文件逐字节保留 v0.2 release 包原样，未做任何修改：

- `include/rnnoise.h`
- `src/` 下全部库源码与头文件，含内置模型权重 `rnnoise_data.c`，以及 `src/x86/`、`src/vec_avx.h`
  （上游 `vec.h` 无条件 include `x86/x86_arch_macros.h`；x86 的 `.c` 只收录不编译）
- `COPYING`、`AUTHORS`、`README`

实际编译的源文件与上游 `Makefile.am` 的 `RNNOISE_SOURCES` 一致（arm64 不编 x86 RTCD）。
未收录：训练 / 导出工具 `src/dump_features.c`、`src/write_weights.c`，以及 autotools 构建脚本。

## 构建

由 `android/app/src/main/cpp/CMakeLists.txt` 编译为 `librnnoise.so`（与 JNI 桥 `rnnoise_jni.c` 同库），
定义与上游 configure 默认一致：`RNNOISE_BUILD`、`DISABLE_DEBUG_FLOAT`；arm64 自动走 `vec_neon.h`。
替代了此前来源无法追溯的预编译 `jniLibs/arm64-v8a/librnnoise.so`。

升级时：用新的官方 release 包整体替换本目录对应文件，并同步更新上表与 `THIRD_PARTY_NOTICES.md`。
