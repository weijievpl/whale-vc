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

class AsyncCapture:
 """Bounded diagnostic sink. No filesystem access or blocking queue put on producer."""
 def __init__(self,directory,tag,sample_rate,window_length,hop_length,
              fail_writes=False,max_bytes=4*1024*1024):
  import queue,threading,hashlib
  self.directory=directory;self.tag=tag;self.ends={};self.max_bytes=max_bytes
  self._args=(directory,tag,sample_rate,window_length,hop_length)
  self._q=queue.Queue(128);self._lock=threading.Lock();self._stop=threading.Event()
  self._bytes=0;self._closed=False;self._error='';self._pending=0
  self._hash={};self._disk={};self._timings=[];self._peak_bytes=0;self._peak_events=0
  self._fail=fail_writes;self._hashlib=hashlib
  self._thread=threading.Thread(target=self._writer,name='rvc-diagnostic-writer',daemon=True)
  self._thread.start()
 def path(self,stage):return os.path.join(self.directory,'capture_%s_%s.f32'%(self.tag,stage))
 def _submit(self,method,args):
  import queue
  if self._closed or self._error:return
  size=sum(a.nbytes for a in args if isinstance(a,np.ndarray))
  # Reserve before copying; producer never waits for disk, even on failure/overflow.
  with self._lock:
   if self._closed or self._error:return
   if size+self._bytes>self.max_bytes:
    self._error='diagnostic queue byte overflow';return
   self._bytes+=size;self._pending+=1
   try:
    frozen=tuple(np.array(a,dtype='<f4',copy=True) if isinstance(a,np.ndarray) else a for a in args)
    self._q.put_nowait((method,frozen,size))
    self._peak_bytes=max(self._peak_bytes,self._bytes);self._peak_events=max(self._peak_events,self._pending)
   except Exception as e:
    self._bytes-=size;self._pending-=1;self._error='diagnostic queue overflow: '+repr(e)
 def append(self,stage,a,sr,start):
  a=np.asarray(a,dtype='<f4').reshape(-1)
  self._submit('append',(stage,a,sr,start))
  self.ends[stage]=start+len(a)
 def window(self,*args):self._submit('window',args)
 def _writer(self):
  import queue
  sink=None
  while not self._stop.is_set() or not self._q.empty():
   try:method,args,size=self._q.get(timeout=.05)
   except queue.Empty:continue
   t=time.perf_counter_ns()
   try:
    if not self._error:
     if self._fail:raise OSError('simulated diagnostic disk write failure')
     if sink is None:sink=Capture(*self._args)
     if method=='append':
      stage,a,sr,start=args
      self._hash.setdefault(stage,self._hashlib.sha256()).update(a.tobytes())
     elif args[4] is not None:
      bid,start,count,closed,a,kind=args
      stage=('%s_block_%%06d'%('model' if kind=='gate' else kind))%bid
      self._hash.setdefault(stage,self._hashlib.sha256()).update(a.tobytes())
     getattr(sink,method)(*args)
   except Exception as e:self._error=repr(e)
   finally:
    self._timings.append((time.perf_counter_ns()-t)/1e6)
    if len(self._timings)>8192:self._timings=self._timings[-8192:]
    with self._lock:self._bytes-=size;self._pending-=1
    self._q.task_done()
  if not self._error:
   try:
    for stage in self._hash:
     h=self._hashlib.sha256()
     with open(self.path(stage),'rb') as f:
      for b in iter(lambda:f.read(65536),b''):h.update(b)
     self._disk[stage]=h.hexdigest()
   except Exception as e:self._error=repr(e)
 def close(self,wait=False):
  self._closed=True;self._stop.set()
  if wait:self._thread.join(timeout=30)
 def snapshot(self):
  with self._lock:
   return dict(complete=self._closed and not self._thread.is_alive() and not self._error and self._pending==0,
    error=self._error,pending=self._pending,queue_bytes=self._bytes,peak_bytes=self._peak_bytes,
    peak_events=self._peak_events,writer_thread='rvc-diagnostic-writer',
    memory_sha256={k:v.hexdigest() for k,v in self._hash.items()},disk_sha256=dict(self._disk),
    write_ms=list(self._timings),ends=dict(self.ends))
