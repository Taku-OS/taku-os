#!/usr/bin/env python3
"""Host coverage for L2 module build/export/sync without a builder or device."""
import importlib.util
import json
import os
from pathlib import Path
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
    def __init__(self, remount_output='remount succeeded\n'):
        self.calls = []
        self.pids = {'com.android.systemui': ['100'], 'system_server': ['50'],
                     'com.android.launcher3': ['200']}
        self.remount_output = remount_output
        self.props = {'ro.product.device': 'tokay', 'ro.build.type': 'userdebug',
                      'sys.boot_completed': '1'}

    def __call__(self, *args, check=True, env=None):
        self.calls.append((args, env))
        if args[0] == 'remount':
            output, self.remount_output = self.remount_output, 'remount succeeded\n'
            return output
        if args[0] == 'get-state':
            return 'device\n'
        return ''

    def shell(self, command, check=True):
        self.calls.append((('shell', command), None))
        if command.startswith('getprop '):
            return self.props[command.split()[1]]
        if command.startswith('pidof '):
            return ' '.join(self.pids.get(command.split()[1], []))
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
        self.assertEqual(l2.sync(device, Path('/staging/SystemUI'), manifest), ['system_ext'])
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
