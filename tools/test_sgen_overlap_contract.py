#!/usr/bin/env python3
"""Regression guard: same global overlap must not receive mismatched SineGen excitation.

The test describes the desired contract for a future streaming SineGen adapter.
It intentionally compares the *current* stateless fixed-64 graph twice; it must
fail until the adapter replaces its per-window reset behavior.  No production
code is imported or changed here.
"""
import os
import unittest
import numpy as np
import onnxruntime as ort

MODEL = "/sdcard/models/胡桃/hutao_sgen_cpu.onnx"


class TestStreamingSineGenContract(unittest.TestCase):
    def test_overlapped_global_frames_are_phase_coherent(self):
        self.assertTrue(os.path.exists(MODEL), MODEL)
        sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])
        rng = np.random.default_rng(20251108)
        noise = rng.standard_normal(25600).astype(np.float32).reshape(1, -1, 1)
        t = np.arange(112, dtype=np.float32) / 100.0
        f0 = 220 * np.exp2((18*np.sin(2*np.pi*1.7*t)+5*np.sin(2*np.pi*.37*t))/1200)
        a = sess.run(None, {"nsff0": f0[:64][None], "noise_breath": noise})[0].reshape(-1)
        b = sess.run(None, {"nsff0": f0[48:112][None], "noise_breath": noise})[0].reshape(-1)
        # A[48:64] and B[0:16] represent the identical global 160ms interval.
        x, y = a[48*400:64*400], b[:16*400]
        cosine = float(x @ y / (np.linalg.norm(x)*np.linalg.norm(y) + 1e-12))
        self.assertGreaterEqual(cosine, 0.999,
                                f"stateless SineGen resets phase across windows: cosine={cosine:.6f}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
