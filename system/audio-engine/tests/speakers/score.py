"""Score Pixel output locally. No embedding vectors leave the Android process."""
from pathlib import Path
from functools import lru_cache
import json
import re
import sys
import numpy as np


def active(rows):
    labels=sorted(set(r[2] for r in rows))
    x=np.zeros((30000,len(labels)),dtype=np.int32)
    for a,b,s in rows:
        x[max(0,round(a*100)):round(b*100),labels.index(s)]=1
    return x


def assignment(mat):
    # Maximum one-to-one speaker time, including a dummy for unmatched clusters.
    @lru_cache(None)
    def best(col,used):
        if col==mat.shape[1]:
            return 0,[]
        options=[best(col+1,used)]
        for i in range(mat.shape[0]):
            if used & (1<<i):continue
            val,pairs=best(col+1,used|(1<<i))
            options.append((val+mat[i,col],pairs+[(i,col)]))
        return max(options)
    return best(0,0)[1]


def diar(name,rows):
    ref=json.loads(Path('fixtures/'+name+'.json').read_text())
    r=active(ref)
    h=active(rows)
    match=np.zeros(len(r),dtype=int)
    for i,j in assignment(r.T@h):
        match+=r[:,i]*h[:,j]
    a,b=r.sum(1),h.sum(1)
    # DER denominator is reference speaker time, including overlap.
    m=np.stack([a,np.maximum(a-b,0),np.maximum(b-a,0),np.minimum(a,b)-match],axis=1)
    length=np.zeros(len(a))
    for u,v,_ in ref:
        length[round(u*100):round(v*100)]=v-u
    solo=a==1
    cuts=[np.ones(len(a),bool),solo,a>1,solo&(length<1),solo&(length>=1)&(length<3),solo&(length>=3)]
    print(name,'actual / inferred',r.shape[1],h.shape[1])
    return np.array([m[t].sum(0) for t in cuts])


def der(groups):
    for name in ('aishell','ali','phone','near','far'):
        target=['f0','f1'] if name=='aishell' else ['f0','f1','ali'] if name=='far' else [name]
        if not all(k in groups for k in target):continue
        x=sum(groups[k] for k in target)
        err=100*x[:,1:]/np.maximum(x[:,:1],1)
        print(name,'ref s',x[:,0]/100,'miss/fa/conf',err[0].round(2),'DER overall/solo/overlap/<1/1–3/3+',err.sum(1).round(2),
              'conf solo/overlap/<1/1–3/3+',err[1:,2].round(2))


def rates(trials,threshold):
    pos=[s for y,s in trials if y]
    neg=[s for y,s in trials if not y]
    t=sum(s>=threshold for s in pos)
    f=sum(s>=threshold for s in neg)
    if not pos or not neg:return (t,len(pos),f,len(neg))
    tar=t*100/len(pos)
    far=f*100/len(neg)
    return [t,len(pos),f,len(neg),*np.round([tar,far,(tar+100-far)/2],2).tolist()]


def verification(rows):
    for subset in ('aishell','ali','phone','near','far'):
        groups={'aishell':['f0','f1'],'ali':['ali'],'phone':['phone'],'near':['near'],'far':['ali','f0','f1']}[subset]
        for n in (10,30,60):
            trials=[(actual==speaker,float(score),group,int(samples)/16000) for _,name,duration,actual,speaker,group,samples,score in rows
                    if name in groups and int(duration)==n]
            if not trials:continue
            print(subset,n,'TP/P FP/N TAR FAR BA',rates([(y,s) for y,s,g,t in trials],.5))
            if n==60:
                for k in ['solo','overlap','<1','1-3','3+']:
                    filt=[(y,s) for y,s,g,t in trials if k==g or g=='solo' and
                          (k=='<1' and t<1 or k=='1-3' and 1<=t<3 or k=='3+' and t>=3)]
                    print('  ',k,rates(filt,.5))
                for threshold in [.3,.4,.6,.7]:
                    print('  ',threshold,rates([(y,s) for y,s,g,t in trials],threshold))


def score(p):
    rows=[s.split() for s in p.read_text().splitlines()]
    clips=[s for s in rows if s[0]=='clip']
    if not clips:return
    sec=sum(int(r[2]) for r in clips)/16000
    print(p.stem,'seconds',round(sec,1),'RTF',round(sum(int(r[3]) for r in clips)/1e9/sec,4),
          'peak MiB',next((round(int(r[1])/1024) for r in rows if r[0]=='VmHWM:'),'incomplete'))
    cost=p.with_suffix('.cost')
    if cost.exists():
        for field in ['temperature','Thermal Status','Charge counter']:
            vals=[int(t) for t in re.findall(r'^ *'+field+r': (\d+)',cost.read_text(),re.M)]
            if vals:print(field,vals[0],max(vals),vals[-1])
    trials=[r for r in rows if r[0]=='trial']
    if trials:
        verification(trials)
        print('enrollment 60 s mean cost',np.mean([int(s[2]) for s in rows if s[0]=='enroll'])/1e9)
    else:
        der({r[1]:diar(r[1],[(float(s[2]),float(s[3]),int(s[4])) for s in rows if s[0]=='seg' and s[1]==r[1]]) for r in clips})


if __name__=='__main__':
    for f in sys.argv[1:]:score(Path(f))
