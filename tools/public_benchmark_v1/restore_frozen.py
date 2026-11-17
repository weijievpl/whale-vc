"""Restore only frozen IDs, then verify exact original WAV bytes. Never selects replacements."""
import pathlib,json,requests,tarfile,hashlib,collections
P=pathlib.Path(__file__).resolve().parent
rows=[json.loads(s) for fn in ['dataset_manifest.jsonl','stress_manifest.jsonl'] for s in (P/fn).read_text().splitlines()]
groups=collections.defaultdict(list)
for r in rows:groups[r['source_url']].append(r)
for url,group in groups.items():
 todo={r['archive_member']:r for r in group if not (P/r['path']).exists() or hashlib.sha256((P/r['path']).read_bytes()).hexdigest()!=r['checksum']}
 if not todo:continue
 with requests.get(url,stream=True,timeout=(30,180)) as response:
  response.raise_for_status();response.raw.decode_content=True
  with tarfile.open(fileobj=response.raw,mode='r|gz') as tar:
   for m in tar:
    if m.name not in todo:continue
    r=todo.pop(m.name);b=tar.extractfile(m).read();assert hashlib.sha256(b).hexdigest()==r['checksum'],r['id']
    dest=P/r['path'];dest.parent.mkdir(parents=True,exist_ok=True);dest.write_bytes(b)
    if not todo:break
 assert not todo,'Missing frozen members: '+repr(todo)
print('frozen files verified/restored; no replacement selected')
