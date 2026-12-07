#!/usr/bin/env python3
"""Compile the hardware neverallow guards with secilc against a real platform policy.

The Taku domains are written in .te (m4) and built inside the ROM tree, so this check models the parts
of taku_agent_worker that matter for the hardware boundary in CIL: its service_manager finds (parsed
from image/sepolicy/taku_agent_worker.te) and its Binder rules with platform_app_all. It then adds the
neverallow lines from image/sepolicy/taku_agent_worker.te and compiles three times:

1. the device policy alone (baseline),
2. plus the worker model and the guards (must compile),
3. plus one deliberately violating rule per guard (each must be rejected).

Usage: check-neverallow.py --secilc PATH --policy-dir DIR
DIR holds the device CIL files pulled from an API 37 image (plat, mapping, genfs, plat_pub_versioned,
vendor, product, product mapping, odm).
"""
import argparse
import pathlib
import re
import subprocess
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[3]
WORKER = ROOT / 'image/sepolicy/taku_agent_worker.te'
ORDER = ('plat_sepolicy.cil', 'mapping_202604.cil', 'plat_sepolicy_genfs_202604.cil', 'plat_pub_versioned.cil',
         'vendor_sepolicy.cil', 'product_sepolicy.cil', 'product_etc_selinux_mapping_202604.cil', 'odm_sepolicy.cil')


def policy_files(directory):
    files = sorted(pathlib.Path(directory).glob('*.cil'))
    out = []
    for suffix in ORDER:
        match = [f for f in files if f.name.endswith(suffix) and f not in out]
        if suffix == 'mapping_202604.cil':
            match = [f for f in match if 'system' in f.name]
        if not match:
            raise SystemExit(f'missing *{suffix} in {directory}')
        out.append(match[0])
    return out


def worker_services():
    text = WORKER.read_text(encoding='utf-8')
    block = re.search(r'allow taku_agent_worker \{([^}]*)\}:service_manager find;', text)
    return block.group(1).split()


def guards():
    """The hardware guards as written in taku_agent_worker.te, translated to CIL."""
    text = WORKER.read_text(encoding='utf-8')
    out = []
    for line in text.splitlines():
        line = line.split('#', 1)[0].strip()
        match = re.fullmatch(r'neverallow taku_agent_worker \{ ([^}]+) \}:(\w+) (\*|\{ [^}]+ \}|\w+);', line)
        if not match:
            continue
        targets, cls, perms = match.group(1).split(), match.group(2), match.group(3)
        if not set(targets) & {'cameraserver_service', 'usb_service', 'bluetooth_manager_service', 'usb_device', 'camera_device'}:
            continue
        perm = 'all' if perms == '*' else perms.strip('{} ')
        for target in targets:
            out.append((target, cls, perm))
    return out


def fragment(violations):
    services = ' '.join(worker_services())
    lines = [
        '(type taku_agent_worker)',
        '(roletype object_r taku_agent_worker)',
        '(typeattributeset domain (taku_agent_worker))',
        '(typeattributeset coredomain (taku_agent_worker))',
        '(typeattribute taku_worker_found_services)',
        f'(typeattributeset taku_worker_found_services ({services}))',
        '(allow taku_agent_worker taku_worker_found_services (service_manager (find)))',
        '(allow taku_agent_worker platform_app_all (binder (call transfer)))',
        '(allow platform_app_all taku_agent_worker (binder (transfer)))',
        '(allow taku_agent_worker platform_app_all (fd (use)))',
        '(allow taku_agent_worker platform_app_all (fifo_file (read getattr)))',
    ]
    for target, cls, perm in guards():
        lines.append(f'(neverallow taku_agent_worker {target} ({cls} ({perm})))')
    lines.extend(violations)
    return '\n'.join(lines) + '\n'


def compile_policy(secilc, files, extra=None):
    with tempfile.TemporaryDirectory() as work:
        inputs = [str(f) for f in files]
        if extra is not None:
            path = pathlib.Path(work, 'taku_hardware_check.cil')
            path.write_text(extra, encoding='utf-8')
            inputs.append(str(path))
        result = subprocess.run([secilc, '-m', '-M', 'true', '-G', '-c', '30', *inputs,
                                 '-o', str(pathlib.Path(work, 'policy')), '-f', '/dev/null'],
                                capture_output=True, text=True)
        return result.returncode, (result.stdout + result.stderr).strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--secilc', required=True)
    parser.add_argument('--policy-dir', required=True)
    args = parser.parse_args()
    files = policy_files(args.policy_dir)
    found = guards()
    if len(found) < 5:
        raise SystemExit(f'expected the hardware neverallow guards in {WORKER}, found {found}')
    code, log = compile_policy(args.secilc, files)
    print(f'baseline: rc={code}')
    if code:
        raise SystemExit(log[-2000:])
    code, log = compile_policy(args.secilc, files, fragment([]))
    print(f'worker model + {len(found)} guards: rc={code}')
    if code:
        raise SystemExit(log[-2000:])
    failures = 0
    for target, cls, perm in found:
        sample = {'service_manager': 'find', 'chr_file': 'read', 'dir': 'search'}.get(cls, 'read')
        code, log = compile_policy(args.secilc, files, fragment([f'(allow taku_agent_worker {target} ({cls} ({sample})))']))
        rejected = code != 0 and 'neverallow' in log.lower()
        print(f'violation {target}:{cls} {sample}: {"rejected" if rejected else "ACCEPTED"}')
        failures += 0 if rejected else 1
    if failures:
        raise SystemExit(f'{failures} violation(s) compiled; a guard is not enforced')
    print('all guards enforced')


if __name__ == '__main__':
    sys.exit(main())
