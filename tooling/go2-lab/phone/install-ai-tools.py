#!/usr/bin/env python3
"""Install Go2 CLI/skill on an explicitly selected Taku userdebug phone.

Requires already enabled adb root; does not change bootloader or root settings.
"""
import argparse
from pathlib import Path
import shlex
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[3]
parser = argparse.ArgumentParser()
parser.add_argument('--adb', required=True)
parser.add_argument('--serial', required=True)
args = parser.parse_args()
adb = [args.adb, '-s', args.serial]


def shell(*command):
    return subprocess.check_output(adb + ['shell', shlex.join(command)]).decode().strip()


if shell('id', '-u') != '0' or shell('getprop', 'ro.build.type') != 'userdebug' or shell('getenforce') != 'Enforcing':
    raise SystemExit('An explicitly authorized Taku userdebug phone with adb root and SELinux Enforcing is required')
remote = '/data/local/agentos/go2-lab'
skill = '/data/local/agentos/home/.codex/skills/taku-go2'
if shell('sh', '-c', f'test -e {remote} -o -e {skill} && echo exists || true'):
    raise SystemExit('Existing Go2 tools found: back them up and review the update before replacing them')
source = (ROOT / 'tooling/go2-lab/skill/taku-go2/SKILL.md').read_text()
with tempfile.TemporaryDirectory() as tmp:
    file = Path(tmp) / 'SKILL.md'; file.write_text(source)
    shell('mkdir', '-p', remote, skill)
    for local, destination in [(ROOT / 'out/go2-lab/client.jar', remote + '/client.jar'),
                               (ROOT / 'tooling/go2-lab/go2', remote + '/go2'), (file, skill + '/SKILL.md')]:
        subprocess.run(adb + ['push', str(local), destination], check=True)
    shell('chmod', '755', remote + '/go2')
    shell('chmod', '644', remote + '/client.jar', skill + '/SKILL.md')
    shell('restorecon', '-R', remote, skill)
print('Installed local Go2 CLI and skill. Verify skills/list in the selected Taku runtime separately.')
