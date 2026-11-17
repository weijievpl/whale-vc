import pathlib,sys,tempfile,unittest,time
import numpy as np
sys.path.insert(0,str(pathlib.Path(__file__).resolve().parents[1]/'android/app/src/main/python'))
from diagnostic_capture import AsyncCapture
class Tests(unittest.TestCase):
 def test_exact_hash_and_close(self):
  with tempfile.TemporaryDirectory() as d:
   c=AsyncCapture(d,'t',16000,10240,8640)
   x=np.arange(100,dtype=np.float32)
   c.append('engine_input',x,16000,0);x[:]=0
   c.close(wait=True)
   np.testing.assert_array_equal(np.fromfile(c.path('engine_input'),'<f4'),np.arange(100,dtype=np.float32))
   s=c.snapshot();self.assertTrue(s['complete']);self.assertEqual(s['memory_sha256'],s['disk_sha256'])
 def test_failure_is_contained(self):
  with tempfile.TemporaryDirectory() as d:
   c=AsyncCapture(d,'t',16000,10240,8640,fail_writes=True)
   c.append('engine_input',np.ones(100,np.float32),16000,0);c.close(wait=True)
   self.assertFalse(c.snapshot()['complete']);self.assertIn('simulated',c.snapshot()['error'])
 def test_large_packet_overflow_explicit(self):
  with tempfile.TemporaryDirectory() as d:
   c=AsyncCapture(d,'t',16000,10240,8640,max_bytes=32)
   c.append('engine_input',np.ones(100,np.float32),16000,0);c.close(wait=True)
   self.assertFalse(c.snapshot()['complete']);self.assertIn('overflow',c.snapshot()['error'])
if __name__=='__main__':unittest.main()
