#!/usr/bin/env python3
"""Exercise the production packager and installer without Android, a network or a release."""
from concurrent.futures import ThreadPoolExecutor
import copy
import hashlib
import fcntl
import io
import json
import os
from pathlib import Path
import runpy
import shutil
import signal
import subprocess
import sys
import tarfile
import tempfile
import time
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
        self.work = Path(temp.name).resolve()
        self.root = self.work / 'device data'
        self.source = self.work / 'inputs'
        self.bin = self.work / 'bin'
        for directory in (self.root, self.source, self.bin):
            directory.mkdir()
        self.script = self.work / 'install-toolchain.sh'
        for name in ('install-toolchain.sh', 'toolchain.sh', 'build-native.sh', 'build-environment.sh', 'native-project.sh'):
            source = (KIT / name).read_text().replace('root=/data/local/agentos', 'root="$TAKU_AGENTOS_ROOT"')
            source = source.replace('export PATH=/apex/com.android.art/bin:/system/bin:/system_ext/bin', '')
            source = source.replace('/system_ext/bin/taku-app-kit', '"$TAKU_AGENTOS_ROOT/../inputs/native"')
            source = source.replace('/system_ext/lib64/taku-app-kit', '"$TAKU_AGENTOS_ROOT/../inputs/native/lib"')
            (self.work / name).write_text(source)
        shutil.copytree(KIT / 'menu-app', self.work / 'menu-app')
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
            elif name == 'native/aapt2':
                path.write_text('''#!/bin/sh
case "$1" in
  version) exit "${TEST_COMPILER_EXIT:-0}" ;;
  link) echo "$0" > "$TEST_BUILD_GATE"; read -r resume; exit 42 ;;
  *) exit 1 ;;
esac
''')
            else:
                path.write_text(name)
            if name in pack['NATIVE']:
                path.chmod(0o755)
            self.lock['files'].append({'path': name, 'bytes': path.stat().st_size,
                                       'sha256': pack['digest'](path), 'sources': ['aapt']})
        pack['write_archive'](self.source, self.archive, self.lock['files'])
        self.pin_archive()
        self.env = {'PATH': str(self.bin) + os.pathsep + os.environ['PATH'], 'TAKU_AGENTOS_ROOT': str(self.root)}
        self.command('app_process', '#!/bin/sh\n[ "$3" = --check ]')
        self.command('getprop', '#!/bin/sh\nprintf "%s\\n" "${TEST_ABI:-arm64-v8a}"')
        # Map the Android flock and Toybox rename/exchange commands to host syscalls.
        self.command('flock', f'''#!{sys.executable}
import fcntl, os, sys
fd = int(sys.argv[-1])
mode = fcntl.LOCK_SH if '-s' in sys.argv else fcntl.LOCK_EX
try:
    fcntl.flock(fd, mode | fcntl.LOCK_NB)
except BlockingIOError:
    if '-n' in sys.argv:
        sys.exit(1)
    if 'TEST_LOCK_WAIT' in os.environ:
        open(os.environ['TEST_LOCK_WAIT'], 'w').close()
    fcntl.flock(fd, mode)
''')
        if sys.platform == 'darwin':
            self.command('stat', f'''#!{sys.executable}
import os, sys
fields = {{'%s': 'st_size', '%u': 'st_uid', '%h': 'st_nlink'}}
print(getattr(os.stat(sys.argv[3]), fields[sys.argv[2]]))
''')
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
        codex_assets = []
        for archive_name, member_name in (
            ('codex.tar.gz', 'codex-aarch64-unknown-linux-musl'),
            ('code-mode-host.tar.gz', 'codex-code-mode-host-aarch64-unknown-linux-musl'),
        ):
            rel = 'adapters/codex-runtime/downloads/' + archive_name
            archive_file = source / rel
            archive_file.parent.mkdir(parents=True, exist_ok=True)
            payload = member_name.encode()
            with tarfile.open(archive_file, 'w:gz') as tar:
                info = tarfile.TarInfo(member_name)
                info.size = len(payload)
                tar.addfile(info, io.BytesIO(payload))
            codex_assets.append({
                'path': rel,
                'sha256': pack['digest'](archive_file),
                'executableSha256': hashlib.sha256(payload).hexdigest(),
            })
        ime = 'system/inputmethod/ime.apk'
        files = {
            'image/app-kit-files.txt': '',
            'image/agent_ui.py': 'def source_inputs(root): return {}\ndef apk_identity(*args): return {}\n',
            'image/runtime-assets.lock.json': json.dumps({'assets': codex_assets}),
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

    def test_offline_archive_stops_at_the_pinned_size(self):
        data = self.archive.read_bytes()
        self.command('head', '#!/bin/sh\necho unexpected-copy >&2\nexit 1')
        for contents in (data[:-1], data + b'x'):
            self.archive.write_bytes(contents)
            result = self.install()
            self.assertIn('Archive size mismatch', result.stderr)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(any(self.root.iterdir()))
        (self.bin / 'head').unlink()
        self.archive.write_bytes(data)
        for candidate in (self.work / 'link', self.work / 'fifo'):
            if candidate.name == 'link':
                candidate.symlink_to(self.archive)
            else:
                os.mkfifo(candidate)
            result = self.run_script('--install', '--archive', candidate)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('Expected a regular archive', result.stderr)
            self.assertFalse(any(self.root.iterdir()))

        # Keep stdin open: an unbounded copy waits for EOF instead of rejecting the extra byte.
        with subprocess.Popen(['sh', self.script, '--install', '--archive', '-'], env=self.env,
                              stdin=subprocess.PIPE, stderr=subprocess.PIPE) as proc:
            proc.stdin.write(data + b'x')
            proc.stdin.flush()
            try:
                self.assertNotEqual(proc.wait(timeout=5), 0)
            finally:
                proc.kill()
            self.assertIn(b'Archive size mismatch', proc.stderr.read())
        self.assertFalse(any(self.root.iterdir()))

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
                    'app-kit-toolchain-v1.0.1/taku-app-kit-toolchain-v1.0.1-arm64-v8a.tar.gz')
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

    def build(self, script, arg, **env):
        return subprocess.run(['sh', self.work / script, arg], env=dict(self.env, **env),
                              text=True, capture_output=True, timeout=10)

    def test_builders_require_verified_tools_and_rom_execution(self):
        entries = [('menu-app/build.sh', '--check-env'), ('build-native.sh', '--check-env')]
        for entry in entries:
            self.assertEqual(self.build(*entry).returncode, 69)
        self.assertEqual(self.install().returncode, 0)
        for entry in entries:
            ready = self.build(*entry)
            self.assertEqual(ready.returncode, 0, ready.stderr)
            self.assertEqual(ready.stdout.splitlines(), ['APP_KIT_TOOLCHAIN_SOURCE=verified',
                             f'APP_KIT_TOOLCHAIN_DIR={(self.root / "toolchain").resolve()}', 'APP_KIT_STATUS=ready'])
            for name in pack['NATIVE']:
                (self.root / 'toolchain' / name).chmod(0o644)
            unexecutable = self.build(*entry)
            self.assertEqual(unexecutable.returncode, 0, unexecutable.stderr)
            for name in pack['NATIVE']:
                (self.root / 'toolchain' / name).chmod(0o755)
            denied = self.build(*entry, TEST_COMPILER_EXIT='126')
            self.assertEqual(denied.returncode, 77, denied)
            self.assertIn('APP_KIT_STATUS=native_exec_denied', denied.stderr)

        for name in ('ecj.jar', 'd8.dex'):
            jar = self.root / 'toolchain' / name
            original = jar.read_bytes()
            jar.write_bytes(b'changed')
            for entry in entries:
                self.assertEqual(self.build(*entry).returncode, 69)
            jar.write_bytes(original)
        self.command('app_process', '#!/bin/sh\nexit 1')
        for entry in entries:
            self.assertEqual(self.build(*entry).returncode, 78)
        self.command('app_process', '#!/bin/sh\n[ "$3" = --check ]')
        (self.root / 'toolchain' / 'native/lib/libtest.so').write_text('changed')
        for entry in entries:
            invalid = self.build(*entry)
            self.assertEqual(invalid.returncode, 69)
            self.assertIn('invalid_toolchain', invalid.stderr)

    def test_install_checks_native_execution_before_transfer(self):
        self.command('curl', '#!/bin/sh\ntouch "$TAKU_AGENTOS_ROOT/downloaded"\nexit 1')
        self.env['TEST_COMPILER_EXIT'] = '126'
        result = self.run_script('--install')
        self.assertEqual(result.returncode, 77, result.stderr)
        self.assertIn('APP_KIT_STATUS=native_exec_denied', result.stderr)
        self.assertFalse(any(self.root.iterdir()))
        self.env['TEST_COMPILER_EXIT'] = '1'
        result = self.install()
        self.assertEqual(result.returncode, 70)
        self.assertIn('native_exec_failed', result.stderr)
        self.assertFalse(any(self.root.iterdir()))

    def test_verify_and_build_share_a_slot_until_both_readers_finish(self):
        self.assertEqual(self.install().returncode, 0)
        active = self.root / 'toolchain'
        old = active.resolve()
        # Two ROM revisions read the same data partition across an upgrade.
        new_kit = self.work / 'new-kit'
        new_kit.mkdir()
        for name in ('toolchain.sh', 'install-toolchain.sh'):
            shutil.copy(self.work / name, new_kit / name)
        revision = self.source / 'native/lib/libtest.so'
        revision.write_text('next version')
        entry = next(f for f in self.lock['files'] if f['path'] == 'native/lib/libtest.so')
        entry.update(bytes=revision.stat().st_size, sha256=pack['digest'](revision))
        pack['write_archive'](self.source, self.archive, self.lock['files'])
        self.lock['archive'].update(bytes=self.archive.stat().st_size, sha256=pack['digest'](self.archive))
        (new_kit / 'toolchain.device.lock').write_text(pack['device_lock'](self.lock))

        # Stop verification during hashing and stop the build at its first link command.
        hash_gate = self.work / 'hash-started'
        hash_resume = self.work / 'hash-resume'
        os.mkfifo(hash_resume)
        self.command('sha256sum', f'''#!/bin/sh
if [ -n "${{TEST_HASH_GATE:-}}" ]; then
  touch "$TEST_HASH_GATE"
  read -r resume < "$TEST_HASH_RESUME"
fi
exec "{shutil.which('sha256sum')}" "$@"
''')
        native = self.work / 'native-project.sh'
        native.write_text(native.read_text().replace('/apex/com.android.art/bin:/system/bin:/system_ext/bin', '$PATH'))
        build_gate = self.work / 'build-started'
        lock_wait = self.work / 'writer-blocked'
        project = self.work / 'project'
        project.mkdir()

        def start(args, **env):
            proc = subprocess.Popen(['sh', *args], env=dict(self.env, **env), stdin=subprocess.PIPE,
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, start_new_session=True)
            def stop():
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                proc.communicate(timeout=5)
            self.addCleanup(stop)
            return proc

        def await_file(path, proc):
            deadline = time.monotonic() + 5
            while not path.exists():
                if proc.poll() is not None:
                    self.fail(f'{path.name}: {proc.communicate()}')
                self.assertLess(time.monotonic(), deadline, path.name)
                time.sleep(0.01)

        def assert_reader_holds_lock():
            fd = os.open(self.root, os.O_RDONLY)
            try:
                with self.assertRaises(BlockingIOError):
                    fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            finally:
                os.close(fd)

        verify = start([self.script, '--verify'], TEST_HASH_GATE=str(hash_gate), TEST_HASH_RESUME=str(hash_resume))
        await_file(hash_gate, verify)
        assert_reader_holds_lock()
        build = start([self.work / 'build-native.sh', '--install-only', project], TEST_BUILD_GATE=str(build_gate))
        await_file(build_gate, build)
        self.assertEqual(str(Path(build_gate.read_text().strip()).resolve()), str(self.source / 'native/aapt2'))
        with hash_resume.open('w') as pipe:
            pipe.write('resume\n')
        self.assertEqual(verify.wait(timeout=5), 0)
        assert_reader_holds_lock()
        writer = start([new_kit / self.script.name, '--install', '--archive', self.archive], TEST_LOCK_WAIT=str(lock_wait))
        await_file(lock_wait, writer)
        self.assertEqual(active.resolve(), old)
        build.stdin.write('resume\n')
        build.stdin.flush()
        self.assertEqual(build.wait(timeout=5), 42)
        self.assertEqual(writer.wait(timeout=5), 0)
        self.assertNotEqual(active.resolve(), old)
        self.assertFalse(old.exists())

    def test_idempotent_install_reclaims_interrupted_slots_and_stage(self):
        self.assertEqual(self.install().returncode, 0)
        active = (self.root / 'toolchain').resolve()
        orphan = self.root / '.toolchain-b'
        shutil.copytree(active, orphan)
        stage = self.root / '.toolchain-stage'
        stage.mkdir()
        (stage / 'link').symlink_to(orphan)
        self.archive.unlink()
        result = self.install()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('APP_KIT_TOOLCHAIN=ready', result.stdout)
        self.assertEqual((self.root / 'toolchain').resolve(), active)
        self.assertFalse(stage.exists())
        self.assertFalse(orphan.exists())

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

    def test_legacy_tree_and_directory_overrides_cannot_supply_tools_or_keys(self):
        lab = self.root / 'light-app-lab'
        old_tools = lab / 'toolchain'
        shutil.copytree(self.source, old_tools)
        shutil.copytree(old_tools / 'native', lab / 'native')
        for name in ('debug.pk8', 'debug.x509.pem'):
            (old_tools / name).write_text('legacy fixture')
        for script in ('build-native.sh', 'menu-app/build.sh'):
            self.assertEqual(self.build(script, '--check-env').returncode, 69)
        self.assertEqual(self.build('menu-app/build.sh', '--check-env').returncode, 69)
        self.assertEqual(self.install().returncode, 0)
        for var in ('TOOLCHAIN_DIR', 'APP_KIT_TOOLCHAIN_DIR', 'APP_KIT_NATIVE_DIR', 'APP_KIT_SIGNING_DIR'):
            with self.subTest(var=var):
                result = self.build('menu-app/build.sh', '--check-env', **{var: str(old_tools)})
                self.assertEqual(result.returncode, 2)
                self.assertIn('unsupported_directory', result.stderr)
        (self.root / 'toolchain').unlink()
        (self.root / 'toolchain').symlink_to(old_tools)
        self.assertEqual(self.build('build-native.sh', '--check-env').returncode, 69)

if __name__ == '__main__':
    unittest.main()
