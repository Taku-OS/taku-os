#!/usr/bin/env python3
"""One read-only pass. systemd owns scheduling, isolation and delayed retries."""
import argparse
import datetime
import fcntl
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
REGRESSIONS = ('runtime-release', 'runtime-assets-fetch', 'multi-runtime-rom',
               'multi-runtime-android-compat', 'multi-runtime')
KEEP = 30


def inspect(root, run, options, status):
    def execute(name, script, *args, timeout=120):
        # Do not forward service, CI, git or signing credentials to any check.
        env = dict(PATH='/usr/bin:/bin', HOME='/nonexistent', LANG='C.UTF-8',
                   GIT_CONFIG_NOSYSTEM='1', GIT_CONFIG_GLOBAL=os.devnull)
        with (run / name).open('wb') as log:
            try:
                process = subprocess.run([sys.executable, '-E', '-s', '-B', script, *args],
                                         cwd=root, env=env, stdin=subprocess.DEVNULL,
                                         stdout=log, stderr=subprocess.STDOUT, timeout=timeout)
                code = process.returncode
            except subprocess.TimeoutExpired:
                log.write(b'\nCheck timed out.\n')
                code = 124
        status['steps'][name] = code
        return code

    if execute('runtime-upstream.log', 'tests/runtime-upstream.test.py'):
        return 'self-test-failed'
    code = execute('report.md', 'scripts/runtime_upstream.py', '--check-channel',
                   *options, '--output', run / 'report.json', timeout=1200)
    if code == 124:
        return 'retry'
    report = json.loads((run / 'report.json').read_bytes())
    complete = report['preflightComplete']
    if (report['releaseAuthorized'] is not False or type(report['changed']) is not bool
            or type(report['retryable']) is not bool or not isinstance(report['blockers'], list)
            or complete is not (not report['blockers'])
            or (complete and (report['retryable'] or report['channel']['source'] == 'rejected'
                              or any(row.get('verification') == 'metadata only' for row in report['components'])))
            or code != int(bool(report['blockers']))):
        return 'invalid-report'
    drift = report['changed'] or any(row['status'] == 'older' for row in report['components'])
    status.update(changed=drift, channel=report['channel']['source'])
    if drift:
        # Run all suites even if a different candidate or an earlier suite is blocked.
        results = [execute(name + '.log', f'tests/{name}.test.py') for name in REGRESSIONS]
        if any(results):
            return 'regression-failed'
    if code:
        return 'retry' if report['retryable'] else 'blocked'
    return 'drift' if drift else 'current'


def run_once(root, state, options):
    state.mkdir(mode=0o700, exist_ok=True, parents=True)
    state = state.resolve()
    with (state / 'monitor.lock').open('a') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            print('Runtime monitor is already running', file=sys.stderr)
            return 1
        stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        run = Path(tempfile.mkdtemp(prefix=f'.run-{stamp}-', dir=state))
        status = dict(steps={}, releaseAuthorized=False)
        try:
            result = inspect(root, run, options, status)
        except (OSError, ValueError, TypeError, KeyError, AttributeError, RecursionError) as error:
            status['error'] = type(error).__name__
            result = 'inspection-failed'
        status['result'] = result
        (run / 'status.json').write_text(json.dumps(status, indent=2) + '\n')
        final = run.rename(state / run.name[1:])
        link = state / '.latest'
        link.unlink(missing_ok=True)
        link.symlink_to(final.name)
        link.replace(state / 'latest')
        print(f'Runtime monitor {result}: {final}/status.json', flush=True)
        history = sorted(p for p in state.iterdir() if not p.is_symlink() and p.is_dir()
                         and re.fullmatch(r'run-[0-9]{8}T[0-9]{12}Z-[a-z0-9_]+', p.name))
        for old in history[:-KEEP]:
            if old != final:
                shutil.rmtree(old)
        if result == 'retry':
            return 75
        return 0 if result in ('current', 'drift') else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--state-dir', required=True, type=Path)
    parser.add_argument('--overlay', type=Path)
    parser.add_argument('--expected-sha256')
    parser.add_argument('--min-serial', type=int, default=1)
    args = parser.parse_args()
    options = ['--min-serial', str(args.min_serial)]
    if args.overlay:
        if not args.overlay.is_absolute() or not args.expected_sha256:
            parser.error('use an absolute overlay directory and an independently approved key fingerprint')
        options.extend(('--overlay', args.overlay))
    if args.expected_sha256:
        options.extend(('--expected-sha256', args.expected_sha256))
    os.umask(0o077)
    return run_once(ROOT, args.state_dir, options)


if __name__ == '__main__':
    raise SystemExit(main())
