# A2 实测：2.40 编译的 ctx 在 2.47 运行库下能否加载

> 结论：**能。四个 ctx 全部加载成功（rc=0），包括两个 2.40 编译的。
> 不需要在 PC 上重新生成任何东西。**

## 一、问题背景

上一轮 H1 找到的五个共享件里，SDK 版本不一致：

| 文件 | 编译 SDK（从文件头扫出） | 大小 |
|---|---|---|
| `hubert_mix_def_t4800.bin` | `v2.47.0.260601114230` | 200,605,696 |
| `rmvpe_fp32_64.bin.bin` | `v2.47.0.260601114230` | 185,143,296 |
| `contentvec_20480_ctx.bin` | `v2.40.0.251030114326_189385` | 201,039,872 |
| `hutao_fromhar_fp32_ctx.bin` | `v2.40.0.251030114326_189385` | 60,067,840 |

App 打包的 QNN 运行库是 **2.47**（来自 `lib/arm64/libQnnHtp.so`）。
上一轮曾踩到："用 2.40 的 qnn-net-run 加载 2.47 编译的 hubert 会
`Could not create context from binary`"。反过来的方向（2.47 运行库加载
2.40 ctx）当时只测了 fromhar 一个，**contentvec_20480 没测过**。

## 二、方法

版本串提取（扫文件头 256 KB，不加载整个 ctx）：

```python
re.compile(rb'v(2\.[0-9]{1,2}\.[0-9]{6,}[0-9A-Za-z_.]*)')
```

加载验证用 App 同款的 2.47 运行库（`/data/local/tmp/qnn247/`，
从 `lib/arm64/` 抽出），逐个 `--retrieve_context` 跑 1 次推理：

```sh
sh /data/data/com.coomi.android/files/home/coomi/ctxload.sh        # 从 /sdcard/models/胡桃/
sh /data/data/com.coomi.android/files/home/coomi/ctxload_priv.sh   # 从 App 私有目录
```

## 三、结果（两次独立运行，路径不同）

### 从 /sdcard/models/胡桃/ 加载

```
hubert_mix_def_t4800.bin  rc=0  load_ms=815
rmvpe_fp32_64.bin.bin     rc=0  load_ms=766
contentvec_20480_ctx.bin  rc=0  load_ms=809   ← 2.40 编译
hutao_fromhar_fp32_ctx.bin rc=0 load_ms=640   ← 2.40 编译
```

### 从 App 私有目录 /data/data/com.rvc.app/files/models/ 加载

```
hubert_mix_def_t4800.bin  rc=0  load_ms=764
rmvpe_fp32_64.bin.bin     rc=0  load_ms=778
contentvec_20480_ctx.bin  rc=0  load_ms=541
hutao_fromhar_fp32_ctx.bin rc=0 load_ms=528
```

`rc=0` = qnn-net-run 正常跑完（包含 ctx 反序列化 + 1 次推理）。
没有任何 `Could not create context from binary` / `Device Creation failure`。

## 四、附带验证：QNN 能从 App 私有目录 mmap

这是部署方案 (a) 是否成立的前提。实测：
- `u:object_r:app_data_file:s0:c91,c257,c512,c768` 上下文下 **rc=0**；
- 用 App uid（`su 10347`）`dd` 读文件 **rc=0**；
- 从 `/sdcard`（FUSE）也能加载，但 `load_ms` 反而略高（809 vs 541 ms 对 contentvec），
  说明私有目录确实更快。

**结论：部署到 `filesDir/models/` 是对的，而且 QNN 不需要额外的 SELinux 放宽。**

## 五、A5 的前提被推翻，因此无命令

A5 的触发条件是"A2 失败"。A2 **没有失败**，所以：

> **不需要在 PC 上用 2.47 重新生成任何 ctx。**
> `model-builder/convert.py` 不需要重新跑。

如果将来真要生成 2.56 s 上下文的 contentvec ctx（D3 的方案 C），
那属于**新功能**而不是修复，命令会写在 D3 的下一轮里。

## 六、仍未验证的部分

| 项 | 状态 |
|---|---|
| 四个 ctx 在**独立的 qnn-net-run 进程**里加载 | ✅ 已实测 rc=0 |
| 四个 ctx 在 **App 进程内**（Chaquopy + rvc_api + ORT 同进程）加载 | ❌ **未实测**，需要用户启动变声后读 `rvc_status.json` 的 `ctxOk` 字段 |
| App 内 `mode=` 变成 `HTP(...)` | ❌ 同上，等用户操作清单第 1 项 |

App 内和独立进程的差别在于：同进程里 ORT 已经加载了 `libonnxruntime.so`，
QNN 再加载 `libQnnHtp.so` 会有符号/dsp 队列竞争。这一层只能真机验证。
