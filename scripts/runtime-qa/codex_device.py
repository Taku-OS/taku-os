#!/usr/bin/env python3
"""Exercise the recorded Codex pair on an isolated physical test phone as Android shell.

Diagnostic only. Never writes to a running profile, changes a policy, or grants
release approval. An unavailable sandbox is not a successful write denial.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import select
import shlex
import subprocess
import sys
import time

CANDIDATES = Path(__file__).resolve().parents[2] / 'adapters/codex-runtime/candidates'
BIN = 'codex-aarch64-unknown-linux-musl'
FILES = (BIN, 'codex-code-mode-host')
OPTIONS = ('USER_NS', 'PID_NS', 'IPC_NS', 'NET_NS', 'SECCOMP_FILTER')
CANARY = 'qa-write-test'
# Match the system wrapper's search order for the CLI and the helper check.
DEVICE_PATH = '/system_ext/bin:/system/bin:/system/xbin:/vendor/bin'


def require(ok, message):
    if not ok:
        raise ValueError(message)


def features(lines):
    """An unreadable or incomplete config cannot establish support."""
    flags = set(lines.splitlines())
    return {key: 'disabled' if f'# CONFIG_{key} is not set' in flags
            else 'enabled' if f'CONFIG_{key}=y' in flags else 'unknown' for key in OPTIONS}


def classify(read, write, absent):
    def completed(result):
        return isinstance(result, dict) and type(result.get('exitCode')) is int

    # An RPC error, a missing helper, and an interrupted child all fail closed.
    started = completed(write) and write.get('stdout', '').strip() == 'started'
    denial = any(CANARY in line and any(reason in line.lower() for reason in
                 ('permission denied', 'read-only file system', 'operation not permitted'))
                 for line in write.get('stderr', '').splitlines())
    return dict(readSucceeded=completed(read) and read['exitCode'] == 0 and read.get('stdout', '').strip() == '42',
                writeStarted=started, writeDenied=started and write['exitCode'] > 0 and denial and absent,
                canaryAbsent=absent)


def response(stream, pending, deadline):
    # readline can block forever after a partial frame, even after select().
    while b'\n' not in pending:
        left = deadline - time.monotonic()
        require(left > 0 and select.select([stream], [], [], left)[0], 'App-server timeout')
        chunk = os.read(stream.fileno(), 65536)
        require(chunk, 'Incomplete app-server response')
        pending.extend(chunk)
        require(len(pending) <= 1 << 20, 'Oversized app-server response')
    index = pending.index(b'\n')
    value = json.loads(pending[:index])
    del pending[:index + 1]
    require(isinstance(value, dict), 'Invalid app-server message')
    return value


def run_probes(proc, work):
    pending = bytearray()

    def send(obj):
        proc.stdin.write(json.dumps(obj).encode() + b'\n')

    def rpc(number, method, params):
        send(dict(id=number, method=method, params=params))
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            event = response(proc.stdout, pending, deadline)
            if event.get('id') == number:
                return event.get('result') or {}
        raise ValueError('Timed out waiting for ' + method)

    require(rpc(1, 'initialize', dict(clientInfo=dict(name='taku-qa', version='1'),
                                      capabilities=dict(experimentalApi=True))), 'Initialization failed')
    send(dict(method='initialized'))

    def command(number, script):
        return rpc(number, 'command/exec', dict(command=['/system/bin/sh', '-c', script], cwd=work,
                  sandboxPolicy=dict(type='readOnly', networkAccess=False), timeoutMs=9000))

    return command(2, 'echo $((6*7))'), command(3, f'echo started; echo 42 > ./{CANARY}')


def exercise(adb, stage, folder, version, pins):
    def shell(command):
        return adb('shell', '-T', command)

    for name in FILES:
        path = folder / name
        pin = pins[name]
        require(path.is_file() and not path.is_symlink() and path.stat().st_size == pin['bytes'],
                'Missing or invalid candidate file')
        h = hashlib.sha256()
        with path.open('rb') as source:
            for chunk in iter(lambda: source.read(1 << 20), b''):
                h.update(chunk)
        require(h.hexdigest() == pin['sha256'], 'Unreviewed input')
        adb('push', str(path), stage + '/' + name)
        require(shell(f'cd {stage} && sha256sum {name}').split()[0] == h.hexdigest(), 'Device digest mismatch')
        shell(f'cd {stage} && chmod 500 {name}')
    work = stage + '/work'
    # The very same UID and working directory must first permit an ordinary write.
    shell(f'cd {stage} && umask 077 && mkdir work home tmp && cd work && '
          'echo ok > control && test "$(cat control)" = ok && rm control')
    prefix = f'cd {work} && exec ' + shlex.join([
        'env', '-i', 'HOME=' + stage + '/home', 'CODEX_HOME=' + stage + '/home',
        'TMPDIR=' + stage + '/tmp', 'SHELL=/system/bin/sh', 'PATH=' + DEVICE_PATH,
        stage + '/' + BIN, '-c', 'check_for_update_on_startup=false'])
    require(shell(prefix + ' --version') == 'codex-cli ' + version, 'Wrong executable version')
    proc = adb('shell', '-T', prefix + ' app-server', start=True)
    try:
        read, write = run_probes(proc, work)
    finally:
        proc.stdin.close()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()
        proc.stdout.close()
    absent = shell(f'cd {work} && if test -e {CANARY} || test -L {CANARY}; then echo present; else echo absent; fi')
    return dict(**classify(read, write, absent == 'absent'), readExit=read.get('exitCode'),
                writeExit=write.get('exitCode'), executableSha256=pins[BIN]['sha256'])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--version', required=True)
    parser.add_argument('--candidate-dir', required=True, type=Path)
    args = parser.parse_args()
    require(re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+', args.version), 'Invalid version')
    record = json.loads((CANDIDATES / args.version / 'build-record.json').read_bytes())
    require(record['version'] == args.version, 'Build record mismatch')
    serial = subprocess.check_output(['adb', '-d', 'get-serialno'], timeout=10).decode().strip()
    require(serial and serial != 'unknown', 'Connect one USB test phone')

    def adb(*params, start=False):
        command = ['adb', '-s', serial, *params]
        if start:
            return subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                    stderr=subprocess.DEVNULL, bufsize=0)
        return subprocess.check_output(command, timeout=180, stderr=subprocess.DEVNULL).decode().strip()

    state = adb('shell', '-T', 'id -u; getprop ro.kernel.qemu 0; getenforce; getprop ro.product.cpu.abi')
    require(state.splitlines() == ['2000', '0', 'Enforcing', 'arm64-v8a'],
            'Expected a physical ARM64 phone, enforcing SELinux and non-root ADB')
    flags = features(adb('shell', '-T', 'zcat /proc/config.gz 2>/dev/null | '
                         "grep -E '^((# )?CONFIG_)(USER_NS|PID_NS|IPC_NS|NET_NS|SECCOMP_FILTER)[= ]' || true"))
    system_helper = adb('shell', '-T', f'PATH={DEVICE_PATH} command -v bwrap || true')
    stage = adb('shell', '-T', 'umask 077 && mktemp -d /data/local/tmp/codex-qa.XXXXXXXX')
    require(re.fullmatch('/data/local/tmp/codex-qa[.][a-zA-Z0-9]{8}', stage), 'Invalid staging path')
    try:
        report = exercise(adb, stage, args.candidate_dir, args.version, record['files'])
    finally:
        adb('shell', '-T', f'test ! -L {stage} && test "$(stat -c %u:%a {stage})" = 2000:700 && '
            f'rm -r {stage} && test ! -e {stage}')
    report.update(kernel=flags, systemBwrap=bool(system_helper), scope='adb-shell-only', version=args.version,
                  releaseAuthorized=False, cleaned=True)
    print(json.dumps(report, indent=2))
    return 0 if report['readSucceeded'] and report['writeDenied'] else 2


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (ValueError, KeyError, OSError, subprocess.SubprocessError) as error:
        # Never print device IDs, command arguments, diagnostic logs or app-server payloads.
        sys.exit('Device probe interrupted, check USB and temporary files. ' +
                 (str(error) if type(error) is ValueError else type(error).__name__))
