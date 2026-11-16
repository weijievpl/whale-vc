#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""F1: 把大的 faiss .index 均匀采样成 App 用的 periphery 分片。

## 为什么需要这个脚本

`model-builder/build_index.py` 生成的是**全量**分片（17.3 万帧 → 532 MB）。
手机端直接吃全量会：
  · 常驻 137 MB → 加上 idx2 与 Python 开销，实际约 200 MB；
  · 加载 0.26~1.2 s（实测），每次 start 都要一次。

所以历史上用的是"4 万帧子集"（23% 密度）。但**那个子集是怎么选的，
仓库里没有脚本** —— 只有一个产好的 `periphery/`。本轮补上。

## 4 万帧怎么选（本脚本的选择与理由）

提供三种模式，默认 `uniform`：

- `uniform`（均匀采样，默认）
  按原行号 `np.linspace(0, ntotal-1, N)` 取。好处：**无偏**，覆盖整个
  特征分布，不需要跑 k-means（十几分钟）；坏处：不保证每个 IVF 簇都有成员。
  实测 nlist=4443、N=40000 → 平均每簇 9 个成员，最空簇 0 个。
  App 的 `rvc_index.mix()` 用 `top-m` 簇 + 并集候选，空簇只是少一个邻居，
  不会崩（已实测 mix 正常返回）。

- `by-energy`（按块能量）
  需要逐帧对应的音频能量，本脚本只接受一个 [N] 的权重数组文件。
  好处：偏向有声段；坏处：**会丢掉轻声/气声段**，而"音色相似度"恰恰
  在这些段上最敏感（用户最在意的"像不像"多在正常说话段，但气声段更容易崩）。
  **不推荐。**

- `kmeans`（按簇均衡）
  每簇取 `N/nlist` 个。好处：簇覆盖均匀；坏处：需要跑 faiss k-means
  或至少遍历倒排表（本脚本用倒排表遍历，约 8 s），且**偏向大簇**（大簇
  内再均匀取，小簇保底 1 个）。

## 产物与体积（40000 帧，实测）

    nq_idx.bin        122.9 MB   [40000, 768] f32
    nq_cent768.bin     13.6 MB   [4443, 768] f32
    nq_members.bin      0.2 MB   [40000] i32      ← 必须是**子集行号**，不是原行号
    nq_offsets.bin      0.0 MB   [4444] i32
    nq_cent2.bin        0.0 MB   [4443] f32
    ------------------------------------------------
    合计              136.7 MB

## 一个必须避开的坑（本轮实测踩到）

`members` 里如果写**原索引行号**，`mix()` 会在
`idx_full[cand]` 处抛 `IndexError: index 50962 is out of bounds for axis 0
with size 40000` —— 因为 `idx_full` 只有 40000 行。
必须写成"子集行号"（0..39999）。`build_index.py` 因为是全量采样，
不存在这个映射问题，所以历史上没暴露。

## 用法

    # 均匀采样 4 万帧
    python3 tools/audit_f1_make_shards.py \
        --index /sdcard/源码/模型/胡桃/胡桃.index \
        --mode uniform --n 40000 \
        --out /sdcard/RVC_UI_Audit/periphery

    # 按簇均衡
    python3 tools/audit_f1_make_shards.py --index ... --mode kmeans --n 40000 --out ...

产物直接 `cp -r periphery /sdcard/models/胡桃/`（或打包进角色包）后，
App 的 `rvc_index.load_index()` 就能加载（该函数先找 `nq_*.bin`，
再找 `ivf_*.bin`，两套都认）。
"""
import argparse
import json
import os
import time

import numpy as np


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--index', required=True)
    ap.add_argument('--out', required=True)
    ap.add_argument('--n', type=int, default=40000)
    ap.add_argument('--mode', choices=['uniform', 'kmeans', 'by-energy'],
                    default='uniform')
    ap.add_argument('--weights', default=None,
                    help='by-energy 模式的 [N] f32 权重（与 index 行一一对应）')
    ap.add_argument('--proj', default=None,
                    help='可选 proj.bin[768,256]，给了就同时产 idx256.bin')
    args = ap.parse_args()

    import faiss

    t_all = time.time()
    idx = faiss.read_index(args.index)
    print('[1/5] index: d=%d ntotal=%d type=%s'
          % (idx.d, idx.ntotal, type(idx).__name__))
    if idx.d != 768:
        raise SystemExit('非 768 维索引，App 当前只支持 768')

    N = min(args.n, idx.ntotal)

    # ---- 选帧 ----
    if args.mode == 'uniform':
        sel = np.linspace(0, idx.ntotal - 1, N).astype(np.int64)
        sel = np.unique(sel)
    elif args.mode == 'by-energy':
        if not args.weights:
            raise SystemExit('by-energy 需要 --weights')
        w = np.fromfile(args.weights, np.float32)
        if w.size != idx.ntotal:
            raise SystemExit('weights 长度 %d != ntotal %d' % (w.size, idx.ntotal))
        sel = np.sort(np.argsort(-w)[:N]).astype(np.int64)
    else:  # kmeans：按簇均衡
        ivf = faiss.extract_index_ivf(idx)
        inv = ivf.invlists
        nlist = ivf.nlist
        per = max(1, N // nlist)
        picked = []
        for i in range(nlist):
            sz = inv.list_size(i)
            if sz == 0:
                continue
            ids = faiss.rev_swig_ptr(inv.get_ids(i), sz).astype(np.int64)
            if len(ids) <= per:
                picked.extend(ids.tolist())
            else:
                pick = np.linspace(0, len(ids) - 1, per).astype(int)
                picked.extend(ids[pick].tolist())
        sel = np.sort(np.asarray(picked[:N], np.int64))
    print('[2/5] 采样 %d 帧 (mode=%s)' % (sel.size, args.mode))

    # ---- 重建子集向量 ----
    t0 = time.time()
    full = idx.reconstruct_n(0, idx.ntotal).astype(np.float32)
    print('[3/5] reconstruct_n(%d) %.2fs  %.1f MB'
          % (idx.ntotal, time.time() - t0, full.nbytes / 1e6))
    sub = np.ascontiguousarray(full[sel])
    del full
    g2s = {int(g): i for i, g in enumerate(sel.tolist())}

    # ---- IVF 结构（members 必须是子集行号！）----
    t0 = time.time()
    ivf = faiss.extract_index_ivf(idx)
    inv = ivf.invlists
    nlist = ivf.nlist
    cent = ivf.quantizer.reconstruct_n(0, nlist).astype(np.float32)
    cent2 = np.sum(cent * cent, axis=1).astype(np.float32)
    offsets = np.zeros(nlist + 1, np.int32)
    members = []
    for i in range(nlist):
        sz = inv.list_size(i)
        if sz:
            ids = faiss.rev_swig_ptr(inv.get_ids(i), sz).astype(np.int64)
            for j in ids:
                s = g2s.get(int(j))
                if s is not None:
                    members.append(s)
        offsets[i + 1] = len(members)
    members = np.asarray(members, np.int32)
    print('[4/5] IVF: nlist=%d 成员=%d  %.2fs'
          % (nlist, members.size, time.time() - t0))
    if members.size != sel.size:
        print('[warn] 成员数 %d != 采样数 %d（有簇为空是正常的）'
              % (members.size, sel.size))

    # ---- 写盘 ----
    out = os.path.join(args.out, 'periphery')
    os.makedirs(out, exist_ok=True)
    files = {
        'nq_idx.bin': sub,
        'nq_cent768.bin': cent,
        'nq_members.bin': members,
        'nq_offsets.bin': offsets,
        'nq_cent2.bin': cent2,
        'nq_idx2.bin': np.sum(sub * sub, axis=1).astype(np.float32),
    }
    if args.proj:
        proj = np.fromfile(args.proj, np.float32).reshape(768, 256)
        files['idx256.bin'] = np.ascontiguousarray(sub @ proj)
    total = 0
    for k, v in files.items():
        p = os.path.join(out, k)
        v.tofile(p)
        sz = os.path.getsize(p)
        total += sz
        print('  %-18s %8.1f MB  %s' % (k, sz / 1e6, v.shape))

    meta = {
        'source': args.index, 'ntotal': int(idx.ntotal), 'nlist': int(nlist),
        'selected': int(sel.size), 'mode': args.mode,
        'bytes': int(total), 'seconds': round(time.time() - t_all, 1),
    }
    json.dump(meta, open(os.path.join(args.out, 'shard_meta.json'), 'w'), indent=1)
    print('[5/5] 合计 %.1f MB  耗时 %.1fs' % (total / 1e6, meta['seconds']))
    print('产物:', out)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
