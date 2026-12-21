"""Paid manual evaluation. Only the hash-pinned public fixtures can be uploaded."""
import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import io
import json
import random
import subprocess
import sys
import threading
import time
import urllib.request
import wave
from clean import ROOT, DATA, NoRedirect, read_key, public_drafts

OUT = ROOT/'out/public-audio-v1'
MODELS = ['helium','3.1-flash-lite','4-carbon']
RULES = (ROOT/'src/AudioCorrection.kt').read_text().split('const val RULES = """')[1].split('"""')[0]
lock = threading.Lock()
RESERVE=.012


def known_cost():
    # Include a cushion for separate text tests and preserve ambiguous charges
    # across restarts. Use only one runner per cache.
    total=.25
    for root in (OUT.parent/'public-audio-v1',OUT.parent/'narration'):
        total+=sum(float(json.loads(p.read_text())['cost']) for p in root.glob('*.json'))
        total+=RESERVE*sum(1 for _ in root.glob('*.reservation'))
    return total


def fixtures():
    files = sorted((DATA/'data').glob('*.wav'))
    drafts = public_drafts()
    audio = {p.stem:p.read_bytes() for p in files}
    if hashlib.sha256(b''.join(audio.values())).hexdigest()!='e78d6d0c2f30d34f28cc30cc418c68cad7e3c7aed79c17e09e3556ccfc7afcd0':
        raise ValueError('Wrong clips')
    music = (OUT/'Kevin_MacLeod_-_Vibe_Ace.ogg').read_bytes()
    if hashlib.sha256(music).hexdigest()!='6c23aed3dd5aa57f2b1652ecab68d15d9b82ad257f54e639eb2880ca09bc118a':
        raise ValueError('Wrong instrumental')
    pcm = subprocess.check_output(['ffmpeg','-loglevel','error','-i','pipe:','-ac','1','-ar','16000','-f','s16le','pipe:'],input=music)
    rng = random.Random(179)
    for i in range(10):
        n=16000*(2+i%5)
        for group,buf in [('music',pcm[i*160000:i*160000+160000]),('silence',bytes(n*2)),
                          ('noise',b''.join(int(rng.gauss(0,100+i*90)).to_bytes(2,'little',signed=True) for _ in range(n)))]:
            f=io.BytesIO()
            with wave.open(f,'wb') as w:
                w.setparams((1,2,16000,0,'NONE',''))
                w.writeframes(buf)
            name=f'{group}{i}'
            audio[name]=f.getvalue()
            drafts[name]='今天我们讨论一下计划。' if i%2==0 else 'Thank you for watching.'
    return audio,drafts


def run(task):
    global spent
    model,mode,k=task
    path=OUT/f'{model}-{mode}-{k}.json'
    if path.exists():
        return
    reserve=RESERVE
    with lock:
        if spent+reserve>7.75:
            return
        marker=OUT/f'{model}-{mode}-{k}-{time.time_ns()}.reservation'
        marker.touch(exist_ok=False)
        spent+=reserve
    content=[dict(type='input_audio',input_audio=dict(format='wav',data=base64.b64encode(audio[k]).decode()))]
    if mode=='hint':
        content.append(dict(type='text',text='草稿：'+drafts[k]))
    payload=dict(model='google/gemini-'+model,temperature=0,max_tokens=384,stream=False,
                 reasoning={'effort':'minimal'},response_format={'type':'json_object'},
                 provider={'order':['Google AI Studio'],'allow_fallbacks':False,'data_collection':'deny'},
                 messages=[dict(role='system',content=RULES),dict(role='user',content=content)])
    req=urllib.request.Request('https://openrouter.ai/api/v1/chat/completions',json.dumps(payload).encode(),
                               {'Authorization':'Bearer '+key,'Content-Type':'application/json'})
    t=time.monotonic()
    try:
        with urllib.request.build_opener(NoRedirect).open(req,timeout=45) as res:
            data=json.load(res)
        price=float(data['usage']['cost'])
        choice=data['choices'][0]
        try:
            answer=json.loads(choice['message']['content'])
            assert isinstance(answer,dict) and isinstance(answer['text'],str) and choice['finish_reason']=='stop'
        except Exception:
            answer=None
        path.write_text(json.dumps(dict(cost=price,seconds=time.monotonic()-t,answer=answer)))
        with lock:
            marker.unlink()
            spent+=price-reserve
    except Exception as exc:
        print(model,mode,k,type(exc).__name__,getattr(exc,'code',None),flush=True)
        if getattr(exc,'code',None) in (400,401,402,403,404,429):
            with lock:
                marker.unlink()
                spent-=reserve


if __name__=='__main__':
    audio,drafts=fixtures()
    if 'controls' in sys.argv:
        target=OUT.parent/'controls'
        target.mkdir(exist_ok=True)
        for name,data in audio.items():
            if not name[0].isdigit():
                (target/(name+'.wav')).write_bytes(data)
        sys.exit(0)
    key=read_key()
    spent=known_cost()
    with ThreadPoolExecutor(8) as pool:
        for model in MODELS:
            ids=[k for k in audio if not k[0].isdigit()]+sorted(k for k in audio if k[0].isdigit())
            for offset in range(0,len(ids),100):
                block=ids[offset:offset+(20 if "pilot" in sys.argv else 100)]
                list(pool.map(run,[(model,mode,k) for k in block for mode in ['alone','hint']]))
                print(model,offset,round(spent,4),flush=True)
                if 'pilot' in sys.argv or spent>7.65 or not any(OUT.glob(model+'-alone-*.json')):
                    break
