#!/usr/bin/env python3
"""Install or check the locked OpenCode files on one already-rooted ARM64 userdebug phone."""
import argparse
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import shutil
import subprocess
import sys


HERE = Path(__file__).resolve().parent
STAGE = HERE / 'downloads/stage'
LOCK = json.loads((HERE / 'runtime.lock.json').read_text())
BASE = '/data/local/agentos'
RUNTIME = 'runtimes/opencode-' + LOCK['version']
TARGETS = (RUNTIME, 'oc-ld', 'bin/opencode')


@dataclass(frozen=True)
class File:
    source: Path
    digest: str
    mode: str


def payload():
    subprocess.run([sys.executable, str(HERE / 'bootstrap.py'), '--verify'], check=True)
    if LOCK['interpreter'] != BASE + '/oc-ld':
        raise ValueError('Unexpected OpenCode loader path')
    files = {RUNTIME + '/' + item['path']: File(STAGE / item['path'], item['stagedSha256'], item['mode'])
             for item in LOCK['assets']}
    files['oc-ld'] = files[RUNTIME + '/lib/ld-musl-aarch64.so.1']
    launcher = HERE / 'opencode'
    files['bin/opencode'] = File(launcher, hashlib.sha256(launcher.read_bytes()).hexdigest(), '0700')
    return files


def adb_path():
    if adb := os.getenv('ADB') or shutil.which('adb'):
        return adb
    for sdk in (os.getenv('ANDROID_SDK_ROOT'), os.getenv('ANDROID_HOME'),
                Path.home() / 'Library/Android/sdk', Path.home() / 'Android/Sdk'):
        if sdk and (Path(sdk) / 'platform-tools/adb').is_file():
            return str(Path(sdk) / 'platform-tools/adb')
    raise ValueError('Set ADB to the path of Android platform-tools/adb')


class Device:
    def __init__(self, serial):
        if not serial.strip():
            raise ValueError('An explicit device serial is required')
        self.command = [adb_path(), '-s', serial]

    def run(self, *args):
        result = subprocess.run([*self.command, *args], capture_output=True, text=True, timeout=300)
        if result.returncode:
            raise ValueError(result.stderr.strip() or f'adb {args[0]} failed with status {result.returncode}')
        return result.stdout.strip()

    def shell(self, script):
        return self.run('shell', 'set -eu\n' + script)

    def installed_targets(self):
        # Only a prefix of the publish order can result from an interrupted install.
        if self.shell('id -u\ngetprop ro.build.type\ngetprop ro.product.cpu.abi').splitlines() != [
                '0', 'userdebug', 'arm64-v8a']:
            raise ValueError('Requires root adbd on an ARM64 userdebug build')
        found = self.shell(f"""
for dir in {BASE} {BASE}/bin {BASE}/runtimes; do
    if [ -L "$dir" ] || {{ [ -e "$dir" ] && [ ! -d "$dir" ]; }}; then
        echo "Unexpected directory: $dir" >&2
        exit 1
    fi
done
for name in {' '.join(TARGETS)}; do
    if [ -e "{BASE}/$name" ] || [ -L "{BASE}/$name" ]; then echo "$name"; fi
done""")
        targets = tuple(found.splitlines())
        if targets != TARGETS[:len(targets)]:
            raise ValueError('Conflicting OpenCode installation. Refusing to modify it.')
        return targets

    def require_root_broker(self):
        # Root adbd alone cannot make the mode-0700 launcher usable by a system-UID broker.
        status = self.shell("""
pid=$(getprop init.svc_debug_pid.taku_broker)
case "$pid" in
    ''|0|*[!0-9]*) echo "Cannot verify the running taku_broker PID" >&2; exit 1 ;;
esac
grep '^Uid:' "/proc/$pid/status"
""")
        if status.split() != ['Uid:', '0', '0', '0', '0']:
            raise ValueError('This development runtime requires a root taku_broker. Refusing to install.')

    def verify(self, root, files):
        commands = [f'cd {root}']
        runtime_files = {name for name in files if name.startswith(RUNTIME + '/')}
        if runtime_files:
            expected = {RUNTIME, RUNTIME + '/lib', *runtime_files}
            expected.update(RUNTIME + '/' + name for name in LOCK['symlinks'])
            entries = self.shell(f'cd {root}\nstat -Lc %u:%a {RUNTIME} {RUNTIME}/lib\n'
                                 f'find {RUNTIME} -print').splitlines()
            if len(entries) < 2 or not all(re.fullmatch(r'0:7[0145][0145]', mode) for mode in entries[:2]):
                raise ValueError('Unsafe OpenCode runtime directory')
            if len(entries) != len(expected) + 2 or set(entries[2:]) != expected:
                raise ValueError('Unexpected OpenCode runtime contents')
            for name, target in LOCK['symlinks'].items():
                commands.append(f'[ "$(readlink {RUNTIME}/{name})" = "{target}" ] || '
                                f'{{ echo "Incorrect link: {name}" >&2; exit 1; }}')
        if 'oc-ld' in files:
            # A legacy symlink must point inside the verified tree, never at a mutable external copy.
            loader = RUNTIME + '/lib/ld-musl-aarch64.so.1'
            commands.append(f'if [ -L oc-ld ]; then case "$(readlink oc-ld)" in {loader}|{BASE}/{loader}) ;; '
                            '*) echo "Incorrect link: oc-ld" >&2; exit 1 ;; esac; fi')
        for name in files:
            regular = '' if name == 'oc-ld' else f'[ ! -L {name} ] && '
            executable = f'[ -x {name} ] && ' if name in ('oc-ld', 'bin/opencode', RUNTIME + '/opencode') else ''
            commands.append(f'{regular}{executable}[ -f {name} ] || '
                            f'{{ echo "Invalid file: {name}" >&2; exit 1; }}')
            commands.append(f'stat -Lc %u:%a {name}')
            commands.append(f'sha256sum {name}')
        lines = self.shell('\n'.join(commands)).splitlines()
        if len(lines) != 2 * len(files):
            raise ValueError('Incomplete device verification')
        for i, (name, file) in enumerate(files.items()):
            uid, permissions = lines[i * 2].split(':')
            mode = int(permissions, 8)
            if uid != '0' or mode & 0o7022 or (name == 'bin/opencode' and mode != 0o700):
                raise ValueError(f'Unsafe owner or permissions: {name}')
            if lines[i * 2 + 1].partition(' ')[0] != file.digest:
                raise ValueError(f'SHA-256 mismatch: {name}')

    def install(self, files, existing=()):
        # Stage on the same filesystem. Publish the launcher last, never replacing an existing path.
        self.require_root_broker()
        pending = TARGETS[len(existing):]
        if existing:
            # The runtime directory is the first atomic move. Only standalone files can be missing.
            published = {name: file for name, file in files.items() if name not in pending}
            self.verify(BASE, published)
            files = {name: files[name] for name in pending}
        tmp = BASE + '/.opencode-' + secrets.token_hex(12)
        self.shell(f'umask 022\nmkdir -p {BASE}/bin {BASE}/runtimes\nmkdir -m 0700 {tmp}')
        try:
            self.shell(f'umask 022\nmkdir -p {tmp}/bin {tmp}/{RUNTIME}/lib')
            for name, file in files.items():
                self.run('push', str(file.source), tmp + '/' + name)
            setup = [f'chmod {file.mode} {tmp}/{name}' for name, file in files.items()]
            if RUNTIME in pending:
                setup += [f'ln -s {target} {tmp}/{RUNTIME}/{name}' for name, target in LOCK['symlinks'].items()]
            self.shell('\n'.join(setup))
            self.verify(tmp, files)
            if self.installed_targets() != existing:
                raise ValueError('OpenCode installation changed while staging')
            if existing:
                self.verify(BASE, published)
            self.require_root_broker()
            for name in pending:
                self.shell(f'mv -Tn {tmp}/{name} {BASE}/{name}\n[ ! -e {tmp}/{name} ]')
        finally:
            # Only this invocation's private random staging directory is disposable.
            failure = sys.exception()
            try:
                self.shell(f'rm -rf {tmp}')
            except (ValueError, OSError, subprocess.SubprocessError):
                if failure is None:
                    raise
                print(f'Could not clean the interrupted staging directory: {tmp}', file=sys.stderr)


PROFILE = {
    'id': 'acp:opencode', 'name': 'OpenCode', 'transport': 'acp_stdio',
    'command': BASE + '/bin/opencode', 'args': ['acp'], 'useMagpie': True,
}


def register(device):
    """Use the same provider as Taku Agent. Do not switch engines or overwrite existing credentials."""
    device.require_root_broker()

    def call(method, params):
        args = shlex.quote(json.dumps(params, separators=(',', ':')))
        raw = device.shell('content call --uri content://org.agentos.assistant.open-access '
                           f'--method runtime/{method} --arg {args}')
        match = re.search(r'result=(\{.*\})\}\]', raw, re.DOTALL)
        if not match:
            raise ValueError(f'No Taku runtime/{method} response. Check Assistant and broker versions.')
        data = json.loads(match.group(1))
        if not data.get('ok'):
            code = data.get('code', '')
            label = code if re.fullmatch('[A-Z_]{1,60}', code) else 'failed'
            raise ValueError(f'Taku runtime/{method} {label}')
        return data['result']

    key = {'id': PROFILE['id']}
    state = call('list', {})
    if not any(item['id'] == key['id'] for item in state['runtimes']):
        call('configure', PROFILE)
    profile = call('read', key)
    if profile.get('hasToken') or any(profile.get(k) != v for k, v in PROFILE.items()):
        raise ValueError('Conflicting OpenCode profile. Existing profile left unchanged.')
    account = call('account/read', key)
    if account.get('connectionMode') != 'magpie' and not (account.get('openCode') and account.get('configured')):
        raise ValueError('Existing OpenCode account needs configuration. No account changes made.')
    # The launcher routes an empty model automatically. A write here could
    # overwrite a selection made in Settings since account/read.
    result = call('test', key)
    if not result.get('ok') or result.get('version') != LOCK['version']:
        raise ValueError('OpenCode ACP handshake or version check failed')
    if call('list', {})['active'] != state['active']:
        raise ValueError('The selected runtime changed during registration. Check the Agent settings.')
    print('OpenCode registered and ACP verified. Select OpenCode in Settings > Agent > Runtime.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True, help='ADB serial of the development device')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--register', action='store_true', help='Register the OpenCode runtime and test ACP after installation')
    mode.add_argument('--check', action='store_true', help='Only verify files, links and OpenCode version')
    args = parser.parse_args()
    try:
        device = Device(args.serial)
        files = payload()
        existing = device.installed_targets()
        if existing != TARGETS:
            if args.check:
                if existing:
                    raise ValueError('Incomplete OpenCode installation. Rerun the installer without --check.')
                raise ValueError('OpenCode is not installed')
            device.install(files, existing)
        device.verify(BASE, files)
        version = device.shell(BASE + '/bin/opencode --version')
        if version not in (LOCK['version'], 'opencode v' + LOCK['version']):
            raise ValueError(f'Unexpected OpenCode version. Expected {LOCK["version"]}.')
        if args.register:
            register(device)
    except (KeyError, ValueError, OSError, subprocess.SubprocessError) as error:
        raise SystemExit(str(error)) from error
    print(f"Verified OpenCode {LOCK['version']} on the selected device")


if __name__ == '__main__':
    main()
