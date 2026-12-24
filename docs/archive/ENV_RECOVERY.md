
## aapt2 包装器坑（clean 后必踩，2026-11-27 实修记录）
- 症状：clean 后 `processDebugResources FAILED: AAPT2 aapt2-override Daemon #0: Daemon startup failed`
- 根因：包装器（aarch64 ELF, aapt2_qemu.c）**硬编码**了旧环境路径
  `/root/.gradle/caches/8.14.4/transforms/058655bc…/transformed/aapt2-8.13.0-13719691-linux/aapt2.x86_64.orig`
  （strings 可提取）。clean 清掉 transforms 后该文件消失 → qemu 找不到二进制。
- 修法：`mkdir -p` 旧路径 → 从
  `caches/modules-2/files-2.1/com.android.tools.build/aapt2/8.13.0-13719691/a24debd3…/aapt2-8.13.0-13719691-linux.jar`
  解出 aapt2 → `ln -sf aapt2 aapt2.x86_64.orig` → 重新构建即过。
- 交接文档 §3.2 的药方正确，但注意 hash 目录是 `8.14.4/transforms/` 而非 `transforms-4/`。
