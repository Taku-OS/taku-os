#!/usr/bin/env python3
"""Exercise actual monitor processes with offline check and release fixtures."""
import fcntl
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

SOURCE = Path(__file__).resolve().parents[1] / 'scripts/runtime-monitor'
SUITES = ('runtime-release', 'runtime-assets-fetch', 'multi-runtime-rom',
          'multi-runtime-android-compat', 'multi-runtime')


class Monitor(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.state = self.root / 'state'
        self.latest = self.state / 'latest'
        self.script = self.root / 'scripts/runtime-monitor/monitor.py'
        self.script.parent.mkdir(parents=True)
        shutil.copyfile(SOURCE / 'monitor.py', self.script)
        (self.root / 'tests').mkdir()
        for suite in ('runtime-upstream', *SUITES):
            (self.root / f'tests/{suite}.test.py').write_text('print("passed")\n')
        (self.root / 'scripts/runtime_upstream.py').write_text("""
import json, os, sys
from pathlib import Path
assert '--check-channel' in sys.argv and 'TAKU_RUNTIME_RELEASES_TOKEN' not in os.environ
path = Path(sys.argv[sys.argv.index('--output') + 1])
assert not (path.parent.parent / 'latest').resolve() == path.parent
report = json.loads(Path('response.json').read_text())
path.write_text(json.dumps(report))
print(' '.join(sys.argv[1:]))
sys.exit(1 if report['blockers'] else 0)
""")
        self.report = dict(channel={'source': 'unconfigured'}, changed=False, retryable=False, components=[],
                           blockers=[], preflightComplete=True, releaseAuthorized=False)

    def run_monitor(self, *args, expected=0):
        (self.root / 'response.json').write_text(json.dumps(self.report))
        proc = subprocess.run([sys.executable, '-I', '-B', self.script, '--state-dir', self.state, *args],
                              env={**os.environ, 'TAKU_RUNTIME_RELEASES_TOKEN': 'fixture'},
                              timeout=30, capture_output=True, text=True)
        self.assertEqual(expected, proc.returncode, proc.stdout + proc.stderr)

    def result(self):
        status = json.loads((self.latest / 'status.json').read_text())
        self.assertIs(status['releaseAuthorized'], False)
        return status['result']

    def test_no_change_then_drift_runs_all_and_keeps_first_report(self):
        self.run_monitor()
        first = self.latest.resolve()
        self.assertEqual('current', self.result())
        self.assertFalse((first / 'runtime-release.log').exists())
        self.report['changed'] = True
        self.run_monitor('--overlay', '/etc/taku/public', '--expected-sha256', 'a' * 64, '--min-serial', '17')
        self.assertNotEqual(first, self.latest.resolve())
        self.assertFalse(json.loads((first / 'report.json').read_text())['changed'])
        self.assertEqual('drift', self.result())
        self.assertIn('--min-serial 17 --overlay /etc/taku/public --expected-sha256', (self.latest / 'report.md').read_text())
        for suite in SUITES:
            self.assertEqual('passed', (self.latest / f'{suite}.log').read_text().strip())

    def test_blocked_candidate_still_runs_regressions_and_only_network_retries(self):
        self.report.update(blockers=['blocked'], preflightComplete=False, changed=True)
        self.run_monitor(expected=1)
        self.assertEqual('blocked', self.result())
        self.assertTrue((self.latest / 'multi-runtime.log').exists())
        self.report['retryable'] = True
        self.run_monitor(expected=75)
        self.assertEqual('retry', self.result())
        (self.root / 'tests/runtime-release.test.py').write_text('raise SystemExit(1)')
        self.run_monitor(expected=1)
        self.assertEqual('regression-failed', self.result())
        self.assertTrue((self.latest / 'multi-runtime.log').exists())

    def test_invalid_or_missing_report_fails_closed(self):
        self.report.update(releaseAuthorized=True)
        self.run_monitor(expected=1)
        self.assertEqual('invalid-report', self.result())
        self.report.update(releaseAuthorized=False, components=[dict(verification='metadata only')])
        self.run_monitor(expected=1)
        self.assertEqual('invalid-report', self.result())
        (self.root / 'scripts/runtime_upstream.py').write_text('raise SystemExit(1)')
        self.run_monitor(expected=1)
        self.assertEqual('inspection-failed', self.result())

    def test_offline_self_test_failure_blocks_network(self):
        (self.root / 'tests/runtime-upstream.test.py').write_text('raise SystemExit(1)')
        self.run_monitor(expected=1)
        self.assertEqual('self-test-failed', self.result())
        self.assertFalse((self.latest / 'report.md').exists())

    def test_exclusive_lock_and_retention(self):
        self.state.mkdir()
        with (self.state / 'monitor.lock').open('w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.run_monitor(expected=1)
            self.assertFalse(self.latest.exists())
        for number in range(34):
            (self.state / f'run-20000101T000000{number:06d}Z-fixture').mkdir()
        (self.state / 'run-unrelated').mkdir()
        self.run_monitor()
        self.assertEqual(29, len(list(self.state.glob('run-*-fixture'))))
        self.assertTrue((self.state / 'run-unrelated').is_dir())

    def test_timer_and_service(self):
        service = SOURCE / 'taku-runtime-monitor.service'
        timer = SOURCE / 'taku-runtime-monitor.timer'
        for value in ('DynamicUser=yes', 'ProtectHome=yes', 'ProtectSystem=strict',
                      'RuntimeMaxSec=35min', 'RestartSec=65min', 'RestartForceExitStatus=75',
                      'StartLimitBurst=3', 'StartLimitIntervalSec=6h'):
            self.assertIn(value, service.read_text())
        for value in ('OnCalendar=*-*-* 00:47:00 UTC', 'Persistent=true', 'WantedBy=timers.target'):
            self.assertIn(value, timer.read_text())
        if shutil.which('systemd-analyze') and Path('/usr/bin/python3').exists():
            subprocess.run(['systemd-analyze', 'verify', service, timer], check=True)


if __name__ == '__main__':
    unittest.main()
