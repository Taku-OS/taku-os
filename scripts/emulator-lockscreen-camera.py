#!/usr/bin/env python3
"""Opt-in simulated flashlight/camera setup for one local development AVD."""
import argparse
import json
from pathlib import Path
import re
import shlex
import subprocess
import time


def prepare(config):
    avd = config['avd']
    if not re.fullmatch(r'[A-Za-z0-9_-][A-Za-z0-9_.-]*', avd):
        raise ValueError('Invalid AVD name')
    path = Path(config['avd_home']) / (avd + '.avd') / 'config.ini'
    original = path.read_text()
    updated = original
    for key in ('hw.camera.back', 'hw.camera.front'):
        updated, count = re.subn(r'(?m)^\s*' + re.escape(key) + r'\s*=.*$', key + '=emulated', updated)
        if not count:
            updated = updated.rstrip('\n') + '\n' + key + '=emulated\n'
    if updated != original:
        backup = path.with_name('config.ini.before-lockscreen-camera')
        if not backup.exists():
            backup.write_text(original)
        path.write_text(updated)


def configure(config):
    port = int(config['port'])
    if port % 2 or not 5554 <= port <= 5682:
        raise ValueError('Invalid emulator port')
    command = [str(Path(config['sdk']) / 'platform-tools/adb'), '-s', f'emulator-{port}']

    def adb(*args):
        return subprocess.check_output(command + list(args), text=True, stderr=subprocess.STDOUT,
                                       timeout=45).strip()

    def shell(*args):
        return adb('shell', shlex.join(args))

    def shortcuts():
        value = json.loads(shell('cmd', 'statusbar', 'lockscreen', 'shortcuts'))
        if not value.get('ok'):
            raise RuntimeError(value)
        return value

    def available():
        return any(s['id'] == 'flashlight' and s['enabled'] for s in shortcuts()['shortcuts'])

    if (adb('emu', 'avd', 'name').splitlines()[0] != config['avd']
            or shell('getprop', 'ro.boot.qemu') != '1'):
        raise RuntimeError('Connected device does not match the selected emulator')
    restarted = False
    if shell('getprop', 'vendor.qemu.sf.fake_camera') != 'both' or not available():
        original_uid = shell('id', '-u')
        try:
            if original_uid != '0':
                adb('root')
                adb('wait-for-device')
            if shell('id', '-u') != '0':
                raise RuntimeError('Live camera repair requires a userdebug emulator with adb root')
            if shell('getprop', 'vendor.qemu.sf.fake_camera') != 'both':
                shell('setprop', 'vendor.qemu.sf.fake_camera', 'both')
                shell('setprop', 'ctl.restart', 'vendor.camera-provider-2-7-google')
                time.sleep(3)
            # FlashlightController caches the camera ID. Refresh only when the new camera is unseen.
            if not available():
                pid = shell('pidof', 'com.android.systemui')
                if not pid.isdigit():
                    raise RuntimeError('Cannot identify one running SystemUI process')
                shell('kill', pid)
                restarted = True
            deadline = time.monotonic() + 45
            while time.monotonic() < deadline:
                try:
                    if available():
                        break
                except (subprocess.SubprocessError, ValueError, RuntimeError):
                    pass
                time.sleep(1)
            else:
                raise RuntimeError('Simulated flashlight unavailable; inspect camera provider')
        finally:
            if original_uid != '0':
                adb('unroot')
                adb('wait-for-device')
    wanted = {'bottom_start': ['flashlight'], 'bottom_end': ['camera']}
    selected = {s['id']: s['selected'] for s in shortcuts()['slots']}
    for slot, selection in wanted.items():
        if selected.get(slot) != selection:
            result = json.loads(shell('cmd', 'statusbar', 'lockscreen', 'shortcuts', 'set', slot, selection[0]))
            if not result.get('ok'):
                raise RuntimeError(result)
    result = shortcuts()
    selected = {s['id']: s['selected'] for s in result['slots']}
    if any(selected.get(slot) != selection for slot, selection in wanted.items()):
        raise RuntimeError('Shortcut selection did not persist')
    print(json.dumps({'ok': True, 'systemuiRestarted': restarted, 'shortcuts': result}))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--startup-config', type=Path, required=True,
                        help='Local JSON with avd, avd_home, port and sdk; never selects a device implicitly')
    parser.add_argument('--prepare-only', action='store_true', help='Save AVD camera modes before cold start')
    args = parser.parse_args()
    config = json.loads(args.startup_config.read_text())
    prepare(config)
    if not args.prepare_only:
        configure(config)


if __name__ == '__main__':
    main()
