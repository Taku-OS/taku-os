#!/usr/bin/env python3
"""L2 single-module incremental build and 差量 sync to one development device.

    build   `m MODULE` in a throwaway container that reuses the last full build's
            source volume and read-only mounts (never while that build is running)
    fetch   `rsync -az` only the module's rebuilt install files to a local staging dir
    compare sha256 of every exported file on the device; all equal -> skip remount and sync
    sync    `adb root && adb remount && ANDROID_PRODUCT_OUT=<staging> adb sync <partition>`,
            then require the device sha256 of every exported file to match the manifest
    restart restart only the affected process and wait until the device shows it; this runs
            whenever the export is non-empty, so a rerun completes an earlier failed restart

A failed or interrupted run can simply be rerun: the builder export keeps every
file the previous export of this module listed, so a no-op rebuild still delivers it.

Every adb call carries the explicit --serial; the device must report the expected
ro.product.device and a userdebug/eng build before anything is written.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))

PRODUCT_OUT = 'out/target/product/tokay'
L2_CONTAINER = 'taku-l2-module-build'
MODULES = {
    # module: (restart strategy, process whose new PID proves the change is live)
    'SystemUI': ('process', 'com.android.systemui'),
    'services': ('framework', 'system_server'),
    'Launcher3QuickStep': ('process', 'com.android.launcher3'),
}
LAUNCHER_WAKE = 'content call --uri content://com.android.launcher3.taku.recents --method list'
SERIAL = re.compile(r'[A-Za-z0-9_][A-Za-z0-9_.:\[\]-]*')
SSH_TARGET = re.compile(r'[A-Za-z0-9_][A-Za-z0-9_.@-]*')


def run(args, *, input=None, capture=True, check=True, env=None):
    result = subprocess.run(args, input=input, text=True, check=False,
                            env=None if env is None else {**os.environ, **env},
                            stdout=subprocess.PIPE if capture else None,
                            stderr=subprocess.STDOUT if capture else None)
    if check and result.returncode:
        raise RuntimeError(f"{shlex.join(map(str, args))} exited {result.returncode}: "
                           f"{(result.stdout or '').strip()[-2000:]}")
    return result.stdout or ''


class Builder:
    """Runs docker on the build host, locally or through ssh."""

    def __init__(self, target, docker, export_dir):
        self.target, self.docker, self.export_dir = target, shlex.split(docker), export_dir

    def command(self, args):
        if self.target == 'local':
            return list(args)
        return ['ssh', '-o', 'BatchMode=yes', self.target, shlex.join(args)]

    def docker_cmd(self, *args):
        return self.command([*self.docker, *args])

    def rsync_source(self):
        source = self.export_dir.rstrip('/') + '/'
        return source if self.target == 'local' else f'{self.target}:{source}'


def container_script(module, jobs, machine):
    """Bash run inside the builder; mirrors image/build.sh's compile environment."""
    select = (ROOT / 'scripts/l2_select.py').read_text()
    if '\nPY\n' in select:
        raise ValueError('l2_select.py must not contain the heredoc terminator')
    return f'''set -euo pipefail
cd /src
# Same lock as image/build.sh: full builds and previews must never share out/ with L2.
exec 9>.taku-builder.lock
flock -n 9 || {{ echo 'Another builder owns this generated checkout' >&2; exit 1; }}
fifo_guard=
cleanup() {{
    if [ -n "$fifo_guard" ]; then kill "$fifo_guard" 2>/dev/null || true; wait "$fifo_guard" 2>/dev/null || true; fi
}}
trap cleanup EXIT
# Keep the exported environment identical to image/build.sh so Soong/Kati do not
# re-read product configuration and invalidate the full build's incremental state.
export BUILD_USERNAME=taku BUILD_HOSTNAME=pixel9-builder WITH_AVB=true
export SOONG_NINJA=ninja SKIP_KERNEL_BUILD=true GODEBUG=asyncpreemptoff=1
export GOMEMLIMIT={machine['soongGoMemoryLimitGiB']}GiB GOMAXPROCS={machine['soongGoMaxProcs']}
export TAKU_R8_SERIAL_GC={int(machine['r8SerialGc'])}
unset SOONG_UI_NINJA_ARGS
set +u
source build/envsetup.sh >/dev/null
source vendor/lineage/vars/aosp_target_release
lunch "lineage_tokay-${{aosp_target_release}}-userdebug" >/dev/null
set -u
[ "$TARGET_BUILD_VARIANT" = userdebug ] || {{ echo 'Expected userdebug target' >&2; exit 1; }}
if [ -f /taku/image/ninja-fifo-guard.py ]; then
    python3 /taku/image/ninja-fifo-guard.py "$PWD/out/.ninja_fifo" "$$" > /export-guard.log 2>&1 &
    fifo_guard=$!
fi
marker=$(mktemp /tmp/l2-marker.XXXXXX)
started=$(date +%s.%N)
m -j{int(jobs)} {shlex.quote(module)}
finished=$(date +%s.%N)
python3 - {shlex.quote(module)} "$marker" {PRODUCT_OUT} /export \\
    --build-seconds "$(python3 -c "print($finished-$started)")" <<'PY'
{select}
PY
'''


def last_build_mounts(builder, name):
    """Reuse the previous full build's volumes/snapshot; refuse while it runs."""
    info = json.loads(run(builder.docker_cmd('container', 'inspect', name)))[0]
    if info['State']['Running']:
        raise ValueError(f'Full build container {name} is running; L2 must not share its source volume')
    mounts, writable_src = [], False
    for mount in info['Mounts']:
        if mount['Destination'] in ('/results', '/export'):
            continue
        kind = mount['Type']
        source = mount['Name'] if kind == 'volume' else mount['Source']
        if kind not in ('volume', 'bind') or ',' in source:
            raise ValueError('Unsupported mount in the last build container: ' + mount['Destination'])
        spec = f"type={kind},source={source},target={mount['Destination']}"
        mounts += ['--mount', spec + ('' if mount['RW'] else ',readonly')]
        # Exactly /src: a writable /src/out or /srcX bind does not make the source writable.
        writable_src = writable_src or (mount['Destination'] == '/src' and mount['RW'])
    if not writable_src:
        raise ValueError('Last build container has no writable /src source volume')
    return mounts


def build(args, builder, machine, image, name):
    mounts = last_build_mounts(builder, name)
    run(builder.command(['mkdir', '-p', builder.export_dir]))
    command = builder.docker_cmd(
        'run', '--rm', '-i', '--name', L2_CONTAINER, '--platform', 'linux/amd64',
        f"--cpus={machine['cpuQuota']}", f"--memory={machine['memoryGiB']}g",
        f"--memory-swap={machine['memoryAndSwapGiB']}g", *mounts,
        '--mount', f'type=bind,source={builder.export_dir},target=/export',
        image, 'bash', '-s')
    print(f'[l2] building {args.module} on {builder.target}', flush=True)
    run(command, input=container_script(args.module, machine['ninjaJobs'], machine), capture=False)


def fetch(builder, staging, module):
    staging.mkdir(parents=True, exist_ok=True)
    run(['rsync', '-az', '--delete', '--stats', builder.rsync_source(), str(staging) + '/'], capture=False)
    manifest = json.loads((staging / 'l2-manifest.json').read_text())
    if manifest.get('schema') != 'taku.l2-export/1' or manifest.get('module') != module:
        raise ValueError(f"Builder export belongs to module {manifest.get('module')!r}, not {module!r}; "
                         'rebuild without --skip-build or use a per-module --export-dir')
    if manifest.get('complete') is not True:
        raise ValueError('Builder export is incomplete (the export was interrupted); '
                         'rerun without --skip-build')
    expected = {item['path'] for item in manifest['files']}
    present = {p.relative_to(staging).as_posix() for p in staging.rglob('*')
               if p.is_file() and p.name != 'l2-manifest.json'}
    if present != expected:
        raise ValueError('Staging differs from the builder manifest')
    for item in manifest['files']:
        if hashlib.sha256((staging / item['path']).read_bytes()).hexdigest() != item['sha256']:
            raise ValueError('Staged file checksum mismatch: ' + item['path'])
    return manifest


class Device:
    def __init__(self, adb, serial):
        self.adb = [adb, '-s', serial]

    def __call__(self, *args, check=True, env=None):
        return run([*self.adb, *args], check=check, env=env)

    def shell(self, command, check=True):
        return self(*('shell', command), check=check).strip()

    def pid(self, process):
        return self.shell(f'pidof {process}', check=False).split()

    def wait(self, predicate, timeout, what):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if predicate():
                return
            time.sleep(0.25)
        raise TimeoutError(f'Timed out after {timeout}s waiting for {what}')


def check_device(device, expect):
    state = device('get-state', check=False).strip()
    if state != 'device':
        raise ValueError(f'Device is not online over adb (state: {state or "absent"})')
    product = device.shell('getprop ro.product.device')
    build_type = device.shell('getprop ro.build.type')
    if product != expect:
        raise ValueError(f'Serial reports ro.product.device={product}, expected {expect}')
    if build_type not in ('userdebug', 'eng'):
        raise ValueError(f'adb remount needs a userdebug/eng build, found {build_type}')


def ensure_root(device):
    """adbd falls back to the shell UID after a reconnect or reboot; kill/stop/start need root."""
    device('root')
    device('wait-for-device')


def remount(device, allow_reboot):
    ensure_root(device)
    output = device('remount', check=False)
    if 'reboot' in output.lower() and 'remount succeeded' not in output.lower():
        if not allow_reboot:
            raise ValueError('adb remount requires a reboot to enable overlayfs/disable verity; '
                             'nothing was synced and the builder export is kept. Rerun the same '
                             'command with --allow-reboot --skip-build once you accept rebooting '
                             'this device')
        device('reboot')
        device('wait-for-device')
        device.wait(lambda: device.shell('getprop sys.boot_completed', check=False) == '1', 300, 'boot')
        ensure_root(device)
        output = device('remount')
    if 'remount succeeded' not in output.lower():
        raise ValueError('adb remount failed: ' + output.strip()[-500:])


def device_hashes(device, paths):
    """sha256 of each product-relative path as the device serves it; unreadable paths are absent."""
    output = device.shell('sha256sum ' + ' '.join(shlex.quote('/' + path) for path in paths)
                          + ' 2>/dev/null', check=False)
    hashes = {}
    for line in output.splitlines():
        fields = line.split(None, 1)
        if len(fields) == 2 and re.fullmatch(r'[0-9a-f]{64}', fields[0]) and fields[1].startswith('/'):
            hashes[fields[1][1:]] = fields[0]
    return hashes


def undelivered(device, manifest):
    hashes = device_hashes(device, [item['path'] for item in manifest['files']])
    return [item['path'] for item in manifest['files'] if hashes.get(item['path']) != item['sha256']]


def sync(device, staging, manifest):
    partitions = sorted({item['path'].split('/', 1)[0] for item in manifest['files']})
    for partition in partitions:
        device('sync', partition, env={'ANDROID_PRODUCT_OUT': str(staging)})
    return partitions


def restart(device, module, timeout):
    strategy, process = MODULES[module]
    # A restart-only rerun skips remount, so it must not rely on remount having rooted adbd.
    ensure_root(device)
    before = device.pid(process)
    if strategy == 'framework':
        device.shell('stop')
        device.shell('start')
        device.wait(lambda: device.pid(process) not in ([], before)
                    and 'package:' in device.shell('pm path android', check=False), timeout,
                    'system_server restart')
    else:
        if before:
            device.shell('kill ' + ' '.join(before))
        if process == 'com.android.launcher3':
            # Taku's default HOME is org.agentos.agent, so a HOME intent would not start
            # Launcher3. Its read-only recents provider brings the Quickstep process back.
            device.shell(LAUNCHER_WAKE, check=False)
        device.wait(lambda: device.pid(process) not in ([], before), timeout, process + ' restart')
    return device.pid(process)


def main(argv=None):
    started = time.monotonic()
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('module', choices=MODULES)
    parser.add_argument('--serial', required=True, help='explicit adb serial of the target device')
    parser.add_argument('--builder', default='local',
                        help="'local' or an ssh target (user@host) that runs the builder's docker")
    parser.add_argument('--docker', default='docker', help="docker invocation on the builder, e.g. 'sudo docker'")
    parser.add_argument('--export-dir', default='/var/tmp/taku-l2-export',
                        help='builder-side root; <root>/<module> receives only that module\'s files')
    parser.add_argument('--staging', type=Path, default=ROOT / 'out/l2-staging',
                        help='local staging root; a per-module subdirectory is mirrored')
    parser.add_argument('--machine-profile', help='tooling/build-machines profile of the builder host '
                        '(defaults to TAKU_BUILD_MACHINE, then the product default)')
    parser.add_argument('--expect-device', default='tokay', help='required ro.product.device')
    parser.add_argument('--adb', default=os.environ.get('ADB') or shutil.which('adb') or 'adb')
    parser.add_argument('--skip-build', action='store_true', help='reuse the export already on the builder')
    parser.add_argument('--allow-reboot', action='store_true',
                        help='permit one reboot if adb remount needs it')
    parser.add_argument('--timeout', type=float, default=120)
    parser.add_argument('--report', type=Path, help='write phase timings as JSON')
    parser.add_argument('--dry-run', action='store_true')
    args = parser.parse_args(argv)
    if not SERIAL.fullmatch(args.serial):
        parser.error('invalid adb serial')
    if args.builder != 'local' and not SSH_TARGET.fullmatch(args.builder):
        parser.error('invalid builder ssh target')
    if not re.fullmatch(r'/[A-Za-z0-9_./-]+', args.export_dir) or '..' in args.export_dir:
        parser.error('export dir must be an absolute plain path')

    import image_build_config as config
    profile, machine = config.load_machine(args.machine_profile)
    # One export per module: a pending export of one module is never replaced by another's.
    builder = Builder(args.builder, args.docker, args.export_dir.rstrip('/') + '/' + args.module)
    staging = args.staging.resolve() / args.module
    if args.dry_run:
        print(f'machine profile {profile}: ninjaJobs={machine["ninjaJobs"]}')
        if not args.skip_build:
            print('build:  ' + shlex.join(builder.docker_cmd('run', '--rm', '-i', '--name', L2_CONTAINER,
                                                             '<mounts of ' + config.NAME + '>', config.IMAGE,
                                                             'bash', '-s')) + f'  # m {args.module}')
        print(f'fetch:  rsync -az --delete {builder.rsync_source()} {staging}/')
        print(f'sync:   {args.adb} -s {args.serial} root && remount && '
              f'ANDROID_PRODUCT_OUT={staging} {args.adb} -s {args.serial} sync <partition>')
        print(f'restart: {MODULES[args.module][0]} -> wait for new {MODULES[args.module][1]} pid')
        return 0

    device = Device(args.adb, args.serial)
    check_device(device, args.expect_device)
    timings = {}
    phase = time.monotonic()
    if not args.skip_build:
        build(args, builder, machine, config.IMAGE, config.NAME)
    timings['build'] = time.monotonic() - phase
    phase = time.monotonic()
    manifest = fetch(builder, staging, args.module)
    timings['fetch'] = time.monotonic() - phase
    report = {'schema': 'taku.l2-timing/1', 'module': args.module, 'serial': args.serial,
              'machineProfile': profile, 'builder': args.builder,
              'files': manifest['files'], 'containerBuildSeconds': manifest.get('buildSeconds')}
    pending = undelivered(device, manifest) if manifest['files'] else []
    report['pending'] = pending
    if not manifest['files']:
        print('[l2] module produced no changed install files; device left untouched')
        partitions, pid = [], None
    else:
        # A matching sha256 proves the files are on disk, not that the running process loaded
        # them (an earlier run may have failed before or during its restart), so always restart.
        partitions = []
        if pending:
            phase = time.monotonic()
            remount(device, args.allow_reboot)
            partitions = sync(device, staging, manifest)
            missing = undelivered(device, manifest)
            if missing:
                raise ValueError('adb sync finished but the device does not serve the exported sha256 for: '
                                 + ', '.join(missing) + '; the builder export is kept for a rerun')
            timings['sync'] = time.monotonic() - phase
        else:
            print('[l2] device already serves every exported file (sha256 match); restarting only')
        phase = time.monotonic()
        pid = restart(device, args.module, args.timeout)
        timings['restart_visible'] = time.monotonic() - phase
    timings['total'] = time.monotonic() - started
    report.update(partitions=partitions, newPid=pid,
                  timings={key: round(value, 3) for key, value in timings.items()})
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps(report, indent=2) + '\n')
    print('TIMING ' + json.dumps(report['timings']))
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (OSError, ValueError, RuntimeError, TimeoutError) as error:
        sys.exit(f'push-l2-module: {error}')
