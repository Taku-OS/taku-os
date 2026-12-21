"""Host-only checks for registration, device compatibility and the launcher policy."""
import json
import os
from pathlib import Path
import shlex
import subprocess
import unittest
from unittest.mock import Mock

import install


class FakeBroker:
    def __init__(self):
        self.methods = []
        self.profile = None
        self.account = {'connectionMode': 'magpie', 'magpieModel': '', 'updatedAt': 0}

    def require_root_broker(self):
        pass

    def shell(self, script):
        args = shlex.split(script)
        method = args[args.index('--method') + 1].removeprefix('runtime/')
        params = json.loads(args[args.index('--arg') + 1])
        self.methods.append(method)
        if method == 'list':
            result = {'active': 'codex', 'runtimes': [self.profile] if self.profile else []}
        elif method == 'configure':
            self.profile = result = params
        elif method == 'read':
            result = self.profile
        elif method == 'account/read':
            result = self.account
        elif method == 'account/save':
            self.account = result = params
        elif method == 'test':
            result = {'ok': True, 'version': install.LOCK['version']}
        else:
            raise AssertionError(method)
        return 'Bundle[{result=' + json.dumps({'ok': True, 'result': result}) + '}]'


class AdapterTest(unittest.TestCase):
    def test_registration_preserves_default_and_is_repeatable(self):
        broker = FakeBroker()
        install.register(broker)
        self.assertEqual(broker.account['magpieModel'], 'group/route-assistant')
        self.assertEqual(broker.profile, install.PROFILE)
        install.register(broker)
        self.assertEqual(broker.methods.count('configure'), 1)
        self.assertEqual(broker.methods.count('account/save'), 1)
        self.assertEqual(broker.methods.count('test'), 2)
        self.assertNotIn('select', broker.methods)

    def test_conflicting_profile_or_direct_account_is_never_overwritten(self):
        for conflict in ('command', 'hasToken', 'account'):
            broker = FakeBroker()
            broker.profile = install.PROFILE.copy()
            if conflict == 'account':
                broker.account['connectionMode'] = 'direct'
            else:
                broker.profile[conflict] = True
            with self.assertRaises(ValueError):
                install.register(broker)
            self.assertFalse({'configure', 'account/save', 'test'}.intersection(broker.methods))

    def test_non_root_broker_fails_before_staging(self):
        for uid in ('1000', '', '0 1000'):
            device = install.Device.__new__(install.Device)
            device.shell = Mock(return_value='Uid: ' + ' '.join([uid] * 4))
            with self.assertRaises(ValueError):
                device.install({})
            self.assertEqual(device.shell.call_count, 1)

    def test_bad_inputs_fail_before_runtime_launch(self):
        launcher = Path(__file__).with_name('opencode')
        for args, env, code in [
            (['run'], {}, 64),
            (['acp', '--config'], {}, 64),
            (['acp'], {}, 78),
            (['acp'], {'OPENAI_BASE_URL': 'https://example.invalid/v1'}, 78),
            (['acp'], {'TAKU_RUNTIME_API_KEY': 'test-only'}, 78),
            (['acp'], {'OPENAI_MODEL': 'bad"model'}, 78),
        ]:
            child_env = {'OPENAI_BASE_URL': 'http://127.0.0.1:3425/v1', **env}
            if env:
                child_env['OPENAI_API_KEY'] = 'test-only'
            child = subprocess.run(['/bin/sh', os.fspath(launcher), *args], env=child_env, capture_output=True)
            self.assertEqual(child.returncode, code)
            self.assertNotIn(b'test-only', child.stdout + child.stderr)


if __name__ == '__main__':
    unittest.main()
