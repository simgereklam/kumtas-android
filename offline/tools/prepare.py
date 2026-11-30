"""Prepare Android assets from a pinned website checkout, model snapshot and Three.js package."""
import argparse
import json
import re
import shutil
import struct
from pathlib import Path
from PIL import Image

p = argparse.ArgumentParser()
for name in ('site','model','three','output'):
    p.add_argument(name, type=Path)
a=p.parse_args()
out=a.output
out.mkdir(exist_ok=True,parents=True)
voices=json.loads(a.site.joinpath('yakut-site-voice.js').read_text().split('Object.freeze(',1)[1].split(');',1)[0])
records=json.loads((a.site/'yakut-sesler/manifest.json').read_text())
keys={k:records[v] for k,v in voices.items() if v in records}
def recording(key,prefix):
    keys[key]=next(v for t,v in records.items() if t.startswith(prefix))
recording('kurumsal','2004 yılında')
recording('kentsel-donusum','Binanızı yıkmadan')
recording('tesekkur','Rica ederim, ne demek')
recording('nasilsin','İyiyim, teşekkür')
recording('selam','Merhaba, sizi dinliyorum')
for path in sorted(a.site.glob('*.html')):
    if path.stem not in keys: continue
    html=path.read_text()
    html=re.sub(r'<(?:meta name="yakut-chat-endpoint"|link rel="preconnect")[^>]*>', '',html)
    html=re.sub(r'<script[^>]*src="yakut-(site-voice|v9)\.js[^"]*"[^>]*></script>','',html)
    html=re.sub(r'<iframe\s[^>]*src="(https://www.google.com/maps[^"]+)"[^>]*>\s*</iframe>',
                lambda m:'<a style="display:block;padding:1rem" href="'+m[1].replace('&output=embed','')+'">Haritada aç</a>',html)
    html=re.sub(r'<img\b[^>]*src="tamam\.[78]\.jpg"[^>]*>', '',html)
    html=re.sub(r"url\(['\"]?tamam\.[78]\.jpg['\"]?\)",'none',html)
    if '</body>' not in html:
        # Two upstream district pages end inside the shared footer.
        footer=(a.site/'bagcilar-kentsel-donusum.html').read_text().split('<footer',1)[1].split('</footer>',1)[0]
        html=html.split('<footer',1)[0]+'<footer'+footer+'</footer><script src="script.js"></script></body></html>'
    html=html.replace('</body>','<script defer src="data.js"></script><script defer src="assistant.js"></script><script type="module" src="avatar.js"></script></body>')
    (out/path.name).write_text(html)
    title=voices.get(path.stem,'').split(' sayfasındayız.')[0]
    if path.stem in ('kurumsal','kentsel-donusum','index'):
        title={'kurumsal':'Kurumsal','kentsel-donusum':'Kentsel Dönüşüm','index':'Ana sayfadayız.'}[path.stem]
    for t,v in records.items():
        if t.lower()==(title+' sayfasındayız.').lower() or (path.stem=='index' and t=='Ana sayfadayız.'):
            keys['nav-'+path.stem]=v
(out/'audio').mkdir(exist_ok=True)
for name in set(keys.values()): shutil.copyfile(a.site/'yakut-sesler'/name,out/'audio'/name)
for html in out.glob('*.html'):
    html.write_text(re.sub(r'yakut-sesler/([0-9a-f]+\.mp3)',r'audio/\1',html.read_text()))
for name in ('style.css','script.js','yakut_v10.glb'):
    shutil.copyfile(a.site/name,out/name)
content=' '.join(x.read_text() for ext in ('*.html','*.css','script.js') for x in out.glob(ext))
for path in a.site.iterdir():
    if path.suffix.lower() not in ('.png','.webp','.jpg') or path.name not in content: continue
    image=Image.open(path)
    image.thumbnail((960,960))
    name=path.stem+'.webp'
    image.save(out/name,'WEBP',quality=75)
    for doc in [*out.glob('*.html'),out/'script.js',out/'style.css']:
        text=doc.read_text()
        if path.name in text: doc.write_text(text.replace(path.name,name))
if (a.site/'kentsel-donusum.mp4').exists():
    import subprocess
    subprocess.run(['ffmpeg','-loglevel','error','-y','-i',str(a.site/'kentsel-donusum.mp4'),'-vf','scale=480:-2','-an','-vcodec','libx264','-threads','2','-crf','31','-movflags','faststart',str(out/'kentsel-donusum.mp4')],check=True)
vendor=out/'three';vendor.mkdir(exist_ok=True)
shutil.copyfile(a.three/'build/three.module.min.js',vendor/'three.js')
shutil.copyfile(a.three/'LICENSE',vendor/'LICENSE')
for name in ('loaders/GLTFLoader.js','utils/BufferGeometryUtils.js'):
    text=(a.three/'examples/jsm'/name).read_text()
    (vendor/Path(name).name).write_text(text.replace("'three'","'./three.js'").replace("'../utils/BufferGeometryUtils.js'","'./BufferGeometryUtils.js'"))

# Keep Turkish subwords and frequently used Latin pieces. Export the original
# per-row quantization scales and Unigram scores alongside the embedding rows.
vocab=json.loads((a.model/'tokenizer.json').read_text())['model']['vocab']
ids=[i for i,(s,_) in enumerate(vocab) if re.fullmatch('[▁a-zA-ZçğıöşüÇĞİÖŞÜâîû0-9]+',s)]
ids.sort(key=lambda i:(not bool(re.search('[çğıöşüÇĞİÖŞÜ]',vocab[i][0])), -vocab[i][1]))
selected=set(ids[:12000])|set(sorted(ids,key=lambda i:-vocab[i][1])[:18000])
selected.update(i for i in ids if len(vocab[i][0])==1)
model=(a.model/'model.safetensors').read_bytes()
size=int.from_bytes(model[:8],'little')
meta=json.loads(model[8:8+size])
offset=8+size
emb=offset+meta['embeddings']['data_offsets'][0]
scales=offset+meta['weights']['data_offsets'][0]
tokens=[]
with (out/'vectors.bin').open('wb') as dest:
    for i in sorted(selected):
        s,score=vocab[i]
        scale=struct.unpack_from('<f',model,scales+4*i)[0]
        tokens.append([s,round(score,5),float(format(scale,'.6g'))])
        dest.write(model[emb+i*256:emb+(i+1)*256])
(out/'vocab.json').write_text(json.dumps(tokens,ensure_ascii=False,separators=(',',':')))
shutil.copyfile(a.model/'README.md',out/'model-attribution.md')
(out/'data.js').write_text('window.yakutRecordings='+json.dumps(keys,ensure_ascii=False)+';')
