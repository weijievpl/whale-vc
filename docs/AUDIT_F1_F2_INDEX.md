# F1/F2：索引分片生成步骤 + 开启后每块开销

> 本轮**不启用** index（保持 `index_loaded=0`，滑块继续置灰）。
> 这里只把"要启用时需要做什么、代价多大"写清楚。

## F1 一、生成步骤（实测跑通，1.8 s）

### 输入
```
/sdcard/源码/模型/胡桃/胡桃.index     547,476,299 B   faiss IndexIVFFlat d=768 ntotal=173309 nlist=4443
```

### 命令
```bash
python3 tools/audit_f1_make_shards.py \
    --index "/sdcard/源码/模型/胡桃/胡桃.index" \
    --mode uniform --n 40000 \
    --out /sdcard/RVC_UI_Audit/periphery

# 然后手工推送（App 读 /sdcard/models/胡桃/periphery/ 或角色包内 periphery/）
cp -r /sdcard/RVC_UI_Audit/periphery "/sdcard/models/胡桃/"
```

### 产物（实测）
```
[1/5] index: d=768 ntotal=173309 type=IndexIVFFlat
[2/5] 采样 40000 帧 (mode=uniform)
[3/5] reconstruct_n(173309) 0.70s  532.4 MB
[4/5] IVF: nlist=4443 成员=40000  0.05s
  nq_idx.bin            122.9 MB  (40000, 768)
  nq_cent768.bin         13.6 MB  (4443, 768)
  nq_members.bin          0.2 MB  (40000,)
  nq_offsets.bin          0.0 MB  (4444,)
  nq_cent2.bin            0.0 MB  (4443,)
  nq_idx2.bin             0.2 MB  (40000,)
[5/5] 合计 136.9 MB  耗时 1.8s
```

### 4 万帧怎么选的

`--mode uniform`（默认）：`np.linspace(0, ntotal-1, 40000)`，即**按原行号均匀采样**。
- **无偏**，不需要跑 k-means（那是十几分钟）；
- 不保证每簇都有成员：nlist=4443、40000 帧 → 平均每簇 9 个，空簇存在但无害
  （`mix()` 用 top-m 簇并集，空簇只是少一个邻居）。

另两个模式（脚本已实现，本轮未用）：
- `--mode kmeans`：按倒排表每簇取 `N/nlist` 个，簇覆盖均匀但偏向大簇；
- `--mode by-energy`：按音频能量加权，**不推荐** —— 会丢掉轻声/气声段，
  而那正是"像不像"最容易崩的地方。

### 一个必须避开的坑（本轮实测踩到）

`nq_members.bin` 里必须写**子集行号**（0..39999），不是原索引行号。
写成原行号会让 `mix()` 在 `idx_full[cand]` 抛：

```
IndexError: index 50962 is out of bounds for axis 0 with size 40000
```

`build_index.py` 因为是全量采样不存在这个映射问题，所以历史上没暴露。
本脚本已修正并实测通过。

## F2 二、开启 index_rate=0.2 后的每块开销（实测）

测试条件：PRoot 容器，Python 3.12 + numpy，`rvc_index.mix(feats[64,768], rate=0.2, k=8, m=2)`，
n=9 次，索引为上面那套 4 万帧分片。

```
load_index        : 0.10 s      常驻内存 136.9 MB
mix(T=64, r=0.2)  : p50 8.9 ms  p95 40.5 ms  max 40.5 ms
mix delta_rms     : 0.19966
```

对比上一轮 P2 记录（另一套同源分片，同样 4 万帧）：
```
上一轮记录：mix_ms 10~17 ms，delta_rms 0.02962
本轮实测：  p50 8.9 ms / p95 40.5 ms，delta_rms 0.19966
```

**delta_rms 差 6.7 倍，与上一轮不一致。** 可能原因（未验证，标注为推测）：
上一轮的 0.02962 是在**真实模型特征**上测的（特征集中在窄流形，近邻距离小），
本轮用的是 `rng.standard_normal` 合成特征（全空间各向同性，近邻距离大）。
`mix()` 的混合幅度正比于"特征到近邻的距离"，所以合成特征必然给出更大的 delta。
**结论：8.9~40 ms 这个耗时可信（与特征分布无关），0.19966 这个 delta 不可引用。**

### 对总预算的影响

```
当前纯计算        357.4 ms  (RTF 0.558)
+ index 8.9 ms    366.3 ms  (RTF 0.572)
+ index p95 40ms  397.4 ms  (RTF 0.621)
```
即使按 p95 算，仍有 243 ms 余量（38%）。**算力不是启用 index 的障碍。**

### 真正的障碍

`load_index` 常驻 **136.9 MB**。而当前 App 在 HTP 下已经常驻：
- 4 个 QNN ctx（mmap，约 647 MB 虚拟 / 实际按页加载）
- ORT session（sgen）

再加 137 MB 的 float32 索引，在 8 GB 机上没问题，但 6 GB 机上要谨慎。
**这是需要用户决定的事，不是技术障碍。**

## 三、本轮状态

| 项 | 状态 |
|---|---|
| 生成脚本 | ✅ 已写 `tools/audit_f1_make_shards.py`，实测 1.8 s 跑通 |
| 产物体积 | ✅ 实测 136.9 MB（六件） |
| members 映射坑 | ✅ 已修正（子集行号） |
| mix 耗时 | ✅ 实测 p50 8.9 ms |
| **是否启用** | ❌ **未启用**（按指令 F1"先不启用 index"） |
| 音色相似度影响 | ⚠ **未测**（本轮的 delta_rms 是合成特征，不可引用） |
