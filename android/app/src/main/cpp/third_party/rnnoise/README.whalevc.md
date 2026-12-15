# RNNoise v0.2（官方 Xiph 源码，供可复现构建）

| 项 | 值 |
|---|---|
| 上游 | https://github.com/xiph/rnnoise |
| 版本 | v0.2（tag 对象 `c9137adac37fe21ede831f8a0aa31c17560c01e7`） |
| 源码 commit | `904a876dce1f9ab8860c0a5000ed151f9f6eef58`（2024-04-15） |
| 取自 | 官方 release 包 `rnnoise-0.2.tar.gz`（https://github.com/xiph/rnnoise/releases/download/v0.2/rnnoise-0.2.tar.gz） |
| release 包 SHA-256 | `90fce4b00b9ff24c08dbfe31b82ffd43bae383d85c5535676d28b0a2b11c0d37` |
| 许可 | BSD-3-Clause（见同目录 `COPYING`） |

## 收录范围

逐字节保留上游文件，未做任何修改：

- `include/rnnoise.h`
- `src/` 下构建库所需的全部 `.c` / `.h`（与上游 `Makefile.am` 的 `RNNOISE_SOURCES` 一致），含内置模型权重 `rnnoise_data.c`
- `COPYING`、`AUTHORS`、`README`

未收录（arm64 构建不需要）：`src/x86/`（SSE4.1 / AVX2 运行时分派）、`src/vec_avx.h`、
训练 / 导出工具 `src/dump_features.c`、`src/write_weights.c`，以及 autotools 构建脚本。

## 构建

由 `android/app/src/main/cpp/CMakeLists.txt` 编译为 `librnnoise.so`（与 JNI 桥 `rnnoise_jni.c` 同库），
定义与上游 configure 默认一致：`RNNOISE_BUILD`、`DISABLE_DEBUG_FLOAT`；arm64 自动走 `vec_neon.h`。
替代了此前来源无法追溯的预编译 `jniLibs/arm64-v8a/librnnoise.so`。

升级时：用新的官方 release 包整体替换本目录对应文件，并同步更新上表与 `THIRD_PARTY_NOTICES.md`。
