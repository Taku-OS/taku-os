#!/usr/bin/env python3
"""Cuttlefish control-group run: pure lineage_gsi_arm64 vs lineage_taku_gsi_arm64.

Runs on an ARM64 Linux host with /dev/kvm. Each variant boots a fresh stock
Cuttlefish (``aosp_cf_arm64_only_phone`` images + matching cvd host package),
installs the raw GSI system image through DSU (``gsi_tool``, the same gsid path
a Pixel uses), reboots into it and records one observation set. Generic checks
(boot, DSU, SELinux, VINTF, AVC denials) must pass for both; Taku checks only
for the Taku variant. Logs and the JSON report go to ``--output``.

    python3 image/gsi/cuttlefish-compare.py \\
        --cvd-host /abs/cvd-host_package --cf-images /abs/aosp_cf_arm64_only_phone-img \\
        --baseline /abs/lineage_gsi_arm64/system.raw.img \\
        --taku /abs/lineage_taku_gsi_arm64/system.raw.img --output /abs/cf-compare
"""
import argparse
import json
import os
import pathlib
import platform
import re
import subprocess
import struct
import sys
import time

TAKU_SERVICES = ('taku_broker', 'taku_display', 'taku_resolver', 'taku_magpie')
TAKU_PACKAGES = ('org.agentos.agent', 'org.agentos.assistant', 'org.agentos.memory',
                 'org.agentos.audio', 'org.agentos.inputmethod')
IME = 'org.agentos.inputmethod/org.fcitx.fcitx5.android.input.FcitxInputMethodService'
VOICE_MODELS = '/system_ext/etc/taku-audio/models'
ROOT_LINKS = {'/system_ext': '/system/system_ext', '/product': '/system/product'}
BOOT_TIMEOUT = 900
USERDATA_BYTES = 8 * 1024 ** 3
STOCK_DATA_ALLOWANCE_MB = 2048
DATA_FS_RESERVED_PERCENT = 5
DSU_MIN_FREE_PERCENT = 40
MAX_DATA_IMAGE_MB = 2 ** 31 - 1  # launch_cvd/CreateBlankImage use a signed int in MiB.

# Shell probes: name -> command. Every probe is read-only.
PROBES = {
    'bootCompleted': 'getprop sys.boot_completed',
    'gsiRunning': 'getprop ro.gsid.image_running',
    'productName': 'getprop ro.product.product.name',  # system.name is generic_system on a GSI
    'selinux': 'getenforce',
    'debuggable': 'getprop ro.debuggable',
    'adbSecure': 'getprop ro.adb.secure',
    'takuTarget': 'getprop ro.taku.image.target',
    'pageSize': 'getconf PAGE_SIZE',
    'vintf': 'vintf 2>&1 | grep -i "compatible?" | tail -n 1',
    'rootLinks': 'readlink /system_ext; readlink /product',
    'services': 'for s in ' + ' '.join(TAKU_SERVICES) + '; do echo "$s=$(getprop init.svc.$s)"; done',
    'packages': 'for p in ' + ' '.join(TAKU_PACKAGES) + '; do echo "$p=$(pm path $p | head -n 1)"; done',
    'homeRole': 'cmd role get-role-holders android.app.role.HOME',
    'assistantRole': 'cmd role get-role-holders android.app.role.ASSISTANT',
    'ime': 'ime list -s',
    'voiceModels': 'ls ' + VOICE_MODELS + ' 2>/dev/null | wc -l',
    'virtualDisplay': 'pm has-feature android.software.activities_on_secondary_displays',
    'deviceProbe': 'sh /system_ext/bin/taku-device device.capabilities 2>&1',
}

# Log counts are taken on the host. A whole logcat must never pass through a shell
# variable or argument: Android's printf is an external toybox command, so a large
# log overflows ARG_MAX and grep would count an empty stream as zero. The device
# streams the buffer and appends logcat's exit status; anything short of adb exit 0
# plus a final "<sentinel>0" line is a failed read, reported as the marker, never 0.
LOG_EXIT_SENTINEL = '__TAKU_LOGCAT_EXIT='
LOG_READ_TIMEOUT = 600


def is_avc(line):
    return 'avc:  denied' in line


LOG_COUNTS = (
    # observation, logcat buffer, failure marker, line predicate
    ('avcDenials', 'all', 'AVC_READ_FAILED', is_avc),
    ('takuAvcDenials', 'all', 'AVC_READ_FAILED',
     lambda line: is_avc(line) and ('taku' in line or 'agentos' in line)),
    ('fatal', 'crash', 'CRASH_READ_FAILED',
     lambda line: 'FATAL EXCEPTION' in line or 'UnsatisfiedLinkError' in line),
)


def log_command(buffer):
    return 'logcat -d -b %s; echo "%s$?"' % (buffer, LOG_EXIT_SENTINEL)


def log_lines(code, output):
    """Return the log lines of one log_command read, or None when the read failed."""
    lines = output.splitlines()
    if code != 0 or not lines or lines[-1] != LOG_EXIT_SENTINEL + '0':
        return None
    return lines[:-1]


def count_logs(read):
    """read(buffer) -> lines or None; returns the LOG_COUNTS observations."""
    cache, counts = {}, {}
    for name, buffer, marker, matches in LOG_COUNTS:
        if buffer not in cache:
            cache[buffer] = read(buffer)
        lines = cache[buffer]
        counts[name] = marker if lines is None else '%d\n' % sum(1 for line in lines if matches(line))
    return counts


def pairs(text):
    return dict(line.split('=', 1) for line in text.splitlines() if '=' in line)


def number(text):
    match = re.search(r'\d+', text or '')
    return int(match.group()) if match else None


def evaluate(variant, obs):
    """Return [{'id', 'scope', 'passed', 'observed'}] for one variant's observations."""
    checks = []

    def check(check_id, scope, passed, observed):
        checks.append({'id': check_id, 'scope': scope, 'passed': bool(passed), 'observed': observed})

    check('boot', 'generic', obs.get('bootCompleted', '').strip() == '1', obs.get('bootCompleted'))
    check('dsuRunning', 'generic', obs.get('gsiRunning', '').strip() == '1', obs.get('gsiRunning'))
    check('selinuxEnforcing', 'generic', obs.get('selinux', '').strip() == 'Enforcing', obs.get('selinux'))
    check('vintfCompatible', 'generic', 'true' in obs.get('vintf', '').lower(), obs.get('vintf'))
    check('noCrashes', 'generic', (obs.get('fatal') or '').strip() == '0', obs.get('fatal'))
    links = obs.get('rootLinks', '').split()
    check('mergedRootSymlinks', 'generic', links == list(ROOT_LINKS.values()), links)
    check('avcDenialsRecorded', 'generic', number(obs.get('avcDenials')) is not None, obs.get('avcDenials'))
    if variant != 'taku':
        return checks
    check('product', 'taku', obs.get('productName', '').strip() == 'lineage_taku_gsi_arm64', obs.get('productName'))
    check('takuTarget', 'taku', obs.get('takuTarget', '').strip() == 'gsi', obs.get('takuTarget'))
    check('devDebuggable', 'taku', obs.get('debuggable', '').strip() == '1', obs.get('debuggable'))
    check('adbAuthentication', 'taku', obs.get('adbSecure', '').strip() == '1', obs.get('adbSecure'))
    check('noTakuAvcDenials', 'taku', number(obs.get('takuAvcDenials')) == 0, obs.get('takuAvcDenials'))
    services = pairs(obs.get('services', ''))
    check('coreServices', 'taku', all(services.get(s) == 'running' for s in TAKU_SERVICES), services)
    packages = pairs(obs.get('packages', ''))
    check('takuPackages', 'taku', all(packages.get(p, '').startswith('package:') for p in TAKU_PACKAGES), packages)
    check('homeIsAgent', 'taku', 'org.agentos.agent' in obs.get('homeRole', ''), obs.get('homeRole'))
    # Taku's ASSISTANT holder is the Agent (SystemAssistantService); org.agentos.assistant must not hold it.
    check('assistantRole', 'taku', obs.get('assistantRole', '').split() == ['org.agentos.agent'],
          obs.get('assistantRole'))
    check('inputMethod', 'taku', IME in obs.get('ime', '').split(), obs.get('ime'))
    check('offlineVoiceModels', 'taku', (number(obs.get('voiceModels')) or 0) > 0, obs.get('voiceModels'))
    check('virtualDisplayFeature', 'taku', obs.get('virtualDisplay', '').strip() == 'true', obs.get('virtualDisplay'))
    # core/taku-device.sh wraps the probe result in a taku/0.1 response envelope.
    try:
        probe = json.loads(obs.get('deviceProbe') or '')
    except ValueError:
        probe = obs.get('deviceProbe')
    result = probe.get('result') if isinstance(probe, dict) and probe.get('ok') is True else None
    ok = (isinstance(result, dict) and result.get('schema') == 'taku.device-capabilities/1'
          and bool(result.get('capabilities')))
    check('deviceProbe', 'taku', ok, probe)
    return checks


def summarize(results):
    variants = {name: {'passed': all(c['passed'] for c in checks), 'checks': checks}
                for name, checks in results.items()}
    return {'schema': 'taku.gsi-cuttlefish-compare/1',
            'passed': bool(variants) and all(v['passed'] for v in variants.values()), 'variants': variants}


# --- Host side --------------------------------------------------------------

def expanded_image_size(path):
    """Read raw size or Android sparse header size without expanding the image."""
    if not path.is_file() or not os.access(path, os.R_OK) or path.stat().st_size == 0:
        raise ValueError('super image must be a nonempty, readable regular file: %s' % path)
    with open(path, 'rb') as stream:
        header = stream.read(28)
    if header[:4] != b'\x3a\xff\x26\xed':
        return path.stat().st_size
    if len(header) != 28:
        raise ValueError('truncated super sparse header: %s' % path)
    _, major, _, file_header, chunk_header, block_size, blocks, chunks, _ = struct.unpack('<I4H4I', header)
    if not (major == 1 and file_header >= 28 and chunk_header >= 12 and block_size > 0
            and block_size % 4 == 0 and blocks > 0
            and 0 < chunks <= (path.stat().st_size - file_header) // chunk_header):
        raise ValueError('invalid super sparse header: %s' % path)
    return block_size * blocks


def data_image_size_mb(system_bytes, userdata_size_mb, super_bytes=0):
    """Budget payload plus stock use, legacy DSU free space and the VAB reserve."""
    payload = (system_bytes + 1024 ** 2 - 1) // 1024 ** 2 + userdata_size_mb + STOCK_DATA_ALLOWANCE_MB
    # Keep 40% free even after both partitions, beyond legacy gsid's pre-allocation
    # check. Newer gsid instead retains one super partition for Virtual A/B on /data.
    usable_percent = 100 - DATA_FS_RESERVED_PERCENT
    legacy_percent = usable_percent - DSU_MIN_FREE_PERCENT
    super_mb = (super_bytes + 1024 ** 2 - 1) // 1024 ** 2
    size = max((payload * 100 + legacy_percent - 1) // legacy_percent,
               ((payload + super_mb) * 100 + usable_percent - 1) // usable_percent)
    if not 0 < size <= MAX_DATA_IMAGE_MB:
        raise ValueError('required stock data image size %s MiB exceeds the supported range 1..%s' % (
            size, MAX_DATA_IMAGE_MB))
    return size


def resolve_adb_vendor_keys(paths=None):
    """Preserve caller keys before HOME is isolated; never read/log key contents."""
    inherited = os.environ.get('ADB_VENDOR_KEYS', '')
    candidates = list(paths or []) + (inherited.split(os.pathsep) if inherited else [])
    if not candidates:
        default = pathlib.Path.home() / '.android/adbkey'
        if default.exists():
            candidates.append(default)
    resolved = []
    for candidate in candidates:
        path = pathlib.Path(candidate).expanduser().resolve()
        mode = os.R_OK | (os.X_OK if path.is_dir() else 0)
        if (not str(candidate) or os.pathsep in str(path)
                or not (path.is_file() or path.is_dir()) or not os.access(path, mode)):
            raise ValueError('ADB key path must be an existing, readable file or searchable directory: %s' % candidate)
        if str(path) not in resolved:
            resolved.append(str(path))
    return os.pathsep.join(resolved) or None


class Host:
    def __init__(self, cvd_host, cf_images, workdir, serial, log, *,
                 userdata_size_mb=USERDATA_BYTES // 1024 ** 2, boot_timeout=BOOT_TIMEOUT,
                 vm_manager=None, userdata_format=None, adb_vendor_keys=None, data_image_mb=None):
        self.cvd_host, self.cf_images, self.workdir = cvd_host, cf_images, workdir
        self.serial, self.log = serial, log
        self.userdata_bytes = userdata_size_mb * 1024 ** 2
        self.boot_timeout = boot_timeout
        self.vm_manager, self.userdata_format = vm_manager, userdata_format
        self.data_image_mb = data_image_mb
        keys = resolve_adb_vendor_keys(adb_vendor_keys)
        self.env = dict(os.environ, HOME=str(workdir), ANDROID_HOST_OUT=str(cvd_host),
                        ANDROID_PRODUCT_OUT=str(cf_images))
        if keys is not None:
            self.env['ADB_VENDOR_KEYS'] = keys
        self.last_adb_state = 'unknown'

    def run(self, args, stdin=None, check=True, timeout=600):
        self.log.write('$ ' + ' '.join(map(str, args)) + '\n')
        self.log.flush()
        result = subprocess.run(list(map(str, args)), stdin=stdin, capture_output=True, text=True,
                                env=self.env, timeout=timeout, check=False)
        self.log.write(result.stdout + result.stderr)
        if check and result.returncode:
            raise RuntimeError('Command failed (%d): %s' % (result.returncode, ' '.join(map(str, args))))
        return result.stdout

    def adb(self, *args, **kwargs):
        return self.run([self.cvd_host / 'bin/adb', '-s', self.serial, *args], **kwargs)

    def shell(self, command, timeout=180):
        return self.adb('shell', command, check=False, timeout=timeout)

    def read_log(self, buffer, timeout=LOG_READ_TIMEOUT):
        """Stream one logcat buffer to the host; None unless adb and logcat both exit 0."""
        args = [self.cvd_host / 'bin/adb', '-s', self.serial, 'shell', log_command(buffer)]
        self.log.write('$ ' + ' '.join(map(str, args)) + '\n')
        try:
            result = subprocess.run(list(map(str, args)), capture_output=True, text=True, errors='replace',
                                    env=self.env, timeout=timeout, check=False)
        except subprocess.TimeoutExpired:
            self.log.write('logcat -b %s read timed out after %ss\n' % (buffer, timeout))
            self.log.flush()
            return None
        lines = log_lines(result.returncode, result.stdout)
        # Keep host.log readable: record the outcome, not the whole buffer.
        self.log.write('adb exit %d, %d bytes, %s\n%s' % (
            result.returncode, len(result.stdout), 'ok' if lines is not None else 'READ FAILED', result.stderr))
        self.log.flush()
        return lines

    def boot_id(self, timeout=180):
        return self.shell('cat /proc/sys/kernel/random/boot_id', timeout=timeout).strip()

    def remaining(self, deadline):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            message = 'Cuttlefish did not finish booting within %s seconds (last ADB state: %s)' % (
                self.boot_timeout, self.last_adb_state)
            if self.last_adb_state == 'unauthorized':
                message += '. ' + self.authorization_error()
            raise RuntimeError(message)
        return remaining

    def authorization_error(self):
        return ('ADB unauthorized for %s: ro.adb.secure=1 requires a private key supplied via '
                '--adb-vendor-keys / ADB_VENDOR_KEYS whose public key is trusted by the '
                'booted image; fresh DSU userdata does not retain stock Android authorizations.' % self.serial)

    def device_state(self, deadline):
        # get-state may report authorization failures only on stderr. The device
        # list exposes the state without requiring an authorized device command.
        output = self.run([self.cvd_host / 'bin/adb', 'devices'], check=False,
                          timeout=min(10, self.remaining(deadline)))
        state = next((fields[1] for line in output.splitlines()
                      if len(fields := line.split()) >= 2 and fields[0] == self.serial), 'missing')
        if state == 'unauthorized' and self.last_adb_state != state:
            self.log.write(self.authorization_error() + '\n')
            self.log.flush()
        self.last_adb_state = state
        return state

    def wait_device(self, deadline=None):
        """TCP transports may disappear after reboot or an adbd root restart."""
        if deadline is None:
            self.last_adb_state = 'unknown'
            deadline = time.monotonic() + self.boot_timeout
        while True:
            self.remaining(deadline)
            try:
                if ':' in self.serial:
                    self.run([self.cvd_host / 'bin/adb', 'connect', self.serial], check=False,
                             timeout=min(10, self.remaining(deadline)))
                if self.device_state(deadline) != 'unauthorized':
                    self.adb('wait-for-device', timeout=min(10, self.remaining(deadline)))
                    self.remaining(deadline)
                    self.last_adb_state = 'device'
                    return
            except (subprocess.TimeoutExpired, RuntimeError):
                # adbd can exit nonzero while its transport is being replaced.
                pass
            time.sleep(min(5, self.remaining(deadline)))

    def wait_boot(self, previous_boot_id=None):
        """Wait for sys.boot_completed; with previous_boot_id, only on a new boot."""
        self.last_adb_state = 'unknown'
        deadline = time.monotonic() + self.boot_timeout
        while True:
            self.wait_device(deadline)
            try:
                current = self.boot_id(timeout=min(180, self.remaining(deadline)))
                new_boot = previous_boot_id is None or (current and current != previous_boot_id)
                if new_boot and self.shell('getprop sys.boot_completed',
                                           timeout=min(180, self.remaining(deadline))).strip() == '1':
                    self.remaining(deadline)
                    return current
            except subprocess.TimeoutExpired:
                pass
            time.sleep(min(5, self.remaining(deadline)))

    def launch(self):
        command = [self.cvd_host / 'bin/launch_cvd', '--daemon', '--report_anonymous_usage_stats=n',
                   '--system_image_dir', self.cf_images, '--resume=false', '--enable_usb=false']
        for name, value in (('vm_manager', self.vm_manager), ('userdata_format', self.userdata_format)):
            if value is not None:
                command.append('--%s=%s' % (name, value))
        if self.userdata_format is not None:
            if self.data_image_mb is None or not 0 < self.data_image_mb <= MAX_DATA_IMAGE_MB:
                raise ValueError('formatting stock userdata requires a positive data_image_mb within the supported range')
            command.extend(['--data_policy=always_create', '--blank_data_image_mb=%s' % self.data_image_mb])
        self.run(command, timeout=self.boot_timeout)
        self.wait_boot()

    def stop(self):
        self.run([self.cvd_host / 'bin/stop_cvd'], check=False)

    def install_dsu(self, image):
        self.adb('root')
        self.wait_device()
        try:
            self.adb('shell', 'gsi_tool', 'wipe')
        except RuntimeError:
            # A fresh stock instance can have nothing to remove. Fail closed for
            # real wipe errors or an unreadable/ambiguous status.
            if self.adb('shell', 'gsi_tool', 'status').strip() != 'normal':
                raise
        with open(image, 'rb') as stream:
            self.adb('shell', '-T', 'gsi_tool', 'install', '--gsi-size', str(image.stat().st_size),
                     '--userdata-size', str(self.userdata_bytes), '--no-reboot', stdin=stream, timeout=1800)
        self.adb('shell', 'gsi_tool', 'enable')
        before = self.boot_id()
        if not before:
            raise RuntimeError('Cannot read boot_id before the DSU reboot')
        self.adb('reboot')
        try:
            self.adb('wait-for-disconnect', check=False, timeout=min(180, self.boot_timeout))
        except subprocess.TimeoutExpired:
            self.log.write('ADB disconnect wait timed out; still requiring a new completed boot.\n')
            self.log.flush()
        # The old adbd may still answer with boot_completed=1: require a new boot.
        self.wait_boot(previous_boot_id=before)
        # adbd restarts unprivileged after reboot; root works only on a debuggable image.
        self.adb('root', check=False)
        self.wait_device()


def observe(host):
    obs = {name: host.shell(command) for name, command in PROBES.items()}
    obs.update(count_logs(host.read_log))
    return obs


def run_variant(name, image, args):
    out = args.output / name
    out.mkdir(parents=True)
    with open(out / 'host.log', 'w') as log:
        host = Host(args.cvd_host, args.cf_images, out, args.serial, log,
                    userdata_size_mb=args.userdata_size_mb, boot_timeout=args.boot_timeout,
                    vm_manager=args.vm_manager, userdata_format=args.userdata_format,
                    adb_vendor_keys=args.adb_vendor_keys, data_image_mb=args.data_image_mb)
        started = time.monotonic()
        try:
            host.launch()
            host.install_dsu(image)
            obs = observe(host)
            obs['bootSeconds'] = round(time.monotonic() - started, 1)
            (out / 'logcat.txt').write_text(host.shell('logcat -d'))
            (out / 'dmesg.txt').write_text(host.shell('dmesg'))
            (out / 'getprop.txt').write_text(host.shell('getprop'))
        finally:
            host.stop()
    (out / 'observations.json').write_text(json.dumps(obs, indent=2) + '\n')
    return evaluate(name, obs)


def positive_integer(value):
    try:
        parsed = int(value)
    except ValueError:
        raise argparse.ArgumentTypeError('must be a positive integer')
    if not 0 < parsed <= 2 ** 31 - 1:
        raise argparse.ArgumentTypeError('must be a positive integer no greater than 2147483647')
    return parsed


def validate_raw_ext4(path):
    """Apply the DSU packager's magic/4096-byte checks, without conversion."""
    if not path.is_file() or not os.access(path, os.R_OK):
        raise ValueError('image must be an existing, readable regular file: %s' % path)
    size = path.stat().st_size
    if size == 0 or size % 4096:
        raise ValueError('raw image size must be a nonzero multiple of 4096: %s' % path)
    with open(path, 'rb') as stream:
        head = stream.read(2048)
    if (len(head) != 2048 or head.startswith((b'\x3a\xff\x26\xed', b'\x1f\x8b'))
            or head[1080:1082] != b'\x53\xef'):
        raise ValueError('image must be raw ext4 (not sparse, gzip or another filesystem): %s' % path)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--cvd-host', type=pathlib.Path, required=True)
    parser.add_argument('--cf-images', type=pathlib.Path, required=True)
    parser.add_argument('--baseline', type=pathlib.Path, required=True, help='raw lineage_gsi_arm64 system image')
    parser.add_argument('--taku', type=pathlib.Path, required=True, help='raw lineage_taku_gsi_arm64 system image')
    parser.add_argument('--serial', default='0.0.0.0:6520')
    parser.add_argument('--userdata-size-mb', type=positive_integer, default=USERDATA_BYTES // 1024 ** 2,
                        help='DSU userdata size in MiB (default: 8192); not the stock CVD data disk')
    parser.add_argument('--boot-timeout', type=positive_integer, default=BOOT_TIMEOUT,
                        help='launch/boot wait timeout in seconds (default: 900)')
    parser.add_argument('--vm-manager', choices=('crosvm', 'qemu_cli', 'gem5'),
                        help='override launch_cvd --vm_manager only when specified')
    parser.add_argument('--userdata-format', choices=('ext4', 'f2fs'),
                        help='recreate stock data sized for both DSU partitions, 2048 MiB stock use, '
                             '5%% filesystem reserve, 40%% free space and cf-images/super.img for Virtual A/B')
    parser.add_argument('--adb-vendor-keys', nargs='+', action='extend',
                        help='private key files or directories of *.adb_key files; merged with ADB_VENDOR_KEYS; repeatable')
    parser.add_argument('--output', type=pathlib.Path, required=True)
    args = parser.parse_args(argv)
    if platform.machine() not in ('aarch64', 'arm64') or not os.access('/dev/kvm', os.R_OK | os.W_OK):
        raise SystemExit('Needs an ARM64 Linux host with read/write /dev/kvm')
    try:
        resolve_adb_vendor_keys(args.adb_vendor_keys)
    except (OSError, ValueError) as error:
        parser.error('--adb-vendor-keys / ADB_VENDOR_KEYS: %s' % error)
    for name in ('baseline', 'taku'):
        try:
            validate_raw_ext4(getattr(args, name))
        except (OSError, ValueError) as error:
            parser.error('--%s: %s' % (name, error))
    args.data_image_mb = None
    if args.userdata_format is not None:
        try:
            args.data_image_mb = data_image_size_mb(max(args.baseline.stat().st_size, args.taku.stat().st_size),
                                                    args.userdata_size_mb,
                                                    expanded_image_size(args.cf_images / 'super.img'))
        except (OSError, ValueError) as error:
            parser.error('--userdata-format: %s' % error)
    args.output.mkdir(parents=True, exist_ok=False)
    results = {name: run_variant(name, image.resolve(), args)
               for name, image in (('baseline', args.baseline), ('taku', args.taku))}
    report = summarize(results)
    (args.output / 'report.json').write_text(json.dumps(report, indent=2) + '\n')
    print(json.dumps(report, indent=2))
    return 0 if report['passed'] else 1


if __name__ == '__main__':
    sys.exit(main())
