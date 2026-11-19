#!/usr/bin/env python3
"""Regression contract for experimental relative gate. Pure CPython; no Android/QNN."""
import importlib.util, os, sys, types, unittest
import numpy as np
ROOT=os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PYDIR=os.path.join(ROOT,'android','app','src','main','python')
stub=types.ModuleType('aa_resample'); stub.downsample_48k_to_16k=lambda x,*a,**k:np.asarray(x,np.float32);stub.reset_stream=lambda *a,**k:None
sys.modules.setdefault('aa_resample',stub)
spec=importlib.util.spec_from_file_location('onnx_role_relative_gate',os.path.join(PYDIR,'onnx_role.py'));R=importlib.util.module_from_spec(spec);spec.loader.exec_module(R)

class TestRelativeGate(unittest.TestCase):
    def test_quiet_speech_opens_above_three_times_noise_floor(self):
        # 4 low blocks establish N≈0.001; 0.004 is quiet but >3N and must open.
        g=R.RelativeNoiseGate()
        for rms in (.001,.0011,.0009,.0010): self.assertFalse(g.decide(rms))
        self.assertTrue(g.decide(.004))
        self.assertGreaterEqual(g.threshold, .002)

    def test_close_requires_400ms_below_close_threshold(self):
        # Engine hops are 540ms: a newly quiet block must be held once, then close.
        g=R.RelativeNoiseGate()
        for rms in (.001,)*4: g.decide(rms)
        self.assertTrue(g.decide(.006))
        self.assertTrue(g.decide(.001))
        self.assertFalse(g.decide(.001))

    def test_floor_avoids_zero_threshold(self):
        g=R.RelativeNoiseGate()
        self.assertGreaterEqual(g.threshold,.002)

if __name__=='__main__':unittest.main()
