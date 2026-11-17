#!/usr/bin/env python3
"""回归：F0 连续性保护不得仅因上一块高八度而整体改写当前块。"""
import importlib.util
import os
import sys
import types
import unittest
import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PYDIR = os.path.join(ROOT, 'android', 'app', 'src', 'main', 'python')
stub = types.ModuleType('aa_resample')
stub.downsample_48k_to_16k = lambda x, *a, **k: np.asarray(x, np.float32)
stub.reset_stream = lambda *a, **k: None
sys.modules.setdefault('aa_resample', stub)
spec = importlib.util.spec_from_file_location('onnx_role_f0_test', os.path.join(PYDIR, 'onnx_role.py'))
R = importlib.util.module_from_spec(spec)
spec.loader.exec_module(R)

class TestF0OctaveGuard(unittest.TestCase):
    def test_does_not_double_valid_110hz_block_from_previous_220hz(self):
        # v241 真机 b007：RMVPE 原始中位 109.3Hz、YIN 块级 101.3Hz；
        # 旧的跨块 "八度修正" 仅因上一块约 219Hz，强制把整块改到约 252Hz。
        # 相邻块的音高不同不等于八度错误；没有独立证据时不得改写模型原始 F0。
        raw = np.array([109.0, 108.0, 110.0, 111.0] * 16, np.float32)
        out = R._apply_octave_continuity(raw, previous_hz=219.0)
        np.testing.assert_allclose(out, raw, rtol=0, atol=0)

if __name__ == '__main__':
    unittest.main()
