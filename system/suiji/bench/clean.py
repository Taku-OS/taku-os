"""Only submit the pinned public X-ASR outputs, never journal files or references."""
import hashlib
import time
import json
from pathlib import Path
import concurrent.futures
import urllib.request
from compare import NoRedirect, read_key

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT.parent/'audio-engine/out/bench'
OUT = ROOT/'out/public-clean-v1'
RULES = (ROOT/'src/Cleaning.kt').read_text().split('const val RULES = """')[1].split('"""')[0]


def public_drafts():
    # Ignore device timings, but pin every public ID and hypothesis before sending.
    rows={p[1]:p[6] for row in (DATA/'x.tsv').read_text().splitlines() if (p:=row.split('\t'))[0]=='clip'}
    if hashlib.sha256(json.dumps(rows,sort_keys=True).encode()).hexdigest()!='f46a532eb6fee38a945419c21cf6abf4ee40bdc459abde7393a4d0c381e65b25':
        raise ValueError('Expected the pinned Pixel public fixture outputs')
    return rows


def batches():
    rows = public_drafts()
    for group in ['a0','a1','b']:
        keys = sorted(k for k in rows if k.endswith(group) and rows[k].strip())
        for i in range(0,len(keys),16):
            ids = keys[i:i+16]
            yield ids,[rows[k] for k in ids]


def run(batch):
    ids, texts = batch
    path = OUT/(ids[0]+'.json')
    if path.exists():
        return
    payload = dict(model='google/gemini-helium',temperature=0.2,max_tokens=4096,stream=False,
                   provider={'order':['Google AI Studio'],'allow_fallbacks':False,'data_collection':'deny'},
                   reasoning={'effort':'minimal'}, messages=[dict(role='system',content=RULES),
                   dict(role='user',content=json.dumps(texts,ensure_ascii=False,separators=(',',':')))])
    req = urllib.request.Request('https://openrouter.ai/api/v1/chat/completions',json.dumps(payload).encode(),
                                  {'Authorization':'Bearer '+read_key(),'Content-Type':'application/json'})
    start=time.monotonic()
    try:
        with urllib.request.build_opener(NoRedirect).open(req,timeout=25) as res:
            data=json.load(res)
        choice=data['choices'][0]
        assert choice['finish_reason']=='stop'
        edits=json.loads(choice['message']['content'])
        assert isinstance(edits,dict)
        path.write_text(json.dumps(dict(seconds=time.monotonic()-start,ids=ids,edits=edits,cost=data['usage']['cost'])))
        print(ids[0],len(edits),flush=True)
    except Exception as exc:
        print(ids[0],type(exc).__name__,getattr(exc,'code',None),flush=True)


if __name__=='__main__':
    OUT.mkdir(parents=True,exist_ok=True)
    with concurrent.futures.ThreadPoolExecutor(3) as pool:
        list(pool.map(run,batches()))
