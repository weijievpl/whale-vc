#!/usr/bin/env python3
"""第十轮 A4：块边界尖峰比的纯函数回归。"""
import unittest
import numpy as np


from ab2_metrics import boundary_spike_ratio


class TestBoundarySpikeMetric(unittest.TestCase):
    def test_continuous_sine_has_low_boundary_ratio(self):
        x = np.sin(2 * np.pi * 220 * np.arange(4000) / 40000).astype(np.float32)
        self.assertLess(boundary_spike_ratio(x, 2000), 2.0)

    def test_one_sample_step_has_high_boundary_ratio(self):
        x = np.sin(2 * np.pi * 220 * np.arange(4000) / 40000).astype(np.float32)
        x[2000:] += .8
        self.assertGreater(boundary_spike_ratio(x, 2000), 3.0)

if __name__ == '__main__':
    unittest.main()
