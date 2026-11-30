"""Fetch versioned offline build inputs. Runtime has no network dependency."""
import hashlib
import json
import subprocess
import sys
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

work=Path(sys.argv[1]).resolve()
work.mkdir(parents=True,exist_ok=True)
site_ref='47350fcd2be81d395073c37d39315fd89e0129c3'
model_ref='869858a74cbb06219019c5f26a3ad5b8c0ff5627'
seda_ref='b5cf32ae4936968b284df3f1c4c79714af71e1fe'
tree=json.loads(urllib.request.urlopen('https://api.github.com/repos/simgereklam/kentseldonusum/git/trees/'+site_ref+'?recursive=1').read())['tree']
tasks=[]
for row in tree:
    path=row['path']
    if row['type']!='blob': continue
    media='/' not in path and path.endswith(('.jpg','.webp','.png')) and path!='tasarim-onizleme.png'
    page='/' not in path and path.endswith('.html') and not path.startswith(('yandex','yakut'))
    if media or page or path.startswith('yakut-sesler/') or path in ('script.js','style.css','yakut_v10.glb','yakut-site-voice.js','kentsel-donusum.mp4'):
        tasks.append((work/'site'/path,'https://raw.githubusercontent.com/simgereklam/kentseldonusum/'+site_ref+'/'+path,row['sha']))
for folder,repo,ref,files in [
    ('model','ibrahimAlbyrk/potion-multilingual-128M-en-tr-int8',model_ref,['tokenizer.json','README.md','model.safetensors']),
    ('assets/seda','atasoglu/seda-v0.1',seda_ref,['encoder.int8.onnx','decoder.onnx','joiner.int8.onnx','tokens.txt','README.md'])]:
    for name in files: tasks.append((work/folder/name,f'https://huggingface.co/{repo}/resolve/{ref}/{name}',None))
tasks.extend([(work/'sherpa.aar','https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar','4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50'),
              (work/'three.tgz','https://registry.npmjs.org/three/-/three-0.164.1.tgz',None),
              (work/'kotlin.jar','https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/1.9.24/kotlin-stdlib-1.9.24.jar',None)])
def download(item):
    path,url,digest=item
    path.parent.mkdir(parents=True,exist_ok=True)
    subprocess.run(['curl','-fsSL','--retry','3',url,'-o',str(path)],check=True)
    if digest:
        data=path.read_bytes()
        actual=hashlib.sha256(data).hexdigest() if len(digest)==64 else hashlib.sha1(b'blob '+str(len(data)).encode()+b'\0'+data).hexdigest()
        if digest!=actual: raise ValueError('Checksum mismatch: '+str(path))
with ThreadPoolExecutor(8) as pool: list(pool.map(download,tasks))
