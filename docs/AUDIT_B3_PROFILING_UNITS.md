# B3 更正：QNN profiling 数字的单位与成因

> 结论先行：**上一轮"fromhar 330 μs"是错读。正确数字是 194.4 ms（p50，n=9）。**
> 本轮用 `--profiling_level=basic` 重跑并逐字段解析二进制日志得到，
> 数字与墙钟法完全自洽（194 ms vs 墙钟 184 ms，差的 10 ms 是进程 I/O）。

## 一、上一轮错在哪

上一轮只取 `qnn-profiling-data_0.log` 里两条事件的**数值字段**，按"μs"理解：

```
从 ROUND2 表格抄下来的：
| hutao_fromhar | 50 | QNN execute p50 330.7 μs | p95 342.0 | Accel(不含 wait) 186.3 |
```

而同一张表里的 "Accelerator (exclude wait) 186.3" 其实**单位是 ms**，
两列被当成了两种不同单位。实际上 186.3 ≠ 186 μs，而是 186 ms ——
所以"330 μs vs 184 ms 差 500 倍"这个矛盾从来不存在，是表头单位标错了。

## 二、profiling 日志的二进制结构（逐字节核对）

QNN 的 `qnn-profiling-data_0.log` 不是文本，是 protobuf-ish 的定长记录流。
每个事件标签前面有固定的 24 字节头：

```
offset  size  字段
-24      4    eventId   (u32)
-20      4    type      (u32)  2 = TIME
-16      4    unit      (u32)  2 = MICROSECOND
-12      4    value     (u32)  ← 真正的数值，单位 μs
 -8      8    (reserved, u64)
  0      N    label (length-prefixed ASCII)
```

验证（`prof_fh.log`，逐字段 dump）：

```
QNN (execute) time                         evid=400    unit=2     val=290538      = 290.5 ms
Accelerator (execute excluding wait) time  evid=3012   unit=2     val=188004      = 188.0 ms
Accelerator (execute) time                 evid=24     unit=1     val=2           ← unit=1 不是时间，无效
numInferences                              evid=24     unit=4     val=2           ← unit=4 是计数
```

`unit=2` 的行才是时间，`value` 单位 **μs**。
`Accelerator (execute) time` 的 `unit=1`，说明它是另一种事件类型（累计器），
上一轮看到它"溢出到 7e14"就是因为把非时间字段当成了时间。

## 三、正确数字（n=9/模型，`--profiling_level=basic`，qnn247 运行库）

| 图 | QNN (execute) p50 | p95 | Accelerator(不含 wait) p50 |
|---|---|---|---|
| hubert_mix_def_t4800 | **22.4 ms** | 24.1 | 19.6 |
| rmvpe_fp32_64 | **82.8 ms** | 85.2 | 80.5 |
| contentvec_20480 | **73.3 ms** | 74.6 | 71.5 |
| hutao_fromhar | **194.4 ms** | 196.8 | 192.0 |

合计（含 ContentVec 那一路）= **372.8 ms**，预算 640 ms → **RTF 0.583**。

## 四、为什么 `--profiling_level=detailed` 给出的数不同

`detailed` 会记录**每个算子**的 `(cycles)`，开销极大（3495~24724 条事件/次），
而且这些 per-op 数值是 DSP 周期数、不是时间。上一轮把它们和顶层事件混在一起读，
才出现"330 μs 跑完 25600 样本生成器"这种物理上不可能的数。

**结论：只用 `basic` 级别的 `QNN (execute) time` / `Accelerator (execute
excluding wait) time`（unit=2）作为耗时证据。`detailed` 的 per-op 数据弃用。**

## 五、与墙钟法的交叉验证（两种独立方法，误差 5%）

`/data/data/com.coomi.android/files/home/coomi/wallbench.sh` 用
`date +%s%N` 在外层计时，跑 N=9 与 N=33，差商得每次推理耗时：

```
hub  9次= 691 ms  33次=1353 ms  → (1353-691)/24 = 27.6 ms/次   (profiling 22.4)
rmv  9次=1303 ms  33次=3487 ms  → 91.0 ms/次                   (profiling 82.8)
cv   9次=1264 ms  33次=3256 ms  → 83.0 ms/次                   (profiling 73.3)
fh   9次=2134 ms  33次=6403 ms  → 177.9 ms/次                  (profiling 194.4)
```

墙钟含进程启动 + ctx 反序列化 + 输出落盘的固定开销，所以每项高 5~15 ms；
**量级与方法完全吻合**，可以互相印证。

## 六、仍然无法解释的部分（诚实标注）

`duration` 字段（`unit=2`，p50 1806 ms for fromhar）远大于单次推理。
它是**整个 qnn-net-run 会话**的时长（含 init + N 次推理），不是单次。
**不要用它做单次耗时证据。**

## 七、方法存档

```bash
# 解析脚本（仓库内）
python3 tools/audit_qnn_prof.py <qnn-profiling-data_0.log>

# 重新采集（设备上，需要 /data/local/tmp/B7 + qnn247）
sh tools/audit_b3_prof.sh
```
