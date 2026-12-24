# 闭环验收规范（Loop 铁律）

> 目的：把「我觉得修好了」换成「机器判定通过」。
> 每轮改完必须全部跑一遍，任何一条 FAIL 不许出包。

---

## L0 编译闭环（必须 0 错误）

```bash
export JAVA_HOME=/home/coomi/toolchains/temurin-17
export PATH=$JAVA_HOME/bin:$PATH
cd /workspace/rvc-mobile/rvc-mobile/android
./gradlew assembleProdDebug --offline 2>&1 | grep -E "^e:|BUILD"
# 期望：BUILD SUCCESSFUL
```

```bash
# Python 语法 + 关键符号存在性
cd /workspace/rvc-mobile/rvc-mobile/android/app/src/main/python
python3 -c "import ast;[ast.parse(open(f).read()) for f in
  ['onnx_role.py','aa_resample.py','eq_fix.py','p9_gamma.py','rvc_index.py']];print('PY OK')"
```

---

## L1 静态自检（禁止已知毒瘤模式）

以下每一项都对应过一次真机崩溃，必须为 0 命中：

| 检查 | 命令 | 期望 |
|---|---|---|
| 局部变量遮蔽（v18 崩溃源） | `grep -n "^\s*real = \[" onnx_role.py` | 空 |
| gsv 输出未 reshape | `grep -n '\["embed"\]\[0\]' onnx_role.py` | 空 |
| 主线程 sleep | `grep -n "Thread.sleep" *.kt` 且不在 `vmic-start` 线程内 | 空 |
| 硬编码张量名喂 ctx | `grep -n '"/dec/m_source' onnx_role.py` 在 run() 内 | 空 |
| dex 可写 | 运行时 `ls -l vmic_inject.dex` | `r--r--r--` |
| stop 文件残留 | `ls $D/stop` | 不存在 |

---

## L2 注入链路闭环（真机，App 真实路径）

```bash
D=/data/data/com.rvc.app/files/vmic

# ① 清场（必须验证 stop 消失）
su -c "pkill -f VmicInject; sleep 0.6; rm -f $D/inject_status.txt $D/inject.log $D/stop"
su -c "ls $D/stop 2>&1"    # 期望 No such file

# ② 起 helper
su -c "cd $D && . $D/env.sh && VMIC_STATE_DIR=$D \
  CLASSPATH=$D/vmic_inject.dex nohup /system/bin/app_process \
  /system/bin VmicInject 17321 1,6,7,9,5,10 app >/dev/null 2>&1 &"
sleep 4
su -c "cat $D/inject_status.txt"    # 期望 phase=LISTEN tracks=6

# ③ 连接 + 写正弦 + 目标录音读回
su -c "cd /data/local/tmp/vmic && . env.sh && CLASSPATH=tcp.dex timeout 15 \
  /system/bin/app_process /system/bin TcpFeed 17321 2 6"
# 期望 [tcp] rec state=1 / read>20000 / RMS>3000 / peak≈11000

# ④ 停止
su -c "touch $D/stop"; sleep 2
su -c "ls $D/inject_status.txt"     # 期望 No such file
su -c "ls -l /proc/*/cmdline 2>/dev/null | wc -l"  # helper 进程已退
```

**判据**：②③④ 全部符合才算注入链路 PASS。

---

## L3 引擎链路闭环（真机）

读取 `/data/data/com.rvc.app/files/rvc_status.json`：

| 字段 | 判据 |
|---|---|
| `engineRunning` | true |
| `injectRunning` | true（若已开注入） |
| `engineProduced` | > 0 且持续增长 |
| `injectWritten` | > 0 且 ≈ engineProduced |
| `gen` 每块耗时 | **< 100ms**（HTP 生效铁证；≈500ms = 回落 ORT，FAIL） |
| `合计` | < 520ms（0.64s 块预算） |
| `丢帧` | 0 |
| `rvc_py.log` | 无 Traceback |

---

## L4 音频正确性（数值，不看听感）

用固定测试音频跑一遍，与参考值比：

```python
# 静音块必须完全无输出
assert np.abs(out_silence).max() == 0.0

# 正常语音：输出 rms 落在 [-24, -12] dBFS
-24 <= 20*log10(rms) <= -12

# 块间音量连续：相邻块 rms 比 < 1.6
```

**L4 的用户可感知映射**：
- 静音有声音 → L4 第 1 条 FAIL → 检查 SILENCE_RMS / 噪声门限
- 说话要很大声 → L4 第 2 条 FAIL → 检查输入归一化增益
- 每帧音量跳 → L4 第 3 条 FAIL → 检查是否逐块 peak 归一

---

## L5 回归（不许弄坏已通过的）

| 项 | 命令 |
|---|---|
| 版本号连续 | `grep versionCode build.gradle.kts` |
| git 干净 | `git status --porcelain` → 空 |
| APK 内 helper dex 与源码一致 | `md5sum` 三处比对 |
| 上次 PASS 的项本轮仍 PASS | 重跑 L1~L4 |

---

## 出包前置

```
L0 ✅ → L1 ✅ → L2 ✅ → L3 ✅ → L4 ✅ → L5 ✅ → 才允许 cp 到 /storage
```

任何一条不过：**改代码，不打版本号**。版本号只用于「六个闭环全绿」的包。

---

## 已知毒瘤清单（历史 bug，禁止复发）

| # | 症状 | 真因 | 防复发检查 |
|---|---|---|---|
| 1 | 注入 EACCES | FIFO 建在 root-only 目录 | L2 ① |
| 2 | 卡住闪退（ANR） | 主线程 `Thread.sleep` | L1 主线程检查 |
| 3 | helper ClassNotFound | `su -c` 无 BOOTCLASSPATH | L2 ② source env.sh |
| 4 | 读到陈旧 READY | helper 退出不删 status | L2 ④ |
| 5 | stop 关不掉 | 主泵阻塞在 read | L2 ④ + 独立 watcher |
| 6 | `IndexError: invalid index to scalar` | gsv 输出未 reshape | L1 reshape 检查 |
| 7 | `KeyError: _dec_m_source...` | QNN 把 `/` 换成 `_` | L1 硬编码名检查 |
| 8 | 静音有咿呀声 | SILENCE_RMS=1e-4 太低 | L4 第 1 条 |
| 9 | 每帧音量跳 | 逐块 peak 归一 | L4 第 3 条 |
| 10 | `TypeError: list < int` | 局部变量 `real` 被覆盖成 list | L1 变量遮蔽检查 |
| 11 | 连不上 helper 端口 | 陈旧 stop 文件 | L2 ① |
| 12 | gen 耗时 500ms | gsv 被 `self.gsv=None` 清空 | L3 gen < 100ms |
