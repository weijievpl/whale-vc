# -*- coding: utf-8 -*-
"""RVC 音色索引（FAISS IVF）批量混合 — App 端版。

与 rvc_periphery.index_mix_ivf 数学等价，但把逐帧 Python 循环改成整块向量化,
64 帧（0.64s 块）从 ~264ms 降到 ~10ms 量级。

数学：f2 + idx2 - 2*f@idx^T = L2 平方距离;
权重 w = (1/( -d2 + 1e-6 ))^2 归一化; out = npy*rate + feats*(1-rate)
"""
import os

import numpy as np

_CACHE = {}


def _load(base, name, dtype=np.float32, shape=None):
    p = os.path.join(base, "periphery", name)
    if not os.path.isfile(p):
        return None
    a = np.fromfile(p, dtype=dtype)
    return a.reshape(shape) if shape else a


def load_index(base):
    """加载 periphery 下的 IVF 索引件；缺任一返回 None。

    【v223.3 / P2】文件名兼容：`model-builder/build_index.py` 产出的是
    `naiqiawang_idx.bin` + `ivf_*.bin` 一套，而 App 读的是 `nq_*.bin` 一套。
    两套内容同源（都是 768 维 faiss IVF 展开）但名字不同，历史上导致
    「脚本跑完了、App 还是说索引没加载」。这里按顺序找两套，先 nq_ 后 ivf_，
    任何一个存在就用，不再依赖人工改名。
    """
    if "ok" in _CACHE:
        return _CACHE if _CACHE["ok"] else None

    # (逻辑名, [候选文件名...], dtype, shape)
    spec = [
        ("idx", ["nq_idx.bin", "naiqiawang_idx.bin"], np.float32, (-1, 768)),
        ("cent", ["nq_cent768.bin", "ivf_cent768.bin"], np.float32, (-1, 768)),
        ("members", ["nq_members.bin", "ivf_members.bin"], np.int32, None),
        ("offsets", ["nq_offsets.bin", "ivf_offsets.bin"], np.int32, None),
        ("cent2", ["nq_cent2.bin", "ivf_cent2.bin"], np.float32, None),
        # idx2 没有 ivf_ 对应件；缺失时由 idx 现场算（见下）
        ("idx2", ["nq_idx2.bin"], np.float32, None),
    ]
    got = {}
    try:
        for key, names, dt, sh in spec:
            got[key] = None
            for n in names:
                v = _load(base, n, dt, sh)
                if v is not None:
                    got[key] = v
                    break
    except Exception:
        got = {k: None for k in got}

    idx = got.get("idx")
    if idx is None or got.get("cent") is None or got.get("members") is None \
            or got.get("offsets") is None or got.get("cent2") is None:
        _CACHE["ok"] = False
        return None

    idx2 = got.get("idx2")
    if idx2 is None:
        # 没有独立 idx2 分片时用 idx 的平方和补齐（与 build_index 的定义一致，
        # 实测 max|diff| = 0.0）。这样 ivf_* 一套也能直接跑。
        idx2 = np.sum(idx * idx, axis=1).astype(np.float32)

    _CACHE.update(ok=True, idx=idx, cent=got["cent"], members=got["members"],
                  offsets=got["offsets"], cent2=got["cent2"], idx2=idx2)
    return _CACHE


def reset_cache():
    _CACHE.clear()


def loaded(base):
    """索引是否真的加载成功（P1）。load_index 缺分片时静默返回 None，
    上层无法区分「没开」和「开了但没件」。这个函数给出确定答案。"""
    c = load_index(base) if base else (_CACHE if _CACHE.get("ok") else None)
    return c is not None


def mix(feats, rate=0.75, k=8, m=2, base=None):
    """feats [T,768] fp32 → 索引混合后 [T,768]。

    批量 IVF：先按簇中心选 top-m 簇，把每帧候选拼成等长候选表（不足补首个），
    然后一次性算距离。避免 Python 逐帧循环。
    """
    c = load_index(base) if base else (_CACHE if _CACHE.get("ok") else None)
    if c is None or rate <= 0.0:
        return np.asarray(feats, np.float32)

    idx_full, cent = c["idx"], c["cent"]
    members, offsets, cent2, idx2 = c["members"], c["offsets"], c["cent2"], c["idx2"]

    feats = np.ascontiguousarray(feats, np.float32)
    T = feats.shape[0]
    if T == 0:
        return feats
    f2 = np.sum(feats * feats, axis=1, keepdims=True)              # [T,1]

    # 1) 簇中心距离 → top-m
    d_cent = f2 + cent2[None, :] - 2.0 * (feats @ cent.T)          # [T,K]
    mm = min(m, cent.shape[0])
    top_m = np.argpartition(d_cent, mm - 1, axis=1)[:, :mm]        # [T,m]

    # 2) 候选表（每帧行数 = 各簇成员并集，取最大长度统一）
    lens = (offsets[top_m + 1] - offsets[top_m]).sum(axis=1)        # [T]
    maxlen = int(lens.max())
    cand = np.zeros((T, maxlen), np.int32)
    for t in range(T):                                             # T 很小（≤248）
        parts = [members[offsets[cl]:offsets[cl + 1]] for cl in top_m[t]]
        cc = np.unique(np.concatenate(parts)) if parts else np.arange(0)
        if cc.size == 0:
            cc = np.arange(idx_full.shape[0])
        n = min(cc.size, maxlen)
        cand[t, :n] = cc[:n]
        if n < maxlen:                                             # 补位：重复首个候选
            cand[t, n:] = cc[0]

    # 3) 批量距离 [T, maxlen]
    sub = idx_full[cand]                                           # [T,maxlen,768]
    d2 = f2 + idx2[cand] - 2.0 * np.einsum('td,tcd->tc', feats, sub)

    # 4) top-k 加权
    kk = min(k, maxlen)
    part = np.argpartition(d2, kk - 1, axis=1)[:, :kk]             # [T,kk]
    idx_sel = np.take_along_axis(cand, part, axis=1)               # [T,kk]
    score = -np.take_along_axis(d2, part, axis=1)                  # [T,kk]
    w = np.square(1.0 / (score + 1e-6))
    w /= w.sum(axis=1, keepdims=True)
    npy = np.einsum('tk,tkd->td', w.astype(np.float32), idx_full[idx_sel])
    return (npy * rate + feats * (1.0 - rate)).astype(np.float32)
