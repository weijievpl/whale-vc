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
    """加载 periphery 下的 IVF 索引件；缺任一返回 None。"""
    if "ok" in _CACHE:
        return _CACHE if _CACHE["ok"] else None
    try:
        idx = _load(base, "nq_idx.bin", np.float32, (-1, 768))
        cent = _load(base, "nq_cent768.bin", np.float32, (-1, 768))
        members = _load(base, "nq_members.bin", np.int32)
        offsets = _load(base, "nq_offsets.bin", np.int32)
        cent2 = _load(base, "nq_cent2.bin", np.float32)
        idx2 = _load(base, "nq_idx2.bin", np.float32)
    except Exception:
        idx = cent = members = offsets = cent2 = idx2 = None
    if any(x is None for x in (idx, cent, members, offsets, cent2, idx2)):
        _CACHE["ok"] = False
        return None
    _CACHE.update(ok=True, idx=idx, cent=cent, members=members,
                  offsets=offsets, cent2=cent2, idx2=idx2)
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
