"""Use only a fresh, explicitly selected Android emulator with no Taku account.
Tests the DUMP-gated receiver, local WebView, selection and isolation. Never logs in."""
from pathlib import Path
import argparse
import hashlib
import json
import re
import secrets
import socket
import struct
import subprocess
import tempfile
import time

parser = argparse.ArgumentParser()
parser.add_argument('--serial', required=True)
parser.add_argument('--repeat-isolated', action='store_true')
parser.add_argument('--port', default=5037, type=int)
options = parser.parse_args()
if not re.fullmatch(r'emulator-[0-9]+', options.serial):
    raise SystemExit('Use an isolated emulator serial')
base = ['adb', '-P', str(options.port), '-s', options.serial]
app = 'ai.taku.lab.claw'
host = 'content://' + app + '.works'
package = Path(__file__).resolve().parents[2]/'package'


def adb(*args):
    return subprocess.check_output(base + list(args), text=True, timeout=25).strip()


def shell(*args):
    return adb('shell', *args)


def call(method, arg=None):
    return shell('content', 'call', '--uri', host, '--method', method,
                 *(['--arg', arg] if arg else []))


def until(check, why, limit=25):
    stop = time.monotonic() + limit
    while time.monotonic() < stop:
        if check():
            return
        time.sleep(.45)
    raise TimeoutError(why)


def summary():
    output = call('list')
    if 'works=' not in output:
        raise RuntimeError('No account collection')
    return json.JSONDecoder().raw_decode(output.split('works=', 1)[1])[0]


def ready():
    return shell('logcat', '-d', '-s', 'ClawLab:I').count('preview game ready')


def import_work(owner, file, reject=False):
    data = file.read_bytes()
    nonce = secrets.token_hex(32)
    digest = hashlib.sha256(data).hexdigest()
    prior = ready()
    with socket.socket() as listener:
        listener.settimeout(20)
        listener.bind(('127.0.0.1', 0))
        listener.listen(1)
        port = adb('reverse', 'tcp:0', 'tcp:'+str(listener.getsockname()[1]))
        try:
            shell('am', 'start', '-a', app + '.IMPORT', '-n', app + '/.ImportActivity',
                  '--es', 'owner', owner, '--es', 'channel', nonce, '--es', 'sha256', digest,
                  '--ei', 'port', port)
            client, _ = listener.accept()
            with client:
                client.settimeout(12)
                channel = client.makefile('rb')
                assert channel.read(64) == nonce.encode()
                if reject:
                    data = b'!' + data[1:]
                client.sendall(struct.pack('>I', len(data)) + data)
                assert channel.read(1) == (b'' if reject else b'\x01')
                channel.close()
        finally:
            adb('reverse', '--remove', 'tcp:' + port)
    if not reject:
        until(lambda: ready() > prior, 'WebView did not enter playable state')
    return digest


if shell('getprop', 'ro.kernel.qemu') != '1':
    raise SystemExit('Expected emulator')
if not options.repeat_isolated and 'account_required' not in call('list'):
    raise SystemExit('Use a fresh emulator app without any existing works')
if shell('pm', 'list', 'packages', 'org.agentos.assistant').strip():
    raise SystemExit('This test targets the legacy host on an isolated stock image only')
with tempfile.TemporaryDirectory() as temp:
    root = Path(temp)
    subprocess.run(['node', 'test/fixture.mjs', temp], cwd=package, check=True)
    owner_a, owner_b = secrets.token_hex(32), secrets.token_hex(32)
    a = import_work(owner_a, root/'one/game.html')
    b = import_work(owner_a, root/'eight/game.html')
    assert {r['sha256'] for r in summary()} == {a, b}
    assert all(not row.get('lastPublishedUrl') for row in summary())
    prior = ready()
    assert 'opened' in call('open', a)
    until(lambda: ready() > prior, 'Agent could not select existing preview')
    assert next(r['sha256'] for r in summary() if r['selected']) == a
    print('PASS one and eight toy previews, two local works, Agent selection')
    import_work(owner_b, root/'eight/game.html', reject=True)
    assert len(summary()) == 2
    import_work(owner_b, root/'eight/game.html')
    assert len(summary()) == 1
    assert 'work_missing' in call('open', a)
    import_work(owner_a, root/'one/game.html')
    assert len(summary()) == 2
    print('PASS corrupt import rejected, separate accounts, repeated import, no publication')
