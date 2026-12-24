# 开发与调试手册（RVC 变声 App）

> 这份文档只回答一件事：**改完代码后，怎么验证它真的在真机上跑通了**。
> 上一轮交付 v15 时，5 个 bug 全部是「机制在 root 探针里能跑，但 App 真实路径跑不通」造成的。
> 下面每一条都是那 5 个 bug 换来的代价，别跳过。

---

## 0. 铁律

1. **验证必须走 App 的真实 uid 路径**，不能用 root 探针代替
   - root 探针（uid=0）能过的，App（u0_a344）不一定能过
   - 反例：AudioPolicy 注册。uid=0 有 `MODIFY_AUDIO_ROUTING` 检查通过；App 直接被 `policyReadyToUse()` 拦成 `null`
2. **主线程零阻塞**：任何 `su`、文件 IO、`Thread.sleep` 轮询都不许出现在 Main 线程
3. **先取证，再改代码**。三个证据源：
   - `logcat -d -b crash`（native abort / ART abort）
   - `/data/anr/anr_*`（主线程卡死，能看到精确行号）
   - `ls -lZ <path>`（SELinux 上下文 + 权限位）

---

## 1. 构建

```bash
export JAVA_HOME=/home/coomi/toolchains/temurin-17
export PATH=$JAVA_HOME/bin:$PATH
cd /workspace/rvc-mobile/rvc-mobile/android
./gradlew assembleProdDebug --offline
```

产物：`android/app/build/outputs/apk/prod/debug/app-prod-debug.apk`

交付：复制到 `/storage/emulated/0/源码/RVC音质修复/`（**用 termux 环境**，proot 写不进 `/storage`）

---

## 2. 注入 helper 载荷（最容易出错的部分）

源码：`/workspace/vmic_probe/VmicInject.java`
产出：`android/app/src/main/assets/vmicinject/classes.dex`

### 2.1 编译命令

```bash
export JAVA_HOME=/home/coomi/toolchains/temurin-17
export PATH=$JAVA_HOME/bin:/opt/mini-sdk/build-tools/35.0.0:$PATH
export PLATFORM=/opt/mini-sdk/platforms/android-36/android.jar

cd /workspace/vmic_probe
rm -rf clsN && mkdir clsN
javac -source 8 -target 8 -cp $PLATFORM -d clsN VmicInject.java
d8 --release --lib $PLATFORM --output clsN clsN/*.class
cp clsN/classes.dex /workspace/rvc-mobile/rvc-mobile/android/app/src/main/assets/vmicinject/classes.dex
```

### 2.2 helper 的五条设计约束（都是踩过的坑）

| 约束 | 原因 |
|---|---|
| 启动命令必须前置 `source env.sh` | `su -c` **不继承** `BOOTCLASSPATH`（实测为空）→ `ClassNotFoundException: VmicInject` → SIGABRT rc=134 |
| dex 权限必须是 `444` | ART 拒绝加载可写 dex：`Writable dex file ... is not allowed` |
| 状态/日志/stop 文件跟着 **FIFO 父目录** 走 | v15 把它们硬编码在 `/data/local/tmp/vmic`，而 App 去私有目录读 → 永远读不到 |
| stop 必须用 **独立线程** 轮询 | 主泵阻塞在 `FileInputStream.read()`，永远轮不到检查 stop 文件 |
| 退出时 **删除 status** | 否则下一轮启动读到陈旧 `phase=READY`，误判为启动成功 |

### 2.3 真机手工验证（不经 App）

```bash
D=/data/data/com.rvc.app/files/vmic

# 清场
su -c 'for p in $(ls /proc | grep -E "^[0-9]+$"); do
  c=$(cat /proc/$p/cmdline 2>/dev/null | tr "\0" " " | head -c 50)
  case "$c" in *VmicInject*) kill -9 $p;; esac; done'
su -c "rm -rf $D"

# 部署（模拟 App 的 stageAssets）
su -c "mkdir -p $D
  cp /workspace/vmic_probe/clsN/classes.dex $D/vmic_inject.dex
  cp /data/local/tmp/vmic/env.sh $D/env.sh
  chown 10344:10344 $D/vmic_inject.dex $D/env.sh
  chmod 444 $D/vmic_inject.dex"

# App uid 建 FIFO
su 10344 -c "mkfifo $D/inject.fifo && chmod 666 $D/inject.fifo"

# 起 helper
su -c "cd $D && . $D/env.sh && CLASSPATH=$D/vmic_inject.dex \
  nohup /system/bin/app_process /system/bin VmicInject \
  $D/inject.fifo 1,6,7,9,5,10 app >/dev/null 2>&1 &"

sleep 4
su -c "cat $D/inject_status.txt"     # 期望: phase=READY tracks=6
```

写入 + 读回（`FifoFeed.java` 已编译在 `/data/local/tmp/vmic/fifo.dex`）：

```bash
su -c "cd /data/local/tmp/vmic && . env.sh && CLASSPATH=/data/local/tmp/vmic/fifo.dex \
  timeout 10 /system/bin/app_process /system/bin FifoFeed $D/inject.fifo 2 6"
# 期望: [fifo] rec state=1 / read=24576 RMS≈4200~4800 peak=11000 preset=6
```

停：

```bash
su -c "touch $D/stop"
sleep 2
su -c "ls $D/inject_status.txt"   # 期望: No such file (已删)
```

---

## 3. 相关文件地图

```
rvc-mobile/rvc-mobile/android/app/src/main/
├── assets/vmicinject/
│   ├── classes.dex        # VmicInject root helper（源码 /workspace/vmic_probe/VmicInject.java）
│   └── env.sh             # BOOTCLASSPATH 等，来自 /data/local/tmp/vmic/env.sh
├── java/com/rvc/app/
│   ├── VirtualMicEngine.kt    # 注入通道门面（startHelper/write/release）
│   ├── VirtualMicScreen.kt    # 声卡页 UI
│   ├── BusScreen.kt           # 总线页（链路可视化 + 总开关）
│   ├── RvcViewModel.kt        # 全部状态与异步编排
│   ├── AppAudioPreview.kt     # 采集→推理→播放/注入主循环
│   ├── RvcResampler.kt        # 40k float → 48k PCM16 绝对时间轴重采样
│   ├── RvcAudioService.kt     # 前台服务保活
│   └── EchidnaRack.kt / RNNoiseDenoiser.kt   # 机架与降噪
└── python/
    ├── onnx_role.py       # HTP(hub+f0) + ORT(gen) + ContentVec(HTP-20480)
    ├── p9_gamma.py        # P9 曲线
    └── rvc_index.py       # FAISS 检索混合
```

**Python 侧最容易踩的坑**：`gsv_api.run` 返回的永远是**一维平铺数组**，不 reshape。
`o["embed"][0]` 会拿到一个 numpy 标量，再切片就是
`IndexError: invalid index to scalar variable`。必须 `np.asarray(x).reshape(-1, 768)`。

---

## 4. 诊断文件（v13 起）

全部在 `/data/data/com.rvc.app/files/`：

| 文件 | 内容 |
|---|---|
| `rvc_debug.log` | Kotlin 侧：引擎启动、注入注册、onnx 信息 |
| `rvc_status.json` | 每秒快照：engineRunning / injectRunning / engineProduced / injectWritten / … |
| `rvc_py.log` | Python 侧：`push` 异常完整 traceback |
| `vmic_diag.log` | `VirtualMicEngine.diag()`：每条注入轨注册结果 |
| `rvc_selftest.txt` | 自检逐类 RMS |

读取（**必须 termux 环境**，proot 看不到 `/data/data`）：

```bash
su -c 'cat /data/data/com.rvc.app/files/rvc_py.log | tail -40'
su -c 'cat /data/data/com.rvc.app/files/rvc_status.json'
```

---

## 5. 当前已知边界

- **ContentVec 长上下文有硬墙**：20480 样本（63 帧）是 VTCM 8MB 上限；
  40960 需要 67MB、81920 需要 128MB，无解。别往长块走。
- **sinpoly 路线已证伪**（cos 0.8141）。HTP 的 Sin 实现与 CPU 不同，多项式替换也救不回。
- **fromhar 是定版路径**（cos 0.99971 / +27.99dB）：`sgen_cpu.onnx`(ORT) → `hutao_fromhar`(HTP)。
- **CER 现状**：原声 0/53、P9 官方 0/53、v9 2~3/53。“往生堂→万香堂”这类专有名词是这条路的天花板。
