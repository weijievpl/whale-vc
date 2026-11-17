#!/usr/bin/env python3
"""Diagnostic-only contract tests; production block and push are executed with models isolated."""
import sys,types,pathlib,tempfile,unittest,json,wave,hashlib
import numpy as np
ROOT=pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'android/app/src/main/python'))
sys.modules.setdefault('aa_resample',types.SimpleNamespace(reset_stream=lambda:None,downsample_48k_to_16k=lambda x:np.asarray(x)[::3]))
import onnx_role as R
from diagnostic_capture import Capture

class Tests(unittest.TestCase):
 def setUp(self):R.set_diagnostic_mode("on")
 def tearDown(self):
  c=getattr(R._ROLE,"_diagnostic_capture",None)
  if c:c.close(wait=True)
  R.set_diagnostic_mode("off")
 def test_continuous_stream_and_window_metadata(self):
  for win,hop in [(10240,8640),(800,200),(960,960),(1024,333)]:
   with tempfile.TemporaryDirectory() as d:
    c=Capture(d,'test',16000,win,hop);x=np.random.default_rng(7).normal(0,.03,win+hop*4+137).astype('<f4')
    for start in range(0,len(x),317):c.append('engine_input',x[start:start+317],16000,start)
    for i,start in enumerate(range(0,len(x)-win+1,hop)):
     c.window(i+1,start,win,False,None)
    got=np.fromfile(c.path('engine_input'),'<f4')
    np.testing.assert_array_equal(got,x)
    rows=[json.loads(s) for s in pathlib.Path(c.events).read_text().splitlines() if json.loads(s)['kind']=='window']
    self.assertEqual([r['absolute_start_sample'] for r in rows],list(range(0,len(x)-win+1,hop)))
    self.assertEqual(rows[-1]['overlaps_previous'],hop<win)
 def test_real_recording_reconstructs_exactly(self):
  p=pathlib.Path('/sdcard/RVC_UI_Audit/recording_compare/recorder_16k.wav')
  if not p.exists():self.skipTest('real recording unavailable')
  with wave.open(str(p)) as w:x=np.frombuffer(w.readframes(w.getnframes()),'<i2').astype(np.float32)/32768
  with tempfile.TemporaryDirectory() as d:
   c=Capture(d,'real',16000,10240,8640)
   for start in range(0,len(x),320):c.append('engine_input',x[start:start+320],16000,start)
   got=np.fromfile(c.path('engine_input'),'<f4')
   self.assertEqual(hashlib.sha256(x.astype('<f4').tobytes()).hexdigest(),hashlib.sha256(got.tobytes()).hexdigest())
   self.assertEqual(len(got),len(x))
 def test_production_block_model_feeds_identical(self):
  # Same real block computation with inference calls replaced by deterministic recording stubs.
  # A change to AGC, F0 processing, feed tensors, or output processing changes this comparison.
  original_window,original_capture,original_role=R._diag_window,R._diag_capture,R._ROLE
  original_append=R._append_diag
  try:
   R._append_diag=lambda rec:None
   outs=[];feeds=[]
   for enabled in (False,True):
    with tempfile.TemporaryDirectory() as d:
     r=R.OnnxRole.__new__(R.OnnxRole)
     r.files_dir=d;r.n_blk=0;r._is_offline=True;r.index_rate=0.;r.pitch=0.;r.rms_mix=.25
     r._f0_hist=np.zeros(0,np.float32);r._f0_anchor=0.
     r.t_hub=r.t_f0=r.t_gen=r.t_sgen=r.t_fromhar=0.;r.gen_htp=False
     r.blk_ms=[];r.blk_rows=[];r._blk_prev=None;r.verbose=False
     r._hub=lambda b:np.ones((64,768),np.float32)*float(b.mean())
     r._f0=lambda b:np.ones(64,np.float32)*110
     calls=[]
     def run(feed):
      calls.append({k:v.copy() for k,v in feed.items()})
      return {'audio':np.sin(np.arange(25600)*.02).astype(np.float32)*.1}
     r.s_gen=types.SimpleNamespace(run=run)
     R._ROLE=r;R._diag_window=original_window if enabled else lambda *a,**k:None
     x=np.random.default_rng(11).normal(0,.06,10240).astype(np.float32)
     outs.append(r.block(x,0));feeds.append(calls)
     if enabled:
      r._diagnostic_capture.close(wait=True)
      rows=[json.loads(z) for z in pathlib.Path(str(pathlib.Path(d)/('capture_'+r._diagnostic_capture.tag+'.jsonl'))).read_text().splitlines()]
      self.assertTrue(any(z['kind']=='agc' for z in rows));self.assertTrue(any(z['kind']=='gate' and z['sent_to_model'] for z in rows))
   np.testing.assert_array_equal(outs[0],outs[1])
   for a,b in zip(feeds[0],feeds[1]):
    for k in a:np.testing.assert_array_equal(a[k],b[k])
  finally:R._diag_window=original_window;R._diag_capture=original_capture;R._ROLE=original_role;R._append_diag=original_append
 def test_gap_not_silently_repaired(self):
  with tempfile.TemporaryDirectory() as d:
   c=Capture(d,'test',16000,640,540);c.append('engine_input',np.zeros(10),16000,0)
   with self.assertRaises(ValueError):c.append('engine_input',np.zeros(10),16000,12)
 def test_silence_return_has_evidence(self):
  with tempfile.TemporaryDirectory() as d:
   r=R.OnnxRole.__new__(R.OnnxRole);r.files_dir=d;r.n_blk=0;r._is_offline=True
   R._ROLE=r
   x=np.zeros(R.BLK16,np.float32)
   R._diag_stream('engine_input',x,16000,0)
   y=r.block(x,0)
   self.assertFalse(y.any())
   c=r._diagnostic_capture
   c.close(wait=True)
   c.events=str(pathlib.Path(d)/('capture_'+c.tag+'.jsonl'))
   rows=[json.loads(s) for s in pathlib.Path(c.events).read_text().splitlines()]
   row=[z for z in rows if z['kind']=='gate'][-1]
   self.assertTrue(row['gate_closed']);self.assertFalse(row['sent_to_model'])
   self.assertEqual(np.fromfile(c.path('engine_input'),'<f4').size,R.BLK16)
 def test_push_identity_with_diagnostics_disabled_or_enabled(self):
  original_add,original_diag=R._add_block,R._diag_stream
  try:
   x=np.random.default_rng(8).normal(0,.03,48000).astype(np.float32)
   runs=[]
   for enabled in (False,True):
    with tempfile.TemporaryDirectory() as d:
     r=types.SimpleNamespace(files_dir=d,_is_offline=True,_unpack_probe=999,_wire_probe=999,_gain_probe=999)
     R._ROLE=r;R._DEN=None;R._GAMMA=None;R._EQ=None
     R._ACC=np.zeros(0,np.float32);R._ACC_BASE=R._POS=R._END=R._EMIT=R._OUT_BASE=R._DROPPED=0
     R._OUT=np.zeros(0,np.float32);R._WS=np.zeros(0,np.float32)
     blocks=[]
     R._add_block=lambda blk,start:blocks.append((start,blk.copy()))
     R._diag_stream=original_diag if enabled else lambda *a,**k:None
     outputs=[R.push(x[i:i+960].tobytes()) for i in range(0,len(x),960)]
     if enabled:
      r._diagnostic_capture.close(wait=True)
      r._diagnostic_capture.events=str(pathlib.Path(d)/('capture_'+r._diagnostic_capture.tag+'.jsonl'))
      captured=np.fromfile(r._diagnostic_capture.path('engine_input'),'<f4')
      self.assertEqual(len(captured),len(x)//3)
      events=[json.loads(z) for z in pathlib.Path(r._diagnostic_capture.events).read_text().splitlines()]
      streams=[z for z in events if z.get('stage')=='engine_input']
      self.assertEqual([z['absolute_start_sample'] for z in streams],list(range(0,len(x)//3,320)))
     runs.append((blocks,outputs,R._POS,R._END))
   self.assertEqual(runs[0][2:],runs[1][2:]);self.assertEqual(runs[0][1],runs[1][1])
   for a,b in zip(runs[0][0],runs[1][0]):self.assertEqual(a[0],b[0]);np.testing.assert_array_equal(a[1],b[1])
  finally:R._add_block=original_add;R._diag_stream=original_diag
if __name__=='__main__':unittest.main()
