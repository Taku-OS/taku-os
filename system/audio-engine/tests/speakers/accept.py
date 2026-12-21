"""Isolated Android SDK emulator only. Run after VoiceFixture against a fresh test journal."""
import json, os, re, shlex, subprocess

assert os.environ['ANDROID_SERIAL'].startswith('emulator-')
def shell(s):
    return subprocess.check_output(['adb','shell',s],text=True).strip()
assert 'Android SDK' in shell('getprop ro.product.model')
def call(method,args,fail=False):
    cmd='content call --uri content://org.agentos.suiji --method '+method+' --arg '+shlex.quote(json.dumps(args,separators=(',',':')))
    raw=shell(cmd)
    obj=json.loads(raw.split('result=',1)[1][:-2])
    assert obj['ok']!=fail, obj.get('code','unexpected success')
    return obj.get('result')

start=int(re.search(r'start=(\d+)',open('out/voice-fixture.log').read())[1])
def voice(action,at=start,fail=False,**opts):
    return call('speakers',dict(action=action,date=shell('date +%F'),start=at,**opts),fail)
call('sync',{})
assert not voice('status')['enabled']
raw=call('lines',dict(start=start))
assert len(raw)==18
ids=[r["id"] for r in raw]
voice('enrol',rawIds=ids[:6],fail=True)
voice('enrol',rawIds=ids[:1]*6,confirmSoloOwner=True,fail=True)
voice('enrol',rawIds=ids[:2],confirmSoloOwner=True,fail=True)
assert voice('enrol',rawIds=ids[:6],confirmSoloOwner=True)['enabled']
voice('analyse',fail=True)
rows=voice('analyse',confirm=True)['lines']
print('public AAC labels training / held out / other',*[sum(r['label']=='owner' for r in rows[i:i+6]) for i in [0,6,12]])
assert not any(r['label']=='owner' for r in rows[12:])
assert any(r['label']=='owner' for r in rows[6:12])
voice('cluster',fail=True)
grouped=voice('cluster',confirm=True)['lines']
assert all(r['label']=='owner' for r in grouped[6:12])
key=grouped[12]['label']
assert key.startswith('group-') and all(r['label']==key for r in grouped[12:])
voice('rename',label=key,name='Public')
assert voice('list')['lines'][17]['display']=='Public'
sides=voice('analyse',at=start+108000,confirm=True)['lines']
assert [x['label'] for x in sides]==['local','remote','unknown','remote']
voice('assign',rawId=ids[12],label='A')
voice('rename',label='A',name='Test')
assert voice('analyse',confirm=True)['lines'][12]['display']=='Test'
assert call('lines',dict(start=start))==raw
assert not voice('remove')['enabled']
voice('list',fail=True)
assert not voice('status')['enabled']
print('PASS enrolment, removal, route tags, manual rename, immutable raw')
