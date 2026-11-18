"""Correct derived diagnostic artifact headers only. Original evidence preserved."""
import pathlib,struct,json,hashlib,numpy as np,soundfile as sf,shutil
P=pathlib.Path('/sdcard/RVC_UI_Audit/deep_v2');rows=[]
for folder in ['device','frontend','generator','generator_cpu','stage']:
 for f in (P/folder).rglob('*.wav'):
  if '.corrected' in f.name:continue
  b=f.read_bytes();fmt=struct.unpack_from('<H',b,20)[0];bits=struct.unpack_from('<H',b,34)[0]
  if fmt!=1 or bits!=32:continue
  # Known writer code writes float bytes into a PCM header; preserve data payload exactly.
  fixed=bytearray(b);struct.pack_into('<H',fixed,20,3);dst=f.with_name(f.stem+'.corrected_float32.wav');dst.write_bytes(fixed);assert dst.read_bytes()[44:]==b[44:]
  rows.append(dict(original=str(f.relative_to(P)),corrected=str(dst.relative_to(P)),original_sha256=hashlib.sha256(b).hexdigest(),corrected_sha256=hashlib.sha256(fixed).hexdigest(),data_payload_unchanged=True))
json.dump(rows,open(P/'artifact_header_corrections.json','w'),indent=2)
# rebuild all listening derivatives with the actual float payload, never overwrite evidence originals
for f in (P/'listening/gate').rglob('*.wav'):
 if f.name=='original.wav':continue
 ident=f.parent.name;mode=f.stem;src=P/'device'/ident/mode/'output.corrected_float32.wav';x,sr=sf.read(src,dtype='float32');sf.write(f,x,sr,subtype='PCM_16')
o=P/'listening/public_de'
for src,dst in [(P/'generator/app_baseline.corrected_float32.wav','01_app_HTP.wav'),(P/'generator_cpu/app_baseline.corrected_float32.wav','02_app_CPU_generator_EXPERIMENT.wav'),(P/'frontend/no_f0_cross_interp.corrected_float32.wav','03_no_F0_cross_interp_EXPERIMENT.wav'),(P/'frontend/no_rms.corrected_float32.wav','04_no_RMS_EXPERIMENT.wav')]:
 x,sr=sf.read(src,dtype='float32');sf.write(o/dst,x,sr,subtype='PCM_16')
a,_=sf.read(P/'generator/app_baseline.corrected_float32.wav');b,_=sf.read(P/'generator_cpu/app_baseline.corrected_float32.wav');r=dict(samples=[len(a),len(b)],cos=float(np.dot(a,b)/(np.linalg.norm(a)*np.linalg.norm(b))),max_abs_error=float(abs(a-b).max()),rms_error=float(np.sqrt(np.mean((a-b)**2))))
json.dump(r,open(P/'generator_corrected_comparison.json','w'),indent=2);print('corrected',len(rows),r)
