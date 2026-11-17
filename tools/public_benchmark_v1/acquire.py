import requests,pathlib,tarfile,csv,io,json,hashlib,concurrent.futures,soundfile as sf,numpy as np
P=pathlib.Path(__file__).resolve().parent;REV='70bb2e84b976b7e960aa89f1c648e09c59f894dd'
LANGS=['cmn_hans_cn','en_us','es_419','ja_jp','ko_kr','fr_fr','de_de','pt_br','it_it','ru_ru']
def acquire(lang):
 tab=P/'sources'/f'{lang}_test.tsv';meta={r[1]:r for r in csv.reader(io.StringIO(tab.read_text()),delimiter='\t') if len(r)==7}
 url=f'https://huggingface.co/datasets/google/fleurs/resolve/{REV}/data/{lang}/audio/test.tar.gz'
 dest=P/'audio'/lang;dest.mkdir(parents=True,exist_ok=True);rows=[];long=[]
 with requests.get(url,stream=True,timeout=(30,180)) as response:
  response.raise_for_status();response.raw.decode_content=True
  with tarfile.open(fileobj=response.raw,mode='r|gz') as tar:
   for m in tar:
    name=pathlib.PurePosixPath(m.name).name
    if not m.isfile() or name not in meta:continue
    r=meta[name];secs=int(r[5])/16000
    role='core' if len(rows)<20 and 3<=secs<=20 else 'long' if len(long)<2 and secs>=20 else None
    if role is None:continue
    data=tar.extractfile(m).read();a,sr=sf.read(io.BytesIO(data),dtype='float32');
    if a.ndim!=1 or not np.isfinite(a).all() or len(a)!=int(r[5]) or sr!=16000 or np.max(abs(a))>1.0001 or not np.any(a):continue
    path=dest/name;path.write_bytes(data)
    rec=dict(id=f'fleurs_{lang}_{name[:-4]}',dataset_name='google/fleurs',dataset_version=REV,split='test',language=lang,speaker_id=None,speaker_id_note='not provided in official TSV',gender=r[6],original_file_id=name,original_sentence_id=r[0],original_text=r[2],official_normalized_text=r[3],original_duration=len(a)/sr,original_sample_rate=sr,sample_count=len(a),license='CC-BY-4.0',checksum=hashlib.sha256(data).hexdigest(),path=str(path.relative_to(P)),source_url=url,archive_member=m.name,metadata_path=str(tab.relative_to(P)),metadata_sha256=hashlib.sha256(tab.read_bytes()).hexdigest(),role=role,quality_status='format/nonfinite/range/nonzero checked; perceptual cleanliness UNKNOWN')
    (rows if role=='core' else long).append(rec)
    if len(rows)==20 and len(long)==2:break
 for i,r in enumerate(rows):r['benchmark_partition']='development' if int(hashlib.sha256(('rvc-v1:'+r['original_sentence_id']).encode()).hexdigest(),16)%2==0 else 'holdout'
 for r in long:r['benchmark_partition']='stress'
 (P/'sources'/f'{lang}_selected.json').write_text(json.dumps(rows+long,ensure_ascii=False,indent=2));print(lang,'core',len(rows),'long',len(long),flush=True)
 return rows,long
if __name__=='__main__':
 if (P/'dataset_manifest.jsonl').exists():raise SystemExit('Frozen manifest exists; do not reselect. Use restore_frozen.py.')
 with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:results=list(pool.map(acquire,LANGS))
 for fname,idx in [('dataset_manifest.jsonl',0),('stress_manifest.jsonl',1)]:
  (P/fname).write_text(''.join(json.dumps(r,ensure_ascii=False)+'\n' for pair in results for r in pair[idx]))
 files=sorted([p for p in (P/'audio').rglob('*') if p.is_file()]+[P/'dataset_manifest.jsonl',P/'stress_manifest.jsonl']+list((P/'sources').glob('*test.tsv')))
 (P/'dataset_checksums.sha256').write_text(''.join(hashlib.sha256(p.read_bytes()).hexdigest()+'  '+str(p.relative_to(P))+'\n' for p in files))
