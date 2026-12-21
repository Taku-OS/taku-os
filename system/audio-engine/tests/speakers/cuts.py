"""How often can one safely label a whole recorder line?"""
from pathlib import Path
from score import active
import sys,json
import numpy as np
rows=[line.split() for line in Path(sys.argv[1]).read_text().splitlines()]
for names in [('f0','f1'),('ali',),('phone',),('near',),('ali','f0','f1')]:
    data=[r for r in rows if len(r)>1 and r[1] in names]
    clips=[r for r in data if r[0]=='clip']
    if not clips:continue
    print(names,len(clips),'cuts, RTF',sum(int(r[3]) for r in clips)*16000/1e9/sum(int(r[2]) for r in clips))
    for gate,whole,half in [(.35,.55,.4),(.5,.65,.55),(.6,.7,.6),(.65,.75,.65)]:
        pos=neg=tp=fp=mixed=labelled=eligible=0
        for name in names:
            ref=json.loads(Path('fixtures/'+name+'.json').read_text())
            labels=sorted({r[2] for r in ref})
            x=active(ref)
            clusters=[]
            truth={}
            scores={}
            for r in data:
                if r[1]!=name:continue
                if r[0]=='pair':scores[r[2],r[3]]=float(r[4])
                if r[0]=='cut':
                    _,_,k,b,agreement=r
                    counts=x[round(int(k)/10):round(int(b)/10)].sum(0)
                    truth[k]=labels[counts.argmax()] if counts.max()>=.9*max(1,counts.sum()) else None
                    eligible+=1
                if r[0]=="owner":
                    _,_,at,s,w,h=r
                    hit=int(b)-int(k)<8000 and float(agreement)>=gate and float(w)>=whole and float(h)>=half
                    if truth[at]==s:pos+=1;tp+=hit
                    else:neg+=1;fp+=hit
            for r in data:
                if r[0]!='cut' or r[1]!=name or int(r[3])-int(r[2])>=8000 or float(r[4])<gate:continue
                at=r[2]
                best,idx=max([(min(scores[i,at] for i in c),j) for j,c in enumerate(clusters)],default=(-1,-1))
                if best>=whole:clusters[idx].append(at)
                else:clusters.append([at])
            for c in clusters:
                if len(c)<2:continue
                labelled+=len(c)
                mixed+=len(c)-max(sum(truth[i]==s for i in c) for s in labels)
        print(gate,whole,half,'owner',tp,pos,fp,neg,'cluster labelled/errors/eligible',labelled,mixed,eligible)
