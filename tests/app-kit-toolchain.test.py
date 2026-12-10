#!/usr/bin/env python3
"""Exercise the production packager and installer without Android, a network or a release."""
from concurrent.futures import ThreadPoolExecutor
import copy
import hashlib
import io
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
from unittest.mock import patch
import zipfile

KIT = Path(__file__).resolve().parents[1] / 'tooling/app-kit'
pack = runpy.run_path(str(KIT / 'package-toolchain.py'))
LOCK = json.loads((KIT / 'toolchain.lock.json').read_text())


class ToolchainTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.work = Path(temp.name)
        self.root = self.work / 'device data'
        self.source = self.work / 'inputs'
        self.bin = self.work / 'bin'
        for directory in (self.root, self.source, self.bin):
            directory.mkdir()
        self.script = self.work / 'install-toolchain.sh'
        shutil.copy(KIT / self.script.name, self.script)
        self.archive = self.work / 'release.tar.gz'
        self.lock = copy.deepcopy(LOCK)
        self.lock['files'] = []
        names = pack['JAVA'] | pack['NATIVE'] | {'native/lib/libtest.so', 'notices/LICENSE.txt'}
        for name in sorted(names):
            path = self.source / name
            path.parent.mkdir(parents=True, exist_ok=True)
            if name in pack['JAVA']:
                with zipfile.ZipFile(path, 'w') as jar:
                    jar.writestr('classes.dex', name.encode())
            else:
                path.write_text(name)
            self.lock['files'].append({'path': name, 'bytes': path.stat().st_size,
                                       'sha256': pack['digest'](path), 'sources': ['aapt']})
        pack['write_archive'](self.source, self.archive, self.lock['files'])
        self.pin_archive()
        self.env = {'PATH': str(self.bin) + os.pathsep + os.environ['PATH'], 'TAKU_AGENTOS_ROOT': str(self.root)}
        self.command('app_process', '#!/bin/sh\n[ "$3" = --check ]')
        self.command('getprop', '#!/bin/sh\nprintf "%s\\n" "${TEST_ABI:-arm64-v8a}"')
        # Map the Android flock and Toybox rename/exchange commands to host syscalls.
        if not shutil.which('flock'):
            self.command('flock', f'#!{sys.executable}\nimport fcntl\nfcntl.flock(9, fcntl.LOCK_EX)')
        self.command('mv', f'''#!{sys.executable}
import ctypes, os, sys
if sys.argv[1] != '-xT':
    os.execv('/bin/mv', ['mv', *[s for s in sys.argv[1:] if s != '-T']])
libc = ctypes.CDLL(None, use_errno=True)
src, dst = map(os.fsencode, sys.argv[2:])
if sys.platform == 'darwin':
    rc = libc.renamex_np(src, dst, 2)
else:
    rc = libc.renameat2(-100, src, -100, dst, 2)
if rc:
    raise OSError(ctypes.get_errno(), 'atomic exchange')
''')

    def command(self, name, content):
        path = self.bin / name
        path.write_text(content + '\n')
        path.chmod(0o755)

    def pin_archive(self):
        self.lock['archive'].update(bytes=self.archive.stat().st_size, sha256=pack['digest'](self.archive))
        (self.work / 'toolchain.device.lock').write_text(pack['device_lock'](self.lock))

    def run_script(self, *args):
        return subprocess.run(['sh', self.script, *args], env=self.env, text=True, capture_output=True, timeout=10)

    def install(self):
        return self.run_script('--install', '--archive', self.archive)

    def test_real_lock_and_rom_inventory(self):
        pack['validate_lock'](LOCK)
        self.assertEqual((KIT / 'toolchain.device.lock').read_text(), pack['device_lock'](LOCK))
        files = {item['path'] for item in LOCK['files']}
        expected = set(pack['NATIVE'])
        by_path = {item['path']: item for item in LOCK['files']}
        pending = list(expected)
        while pending:
            for lib in by_path[pending.pop()]['needed']:
                name = 'native/lib/' + lib
                if lib not in LOCK['systemLibraries'] and name not in expected:
                    pending.append(name)
                    expected.add(name)
        self.assertEqual(expected, {p for p in files if p.startswith('native/')})
        for source in LOCK['sources'].values():
            self.assertTrue(source['license'] and pack['SHA'].fullmatch(source['sha256']))
        image = KIT.parents[1] / 'image'
        rom = (image / 'app-kit-files.txt').read_text().splitlines()
        self.assertFalse(files.intersection(rom))
        self.assertIn('install-toolchain.sh', rom)
        self.assertIn('toolchain.device.lock', rom)
        self.assertNotIn(LOCK['archive']['githubRelease']['asset'], (image / 'runtime-assets.lock.json').read_text())
        self.lock['files'][0]['path'] = '../escape'
        with self.assertRaises(ValueError):
            pack['validate_lock'](self.lock)

    def test_arm64_snapshot_fetches_and_reuses_only_verified_archive(self):
        repo = KIT.parents[1]
        lock_path = self.work / 'tooling/app-kit/toolchain.lock.json'
        lock_path.parent.mkdir(parents=True)
        lock_path.write_text(json.dumps(self.lock))
        scripts = self.work / 'scripts'
        scripts.mkdir()
        shutil.copy(repo / 'scripts/prepare-image-assets.py', scripts)
        (self.work / 'image').mkdir()
        (self.work / 'image/runtime-assets.lock.json').write_text('{"assets": []}')
        stage = runpy.run_path(str(repo / 'image/app-kit-native.py'))['stage']
        release = self.lock['archive']['githubRelease']
        archive_path = Path('out/app-kit') / release['asset']
        default_cache = self.work / archive_path
        default_cache.parent.mkdir(parents=True)
        default_cache.write_bytes(b'invalid cache')
        snapshot = self.work / 'snapshot'
        with patch.dict(os.environ, {'TAKU_APP_KIT_ARCHIVE': ''}), \
                patch('urllib.request.urlopen', return_value=io.BytesIO(self.archive.read_bytes())) as download:
            files = stage(self.work, snapshot)
            download.assert_called_once_with(
                f"https://github.com/{release['repo']}/releases/download/{release['tag']}/{release['asset']}", timeout=60)
            self.assertEqual(default_cache.read_bytes(), self.archive.read_bytes())
            prefetch = subprocess.run([sys.executable, scripts / 'prepare-image-assets.py', '--app-kit-archive'],
                                      check=True, text=True, capture_output=True)
            self.assertIn('Verified cached asset: ' + str(archive_path), prefetch.stdout)
            prefix = 'system/localapp-installer/prebuilt/'
            expected = {prefix + item['path']: item['sha256'] for item in self.lock['files']
                        if item['path'].startswith(('native/', 'notices/'))}
            self.assertEqual({name: pack['digest'](snapshot / name) for name in files}, expected)
            extra = self.work / 'cache'
            (extra / archive_path).parent.mkdir(parents=True)
            default_cache.rename(extra / archive_path)
            self.assertEqual(stage(self.work, snapshot, cache_roots=[extra]), files)
            download.assert_called_once()
        with patch.dict(os.environ, {'TAKU_APP_KIT_ARCHIVE': str(self.archive)}):
            next(item for item in self.lock['files'] if item['path'] == 'notices/LICENSE.txt')['sha256'] = '0' * 64
            lock_path.write_text(json.dumps(self.lock))
            with self.assertRaisesRegex(ValueError, 'Invalid app-kit bytes: notices/LICENSE.txt'):
                stage(self.work, snapshot)
            self.archive.write_bytes(b'wrong archive')
            with self.assertRaisesRegex(ValueError, 'App-kit archive digest mismatch'):
                stage(self.work, snapshot)

    def test_emulator_snapshot_stages_native_tools_only_for_arm64(self):
        repo = KIT.parents[1]
        source = self.work / 'checkout'
        # Exercise the real snapshot CLI and App Kit stager. Other components have their own ROM tests.
        ime = 'system/inputmethod/ime.apk'
        files = {
            'image/app-kit-files.txt': '',
            'image/agent_ui.py': 'def source_inputs(root): return {}\ndef apk_identity(*args): return {}\n',
            'image/runtime-assets.lock.json': '{"assets":[]}',
            'system/assistant/markdown-dependencies.json': '{"assets":[]}',
            'system/audio-engine/rom-input-lock.json': '{"assets":[]}',
            'system/memory/vector-dependencies.json': '{"assets":[]}',
            'system/inputmethod/rom-input-lock.json': json.dumps(
                {'path': ime, 'sha256': hashlib.sha256(b'fixture IME').hexdigest(), 'jni': []}),
            ime: 'fixture IME',
            'system/inputmethod/prepare-rom.py': '',
            'system/agent-app/out/TakuAgent.apk': 'fixture APK',
            'system/agent-app/scripts/export-reply-contract.ts': '',
            'scripts/prepare-memory-vectors.py': '',
            'system/audio-engine/prebuilt/models/manifest.json': '{"files":[]}',
            'system/audio-engine/models/rom-files.mk': '',
            'system/audio-engine/prepare-rom.py': ('def model_makefile(names): return ""\n'
                                                  'def voice_blueprint(names): return ""\n'
                                                  'def validate_inputs(*args): pass\n'),
            'tooling/app-kit/toolchain.lock.json': json.dumps(self.lock),
        }
        for name in ('image/app-kit-native.py', 'scripts/prepare-image-assets.py'):
            files[name] = (repo / name).read_text()
        for name, content in files.items():
            path = source / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content)
        subprocess.run(['git', 'init', '-q', source], check=True)
        subprocess.run(['git', 'add', '--force', '.'], cwd=source, check=True)
        subprocess.run(['git', '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.org',
                        'commit', '--no-gpg-sign', '-qm', 'fixture'], cwd=source, check=True)
        cache = self.work / 'cache'
        command = [sys.executable, repo / 'image/emulator/prepare-input.py', '--source', source,
                   '--agent-build', source, '--tools', self.bin, '--cache', cache]
        env = {**os.environ, 'TAKU_EMULATOR_ARCH': 'x86_64', 'TAKU_PREINSTALL_TRYON': 'false',
               'TAKU_APP_KIT_ARCHIVE': str(self.work / 'missing')}
        output = self.work / 'emulator-x86'
        subprocess.run([*command, '--output', output], env=env, check=True, capture_output=True)
        native = Path('system/localapp-installer/prebuilt/native/aapt2')
        self.assertFalse((output / native).exists())
        cached = cache / 'out/app-kit' / self.lock['archive']['githubRelease']['asset']
        cached.parent.mkdir(parents=True)
        shutil.copy(self.archive, cached)
        output = self.work / 'emulator-arm'
        subprocess.run([*command, '--arch', 'arm64', '--output', output],
                       env={**env, 'TAKU_APP_KIT_ARCHIVE': ''}, check=True, capture_output=True)
        records = json.loads((output / 'emulator-input.json').read_text())['files']
        self.assertIn({'path': native.as_posix(), 'sha256': pack['digest'](self.source / 'native/aapt2')}, records)
        self.assertEqual((output / native).read_bytes(), (self.source / 'native/aapt2').read_bytes())

    def test_reproducible_package_and_fail_closed_input(self):
        output = self.work / 'copy.tar.gz'
        for file in self.source.rglob('*'):
            os.utime(file, (1600000001, 1600000001))
        pack['package'](self.source, output, self.lock)
        self.assertEqual(output.read_bytes(), self.archive.read_bytes())
        for name in ('debug.pk8', 'debug.x509.pem', 'other.JKS', 'other.keystore', 'other.p12', 'other.key'):
            with self.subTest(name=name):
                bad = self.source / 'native' / name
                bad.touch()
                with self.assertRaisesRegex(ValueError, 'Signing material'):
                    pack['package'](self.source, output, self.lock)
                bad.unlink()
        (self.source / 'native/lib/link.so').symlink_to('libtest.so')
        with self.assertRaisesRegex(ValueError, 'Unexpected input'):
            pack['package'](self.source, output, self.lock)
        (self.source / 'native/lib/link.so').unlink()
        jar_path = self.source / 'ecj.jar'
        original = jar_path.read_bytes()
        with zipfile.ZipFile(jar_path, 'a') as jar:
            jar.writestr('nested/signing.p12', b'fixture')
        changed = copy.deepcopy(self.lock)
        entry = next(f for f in changed['files'] if f['path'] == 'ecj.jar')
        entry.update(bytes=jar_path.stat().st_size, sha256=pack['digest'](jar_path))
        with self.assertRaisesRegex(ValueError, 'Signing material inside'):
            pack['package'](self.source, output, changed)
        jar_path.write_bytes(original)
        (self.source / 'native/aapt').write_bytes(b'x' * len('native/aapt'))
        with self.assertRaisesRegex(ValueError, 'SHA-256 mismatch'):
            pack['package'](self.source, output, self.lock)
        self.assertEqual(output.read_bytes(), self.archive.read_bytes())

    def test_tamper_repair_atomic_switch_and_idempotence(self):
        self.assertEqual(self.run_script('--check').returncode, 69)
        with ThreadPoolExecutor(max_workers=3) as pool:
            results = list(pool.map(lambda _: self.install(), range(3)))
        self.assertCountEqual([r.stdout.strip() for r in results],
                              ['APP_KIT_TOOLCHAIN=installed'] + ['APP_KIT_TOOLCHAIN=ready'] * 2, results)
        active = self.root / 'toolchain'
        old = active.resolve()
        self.assertEqual(self.run_script('--verify').returncode, 0)
        result = self.run_script('--install', '--archive', self.work / 'absent')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(active.resolve(), old)
        (active / 'ecj.jar').write_text('changed')
        self.assertEqual(self.run_script('--check').returncode, 69)
        data = self.archive.read_bytes()
        self.archive.write_bytes(data[:-1] + bytes([data[-1] ^ 1]))
        self.assertNotEqual(self.install().returncode, 0)
        self.assertEqual(active.resolve(), old)
        self.assertFalse((self.root / '.toolchain-stage').exists())
        self.archive.write_bytes(data)
        self.assertEqual(self.install().returncode, 0)
        self.assertNotEqual(active.resolve(), old)
        self.assertEqual(self.run_script('--verify').returncode, 0)
        path = active / 'native/aapt'
        path.unlink()
        path.symlink_to(self.source / 'native/aapt')
        self.assertEqual(self.run_script('--verify').returncode, 69)

    def test_invalid_archive_paths_links_and_files(self):
        # Pin each fixture's outer hash so the inner checks must reject it independently.
        for kind in ('traversal', 'absolute', 'duplicate', 'symlink', 'hardlink', 'content'):
            with self.subTest(kind=kind):
                with tarfile.open(self.archive, 'w:gz') as tar:
                    for item in self.lock['files']:
                        path = item['path']
                        info = tarfile.TarInfo(path)
                        info.mode = 0o755 if path in pack['NATIVE'] else 0o644
                        data = (self.source / path).read_bytes()
                        if path == 'ecj.jar':
                            if kind == 'traversal':
                                info.name = '../escape'
                            elif kind == 'absolute':
                                info.name = str(self.work / 'escape')
                            elif kind in ('symlink', 'hardlink'):
                                info.type = tarfile.SYMTYPE if kind == 'symlink' else tarfile.LNKTYPE
                                info.linkname = str(self.work / 'escape')
                                data = b''
                            elif kind == 'duplicate':
                                tar.addfile(info)
                            else:
                                data = b'wrong'
                        info.size = len(data)
                        tar.addfile(info, io.BytesIO(data))
                self.pin_archive()
                result = self.install()
                self.assertNotEqual(result.returncode, 0, result)
                self.assertFalse(any(self.root.iterdir()))
                self.assertFalse((self.work / 'escape').exists())

    def test_unsupported_architecture(self):
        self.env['TEST_ABI'] = 'x86_64'
        self.assertNotEqual(self.install().returncode, 0)
        self.assertFalse(any(self.root.iterdir()))

    def test_unpublished_release_reports_offline_option(self):
        self.command('curl', '#!/bin/sh\nprintf 404\nexit 22')
        result = self.run_script('--install')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('HTTP 404', result.stderr)
        self.assertIn('not be published yet', result.stderr)
        self.assertIn('--archive FILE', result.stderr)
        self.assertFalse(any(self.root.iterdir()))
        self.assertEqual(self.install().returncode, 0)

    def test_release_download_verifies_locked_archive(self):
        self.command('curl', f'''#!{sys.executable}
import shutil, sys
args = sys.argv[1:]
assert args[-1] == ('https://github.com/Taku-OS/taku-os/releases/download/'
                    'app-kit-toolchain-v1.0.0/taku-app-kit-toolchain-v1.0.0-arm64-v8a.tar.gz')
assert args[0] == '-q' and '--location' in args
assert args[args.index('--proto') + 1] == args[args.index('--proto-redir') + 1] == '=https'
assert args[args.index('--write-out') + 1] == '%{{http_code}}'
shutil.copyfile({str(self.archive)!r}, args[args.index('-o') + 1])
print(200, end='')
''')
        original = self.archive.read_bytes()
        self.archive.write_bytes(original[:-1] + bytes([original[-1] ^ 1]))
        result = self.run_script('--install')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Archive SHA-256 mismatch', result.stderr)
        self.assertFalse(any(self.root.iterdir()))
        self.archive.write_bytes(original)
        result = self.run_script('--install')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), 'APP_KIT_TOOLCHAIN=installed')
        self.assertEqual(self.run_script('--verify').returncode, 0)

    def test_builders_use_the_unified_compiler_without_a_signing_file(self):
        shutil.copytree(KIT / 'menu-app', self.work / 'menu-app')
        for name in ('build-native.sh', 'build-environment.sh'):
            shutil.copy(KIT / name, self.work / name)

        def build(script, arg, env):
            return subprocess.run(['sh', self.work / script, arg], env=env, text=True, capture_output=True)
        env = dict(self.env, APP_KIT_NATIVE_DIR=str(self.root / 'toolchain/native'))
        # The unified install path wins even when an incomplete legacy tree exists.
        (self.root / 'light-app-lab/toolchain').mkdir(parents=True)
        for script, arg in [('menu-app/build.sh', '--check-env'), ('build-native.sh', 'project')]:
            result = build(script, arg, env)
            self.assertEqual(result.returncode, 69)
            self.assertIn('install-toolchain.sh --install', result.stderr)
        self.assertEqual(self.install().returncode, 0)
        self.assertEqual(build('menu-app/build.sh', '--check-env', env).returncode, 0)
        override = dict(env, TOOLCHAIN_DIR=str(self.work / 'unavailable'))
        self.assertEqual(build('menu-app/build.sh', '--check-env', override).returncode, 69)
        (self.root / 'toolchain/native/lib/libtest.so').unlink()
        self.assertEqual(build('menu-app/build.sh', '--check-env', env).returncode, 69)

    def test_host_prewarm_streams_to_the_selected_serial(self):
        self.env['INSTALLER'] = str(self.script)
        self.command('adb', '''#!/bin/sh
[ "$1 $2 $3 $4 $5 $6" = "-s demo-serial shell -T sh /system_ext/etc/taku/app-kit/install-toolchain.sh" ] || exit 2
shift 6
exec sh "$INSTALLER" "$@"''')
        command = ['sh', KIT / 'prewarm-toolchain.sh', 'demo-serial', self.archive]
        first = subprocess.run(command, env=self.env, text=True, capture_output=True)
        self.assertEqual(first.returncode, 0, first.stderr)
        self.assertIn('APP_KIT_TOOLCHAIN=installed', first.stdout)
        self.archive.unlink()
        second = subprocess.run(command, env=self.env, text=True, capture_output=True)
        self.assertEqual(second.returncode, 0, second.stderr)
        self.assertIn('APP_KIT_TOOLCHAIN=ready', second.stdout)

    def test_legacy_split_layout(self):
        lab = self.root / 'light-app-lab'
        tools = lab / 'toolchain'
        tools.mkdir(parents=True)
        shutil.copytree(self.source / 'native', lab / 'native')
        for name in pack['JAVA']:
            (tools / name).touch()
        for name in pack['NATIVE']:
            (lab / name).chmod(0o755)
        result = subprocess.run(['sh', KIT / 'menu-app/build.sh', '--check-env'],
                                env=dict(self.env, APP_KIT_NATIVE_DIR=str(lab / 'native')), text=True, capture_output=True)
        self.assertEqual(result.returncode, 0, result.stderr)


if __name__ == '__main__':
    unittest.main()
