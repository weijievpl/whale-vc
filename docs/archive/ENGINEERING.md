# RVC 变声 App — 工程化与验收规范

> 这份文档是给「改代码的人」和「验收的人」看的。
> 它解决的问题是：**为什么每次都"修好了"却又有新 bug**。
>
> 结论先写在这里：过去几轮的问题不是某个 bug 难，而是**验证方式只在单点闭环**。
> 每次只验证"我改的那一行能跑"，没有验证"整条链路在新代码下仍然成立"。
> 于是任何一个假设（张量名、权限位、线程模型、FIFO 语义）错一次，就冒一个新 bug。
> 下面用「五层闭环 + 红黄绿清单」把这个洞堵上。

---

## 一、五层闭环模型

任何一次改动，必须在这五层都自证，缺一层就不许交付。

| 层 | 名字 | 要回答的问题 | 谁来验 |
|---|---|---|---|
| L1 | **单元** | 这段逻辑单独算，结果对不对？ | 本地脚本 / numpy 复现 |
| L2 | **契约** | 外部给的名字/形状/类型，和真实运行时一致吗？ | 从**运行产物**里 dump，不靠记忆 |
| L3 | **进程** | 这个进程自己能不能起来、活住、干净退出？ | adb/root 手动起，看状态文件 |
| L4 | **端到端** | App 的真实 uid 走完整路径，数据完好到达终点吗？ | **必须用 App uid**，禁止 root 代替 |
| L5 | **回归** | 我这次改的东西，没把别的已验证项弄坏吧？ | 跑一遍下面的验收清单 |

过去的 bug 分布（很说明问题）：

| Bug | 漏在哪一层 |
|---|---|
| FIFO 建 `/data/local/tmp` → EACCES | **L4**（root 能跑，App 不能） |
| 主线程 `Thread.sleep` → ANR | **L4**（CLI 无 UI 线程） |
| `su -c` 无 BOOTCLASSPATH → SIGABRT | **L3**（探针每次都手动 source，掩盖问题） |
| 陈旧 `phase=READY` | **L3**（只跑一次，无重开场景） |
| stop 文件不生效 | **L3**（用 timeout 杀，没测优雅退出） |
| `gsv` 初始化顺序 → gen 从未走 HTP | **L2**（没核对产物，只信代码意图） |
| `KeyError: sin_gen` | **L2**（硬编码 ONNX 名，QNN 已改名） |
| 静音也"咿呀" | **L5**（改了门限没测真实底噪段） |

**八条里六条是 L2/L3/L4 的验证缺失，不是逻辑写错。** 这就是"东拼西凑"的技术定义。

---

## 二、L2 契约层：禁止硬编码运行时名字

任何跨进程/跨框架的标识符（QNN 张量名、文件路径、环境变量），
**必须在运行时查询再使用**，不许从文档或记忆里抄。

### 已踩实例：QNN 张量名转换

```python
# ONNX 里的名字
/dec/m_source/l_sin_gen/Add_3_output_0

# QNN 编译进 ctx 后的真实名字（"/" 全部变 "_"）
_dec_m_source_l_sin_gen_Add_3_output_0
```

硬编码前者 → `gsv_api.run()` 内部 `tensors[name]` → `KeyError`。

### 标准做法

```python
def _qnn_tensor_name(gsv, candidates):
    """按运行时真实名字解析，找不到返回 None 由调用方决定必需/可选。"""
    names = [gsv.in_name(i) for i in range(gsv.n_in)]
    norm = lambda x: str(x).replace('/', '_').replace('.', '_')
    want = [norm(c) for c in candidates]
    for n in names:
        nn = norm(n)
        for w in want:
            if nn == w or nn.endswith(w) or w.endswith(nn):
                return n
    return None
```

必需项缺失 → 抛异常并**把真实名字列表打进日志**：

```
fromhar ctx 缺必需输入 ['har']（真实张量: ['phone','phone_lengths','pitch','sid','noise_z','_dec_m_source_l_sin_gen_Add_3_output_0']）
```

这样下一个接手的人一眼看到真相，不用再猜。

### 查真实名字的命令

```bash
# ctx 的图输入/输出名（明文可 grep）
su -c "strings -n 3 /data/data/com.rvc.app/files/models/hutao_fromhar_fp32_ctx.bin | grep -xE 'phone|phone_lengths|pitch|sid|noise_z|_dec_m_source_l_sin_gen_Add_3_output_0'"

# 完整元数据（含 dims/dtype）
qnn-context-binary-utility --context_binary=<ctx.bin> --json_file=/tmp/info.json
```

---

## 三、L3 进程层：helper 的五个不变量

`VmicInject`（root helper）必须同时满足下面五条，缺一条都会表现成"注入通道打不开"。

| # | 不变量 | 违反后的症状 | 检查方法 |
|---|---|---|---|
| 1 | 启动前 `source env.sh` | `ClassNotFoundException` → SIGABRT rc=134 | 日志有没有 `[inject] start` |
| 2 | dex 必须 `444` | ART `Writable dex file is not allowed` | `ls -l` 看权限位 |
| 3 | 状态/日志/stop 文件与数据通道**同源** | App 永远读到空状态 | 两边路径一致 |
| 4 | stop 用**独立线程**轮询 | 关不掉，进程常驻 | 写 stop 后 3s 内进程消失 |
| 5 | 退出时**删除 status** | 下一轮读到陈旧 READY 误判成功 | 退出后文件不存在 |

### 数据通道：为什么从 FIFO 换成 TCP

FIFO 的语义是"**没有写者 = EOF**"。App 在 helper READY 之后才打开写端，
任何时序抖动（打开失败、GC 停顿、用户手快关掉）都会让 helper 立刻读到 EOF 退出：

```
[inject:app] READY tracks=6
[inject:app] eof          ← 写端还没打开/刚关掉
[inject:app] exited
```

表现为界面 `helper 未就绪: phase=IDLE…eof exited`。

TCP loopback 是 server/accept 模型，**没有客户端时 helper 只是等待**，不会退出：

```
phase=LISTEN tracks=6      ← 就绪，等客户端
[inject:app] client connected
phase=RUNNING tracks=6
```

App 侧断线重连即可，helper 一直活着。这是本轮最关键的结构性修复。

### 手工验证一串

```bash
D=/data/data/com.rvc.app/files/vmic
PORT=17321

# 起 helper
su -c "cd $D && . $D/env.sh && VMIC_STATE_DIR=$D \
  CLASSPATH=$D/vmic_inject.dex nohup /system/bin/app_process /system/bin \
  VmicInject $PORT 1,6,7,9,5,10 app >/dev/null 2>&1 &"
sleep 4
su -c "cat $D/inject_status.txt"      # 期望 phase=LISTEN tracks=6

# 送数据 + 读回（用 App uid 的 AudioRecord 验，不要 root）
su -c "cd /data/local/tmp/vmic && . /data/local/tmp/vmic/env.sh && \
  CLASSPATH=/data/local/tmp/vmic/tcpfeed.dex timeout 12 \
  /system/bin/app_process /system/bin TcpFeed $PORT 2 6"
# 期望 [tcp] read≈24576 RMS≈4200~4800 peak=11000

# 停
su -c "touch $D/stop"; sleep 2
su -c "ls $D/inject_status.txt"       # 期望 No such file
```

---

## 四、L4 端到端：必须用 App 的真实 uid

**root 探针能过 ≠ App 能过。** 这几条差异已被实测证实：

| 能力 | uid=0 | App(u0_a344) |
|---|---|---|
| `AudioPolicy.createAudioTrackSource` | ✅ 返回 AudioTrack | ❌ 返回 null（`policyReadyToUse()` 要求 `MODIFY_AUDIO_ROUTING`） |
| 写自己私有目录 | ✅ | ✅ |
| 进 `/data/local/tmp/vmic`（0755 root） | ✅ | ❌ EACCES |

所以 L4 的验收脚本**必须**以 App uid 跑：

```bash
su 10344 -c '<你的验证命令>'
```

且**不能在 Main 线程做任何 IO**——ANR 栈会精确指出行号（`installHelper.kt:143 → Thread.sleep`）。

---

## 五、验收清单（每轮交付前逐条打勾）

### 红（一条不过就不许发版）

- [ ] `./gradlew assembleProdDebug` 0 error
- [ ] `rvc_py.log` 最新 100 行**没有 Traceback**
- [ ] `rvc_debug.log` 最新 20 行**没有"失败"**
- [ ] helper `phase` 能到 `LISTEN`（不是 `IDLE`/`ERROR`）
- [ ] App uid 写数据 → AudioRecord 读回 `peak` 与写入值一致（±5%）
- [ ] 点开关时**主线程不卡**（ANR 目录无新文件）
- [ ] 关注入后 3 秒内 helper 进程消失、status 已删

### 黄（影响体验，需记录并在下一轮修）

- [ ] 总线页 `gen` < 100ms（确认走 HTP 而非 ORT）
- [ ] 静音 10 秒无输出
- [ ] 正常音量说话无需喊
- [ ] 块间音量无跳变

### 绿（优化项）

- [ ] UI 主题、布局微调
- [ ] 延迟实测

---

## 六、已知正确性基线（不要重复实验）

| 项 | 数值 | 来源 |
|---|---|---|
| contentvec 10240 HTP | 41ms | 真机 |
| contentvec 20480 HTP | 73ms | 真机 |
| rmvpe fp32 t64 | 57ms | 真机 |
| hutao fromhar HTP | 19~22ms | 真机 |
| fromhar ctx 精度 | cos 0.99971 / +27.99dB | B7 真机 |
| ContentVec 上下文上限 | 20480（VTCM 8MB 墙） | 编译实测 |
| 40960/81920 | 需 67MB/128MB，无解 | 编译实测 |
| sinpoly 路线 | cos 0.8141，**已证伪** | B7 真机 |
| P9 官方 / 0.64s / 1.28s 音质 | 0.9537 / 0.8505 / 0.8825 | 历史测量 |
| CER | 原声 0/53、P9 0/53、v9 2~3/53 | 人工听测 |

---

## 七、写入代码的三条硬规则

1. **跨框架标识符一律运行时解析**，找不到就把真实值打进日志
2. **UI 线程零阻塞**：`su`、文件、网络、`sleep` 全部后台
3. **每个 if 分支都要有日志**，静默 `continue` 是最贵的 bug 来源

违反任一条，代码审查直接打回。
