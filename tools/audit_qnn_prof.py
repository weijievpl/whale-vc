#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""解析 QNN qnn-profiling-data_0.log 的二进制事件流。

【v224 / B3】这个脚本存在的理由：上一轮把 profiling 的数值字段误当成 μs，
得出"fromhar 330 μs 却要 184 ms 墙钟，差 500 倍"的矛盾结论。实测那 330 是
**Accelerator 累计器字段**（unit=1，非时间），真正的单次耗时在
`QNN (execute) time`（unit=2，μs）。

事件记录布局（逐字节核对过）：

    offset  size  field
    -24      4   eventId  u32
    -20      4   type     u32
    -16      4   unit     u32   (2 = MICROSECOND，其余不是时间)
    -12      4   value    u32   ← 单位 μs
     -8      8   reserved u64
      0      N   label (4 字节长度前缀 + ASCII)

用法：
    python3 tools/audit_qnn_prof.py <log> [--json out.json]

输出：
    · 顶层事件表（只有 unit=2 的才当时间）
    · 每图 p50 / p95 / max（n = 事件条数）
    · 明确标注哪些字段被丢弃、为什么
"""
import argparse
import json
import struct
import sys

# 顶层耗时事件（单位 μs，可直接用于报告）
TIME_EVENTS = {
    'QNN (execute) time',
    'Accelerator (execute excluding wait) time',
    'QNN (init) time',
    'Accelerator (init) time',
    'RPC (execute) time',
    'RPC (init) time',
}
# 非单次耗时：会话级或计数字段，禁止当单次耗时用
NON_UNIT_EVENTS = {
    'duration': '整个会话时长（含 init + N 次推理），不是单次',
    'numInferences': '计数，不是时间（unit=4）',
}


def explain(name, units):
    """按实测 unit 给每个字段一句结论，不写死假设。"""
    if name == 'Accelerator (execute) time':
        if units == [2]:
            return 'basic 级别下是有效时间（unit=2），可与 Accelerator(excl wait) 互校'
        return ('detailed 级别下 unit=%s → 是累计器，跨版本会溢出到 1e14，'
                '禁止当单次耗时' % units)
    if name.endswith('(cycles)'):
        return 'DSP 周期数，只在 detailed 出现，不可与时间混用'
    return NON_UNIT_EVENTS.get(name, '')


def parse(path):
    d = open(path, 'rb').read()
    labs = []
    i = 0
    while i < len(d) - 8:
        ln = struct.unpack_from('<I', d, i)[0]
        if 4 < ln < 200 and i + 4 + ln <= len(d):
            s = d[i + 4:i + 4 + ln]
            if all(32 <= c < 127 or c == 0 for c in s):
                labs.append((i, ln, s.rstrip(b'\x00').decode('ascii', 'ignore')))
                i += 4 + ln
                continue
        i += 1
    ev = {}
    for lp, ln, name in labs:
        if lp < 24:
            continue
        unit = struct.unpack_from('<I', d, lp - 16)[0]
        val = struct.unpack_from('<I', d, lp - 12)[0]
        ev.setdefault(name, []).append((val, unit))
    return ev


def q(a, p):
    if not a:
        return None
    return a[min(len(a) - 1, int(round(p * (len(a) - 1))))]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('log')
    ap.add_argument('--json', default=None)
    a = ap.parse_args()

    ev = parse(a.log)
    print('=== 顶层事件（unit=2 才当时间，单位 μs）===')
    got = {}
    for name in list(TIME_EVENTS):
        rows = ev.get(name, [])
        vals = sorted(v for v, u in rows if u == 2)
        if not vals:
            continue
        got[name] = {
            'n': len(vals),
            'p50_ms': round(q(vals, .5) / 1000.0, 1),
            'p95_ms': round(q(vals, .95) / 1000.0, 1),
            'max_ms': round(q(vals, 1.0) / 1000.0, 1),
        }
        print('  %-44s n=%-4d p50=%8.1f ms  p95=%8.1f  max=%8.1f' % (
            name, len(vals), got[name]['p50_ms'], got[name]['p95_ms'],
            got[name]['max_ms']))
    print('\n=== 被丢弃/需注意的字段 ===')
    for name in list(NON_UNIT_EVENTS) + ['Accelerator (execute) time',
                                        'QNN Accelerator (execute) time']:
        rows = ev.get(name, [])
        if not rows:
            continue
        units = sorted({u for _, u in rows})
        print('  %-44s n=%-4d unit=%s  ← %s' % (
            name, len(rows), units, explain(name, units)))
    per_op = sum(1 for k in ev if k.endswith('(cycles)'))
    if per_op:
        print('  %-44s n=%-4d ← DSP 周期数，只在 detailed 出现，不可与时间混用'
              % ('per-op (cycles)', per_op))

    if a.json:
        json.dump(got, open(a.json, 'w'), indent=1)
        print('\n写出', a.json)
    return 0


if __name__ == '__main__':
    sys.exit(main())
