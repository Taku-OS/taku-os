"""Host-only checks for registration, device compatibility and the launcher policy."""
import hashlib
import io
import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

import install


class LocalDevice(install.Device):
    """Run the installer shell in a temporary filesystem with synthetic root metadata."""
    def __init__(self, root):
        self.root = root
        self.interrupt = None
        self.pushed = []

    def require_root_broker(self):
        pass

    def run(self, action, *args):
        if action == 'push':
            if self.interrupt in ('push', 'disconnect'):
                raise ValueError('Interrupted transfer')
            self.pushed.append(args[0])
            shutil.copyfile(args[0], self.root / args[1])
            return ''
        script, = args
        if script.endswith('getprop ro.product.cpu.abi'):
            return '0\nuserdebug\narm64-v8a'
        if script.endswith('bin/opencode --version'):
            return install.LOCK['version']
        if self.interrupt == 'disconnect' and 'rm -rf ' in script:
            raise ValueError('Device disconnected')
        if self.interrupt and 'mv -Tn ' in script and f' phone/{self.interrupt}\n' in script:
            raise ValueError('Interrupted publish')
        # BSD and GNU stat/mv have different flags. Keep the real file modes.
        stat = 'stat -Lf "0:%OLp"' if sys.platform == 'darwin' else 'stat -Lc "0:%a"'
        script = script.replace('stat -Lc %u:%a', stat)
        if sys.platform == 'darwin':
            script = script.replace('mv -Tn ', 'mv -n ')
            if not shutil.which('sha256sum'):
                script = script.replace('sha256sum ', 'shasum -a 256 ')
        result = subprocess.run(['/bin/sh', '-c', script], cwd=self.root, capture_output=True, text=True)
        if result.returncode:
            raise ValueError(result.stderr.strip() or 'Fixture command failed')
        return result.stdout.strip()


class RecoveryTest(unittest.TestCase):
    def setUp(self):
        tmp = self.enterContext(tempfile.TemporaryDirectory())
        self.device = LocalDevice(Path(tmp))
        self.phone = Path(tmp) / 'phone'
        self.home = self.phone / 'runtimes/acp_opencode'
        self.home.mkdir(parents=True)
        (self.home / 'session').write_text('keep')
        files = {}
        for asset in install.LOCK['assets']:
            path = Path(tmp) / Path(asset['path']).name
            path.write_text(asset['path'])
            files[install.RUNTIME + '/' + asset['path']] = install.File(
                path, hashlib.sha256(path.read_bytes()).hexdigest(), asset['mode'])
        files['oc-ld'] = files[install.RUNTIME + '/lib/ld-musl-aarch64.so.1']
        launcher = Path(tmp) / 'launcher'
        launcher.write_text('launcher')
        files['bin/opencode'] = install.File(launcher, hashlib.sha256(launcher.read_bytes()).hexdigest(), '0700')
        self.enterContext(patch.object(install, 'BASE', 'phone'))
        self.enterContext(patch.object(install, 'Device', return_value=self.device))
        self.enterContext(patch.object(install, 'payload', return_value=files))

    def run_install(self, *args):
        with patch.object(sys, 'argv', ['install.py', '--serial', 'fixture', *args]):
            install.main()

    def test_retry_after_transfer_and_each_publish_boundary(self):
        for failure in ('push', 'oc-ld', 'bin/opencode'):
            self.device.interrupt = failure
            with self.assertRaisesRegex(SystemExit, 'Interrupted'):
                self.run_install()
            self.assertFalse((self.phone / 'bin/opencode').exists())
            self.assertFalse(list(self.phone.glob('.opencode-*')))
            with self.assertRaises(SystemExit):
                self.run_install('--check')
        self.device.interrupt = None
        self.run_install()
        self.run_install('--check')
        self.run_install()
        self.assertEqual([Path(p).name for p in self.device.pushed].count('opencode'), 1)
        self.assertEqual((self.home / 'session').read_text(), 'keep')

    def test_disconnect_keeps_first_error_and_never_removes_another_stage(self):
        self.device.interrupt = 'disconnect'
        with patch.object(sys, 'stderr', io.StringIO()) as errors:
            with self.assertRaisesRegex(SystemExit, 'Interrupted transfer'):
                self.run_install()
        stage, = self.phone.glob('.opencode-*')
        self.assertIn(stage.name, errors.getvalue())
        self.device.interrupt = None
        self.run_install()
        self.assertTrue(stage.is_dir())

    def test_unrecognized_or_changed_files_prevent_retry(self):
        loader = self.phone / 'oc-ld'
        loader.write_text('foreign')
        with self.assertRaises(SystemExit):
            self.run_install()
        self.assertEqual(loader.read_text(), 'foreign')
        self.assertFalse(self.device.pushed)
        loader.unlink()
        self.device.interrupt = 'oc-ld'
        with self.assertRaisesRegex(SystemExit, 'Interrupted'):
            self.run_install()
        self.device.interrupt = None
        self.device.pushed.clear()
        binary = self.phone / install.RUNTIME / 'opencode'
        binary.write_text('modified')
        with self.assertRaisesRegex(SystemExit, 'SHA-256 mismatch'):
            self.run_install()
        self.assertEqual(binary.read_text(), 'modified')
        self.assertFalse(self.device.pushed)
        self.assertFalse(loader.exists())

    def test_writable_directory_or_external_loader_stops_publish(self):
        self.device.interrupt = 'bin/opencode'
        with self.assertRaisesRegex(SystemExit, 'Interrupted'):
            self.run_install()
        self.device.interrupt = None
        self.device.pushed.clear()
        lib = self.phone / install.RUNTIME / 'lib'
        lib.chmod(0o777)
        with self.assertRaisesRegex(SystemExit, 'Unsafe OpenCode runtime directory'):
            self.run_install()
        lib.chmod(0o755)
        loader = self.phone / 'oc-ld'
        loader.rename(self.phone / 'external')
        loader.symlink_to('external')
        with self.assertRaisesRegex(SystemExit, 'Incorrect link: oc-ld'):
            self.run_install()
        self.assertFalse(self.device.pushed)
        self.assertFalse((self.phone / 'bin/opencode').exists())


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
        self.assertEqual(broker.account['magpieModel'], '')
        self.assertEqual(broker.profile, install.PROFILE)
        install.register(broker)
        self.assertEqual(broker.methods.count('configure'), 1)
        self.assertNotIn('account/save', broker.methods)
        self.assertEqual(broker.methods.count('test'), 2)
        self.assertNotIn('select', broker.methods)

    def test_model_selected_after_account_read_survives_registration(self):
        class ChangingBroker(FakeBroker):
            def shell(self, script):
                response = super().shell(script)
                if self.methods[-1] == 'account/read':
                    self.account.update(magpieModel='group/custom', updatedAt=1)
                return response

        broker = ChangingBroker()
        install.register(broker)
        self.assertEqual(broker.account['magpieModel'], 'group/custom')
        self.assertNotIn('account/save', broker.methods)
        self.assertIn('test', broker.methods)

    def test_registration_keeps_configured_direct_account(self):
        broker = FakeBroker()
        broker.account.update(openCode=True, configured=True, connectionMode="direct", authKind="subscription")
        install.register(broker)
        self.assertNotIn("account/save", broker.methods)
        self.assertIn("test", broker.methods)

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

    def test_rom_launcher_and_asset(self):
        root = Path(__file__).resolve().parents[2]
        assets = json.loads((root / 'image/runtime-assets.lock.json').read_text())['assets']
        upstream = json.loads(Path(__file__).with_name('runtime.lock.json').read_text())['assets'][0]
        rom, = [item for item in assets if item['path'].endswith('/opencode-linux-arm64-musl.tar.gz')]
        for key in ('url', 'githubRelease', 'bytes', 'sha256'):
            self.assertEqual(rom[key], upstream[key])
        with tempfile.TemporaryDirectory() as tmp:
            launcher = Path(tmp) / 'opencode-acp'
            source = Path(__file__).with_name('opencode').read_text()
            launcher.write_text(source.replace('/system_ext/bin/opencode-acp', str(launcher))
                                .replace('/system_ext/bin/taku-acp-run', str(Path(tmp) / 'run'))
                                .replace('/system/bin:/system_ext/bin', '/usr/bin:/bin'))
            stub = Path(tmp) / 'run'
            stub.write_text('#!/bin/sh\n[ "$*" = "--taku-opencode acp --log-level none" ] || exit 1\n'
                            '[ -z "$OPENAI_API_KEY" ] && [ -z "$OPENAI_BASE_URL" ] || exit 2\n'
                            'if [ "$TAKU_OC_ROUTE" = subscription ]; then [ -z "$TAKU_OC_KEY" ] || exit 3; '
                            'else [ "$TAKU_OC_KEY" = test-only ] || exit 4; fi\n'
                            'printf "%s" "$OPENCODE_CONFIG_CONTENT"\n')
            stub.chmod(0o700)
            for port, code in ((3425, 78), (3431, 0)):
                url = f'http://127.0.0.1:{port}/v1'
                child = subprocess.run(['/bin/sh', str(launcher)], env={
                    'HOME': tmp, 'OPENAI_BASE_URL': url, 'OPENAI_API_KEY': 'test-only'
                }, capture_output=True)
                self.assertEqual(child.returncode, code, child.stderr)
                if not code:
                    self.assertEqual(json.loads(child.stdout)['providers']['taku']['settings']['baseURL'], url)
                    self.assertNotIn(b'test-only', child.stdout)

            direct = dict(HOME=tmp, TAKU_OC_ROUTE='api_key', OPENAI_MODEL='org/example',
                          OPENAI_BASE_URL='https://example.org/v1', OPENAI_API_KEY='test-only')
            cmd = ['/bin/sh', str(launcher)]
            key_config = subprocess.check_output(cmd, env=direct)
            self.assertNotIn(b'test-only', key_config)
            provider = json.loads(key_config)['providers']['taku']
            self.assertEqual(provider['settings']['baseURL'], 'https://example.org/v1')
            self.assertEqual(provider['models']['assistant']['modelID'], 'org/example')
            self.assertTrue(provider['package'].endswith('/openai-compatible'))
            for env in (dict(direct, OPENAI_BASE_URL='http://example.org'),
                        dict(direct, TAKU_OC_ROUTE='subscription')):
                self.assertEqual(subprocess.run(cmd, env=env).returncode, 78)
            go = dict(HOME=tmp, TAKU_OC_ROUTE='subscription', OPENAI_MODEL='kimi-k3')
            config = json.loads(subprocess.check_output(cmd, env=go))
            self.assertEqual(config['model'], 'opencode-go/kimi-k3')
            self.assertNotIn('providers', config)
            self.assertEqual(config['policies'][-1]['resource'], 'opencode-go')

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
