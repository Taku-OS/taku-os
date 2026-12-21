"""Score decoded public X-ASR text and cached cloud responses without network access."""
from collections import Counter
import json
import re
import statistics
import sys
from listen import DATA, MODELS, OUT
from clean import OUT as TEXT
sys.path.insert(0,str(DATA.parents[1]/'tests/asr'))
from score import tokens, edits

refs=json.loads((DATA/'refs.json').read_text())
drafts={p[1]:p[6] for row in (DATA/'x.tsv').read_text().splitlines() if (p:=row.split('\t'))[0]=='clip'}
cases=[]


def report(name,lines,raw=drafts):
    scores=[]
    for group in ['a','b']:
        keys=[k for k in refs if k[3]==group]
        err=total=new=gross=punct=novel=0
        for k in keys:
            hyp=lines.get(k,'')
            ref=refs[k]['label']
            a,b=[tokens(t,group=='b') for t in [ref,hyp]]
            err+=edits(a,b)
            total+=len(a)
            if re.search('[.?!，。！？,]',hyp): punct+=1
            words=tokens(hyp,True)
            absent=set(words)-set(tokens(ref,True))
            novel+=bool(absent)
            extra=absent-set(tokens(raw[k],True))
            new+=bool(extra)
            gross+=len(words)>=4 and sum(w in extra for w in words)>=len(words)*.6
        scores.append([round(err/total*100,2),punct,novel,new,gross])
    print(name,len(lines),scores)


def gated(name,lines,conf):
    out=dict(drafts)
    for k,text in lines.items():
        record=dict(k=k,raw=drafts[k],candidate=text,duration=refs[k]['samples']//16,
                    confidence=conf.get(k),name=name)
        cases.append(record)
        if (name,k) in passed:
            out[k]=text
    accepted=[k for k in refs if (name,k) in passed]
    share=sum(refs[k]['samples'] for k in accepted)/sum(r['samples'] for r in refs.values())
    print('passed',len(accepted),'changed',sum(out[k]!=drafts[k] for k in refs),'duration %',round(100*share,2))
    report('accepted-'+name,out)


if __name__=='__main__':
    path=OUT.parent/'accepted.tsv'
    passed=set(tuple(l.split('\t')) for l in path.read_text().splitlines()) if path.exists() else set()
    report('raw',drafts,{k:'' for k in refs})
    cleaned=dict(drafts)
    cost=0
    for f in TEXT.glob('*.json'):
        d=json.loads(f.read_text())
        cost+=d['cost']
        for i,k in enumerate(d['ids']):
            cleaned[k]=d['edits'].get(str(i),drafts[k])
    print('text cost',cost,'hour',cost*3600/(sum(r['samples'] for r in refs.values())/16000))
    sensitive={p[1]:p[6] for row in (DATA/'sensitive.tsv').read_text().splitlines()
               if (p:=row.split('\t'))[0]=='clip' and p[1] in refs} if (DATA/'sensitive.tsv').exists() else {}
    if sensitive: report('local-v7',sensitive)
    report('text',cleaned)
    gated('text',cleaned,{})
    for model in MODELS:
        for mode in ['alone','hint']:
            name=model+'-'+mode
            lines={}
            conf={}
            latency=[]
            categories=Counter()
            price=seconds=controls=returns=invalid=media=0
            for f in OUT.glob(name+'-*.json'):
                k=f.stem[len(name)+1:]
                d=json.loads(f.read_text())
                a=d['answer']
                if k not in refs:
                    group=k[:-1]
                    categories[(group,'yes' if a and a['text'].strip() else 'empty' if a else 'invalid')]+=1
                    controls+=1
                    if a and a['text'].strip(): returns+=1
                    if not a: invalid+=1
                    continue
                latency.append(d['seconds'])
                price+=d['cost']
                seconds+=refs[k]['samples']/16000
                if not a: continue
                lines[k]=a['text']
                conf[k]=a.get('confidence',0) if a.get('kind')=='live' else 0
                media+=int(a.get('kind')=='media')
            if latency:
                print(sorted(categories.items()))
                print('coverage',len(latency),'controls',controls,returns,invalid,'media',media,
                      'hour',round(price*3600/seconds,4),'p50',round(statistics.median(latency),2),
                      'p95',round(sorted(latency)[int(.95*len(latency))],2))
                report(name,lines)
                gated(name,lines,conf)
    (OUT.parent/'cases.json').write_text(json.dumps(cases))
    if (DATA/'vad.tsv').exists():
        vad=[row.split('\t') for row in (DATA/'vad.tsv').read_text().splitlines()]
        for t in sorted(set(p[1] for p in vad)):
            for group in ('a','b','controls'):
                rows=[p for p in vad if p[1]==t and (p[0][3] if p[0] in refs else 'controls')==group]
                print('vad',t,group,'zero',sum(int(p[3])==0 for p in rows),'retained %',
                      round(100*sum(int(p[3]) for p in rows)/sum(int(p[2]) for p in rows),2))
    print('billed responses',cost+sum(json.loads(f.read_text())['cost'] for f in OUT.glob('*.json')))
