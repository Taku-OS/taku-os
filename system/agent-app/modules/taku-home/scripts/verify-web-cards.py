#!/usr/bin/env python3
"""Exercise the real web card surface and Agent paths on an isolated emulator with no model calls."""
import argparse
import json
import shlex
import subprocess
import time
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--serial', required=True)
parser.add_argument('--adb', default='adb')
parser.add_argument('--output', type=Path, required=True)
args = parser.parse_args()
if not args.serial.startswith('emulator-'):
    parser.error('Use an isolated emulator')
device = [args.adb, '-s', args.serial]
args.output.mkdir(parents=True, exist_ok=True)


def call(method, *, expected=None, **params):
    command = ['content', 'call', '--uri', 'content://org.agentos.agent.home-feed',
               '--method', 'feed/' + method, '--arg', json.dumps(params)]
    raw = subprocess.check_output(device + ['shell', shlex.join(command)], timeout=30, text=True)
    answer = json.JSONDecoder().raw_decode(raw[raw.index('{"'):])[0]
    if expected:
        assert answer.get('code') == expected, answer
        return
    assert answer['ok'], answer
    return answer['result']


def capture(name):
    with (args.output / (name + '.png')).open('wb') as output:
        subprocess.run(device + ['exec-out', 'screencap', '-p'], stdout=output, check=True, timeout=10)


doc = dict(format='taku-web-1', title='Replay check', needs={}, unmet=[], initial={'n': 0, 'note': ''},
           html='<h2>Replay check</h2><output id="result">0</output>'
                '<button name="up" type="button">Add</button><input name="note">',
           css='output{font-size:56px;display:block} button,input{height:48px}',
           actions={'up': dict(label='Add', capability='script', args={})}, regions={})
script = """export default async function attach(taku) {
  const output = document.getElementById('result')
  output.textContent = (await taku.state.get()).values.n
  taku.actions.on('up', async () => {
    const {values,version} = await taku.state.get()
    await taku.state.set({n:values.n+1},version)
    output.textContent = values.n+1
  })
}"""
previous = call('webMode')['enabled']
card = None
try:
    call('webMode', enabled=True)
    call('review', skeleton={**doc, 'html': '<script>throw Error()</script>'}, expected='INVALID_CARD')
    created = call('skeleton', skeleton=doc, placement='page', open=True)
    card = created['id']
    call('input', id=card, values={'note': 'keep'})
    for event in ['one', 'one', 'two']:
        call('action', id=card, actionId='up', requestId=event)
    capture('pending')
    call('hydrate', id=card, base=created['revision'], script=script)
    for _ in range(15):
        item = call('get', id=card)
        if not item.get('pending'):
            break
        time.sleep(.15)
    assert item['state'] == {'note': 'keep', 'n': 2}, item
    capture('attached')
    call('panel', verb='place', id=card, placement='feed')
    call('panel', verb='remove', id=card)
    assert call('get', id=card)['removed']
    call('panel', verb='undo', id=card)
    item = call('get', id=card)
    assert item['placement'] == 'feed' and not item['removed'] and item['state']['n'] == 2
    print('PASS web cards')
finally:
    if card:
        call('remove', id=card)
    call('webMode', enabled=previous)
