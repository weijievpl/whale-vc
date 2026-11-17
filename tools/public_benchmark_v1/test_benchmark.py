import unittest,tempfile,pathlib
import numpy as np,soundfile as sf
from benchmark import normalize,text_score,measure
class Test(unittest.TestCase):
 def test_punctuation(self):
  for lang,a,b in [('en_us','Hello, WORLD!','hello world'),('cmn_hans_cn','你好，世界！','你好世界'),('ja_jp','こんにちは。','こんにちは'),('ko_kr','안녕하세요!','안녕하세요'),('fr_fr','Été!','été'),('de_de','Über!','über'),('es_419','¡Hola!','hola'),('pt_br','Olá!','olá'),('it_it',"L’amico!","l'amico"),('ru_ru','Привет!','привет')]:self.assertEqual(text_score(a,b,lang)['cer'],0)
 def test_accents_not_erased(self):self.assertNotEqual(normalize('sí','es_419'),normalize('si','es_419'))
 def test_no_fake_cjk_wer(self):self.assertIsNone(text_score('你好','你好','cmn_hans_cn')['wer'])
 def test_edit(self):self.assertEqual(text_score('a b','a c','en_us')['wer'],.5)
 def test_pitch_proxy_calibration(self):
  with tempfile.TemporaryDirectory() as d:
   for hz in [110,220]:
    p=pathlib.Path(d)/'a.wav';sf.write(p,.1*np.sin(2*np.pi*hz*np.arange(16000)/16000),16000,subtype='FLOAT');r=measure(p);f=np.array(r['f0_hz']);self.assertLess(abs(np.median(f[f>0])/hz-1),.02)
if __name__=='__main__':unittest.main()
