"""Exercise the production builder and approval card on a provisioned, disposable AOSP emulator."""
import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET

PACKAGE = 'org.agentos.localapp.installtest'
REMOTE = '/data/local/agentos/localapp-install-test'
CLI = ['su', '1000', 'env', 'CLASSPATH=/system_ext/framework/agentos-task-broker.jar',
       'app_process', '/system/bin', 'org.agentos.lab.LocalAppCli']
MANIFEST = ('<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{package}" android:versionCode="{version}">'
            '<uses-sdk android:minSdkVersion="30" android:targetSdkVersion="{sdk}"/>{extra}'
            '<queries><provider android:authorities="org.agentos.localinstaller"/></queries>'
            '<application android:label="Local install test"><activity android:name="org.agentos.localapp.installtest.Main" '
            'android:exported="true"><intent-filter><action android:name="android.intent.action.MAIN"/>'
            '<category android:name="android.intent.category.LAUNCHER"/></intent-filter></activity></application></manifest>')
MAIN = """package org.agentos.localapp.installtest;
public class Main extends android.app.Activity {
    @Override public void onCreate(android.os.Bundle state) {
        super.onCreate(state);
        try {
            getContentResolver().call(android.net.Uri.parse("content://org.agentos.localinstaller"), "check", null, null);
            throw new AssertionError("An ordinary app reached the trusted installer");
        } catch (SecurityException rejected) { /* The platform or the provider must deny this caller. */ }
        var prefs = getSharedPreferences("state", 0);
        int launches = prefs.getInt("launches", 0) + 1;
        prefs.edit().putInt("launches", launches).commit();
        android.widget.TextView view = new android.widget.TextView(this);
        view.setText("Local test launch " + launches);
        setContentView(view);
    }
}"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('serial')
    parser.add_argument('--save-installed-apk', type=Path, help='Save the public installed APK for a second emulator')
    parser.add_argument('--foreign-base', type=Path, help='An installed APK saved by this test on the first emulator')
    args = parser.parse_args()
    if not re.fullmatch(r'emulator-[0-9]+', args.serial):
        parser.error('A disposable emulator serial is required')
    adb = ['adb', '-s', args.serial]

    def call(*cmd, check=True):
        return subprocess.run([*adb, *cmd], capture_output=True, text=True, check=check, timeout=90).stdout.strip()

    def shell(*cmd, **kwargs):
        return call('shell', *cmd, **kwargs)

    assert shell('getprop', 'ro.kernel.qemu') == '1'
    assert shell('getprop', 'ro.build.version.sdk') == '36'
    assert shell('getprop', 'ro.product.cpu.abi') == 'arm64-v8a'
    assert shell('getenforce') == 'Enforcing'
    assert not shell('pm', 'path', PACKAGE, check=False), 'Use a fresh emulator'
    shell('mkdir', REMOTE)
    try:
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            (work / 'Main.java').write_text(MAIN)
            shell('mkdir', REMOTE + '/src')
            call('push', str(work / 'Main.java'), REMOTE + '/src/Main.java')
            shell('chown', '-R', 'system:system', REMOTE)

            def manifest(version, package=PACKAGE, sdk=36, extra=''):
                path = work / 'AndroidManifest.xml'
                path.write_text(MANIFEST.format(version=version, package=package, sdk=sdk, extra=extra))
                call('push', str(path), REMOTE + '/AndroidManifest.xml')

            def refuse(input_apk, reason):
                result = subprocess.run([*adb, 'shell', *CLI, input_apk], capture_output=True, text=True, timeout=30)
                assert result.returncode != 0 and reason in result.stdout + result.stderr, result

            def reject_manifest(reason, **changes):
                manifest(1, **changes)
                output = REMOTE + '/rejected.apk'
                shell('su', '1000', 'env', 'LD_LIBRARY_PATH=/system_ext/lib64/taku-app-kit',
                      '/system_ext/bin/taku-app-kit/aapt2', 'link', '-I', '/data/local/agentos/toolchain/android.jar',
                      '--manifest', REMOTE + '/AndroidManifest.xml', '-o', output)
                refuse(output, reason)

            denied = subprocess.run([*adb, 'shell', 'su', '2000', 'content', 'call', '--uri',
                                     'content://org.agentos.localinstaller', '--method', 'begin'],
                                    capture_output=True, text=True, timeout=15)
            assert 'Permission Denial' in denied.stdout + denied.stderr or 'Untrusted installer caller' in denied.stdout + denied.stderr
            reject_manifest('namespace', package='org.agentos.outside')
            reject_manifest('Target SDK', sdk=35)
            for permission in ('REQUEST_INSTALL_PACKAGES', 'SYSTEM_ALERT_WINDOW', 'BIND_ACCESSIBILITY_SERVICE',
                               'READ_SMS', 'RECEIVE_SMS', 'CALL_PHONE', 'MANAGE_EXTERNAL_STORAGE',
                               'WRITE_SETTINGS', 'QUERY_ALL_PACKAGES', 'CAMERA', 'INSTALL_PACKAGES'):
                reject_manifest('allowlist', extra=f'<uses-permission android:name="android.permission.{permission}"/>')
            refuse(shell('pm', 'path', 'org.agentos.surfaces').removeprefix('package:'), 'Expected an unsigned build')
            print('Rejected shell, foreign namespace, older SDK, 11 prohibited permissions and pre-signed input.', flush=True)

            def decide(label):
                deadline = time.monotonic() + 45
                while time.monotonic() < deadline:
                    shell('uiautomator', 'dump', '--windows', '/data/local/tmp/localapp-approval.xml')
                    root = ET.fromstring(call('exec-out', 'cat', '/data/local/tmp/localapp-approval.xml'))
                    nodes = {n.get('text'): n for n in root.iter('node') if n.get('package') == 'org.agentos.surfaces'}
                    if PACKAGE in nodes and 'Install this local app?' in nodes and label in nodes:
                        x, y, right, bottom = map(int, re.findall(r'\d+', nodes[label].get('bounds')))
                        shell('input', 'tap', str((x + right) // 2), str((y + bottom) // 2))
                        return
                    time.sleep(.25)
                raise AssertionError('Approval card did not appear')

            def build(version, label, replace=False):
                manifest(version)
                cmd = [*adb, 'shell', 'su', '1000', 'sh', '/system_ext/etc/taku/app-kit/build-native.sh', '--install-only', REMOTE]
                with subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as p:
                    try:
                        for line in p.stdout:
                            if 'INSTALL_STATUS=waiting_for_user' in line:
                                break
                        else:
                            raise AssertionError('Build ended before approval')
                        staging = '/data/user/0/org.agentos.localinstaller/no_backup/staging'
                        assert shell('stat', '-c', '%a', staging) == '700'
                        assert shell('stat', '-c', '%a', staging + '/*.apk').splitlines() == ['600', '600']
                        denied = subprocess.run([*adb, 'shell', 'su', '2000', 'ls', staging],
                                                capture_output=True, text=True, timeout=10)
                        assert denied.returncode != 0
                        if version == 1:
                            assert not shell('pm', 'path', PACKAGE, check=False)
                        if replace:
                            shell('su', '1000', 'truncate', '-s', '0', REMOTE + '/build/aligned.apk')
                        decide(label)
                        output = p.communicate(timeout=60)[0]
                        assert p.returncode == (4 if label == 'Cancel' else 0), output
                    finally:
                        if p.poll() is None:
                            p.kill()

            def launch(expected):
                assert 'Status: ok' in shell('am', 'start', '-W', '-n', PACKAGE + '/.Main')
                shell('uiautomator', 'dump', '/data/local/tmp/localapp-launch.xml')
                assert 'Local test launch ' + str(expected) in call('exec-out', 'cat', '/data/local/tmp/localapp-launch.xml')
                apk = shell('pm', 'path', PACKAGE).removeprefix('package:')
                call('pull', apk, str(work / 'installed.apk'))
                cert = subprocess.check_output([str(Path(os.environ['ANDROID_SDK_ROOT']) / 'build-tools/36.0.0/apksigner'),
                                                'verify', '--print-certs', str(work / 'installed.apk')], text=True)
                return re.search('certificate SHA-256 digest: ([a-f0-9]+)', cert)[1]

            shell('input', 'keyevent', 'KEYCODE_WAKEUP')
            shell('wm', 'dismiss-keyguard')
            if args.foreign_base:
                tools = Path(os.environ['ANDROID_SDK_ROOT']) / 'build-tools/36.0.0'
                metadata = subprocess.check_output([tools / 'aapt2', 'dump', 'badging', args.foreign_base], text=True)
                assert metadata.startswith("package: name='" + PACKAGE + "'")
                # Seed a legacy package on a stock SDK image. A fully integrated Taku image
                # rejects this setup itself because its package manager reserves the namespace.
                setup = subprocess.run([*adb, 'install', '--no-incremental', str(args.foreign_base)],
                                       capture_output=True, text=True, timeout=60)
                if setup.returncode == 0:
                    reject_manifest('different signer')
                    assert shell('pm', 'uninstall', PACKAGE) == 'Success'
                    print('Rejected replacement of the same package signed by the other emulator.', flush=True)
                else:
                    assert 'Local apps require the system local app installer' in setup.stdout + setup.stderr
                    print('The OS rejected a foreign install before the package existed.', flush=True)
            build(1, 'Cancel')
            assert not shell('pm', 'path', PACKAGE, check=False)
            print('First install declined; package absent.', flush=True)
            build(1, 'Install', replace=True)
            first = launch(1)
            print('Approved snapshot survived source replacement and launched.', flush=True)
            shell('am', 'force-stop', 'org.agentos.localinstaller')
            build(2, 'Install')
            assert launch(2) == first
            if args.save_installed_apk:
                shutil.copyfile(work / 'installed.apk', args.save_installed_apk)
            print(f'Device certificate SHA-256 {first}', flush=True)
            print('Same signer after process restart, version upgraded, app data preserved.', flush=True)
    finally:
        shell('pm', 'uninstall', PACKAGE, check=False)
        shell('rm', '-rf', REMOTE)
        shell('rm', '-f', '/data/local/tmp/localapp-approval.xml', '/data/local/tmp/localapp-launch.xml')


if __name__ == '__main__':
    main()
