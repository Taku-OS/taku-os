"""Paid background-media probe. Run after listen.py, within the same budget."""
import hashlib
import io
import json
import subprocess
import wave
import listen as runner

sources = {'198-209-0000':'0473ba9613befa1026db5e254546f105aeffba8366b5468fc5e8d474d844ca1d',
           '3436-172162-0000':'780e482b52f2c8a500356babf60178ce005449cc171a8537eb3ef2961eb3e855'}
if __name__=='__main__':
    runner.spent=runner.known_cost()
    runner.OUT=runner.OUT.parent/'narration'
    runner.OUT.mkdir(exist_ok=True)
    runner.audio={}
    for name,digest in sources.items():
        source=(runner.OUT.parent/(name+'.ogg')).read_bytes()
        if hashlib.sha256(source).hexdigest()!=digest:
            raise ValueError('Wrong audiobook')
        pcm=subprocess.check_output(['ffmpeg','-loglevel','error','-i','pipe:','-ar','16000','-ac','1','-f','s16le','pipe:'],input=source)
        for i in range(len(pcm)//96000):
            f=io.BytesIO()
            with wave.open(f,'wb') as w:
                w.setparams((1,2,16000,0,'NONE',''))
                w.writeframes(pcm[i*96000:(i+1)*96000])
            runner.audio[name+str(i)]=f.getvalue()
    runner.key=runner.read_key()
    with runner.ThreadPoolExecutor(3) as pool:
        for model in runner.MODELS:
            list(pool.map(runner.run,[(model,'alone',k) for k in runner.audio]))
            answers=[json.loads(p.read_text())['answer'] or {} for p in runner.OUT.glob(model+'-*.json')]
            print(model,len(answers),[a.get('kind') for a in answers])
