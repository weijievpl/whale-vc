"""Diagnostic-only float32 streams and explicit sample-axis events. Never edits audio."""
import os,json,time,struct
import numpy as np

class Capture:
 def __init__(self,directory,tag,sample_rate,window_length,hop_length):
  self.directory=directory;self.tag=tag;self.sample_rate=sample_rate
  self.window_length=window_length;self.hop_length=hop_length
  self.ends={};self.previous_end=None;self.window_overlaps={}
  os.makedirs(directory,exist_ok=True)
  self.events=os.path.join(directory,'capture_%s.jsonl'%tag)
  self.event(kind='session',schema=1,axis='session-relative sample index; wall clock is not a hardware timestamp',
             created_unix_ns=time.time_ns(),window_length=window_length,hop_length=hop_length)
 def path(self,stage):return os.path.join(self.directory,'capture_%s_%s.f32'%(self.tag,stage))
 def event(self,**row):
  with open(self.events,'a',encoding='utf-8') as f:f.write(json.dumps(row,ensure_ascii=False)+'\n')
 def append(self,stage,a,sr,start):
  a=np.asarray(a,dtype='<f4').reshape(-1)
  expected=self.ends.get(stage,0)
  if start!=expected:raise ValueError('%s timeline gap/overlap: expected %d got %d'%(stage,expected,start))
  with open(self.path(stage),'ab') as f:f.write(a.tobytes())
  self.ends[stage]=start+len(a)
  self.event(kind='stream',stage=stage,absolute_start_sample=start,sample_count=len(a),sample_rate=sr,
             byte_offset=start*4,dtype='float32-le',sha256_scope='raw file; no normalization',
             rms=float(np.sqrt(np.mean(a*a))) if len(a) else 0.)
  # Valid IEEE_FLOAT WAV header; update after every write so interrupted runs remain readable.
  p=self.path(stage)+'.wav';new=not os.path.exists(p)
  with open(p,'ab') as f:
   if new:f.write(b'RIFF'+struct.pack('<I',36)+b'WAVEfmt '+struct.pack('<IHHIIHH',16,3,1,sr,sr*4,4,32)+b'data'+struct.pack('<I',0))
   f.write(a.tobytes())
  size=os.path.getsize(p)
  with open(p,'r+b') as f:f.seek(4);f.write(struct.pack('<I',size-8));f.seek(40);f.write(struct.pack('<I',size-44))
 def window(self,block_id,start,count,gate_closed,model_audio,kind='window'):
  overlap=(self.previous_end is not None and start<self.previous_end) if kind=='window' else self.window_overlaps.get(block_id,False)
  row=dict(kind=kind,block_id=block_id,absolute_start_sample=start,sample_count=count,
    sample_rate=self.sample_rate,window_length=self.window_length,hop_length=self.hop_length,
    overlaps_previous=overlap,passed_silence_gate=None if kind=='window' else not gate_closed,gate_closed=None if kind=='window' else gate_closed,
    sent_to_model=(model_audio is not None and kind=='gate'),engine_stream=self.path('engine_input'))
  if kind=='window':
   self.previous_end=start+count;self.window_overlaps[block_id]=overlap
  if model_audio is not None:
   stage=('%s_block_%%06d' % ('model' if kind=='gate' else kind))%block_id
   self.append(stage,model_audio,self.sample_rate,0);row['stage_file']=self.path(stage)
   row['model_input_absolute_start_sample']=start
  self.event(**row)
