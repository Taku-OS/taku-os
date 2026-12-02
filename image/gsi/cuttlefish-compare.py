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
import sys
import time

TAKU_SERVICES = ('taku_broker', 'taku_display', 'taku_resolver', 'taku_godmode', 'taku_magpie')
TAKU_PACKAGES = ('org.agentos.agent', 'org.agentos.assistant', 'org.agentos.memory',
                 'org.agentos.audio', 'org.agentos.inputmethod')
IME = 'org.agentos.inputmethod/org.fcitx.fcitx5.android.input.FcitxInputMethodService'
VOICE_MODELS = '/system_ext/etc/taku-audio/models'
ROOT_LINKS = {'/system_ext': '/system/system_ext', '/product': '/system/product'}
BOOT_TIMEOUT = 900
USERDATA_BYTES = 8 * 1024 ** 3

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
    # logd keeps audit records readable by the shell UID; a failed read must not count as zero.
    'avcDenials': 'out=$(logcat -d -b all 2>&1) || { echo AVC_READ_FAILED; exit 0; }; '
                  'printf "%s\\n" "$out" | grep -c "avc:  denied"',
    'takuAvcDenials': 'out=$(logcat -d -b all 2>&1) || { echo AVC_READ_FAILED; exit 0; }; '
                      'printf "%s\\n" "$out" | grep "avc:  denied" | grep -c "taku\\|agentos"',
    'fatal': 'logcat -d -b crash 2>/dev/null | grep -cE "FATAL EXCEPTION|UnsatisfiedLinkError" ; true',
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
    check('noCrashes', 'generic', number(obs.get('fatal')) == 0, obs.get('fatal'))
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

class Host:
    def __init__(self, cvd_host, cf_images, workdir, serial, log):
        self.cvd_host, self.cf_images, self.workdir = cvd_host, cf_images, workdir
        self.serial, self.log = serial, log
        self.env = dict(os.environ, HOME=str(workdir), ANDROID_HOST_OUT=str(cvd_host),
                        ANDROID_PRODUCT_OUT=str(cf_images))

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

    def shell(self, command):
        return self.adb('shell', command, check=False, timeout=180)

    def boot_id(self):
        return self.shell('cat /proc/sys/kernel/random/boot_id').strip()

    def wait_boot(self, previous_boot_id=None):
        """Wait for sys.boot_completed; with previous_boot_id, only on a new boot."""
        self.adb('wait-for-device', timeout=BOOT_TIMEOUT)
        deadline = time.monotonic() + BOOT_TIMEOUT
        while time.monotonic() < deadline:
            current = self.boot_id()
            new_boot = previous_boot_id is None or (current and current != previous_boot_id)
            if new_boot and self.shell('getprop sys.boot_completed').strip() == '1':
                return current
            time.sleep(5)
        raise RuntimeError('Cuttlefish did not finish booting')

    def launch(self):
        self.run([self.cvd_host / 'bin/launch_cvd', '--daemon', '--report_anonymous_usage_stats=n',
                  '--system_image_dir', self.cf_images, '--resume=false'], timeout=BOOT_TIMEOUT)
        self.wait_boot()

    def stop(self):
        self.run([self.cvd_host / 'bin/stop_cvd'], check=False)

    def install_dsu(self, image):
        self.adb('root')
        self.adb('wait-for-device')
        with open(image, 'rb') as stream:
            self.adb('shell', 'gsi_tool', 'install', '--gsi-size', str(image.stat().st_size),
                     '--userdata-size', str(USERDATA_BYTES), '--wipe', stdin=stream, timeout=1800)
        self.adb('shell', 'gsi_tool', 'enable')
        before = self.boot_id()
        if not before:
            raise RuntimeError('Cannot read boot_id before the DSU reboot')
        self.adb('reboot')
        self.adb('wait-for-disconnect', check=False, timeout=180)
        # The old adbd may still answer with boot_completed=1: require a new boot.
        self.wait_boot(previous_boot_id=before)
        # adbd restarts unprivileged after reboot; root works only on a debuggable image.
        self.adb('root', check=False)
        self.adb('wait-for-device', timeout=BOOT_TIMEOUT)


def observe(host):
    return {name: host.shell(command) for name, command in PROBES.items()}


def run_variant(name, image, args):
    out = args.output / name
    out.mkdir(parents=True)
    with open(out / 'host.log', 'w') as log:
        host = Host(args.cvd_host, args.cf_images, out, args.serial, log)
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


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--cvd-host', type=pathlib.Path, required=True)
    parser.add_argument('--cf-images', type=pathlib.Path, required=True)
    parser.add_argument('--baseline', type=pathlib.Path, required=True, help='raw lineage_gsi_arm64 system image')
    parser.add_argument('--taku', type=pathlib.Path, required=True, help='raw lineage_taku_gsi_arm64 system image')
    parser.add_argument('--serial', default='0.0.0.0:6520')
    parser.add_argument('--output', type=pathlib.Path, required=True)
    args = parser.parse_args(argv)
    if platform.machine() not in ('aarch64', 'arm64') or not os.access('/dev/kvm', os.R_OK | os.W_OK):
        raise SystemExit('Needs an ARM64 Linux host with read/write /dev/kvm')
    args.output.mkdir(parents=True, exist_ok=False)
    results = {name: run_variant(name, image.resolve(), args)
               for name, image in (('baseline', args.baseline), ('taku', args.taku))}
    report = summarize(results)
    (args.output / 'report.json').write_text(json.dumps(report, indent=2) + '\n')
    print(json.dumps(report, indent=2))
    return 0 if report['passed'] else 1


if __name__ == '__main__':
    sys.exit(main())
