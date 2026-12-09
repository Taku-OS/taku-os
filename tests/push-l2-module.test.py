#!/usr/bin/env python3
"""Host coverage for L2 module build/export/sync without a builder or device."""
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


select = load('l2_select', ROOT / 'scripts/l2_select.py')
l2 = load('push_l2_module', ROOT / 'scripts/push-l2-module.py')
PRODUCT = 'out/target/product/tokay'


class Workspace(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        cwd = os.getcwd()
        os.chdir(self.root)
        self.addCleanup(os.chdir, cwd)
        self.product = Path(PRODUCT)

    def write(self, relative, content, age=0):
        path = self.product / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)
        if age:
            os.utime(path, (path.stat().st_mtime - age,) * 2)
        return path

    def module_info(self, installed):
        (self.product / 'module-info.json').parent.mkdir(parents=True, exist_ok=True)
        (self.product / 'module-info.json').write_text(json.dumps(installed))


class SelectTest(Workspace):
    def test_exports_only_rebuilt_install_files_and_dexpreopt_siblings(self):
        apk = 'system_ext/priv-app/SystemUI/SystemUI.apk'
        self.module_info({'SystemUI': {'installed': [f'{PRODUCT}/{apk}']},
                          'Other': {'installed': [f'{PRODUCT}/system/app/Other/Other.apk']}})
        self.write('system/app/Other/Other.apk', 'other')
        self.write('system_ext/priv-app/SystemUI/oat/arm64/SystemUI.vdex', 'stale', age=3600)
        marker = self.root / 'marker'
        marker.touch()
        os.utime(marker, (marker.stat().st_mtime - 60,) * 2)
        self.write(apk, 'new apk')
        self.write('system_ext/priv-app/SystemUI/oat/arm64/SystemUI.odex', 'new odex')
        self.write('system_ext/priv-app/SystemUI/oat/arm64/Unrelated.odex', 'not ours')
        export = self.root / 'export'
        (export / 'system').mkdir(parents=True)
        (export / 'system/leftover').write_text('old run')
        manifest = select.export('SystemUI', marker, self.product, export, 12.5)
        paths = [item['path'] for item in manifest['files']]
        self.assertEqual(paths, [apk, 'system_ext/priv-app/SystemUI/oat/arm64/SystemUI.odex'])
        self.assertEqual((export / apk).read_text(), 'new apk')
        self.assertFalse((export / 'system').exists(), 'previous export must be cleared')
        self.assertEqual(json.loads((export / 'l2-manifest.json').read_text())['buildSeconds'], 12.5)

    def test_refuses_to_clear_an_export_dir_with_unmanaged_files(self):
        self.module_info({'services': {'installed': [f'{PRODUCT}/system/framework/services.jar']}})
        self.write('system/framework/services.jar', 'jar')
        marker = self.root / 'marker'
        marker.touch()
        export = self.root / 'export'
        export.mkdir()
        (export / 'notes.txt').write_text('keep me')
        with self.assertRaisesRegex(ValueError, 'does not manage: notes.txt'):
            select.export('services', marker, self.product, export)
        self.assertEqual((export / 'notes.txt').read_text(), 'keep me')

    def test_unchanged_module_exports_nothing(self):
        self.module_info({'services': {'installed': [f'{PRODUCT}/system/framework/services.jar']}})
        self.write('system/framework/services.jar', 'jar', age=3600)
        marker = self.root / 'marker'
        marker.touch()
        manifest = select.export('services', marker, self.product, self.root / 'export')
        self.assertEqual(manifest['files'], [])

    def test_no_op_rebuild_keeps_the_previous_export_of_the_same_module(self):
        apk = 'system_ext/priv-app/SystemUI/SystemUI.apk'
        odex = 'system_ext/priv-app/SystemUI/oat/arm64/SystemUI.odex'
        self.module_info({'SystemUI': {'installed': [f'{PRODUCT}/{apk}']}})
        first = self.root / 'first'
        first.touch()
        os.utime(first, (first.stat().st_mtime - 60,) * 2)
        self.write(apk, 'v2')
        self.write(odex, 'v2 odex')
        export = self.root / 'export'
        select.export('SystemUI', first, self.product, export)
        second = self.root / 'second'
        second.touch()  # `m` rebuilt nothing: every install file is older than this marker.
        manifest = select.export('SystemUI', second, self.product, export)
        self.assertEqual([f['path'] for f in manifest['files']], [apk, odex])
        self.assertEqual(manifest['carried'], [apk, odex])
        self.assertEqual((export / apk).read_text(), 'v2')
        # A rebuilt file is copied fresh, not carried.
        self.write(apk, 'v3')
        os.utime(self.product / apk, (second.stat().st_mtime + 1,) * 2)
        manifest = select.export('SystemUI', second, self.product, export)
        self.assertEqual(manifest['carried'], [odex])
        self.assertEqual((export / apk).read_text(), 'v3')

    def test_previous_export_of_another_module_or_a_dropped_file_is_not_carried(self):
        apk = 'system_ext/priv-app/SystemUI/SystemUI.apk'
        self.module_info({'SystemUI': {'installed': [f'{PRODUCT}/{apk}']}})
        self.write(apk, 'v1', age=3600)
        marker = self.root / 'marker'
        marker.touch()
        export = self.root / 'export'
        export.mkdir()
        for previous in ({'schema': 'taku.l2-export/1', 'module': 'services', 'files': [{'path': apk}]},
                         {'schema': 'taku.l2-export/1', 'module': 'SystemUI',
                          'files': [{'path': 'system_ext/priv-app/SystemUI/Removed.apk'}]}):
            with self.subTest(previous=previous):
                (export / 'l2-manifest.json').write_text(json.dumps(previous))
                self.assertEqual(select.export('SystemUI', marker, self.product, export)['files'], [])

    def test_unreadable_previous_manifest_stops_without_clearing(self):
        apk = 'system_ext/priv-app/SystemUI/SystemUI.apk'
        self.module_info({'SystemUI': {'installed': [f'{PRODUCT}/{apk}']}})
        self.write(apk, 'v1', age=3600)
        marker = self.root / 'marker'
        marker.touch()
        export = self.root / 'export'
        (export / 'system_ext').mkdir(parents=True)
        (export / 'system_ext/pending').write_text('undelivered')
        for broken in ('{', '[]', '{"schema": "other/1"}', '{"schema": "taku.l2-export/1", "files": [{}]}'):
            with self.subTest(broken=broken):
                (export / 'l2-manifest.json').write_text(broken)
                with self.assertRaisesRegex(ValueError, 'unreadable'):
                    select.export('SystemUI', marker, self.product, export)
                self.assertEqual((export / 'system_ext/pending').read_text(), 'undelivered')

    def test_leftover_manifest_tmp_stops_unless_the_incomplete_manifest_lists_the_selection(self):
        apk = 'system_ext/priv-app/SystemUI/SystemUI.apk'
        self.module_info({'SystemUI': {'installed': [f'{PRODUCT}/{apk}']}})
        self.write(apk, 'v2', age=3600)
        marker = self.root / 'marker'
        marker.touch()
        export = self.root / 'export'
        export.mkdir()
        tmp = export / 'l2-manifest.json.tmp'
        for formal, stops in ((None, True), ('{', True),
                              ({'complete': True, 'files': []}, True),
                              ({'complete': False, 'files': [], 'module': 'services'}, True),
                              ({'complete': False, 'files': [{'path': apk}]}, False)):
            with self.subTest(formal=formal):
                manifest = export / 'l2-manifest.json'
                if formal is None:
                    manifest.unlink(missing_ok=True)
                else:
                    manifest.write_text(formal if isinstance(formal, str) else json.dumps(
                        {'schema': 'taku.l2-export/1', 'module': 'SystemUI', **formal}))
                tmp.write_text(json.dumps({'schema': 'taku.l2-export/1', 'module': 'SystemUI',
                                           'complete': False, 'files': [{'path': apk}]}))
                if stops:
                    with self.assertRaisesRegex(ValueError, 'Interrupted export'):
                        select.export('SystemUI', marker, self.product, export)
                    self.assertTrue(tmp.is_file())
                else:
                    result = select.export('SystemUI', marker, self.product, export)
                    self.assertEqual([f['path'] for f in result['files']], [apk])
                    self.assertFalse(tmp.exists())

    def test_rejects_missing_module_and_paths_outside_syncable_partitions(self):
        marker = self.root / 'marker'
        marker.touch()
        self.module_info({'Boot': {'installed': [f'{PRODUCT}/boot.img']},
                          'Escape': {'installed': ['out/host/linux-x86/bin/tool']}})
        for module, message in [('Missing', 'absent'), ('Boot', 'only covers'), ('Escape', 'outside')]:
            with self.subTest(module=module):
                with self.assertRaisesRegex(ValueError, message):
                    select.export(module, marker, self.product, self.root / 'export')


class ContainerTest(unittest.TestCase):
    machine = {'soongGoMemoryLimitGiB': 24, 'soongGoMaxProcs': 4, 'r8SerialGc': True}

    def test_script_is_valid_bash_with_module_build_and_inline_selector(self):
        script = l2.container_script('SystemUI', 56, self.machine)
        self.assertIn('m -j56 SystemUI\n', script)
        self.assertIn('export TAKU_R8_SERIAL_GC=1', script)
        self.assertIn('GOMEMLIMIT=24GiB', script)
        self.assertIn(select.__doc__.splitlines()[0], script)
        lock = script.index('exec 9>.taku-builder.lock')
        self.assertLess(script.index('cd /src'), lock)
        self.assertLess(lock, script.index('flock -n 9'))
        self.assertLess(script.index('flock -n 9'), script.index('m -j56'))
        self.assertIn('export BUILD_USERNAME=taku BUILD_HOSTNAME=pixel9-builder WITH_AVB=true', script)
        self.assertIn('fifo_guard=$!', script)
        self.assertIn('trap cleanup EXIT', script)
        subprocess.run(['bash', '-n'], input=script, text=True, check=True)

    def inspect(self, running=False, mounts=None):
        mounts = mounts if mounts is not None else [
            {'Type': 'volume', 'Name': 'taku-src', 'Destination': '/src', 'RW': True},
            {'Type': 'volume', 'Name': 'taku-ref', 'Destination': '/reference', 'RW': False},
            {'Type': 'bind', 'Source': '/snap/abc', 'Destination': '/taku', 'RW': False},
            {'Type': 'bind', 'Source': '/out', 'Destination': '/results', 'RW': True}]
        return json.dumps([{'State': {'Running': running}, 'Mounts': mounts}])

    def test_reuses_last_build_mounts_but_never_its_results_or_a_running_build(self):
        builder = l2.Builder('taku@builder', 'sudo docker', '/var/tmp/l2')
        with mock.patch.object(l2, 'run', return_value=self.inspect()) as run:
            mounts = l2.last_build_mounts(builder, 'taku-pixel9-android17-build')
        self.assertEqual(run.call_args.args[0][:4], ['ssh', '-o', 'BatchMode=yes', 'taku@builder'])
        self.assertIn('sudo docker container inspect taku-pixel9-android17-build', run.call_args.args[0][4])
        self.assertIn('type=volume,source=taku-src,target=/src', mounts)
        self.assertIn('type=volume,source=taku-ref,target=/reference,readonly', mounts)
        self.assertIn('type=bind,source=/snap/abc,target=/taku,readonly', mounts)
        self.assertFalse(any('/results' in m for m in mounts))
        with mock.patch.object(l2, 'run', return_value=self.inspect(running=True)):
            with self.assertRaisesRegex(ValueError, 'is running'):
                l2.last_build_mounts(builder, 'x')
        with mock.patch.object(l2, 'run', return_value=self.inspect(mounts=[])):
            with self.assertRaisesRegex(ValueError, 'writable /src'):
                l2.last_build_mounts(builder, 'x')


@unittest.skipUnless(shutil.which('rsync'), 'rsync is required')
class FetchTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.export = self.root / 'export'
        product = self.root / PRODUCT
        product.mkdir(parents=True)
        (product / 'module-info.json').write_text(json.dumps(
            {'SystemUI': {'installed': [f'{PRODUCT}/system_ext/priv-app/SystemUI/SystemUI.apk']}}))
        (self.root / 'marker').touch()
        apk = product / 'system_ext/priv-app/SystemUI/SystemUI.apk'
        apk.parent.mkdir(parents=True)
        apk.write_text('fresh')
        cwd = os.getcwd()
        os.chdir(self.root)
        self.addCleanup(os.chdir, cwd)
        select.export('SystemUI', self.root / 'marker', Path(PRODUCT), self.export)

    def test_rsync_mirrors_only_the_export_and_verifies_checksums(self):
        staging = self.root / 'staging'
        (staging / 'system').mkdir(parents=True)
        (staging / 'system/previous-run').write_text('stale')
        builder = l2.Builder('local', 'docker', str(self.export))
        manifest = l2.fetch(builder, staging, 'SystemUI')
        self.assertEqual([f['path'] for f in manifest['files']],
                         ['system_ext/priv-app/SystemUI/SystemUI.apk'])
        self.assertFalse((staging / 'system/previous-run').exists())
        (self.export / 'system_ext/priv-app/SystemUI/SystemUI.apk').write_text('tampered')
        with self.assertRaisesRegex(ValueError, 'checksum'):
            l2.fetch(builder, staging, 'SystemUI')

    def test_export_from_another_module_is_never_synced(self):
        builder = l2.Builder('local', 'docker', str(self.export))
        with self.assertRaisesRegex(ValueError, "belongs to module 'SystemUI', not 'services'"):
            l2.fetch(builder, self.root / 'staging', 'services')
        manifest = json.loads((self.export / 'l2-manifest.json').read_text())
        manifest['schema'] = 'other/1'
        (self.export / 'l2-manifest.json').write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, 'belongs to module'):
            l2.fetch(builder, self.root / 'staging', 'SystemUI')


class FakeDevice:
    """adb double: `sync` copies the staged partition tree, `sha256sum` hashes what it holds.

    Like a userdebug device, adbd starts (and comes back after a reboot) as the shell UID:
    remount, sync, kill and stop/start are refused until `adb root`.
    """

    def __init__(self, remount_output='remount succeeded\n'):
        self.calls = []
        self.files = {}  # absolute device path -> bytes
        self.sync_failures = 0
        self.sync_failures_after_write = 0
        self.sync_drops = False
        self.kill_failures = 0  # adb transport error before the kill reaches the device
        self.kills_ignored = 0  # kill sent, but the process does not come back in time
        self.pids = {'com.android.systemui': ['100'], 'system_server': ['50'],
                     'com.android.launcher3': ['200']}
        self.remount_output = remount_output
        self.rooted = False
        self.props = {'ro.product.device': 'tokay', 'ro.build.type': 'userdebug',
                      'sys.boot_completed': '1'}

    def __call__(self, *args, check=True, env=None):
        self.calls.append((args, env))
        if args[0] == 'root':
            self.rooted = True
            return 'restarting adbd as root\n'
        if args[0] == 'remount':
            if not self.rooted:
                return 'Not running as root. Try "adb root" first.\n'
            return self.remount_output  # A reboot request repeats until the device reboots.
        if args[0] == 'reboot':
            self.remount_output = 'remount succeeded\n'
            self.rooted = False
        if args[0] == 'get-state':
            return 'device\n'
        if args[0] == 'sync':
            if not self.rooted:
                raise RuntimeError('adb sync exited 1: remote couldn\'t create file: Permission denied')
            if self.sync_failures:
                self.sync_failures -= 1
                raise RuntimeError('adb sync exited 1: protocol fault (could not read status)')
            tree = Path(env['ANDROID_PRODUCT_OUT']) / args[1]
            for path in sorted(tree.rglob('*')) if tree.is_dir() else []:
                if path.is_file() and not self.sync_drops:
                    self.files['/' + path.relative_to(tree.parent).as_posix()] = path.read_bytes()
            if self.sync_failures_after_write:
                self.sync_failures_after_write -= 1
                raise RuntimeError('adb sync exited 1: device offline after the last write')
        return ''

    def shell(self, command, check=True):
        self.calls.append((('shell', command), None))
        if command.startswith('sha256sum '):
            words = shlex.split(command)
            if words[-1] != '2>/dev/null':
                raise AssertionError('sha256sum must not mix stderr into its output: ' + command)
            return '\n'.join(f'{hashlib.sha256(self.files[p]).hexdigest()}  {p}'
                             for p in words[1:-1] if p in self.files)
        if command.startswith('getprop '):
            return self.props[command.split()[1]]
        if command.startswith('pidof '):
            return ' '.join(self.pids.get(command.split()[1], []))
        if (command.startswith('kill ') or command in ('stop', 'start')) and not self.rooted:
            # shell (UID 2000) may not signal app/system processes or write ctl.stop/ctl.start.
            raise RuntimeError(f'adb shell {command} exited 1: Operation not permitted')
        if command.startswith('kill ') and self.kill_failures:
            self.kill_failures -= 1
            raise RuntimeError("adb exited 1: error: device '%s' not found" % 'X')
        if command.startswith('kill ') and self.kills_ignored:
            self.kills_ignored -= 1
            return ''
        if command.startswith('kill '):
            for name, pids in self.pids.items():
                if pids and pids[0] in command.split()[1:]:
                    self.pids[name] = [str(int(pids[0]) + 1)]
        if command == 'start':
            self.pids['system_server'] = ['51']
        if command == l2.LAUNCHER_WAKE:
            self.pids['com.android.launcher3'] = [str(int(self.pids['com.android.launcher3'][0]) + 1)]
            return 'Result: Bundle[{result={"tasks":[]}}]'
        if command == 'pm path android':
            return 'package:/system/framework/framework-res.apk'
        return ''

    pid = l2.Device.pid
    wait = l2.Device.wait


class DeviceFlowTest(unittest.TestCase):
    def test_rejects_wrong_device_or_user_build_before_writing(self):
        device = FakeDevice()
        device.props['ro.product.device'] = 'mt6897'
        with self.assertRaisesRegex(ValueError, 'expected tokay'):
            l2.check_device(device, 'tokay')
        device.props.update({'ro.product.device': 'tokay', 'ro.build.type': 'user'})
        with self.assertRaisesRegex(ValueError, 'userdebug'):
            l2.check_device(device, 'tokay')
        self.assertFalse(any(c[0][0] in ('root', 'remount', 'sync') for c in device.calls))

    def test_remount_reboot_needs_explicit_permission(self):
        device = FakeDevice('Now reboot your device for settings to take effect\n')
        with self.assertRaisesRegex(ValueError, '--allow-reboot'):
            l2.remount(device, allow_reboot=False)
        self.assertFalse(any(c[0][0] == 'reboot' for c in device.calls))
        device = FakeDevice('Now reboot your device for settings to take effect\n')
        l2.remount(device, allow_reboot=True)
        self.assertEqual([c[0][0] for c in device.calls if c[0][0] in ('reboot', 'remount')],
                         ['remount', 'reboot', 'remount'])

    def test_sync_only_touched_partitions_and_restart_waits_for_new_process(self):
        device = FakeDevice()
        manifest = {'files': [{'path': 'system_ext/priv-app/SystemUI/SystemUI.apk'},
                              {'path': 'system_ext/priv-app/SystemUI/oat/arm64/SystemUI.odex'}]}
        l2.ensure_root(device)  # remount() always roots first
        self.assertEqual(l2.sync(device, Path('/staging/SystemUI'), manifest), ['system_ext'])
        device.rooted = False  # restart() must not depend on that
        sync_call, = [c for c in device.calls if c[0][0] == 'sync']
        self.assertEqual(sync_call, (('sync', 'system_ext'), {'ANDROID_PRODUCT_OUT': '/staging/SystemUI'}))
        self.assertEqual(l2.restart(device, 'SystemUI', 5), ['101'])
        self.assertEqual(l2.restart(device, 'services', 5), ['51'])
        self.assertEqual(l2.restart(device, 'Launcher3QuickStep', 5), ['202'])
        commands = [c[0][1] for c in device.calls if c[0][0] == 'shell']
        self.assertIn(l2.LAUNCHER_WAKE, commands)
        self.assertFalse(any('category.HOME' in c for c in commands))

    def test_restart_times_out_when_process_does_not_come_back(self):
        device = FakeDevice()
        device.shell = lambda command, check=True: '100' if command.startswith('pidof') else ''
        with self.assertRaises(TimeoutError):
            l2.restart(device, 'SystemUI', 0.3)


@unittest.skipUnless(shutil.which('rsync'), 'rsync is required')
class RetryFlowTest(Workspace):
    """Two real runs of main(): real selector/export/rsync fetch; only `m` and adb are doubles."""
    APK = 'system_ext/priv-app/SystemUI/SystemUI.apk'
    ODEX = 'system_ext/priv-app/SystemUI/oat/arm64/SystemUI.odex'

    def setUp(self):
        super().setUp()
        self.module, self.export_name = 'SystemUI', 'export'
        self.module_info({'SystemUI': {'installed': [f'{PRODUCT}/{self.APK}']}})
        self.write(self.APK, 'v1', age=7200)
        self.write(self.ODEX, 'v1 odex', age=7200)
        self.device = FakeDevice()
        self.device.files = {'/' + self.APK: b'v1', '/' + self.ODEX: b'v1 odex'}
        self.builds = []
        patches = [mock.patch.object(l2, 'build', self.fake_build),
                   mock.patch.object(l2, 'Device', lambda adb, serial: self.device)]
        for patch in patches:
            patch.start()
            self.addCleanup(patch.stop)

    def fake_build(self, args, builder, machine, image, name):
        """Mirror container_script: fresh marker, `m`, then the real selector on its export dir."""
        content = self.builds.pop(0)
        marker = self.root / 'marker'
        marker.write_text('')
        now = marker.stat().st_mtime
        for relative, text in ((self.APK, content), (self.ODEX, content + ' odex')):
            path = self.product / relative
            if path.read_text() != text:
                path.write_text(text)
                os.utime(path, (now + 1,) * 2)
            else:
                os.utime(path, (now - 100,) * 2)  # ninja no-op: older than the new marker
        select.export(args.module, marker, Path(PRODUCT), Path(builder.export_dir), 1.0)

    def main(self, *extra):
        return l2.main([self.module, '--serial', 'X', '--export-dir', str(self.root / self.export_name),
                        '--staging', str(self.root / 'staging'), '--timeout', '2', *extra])

    def device_actions(self):
        return [c[0][0] for c in self.device.calls if c[0][0] in ('root', 'remount', 'reboot', 'sync')]

    def assert_delivered(self, version):
        self.assertEqual(self.device.files['/' + self.APK], version.encode())
        self.assertEqual(self.device.files['/' + self.ODEX], (version + ' odex').encode())

    def test_reboot_prompt_then_rerun_with_no_op_build_delivers(self):
        for extra in (('--allow-reboot',), ('--allow-reboot', '--skip-build')):
            with self.subTest(rerun=extra):
                self.device.remount_output = 'Now reboot your device for settings to take effect\n'
                self.device.calls.clear()
                version = 'v%d' % (len(self.device.files['/' + self.APK]) + 10)
                self.builds = [version, version]
                with self.assertRaisesRegex(ValueError, '--allow-reboot --skip-build'):
                    self.main()
                self.assertNotIn('sync', self.device_actions())
                self.assertNotEqual(self.device.files['/' + self.APK], version.encode())
                before = self.device.pids['com.android.systemui']
                self.assertEqual(self.main(*extra), 0)
                self.assert_delivered(version)
                self.assertEqual(self.device_actions().count('reboot'), 1)
                self.assertNotEqual(self.device.pids['com.android.systemui'], before)
                self.assertEqual(self.builds, [] if '--skip-build' not in extra else [version])

    def test_failed_transfer_then_rerun_with_no_op_build_delivers(self):
        real_fetch = l2.fetch
        failures = {'fetch': 1}

        def flaky_fetch(*args):
            if failures['fetch']:
                failures['fetch'] -= 1
                raise RuntimeError('rsync exited 12: connection unexpectedly closed')
            return real_fetch(*args)

        for stage in ('fetch', 'adb sync'):
            with self.subTest(stage=stage), mock.patch.object(l2, 'fetch', flaky_fetch):
                version = 'v-' + stage.replace(' ', '-')
                self.builds = [version, version]
                failures['fetch'] = 1 if stage == 'fetch' else 0
                self.device.sync_failures = 1 if stage == 'adb sync' else 0
                with self.assertRaises(RuntimeError):
                    self.main()
                before = self.device.pids['com.android.systemui']
                self.assertEqual(self.main(), 0)
                self.assert_delivered(version)
                self.assertNotEqual(self.device.pids['com.android.systemui'], before)

    def test_delivered_export_is_only_restarted_on_a_no_op_rerun(self):
        self.builds = ['v2', 'v2']
        self.assertEqual(self.main(), 0)
        self.assert_delivered('v2')
        self.device.calls.clear()
        before = self.device.pids['com.android.systemui']
        report = self.root / 'report.json'
        self.assertEqual(self.main('--report', str(report)), 0)
        self.assertEqual(self.device_actions(), ['root'], 'no remount/sync when every sha256 matches')
        self.assertNotEqual(self.device.pids['com.android.systemui'], before)
        result = json.loads(report.read_text())
        self.assertEqual(result['pending'], [])
        self.assertEqual(result['newPid'], self.device.pids['com.android.systemui'])

    def test_failed_restart_after_delivery_is_completed_by_a_no_op_rerun(self):
        for stage in ('sync error after every write', 'adb error before kill', 'restart wait timeout'):
            with self.subTest(stage=stage):
                version = 'v-' + stage.split()[0]
                self.builds = [version, version]
                self.device.sync_failures_after_write = int(stage.startswith('sync'))
                self.device.kill_failures = int(stage.startswith('adb'))
                self.device.kills_ignored = int(stage.startswith('restart'))
                before = self.device.pids['com.android.systemui']
                with self.assertRaises((RuntimeError, TimeoutError)):
                    self.main()
                self.assert_delivered(version)  # on disk...
                self.assertEqual(self.device.pids['com.android.systemui'], before)  # ...but not live
                self.device.calls.clear()
                report = self.root / 'report.json'
                self.assertEqual(self.main('--report', str(report)), 0)
                self.assertNotEqual(self.device.pids['com.android.systemui'], before)
                self.assertNotIn('sync', self.device_actions())
                self.assertEqual(json.loads(report.read_text())['newPid'],
                                 self.device.pids['com.android.systemui'])

    def test_restart_only_rerun_regains_root_after_adbd_falls_back_to_shell(self):
        for module, apk, odex, process in (
                ('SystemUI', self.APK, self.ODEX, 'com.android.systemui'),
                ('services', 'system/framework/services.jar', 'system/framework/oat/arm64/services.odex',
                 'system_server')):
            with self.subTest(module=module):
                self.module, self.APK, self.ODEX = module, apk, odex
                self.module_info({module: {'installed': [f'{PRODUCT}/{apk}']}})
                self.write(apk, 'v1', age=7200)
                self.write(odex, 'v1 odex', age=7200)
                self.builds = ['v2', 'v2']
                self.device.kill_failures = int(module == 'SystemUI')  # files land, restart fails
                if module == 'services':
                    real_shell = FakeDevice.shell

                    def stop_drops(device, command, check=True, state={'failed': False}):
                        if command == 'stop' and not state['failed']:
                            state['failed'] = True
                            raise RuntimeError("adb exited 1: error: device 'X' not found")
                        return real_shell(device, command, check)
                    self.device.shell = stop_drops.__get__(self.device)
                with self.assertRaises(RuntimeError):
                    self.main()
                self.assert_delivered('v2')
                self.device.rooted = False  # USB reconnect / adbd restart: back to the shell UID
                self.device.calls.clear()
                before = self.device.pids[process]
                report = self.root / 'report.json'
                self.assertEqual(self.main('--report', str(report)), 0)
                self.assertEqual(self.device_actions(), ['root'])
                self.assertNotEqual(self.device.pids[process], before)
                self.assertEqual(json.loads(report.read_text())['newPid'], self.device.pids[process])
                self.device.shell = FakeDevice.shell.__get__(self.device)

    def test_failed_manifest_rename_never_ends_in_a_partial_delivery(self):
        real_replace = Path.replace
        for previous in ('empty', 'apk only'):
            for failing in (1, 2):  # 1: the pending (incomplete) manifest, 2: the complete one
                with self.subTest(previous=previous, failing_rename=failing):
                    self.export_name = f'export-{previous.replace(" ", "-")}-{failing}'
                    export = self.root / self.export_name / 'SystemUI'
                    export.mkdir(parents=True)
                    self.write(self.APK, 'v1', age=7200)
                    self.write(self.ODEX, 'v1 odex', age=7200)
                    self.device.files = {'/' + self.APK: b'v1', '/' + self.ODEX: b'v1 odex'}
                    files = [] if previous == 'empty' else [
                        {'path': self.APK, 'bytes': 2, 'sha256': hashlib.sha256(b'v1').hexdigest()}]
                    (export / 'l2-manifest.json').write_text(json.dumps(
                        {'schema': 'taku.l2-export/1', 'module': 'SystemUI', 'complete': True,
                         'files': files, 'carried': [], 'buildSeconds': 1.0}))
                    renames = []

                    def flaky_replace(path, target):
                        if path.name == 'l2-manifest.json.tmp':
                            renames.append(path)
                            if len(renames) == failing:
                                raise OSError(5, 'Input/output error', str(target))
                        return real_replace(path, target)

                    self.builds = ['v2']
                    with mock.patch.object(Path, 'replace', flaky_replace):
                        with self.assertRaises(OSError):
                            self.main()
                    pending = export / 'l2-manifest.json.tmp'
                    self.assertTrue(pending.is_file())
                    self.device.calls.clear()
                    with self.assertRaisesRegex(ValueError, 'Staging differs|export is incomplete'):
                        self.main('--skip-build')  # never fetch a half-written export
                    if failing == 1:
                        # The leftover is the only record of the v2 selection: stop, keep it.
                        self.builds = ['v2']  # `m` rebuilds nothing now
                        with self.assertRaisesRegex(ValueError, 'Interrupted export'):
                            self.main()
                        self.assertTrue(pending.is_file(), 'the pending selection must survive the rerun')
                        # The documented recovery: move the manifest into place and rerun.
                        pending.rename(export / 'l2-manifest.json')
                    self.assertNotIn('sync', self.device_actions())
                    self.assertEqual(self.device.files['/' + self.APK], b'v1')
                    before = self.device.pids['com.android.systemui']
                    self.builds = ['v2']
                    self.assertEqual(self.main(), 0)
                    self.assert_delivered('v2')
                    self.assertNotEqual(self.device.pids['com.android.systemui'], before)

    def test_interrupted_export_is_carried_in_full_by_a_no_op_rerun(self):
        self.builds = ['v1']  # nothing rebuilt: a valid, empty previous manifest
        self.assertEqual(self.main(), 0)
        self.assertEqual(json.loads((self.root / 'export/SystemUI/l2-manifest.json').read_text())['files'], [])
        real_copy, copies = shutil.copy2, []

        def flaky_copy(source, destination, **kwargs):
            copies.append(source)
            if len(copies) == 2:
                raise OSError(5, 'Input/output error', str(destination))
            return real_copy(source, destination, **kwargs)

        self.builds = ['v2']
        with mock.patch.object(select.shutil, 'copy2', flaky_copy):
            with self.assertRaises(OSError):
                self.main()
        self.assertEqual(len(copies), 2)
        self.assertEqual(self.device.files['/' + self.APK], b'v1')
        with self.assertRaisesRegex(ValueError, 'incomplete'):
            self.main('--skip-build')  # the interrupted export is never synced as is
        self.assertNotIn('sync', self.device_actions())
        before = self.device.pids['com.android.systemui']
        self.builds = ['v2']  # `m` is now a no-op: both files are older than the new marker
        self.assertEqual(self.main(), 0)
        self.assert_delivered('v2')
        self.assertNotEqual(self.device.pids['com.android.systemui'], before)

    def test_sync_that_does_not_land_the_manifest_sha_fails_without_restart(self):
        self.builds = ['v2']
        self.device.sync_drops = True
        before = self.device.pids['com.android.systemui']
        with self.assertRaisesRegex(ValueError, 'does not serve the exported sha256'):
            self.main()
        self.assertEqual(self.device.pids['com.android.systemui'], before)
        self.assertTrue((self.root / 'export/SystemUI' / self.APK).is_file(), 'export must be kept')


class CliTest(unittest.TestCase):
    def invoke(self, *args):
        return subprocess.run([sys.executable, ROOT / 'scripts/push-l2-module.py', *args],
                              capture_output=True, text=True)

    def test_dry_run_and_argument_validation(self):
        for module in l2.MODULES:
            result = self.invoke(module, '--serial', 'emulator-5554', '--dry-run')
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn('rsync -az', result.stdout)
        env = {**os.environ, 'TAKU_BUILD_MACHINE': 'macmini-m4-pro-64g'}
        result = subprocess.run([sys.executable, ROOT / 'scripts/push-l2-module.py', 'SystemUI',
                                 '--serial', 'x', '--machine-profile', 'cloud-c3d-standard-60', '--dry-run'],
                                capture_output=True, text=True, env=env)
        self.assertIn('machine profile cloud-c3d-standard-60: ninjaJobs=56', result.stdout, result.stderr)
        for args in [('SystemUI',), ('Settings', '--serial', 'x'),
                     ('SystemUI', '--serial=--help'),
                     ('SystemUI', '--serial', 'x', '--builder', 'host;rm -rf /'),
                     ('SystemUI', '--serial', 'x', '--export-dir', '../escape')]:
            with self.subTest(args=args):
                self.assertEqual(self.invoke(*args, '--dry-run').returncode, 2)


if __name__ == '__main__':
    unittest.main()
