"""Diagnostic upper bound for offline clustering projected onto whole lines."""
import sys
from pathlib import Path
import json
from score import active, assignment
import numpy as np


def project(name,rows,cuts):
    ref=json.loads(Path('fixtures/'+name+'.json').read_text())
    x=active(ref)
    hyp=active([(float(r[2]),float(r[3]),int(r[4])) for r in rows if r[0]=='seg' and r[1]==name])
    mapping={j:i for i,j in assignment(x.T@hyp)}
    counts=np.zeros((4,3),int)
    assigned=[[] for _ in counts]
    for _,n,a,b,g in cuts:
        if n!=name:continue
        sel=slice(round(int(a)/10),round(int(b)/10))
        c=x[sel].sum(0)
        y=hyp[sel]
        est=y.sum(0)
        pure=c.max()>=.90*max(1,c.sum())
        for i,threshold in enumerate([0,.35,.5,.65]):
            counts[i,0]+=1
            if float(g)<threshold or not est.size or est.max()<.975*max(1,est.sum()) or est.max()<.5*len(y):continue
            assigned[i].append((est.argmax(),not pure or mapping.get(est.argmax())!=c.argmax()))
    for i,pairs in enumerate(assigned):
        for speaker,error in pairs:
            if sum(s==speaker for s,_ in pairs)<2:continue
            counts[i,1]+=1
            counts[i,2]+=error
    return counts


cuts=[r.split() for r in Path(sys.argv[1]).read_text().splitlines() if r.startswith('cut')]
for path in sys.argv[2:]:
    rows=[r.split() for r in Path(path).read_text().splitlines()]
    assert rows[-1][0]=='VmHWM:'
    for name in ('f0','f1','ali','phone','near'):
        if any(r[1]==name for r in cuts):
            print(path,name,'eligible, accepted, errors at half agreement 0/.35/.5/.65',project(name,rows,cuts).tolist())
