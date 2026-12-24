#!/usr/bin/env python3
"""scripts/test-jev-magpie-live.py leaves a device alone when it could not put Jev's binding back."""
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPT = 'scripts/test-jev-magpie-live.py'
JEV = 'openrouter/typesafe/jev-latest'

# Answers what the script reads from the device; anything else is recorded as a write and fails.
FAKE_ADB = '''#!%s
import json, os, pathlib, shlex, sys
state = json.loads(os.environ['FAKE_DEVICE'])
words = sys.argv[3:]
if words[0] == 'shell':
    words = ['shell'] + shlex.split(words[1])
text = ' '.join(words)
def answer(value):
    print(value)
    sys.exit()
def result(value):
    answer('Bundle[{result=' + json.dumps({'ok': True, 'result': value}) + '}]')
reads = {
    'emu avd name': 'Taku_ImageIntegration_20261010',
    'emu avd status': 'virtual device is running',
    'shell id -u': '0',
    'shell settings --user 0 get secure assist_screenshot_enabled': '1',
    'shell cat /proc/uptime': '100.00 50.00',
}
if text in reads:
    answer(reads[text])
if 'resolve-activity' in words:
    answer('org.agentos.agent/.MainActivity')
if 'NativeSocketProbe' in text and json.loads(words[-1]).get('method') == 'account/read':
    answer(json.dumps({'account': {}}))
if words[1:3] == ['sh', '-c'] and ('usage.jsonl' in text or 'echo pending' in text):
    answer('')
if words[1:3] == ['content', 'call']:
    method, params = words[words.index('--method') + 1], json.loads(words[words.index('--arg') + 1])
    if method == 'readSystemAi':
        result({'groups': state['groups']})
    if params.get('operation') == 'readConnection':
        result({'mode': 'openai', 'model': ''})
    if params.get('operation') == 'readJev':
        result(state['jev'])
with pathlib.Path(os.environ['FAKE_WRITES']).open('a') as writes:
    writes.write(text + '\\n')
sys.exit(1)
''' % sys.executable


class JevMagpieLiveTest(unittest.TestCase):
    def run_script(self, enabled, selected, groups=('mine',), *arguments):
        """The script's exit code and errors, and the writes it tried."""
        with tempfile.TemporaryDirectory() as folder:
            root = pathlib.Path(folder)
            (root / 'scripts').mkdir()
            shutil.copy(ROOT / SCRIPT, root / SCRIPT)
            adb = root / 'adb'
            adb.write_text(FAKE_ADB)
            adb.chmod(0o755)
            device = {
                'groups': [{'id': group, 'members': [JEV]} for group in groups],
                'jev': {'enabled': enabled, 'selected': selected,
                        'models': [{'id': 'group/' + group, 'imageInput': True} for group in groups]},
            }
            writes = root / 'writes'
            environment = {**os.environ, 'ADB': str(adb), 'FAKE_DEVICE': json.dumps(device), 'FAKE_WRITES': str(writes)}
            done = subprocess.run([sys.executable, '-B', str(root / SCRIPT), '--serial', 'fake', '--allow-live-model-calls', *arguments],
                                  env=environment, capture_output=True, text=True, timeout=60)
            return done.returncode, done.stderr, writes.read_text().splitlines() if writes.exists() else []

    def assert_refused(self, reason, *state):
        code, errors, writes = self.run_script(*state)
        self.assertNotEqual(code, 0)
        self.assertIn(reason, errors)
        self.assertEqual(writes, [])

    def test_refuses_jev_on_without_a_group(self):
        self.assert_refused('Jev is on without a model group', True, '')

    def test_refuses_a_group_that_is_gone(self):
        self.assert_refused('The current Jev group no longer exists', True, 'group/gone')
        self.assert_refused('The current Jev group no longer exists', False, 'group/gone')

    def test_refuses_without_an_image_capable_group(self):
        self.assert_refused('No image-capable Jev group', False, '', ())
        self.assert_refused('Choose a configured image-capable Jev group', True, 'group/mine', ('mine',), '--model', 'other/model')

    def test_goes_on_from_a_state_it_can_restore(self):
        for state in [(False, ''), (True, 'group/mine'), (True, 'group/mine', ('mine', 'other'), '--model', 'group/other')]:
            _, errors, writes = self.run_script(*state)
            self.assertTrue(writes and writes[0].startswith('shell mkdir -p /data/local/tmp/taku-jev-live-'), errors)


if __name__ == '__main__':
    unittest.main()
