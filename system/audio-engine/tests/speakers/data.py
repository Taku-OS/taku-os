"""Run in out/bench/speaker. All times in seconds except sample indices in .test."""
import io
import json
from pathlib import Path
import subprocess
import tarfile
import numpy as np
import pyarrow.parquet as pq
from praatio import textgrid
import soundfile as sf

R=16000
out=Path('fixtures')
out.mkdir(exist_ok=True)


def save(name,pcm,rows,bank=None):
    end=300*R
    assert len(pcm)>=end and pcm.ndim==1 and pcm.dtype==np.int16
    pcm[:end].tofile(out/(name+'.pcm'))
    rows=sorted((a,b,str(i)) for a,b,i in rows if b>a)
    turns=[(a,min(300,b),i) for a,b,i in rows if a<300]
    (out/(name+'.json')).write_text(json.dumps(turns))
    # Only the part beyond the evaluation window can contribute enrolment audio.
    # Remove overlap, keeping contiguous examples at least one second long.
    speakers=sorted({i for a,b,i in rows})
    mask=np.zeros(len(pcm)//160+1,dtype=int)
    for a,b,i in rows:
        mask[round(a*100):round(b*100)]+=1
    enrolled=[]
    for i in speakers:
        if bank is None:
            bits=[]
            for a,b,j in rows:
                if i!=j or a<301:continue
                start=round(a*100)
                solo=mask[start:round(b*100)]==1
                edges=np.flatnonzero(np.diff(np.r_[False,solo,False]))
                for u,v in edges.reshape(-1,2):
                    if v-u>=100:bits.append(pcm[(start+u)*160:(start+v)*160])
            if sum(map(len,bits))<60*R:continue
            voice=np.concatenate(bits)
        else:voice=bank[i]
        voice[:60*R].tofile(out/f'{name}-{i}.enroll')
        enrolled.append(i)
    with (out/(name+'.test')).open('w') as f:
        for a,b,i in turns:
            # Keep overlap as a separate stratum. Cap each probe at eight seconds.
            u,v=round(a*R),round(min(b,a+8)*R)
            if v-u<int(.32*R):continue
            group='overlap' if (mask[round(u/160):round(v/160)]>1).any() else 'solo'
            print(u,v,i,group,file=f)
    print(name,len(turns),speakers,enrolled)


def reads(n):
    with tarfile.open(f'S{n:04}.tgz','r|gz') as tar:
        for item in tar:
            if not item.name.endswith('.wav'):continue
            x,r=sf.read(io.BytesIO(tar.extractfile(item).read()),dtype='int16')
            assert r==R
            active=np.where(np.abs(x.astype(float))>max(100,np.max(np.abs(x.astype(float)))*.025))[0]
            if len(active):yield x[active[0]:active[-1]+1]


def phone(near=False):
    # A controlled narrowband two-person contrast. Separate utterances for enrolment.
    streams={str(i):reads(i) for i in (2,3)}
    bank={}
    for i,g in streams.items():
        parts=[]
        while sum(map(len,parts))<60*R:parts.append(next(g))
        bank[i]=np.concatenate(parts)
    parts=[]
    rows=[]
    s=0
    while s<300*R:
        i=str(2+len(rows)%2)
        piece=next(streams[i])
        rows.append((s/R,(s+len(piece))/R,i))
        parts.extend([piece,np.zeros(19200 if near else 4800,dtype='int16')])
        s+=len(piece)+(19200 if near else 4800)
    x=np.concatenate(parts)
    if near:return save('near',x,rows,bank)
    y=subprocess.check_output(['ffmpeg','-loglevel','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:',
        '-af','highpass=f=300,lowpass=f=3400,aresample=8000,aresample=16000','-f','s16le','pipe:'],input=x.tobytes())
    save('phone',np.frombuffer(y,dtype='int16'),rows,bank)


if __name__=='__main__':
    for i,f in enumerate(sorted(Path('..').glob('L_*.TextGrid'))):
        grid=textgrid.openTextgrid(str(f),includeEmptyIntervals=False)
        x,sr=sf.read(f.with_suffix('.flac'),dtype='int16')
        assert sr==R
        save(f'f{i}',x[:,0],[(a,b,str(j)) for j,t in enumerate(grid.tiers) for a,b,_ in t.entries])
    phone()
    phone(True)
    assert Path('ali.parquet').stat().st_size==524209966
    row=pq.read_table('ali.parquet').to_pylist()[0]
    x,sr=sf.read(io.BytesIO(row['audio']['bytes']),dtype='int16')
    print(row['audio']['path'],x.shape,sr)
    assert sr==R
    spk=sorted(set(row['speakers']))
    save('ali',x if x.ndim==1 else x[:,0],[(a,b,spk.index(i)) for a,b,i in zip(row['timestamps_start'],row['timestamps_end'],row['speakers'])])
