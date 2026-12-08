"""Exercise the real wrapper with fake Android executables; never contacts a device."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--shell', default='/bin/sh')
parser.add_argument('--tmpdir-mode', choices=('inherit', 'unset', 'unwritable', 'missing'), default='inherit')
options = parser.parse_args()
SOURCE = Path(__file__).resolve().parents[1] / 'phone-display'
# Android mksh implements heredocs/here-strings via temp files in $TMPDIR
# (defaulting to root-only /data/local when unset). Guard against regressions.
for _lineno, _line in enumerate(SOURCE.read_text(encoding='utf-8').splitlines(), 1):
    _code = _line.split('#', 1)[0]
    assert '<<' not in _code, f'phone-display:{_lineno} uses heredoc/here-string (fails under non-root mksh): {_line}'

with tempfile.TemporaryDirectory(prefix='taku-display-test-') as directory:
    root = Path(directory)
    binary = root / 'bin'
    binary.mkdir()
    display = root / 'display'
    (display / 'screens').mkdir(parents=True)
    launcher = binary / 'taku-display-lock'
    subprocess.run(['cc', '-Wall', '-Wextra', '-Werror', f'-DDISPLAY_ROOT="{display}"',
                    str(SOURCE.with_name('display-lock.c')), '-o', str(launcher)], check=True)
    state = root / 'states'
    state.mkdir()
    log = root / 'calls.jsonl'
    stub = binary / 'android-stub'
    stub.write_text('''#!/usr/bin/env python3
import fcntl, json, os, pathlib, sys, time, uuid
state = pathlib.Path(os.environ['DISPLAY_TEST_STATE'])
args = sys.argv[1:]
name = pathlib.Path(sys.argv[0]).name
with open(os.environ['DISPLAY_TEST_LOG'], 'a') as f:
    f.write(json.dumps([name] + args) + '\\n')
if name == 'getprop':
    print('running')
elif name == 'setprop':
    if args == ['ctl.start', 'taku_display']: (state / 'default').write_text(str(uuid.uuid4()))
    elif args == ['ctl.stop', 'taku_display']: (state / 'default').unlink(missing_ok=True)
elif name == 'setsid':
    if os.environ.get('DISPLAY_TEST_SECURE_EXEC'):
        os.environ.pop('TMPDIR', None)  # Android's AT_SECURE environment cleanup
    os.execvp(args[0], args)
elif name == 'app_process':
    assert os.umask(0o007) == 0o007, 'display command lost its restrictive umask'
    if args[1] == 'org.agentos.lab.VirtualDisplayHost':
        assert os.environ['CLASSPATH'] == '/system_ext/framework/agentos-virtual-display.jar'
        assert os.environ['PATH'].split(':')[0] == str(pathlib.Path(sys.argv[0]).parent)
        assert os.getenv('TMPDIR') == os.getenv('DISPLAY_TEST_EXPECTED_TMPDIR')
        assert os.path.sameopenfile(1, 2)
        assert os.path.samestat(os.fstat(0), os.stat('/dev/null'))
        print('host started', file=sys.stderr, flush=True)
        try: os.fstat(9)
        except OSError: pass
        else: sys.exit('host inherited lifecycle lock')
        (state / args[2]).write_text(str(uuid.uuid4()))
    else:
        assert int(os.environ['DISPLAY_TEST_CALLER_PID']) in (os.getpid(), os.getppid()), 'dispatch lost caller PID'
        command = args[2]
        key = args[3] if len(args) > 3 else 'default'
        if command == 'list':
            print(json.dumps({'screens': sorted(p.name for p in state.iterdir())}))
        elif command == 'status':
            if not (state / key).exists(): sys.exit(1)
            print(json.dumps({'screenKey': key, 'generation': (state / key).read_text()}))
        elif command == 'removal-status':
            actual = (state / key).read_text() if (state / key).exists() else None
            print(json.dumps({'state': 'gone' if actual is None else 'current' if actual == args[4] else 'replaced'}))
        elif command == 'stop':
            os.fstat(9)  # The lifecycle lock must survive into DisplayControl.
            if os.environ.get('DISPLAY_TEST_REMOVAL_STOP'):
                assert os.getpid() == int(os.environ['DISPLAY_TEST_CALLER_PID']), 'removal-stop lost caller PID'
            if len(args) > 4 and (state / key).read_text() != args[4]: sys.exit(1)
            (state / key).unlink()
            if os.environ.get('DISPLAY_TEST_BLOCK_STOP') == key:
                events = pathlib.Path(os.environ['DISPLAY_TEST_EVENTS'])
                (events / ('stopped-' + key)).touch()
                until = time.monotonic() + 10
                while not (events / ('release-' + key)).exists():
                    if time.monotonic() > until: sys.exit('stop barrier timed out')
                    time.sleep(0.01)
        elif command == 'capture':
            print(json.dumps({'screenKey': key}))
            print(str(state / key / 'screen.png'))
        elif command == 'id': print('42')
''')
    stub.chmod(0o755)
    for name in ('app_process', 'getprop', 'setprop', 'setsid'):
        (binary / name).symlink_to(stub)
    host = binary / 'taku-display-host'
    runtime_tmp = root / 'runtime-tmp'
    host.write_text(SOURCE.with_name(host.name).read_text()
                    .replace('/system/bin/sh', options.shell)
                    .replace('/data/local/agentos/tmp', str(runtime_tmp))
                    .replace('/system/bin/app_process', str(binary / 'app_process')))
    host.chmod(0o755)
    wrapper = root / 'phone-display'
    wrapper.write_text(SOURCE.read_text().replace('/system/bin/app_process', str(binary / 'app_process'))
                       .replace('/system_ext/bin/taku-display-lock', str(launcher))
                       .replace('/system_ext/bin/taku-display-host', str(host))
                       .replace('/system/bin/sh', options.shell)
                       .replace('/data/local/agentos/virtual-display', str(root / 'display')))
    environment = dict(os.environ, PATH=str(binary) + ':' + os.environ['PATH'],
                       DISPLAY_TEST_STATE=str(state), DISPLAY_TEST_LOG=str(log))
    # BUG-0076: also exercise invocations whose TMPDIR is completely unset.
    environment_no_tmp = {k: v for k, v in environment.items() if k != 'TMPDIR'}
    prefix = []
    if options.tmpdir_mode != 'inherit':
        assert os.geteuid() != 0, 'temporary-file regression must run as a non-root user'
        # Keep only this fixture writable. In particular mksh cannot silently
        # fall back to the host /tmp when TMPDIR is absent or unusable.
        prefix = ['bwrap', '--ro-bind', '/', '/', '--dev', '/dev', '--bind', str(root), str(root), '--']
        environment.pop('TMPDIR', None)
        if options.tmpdir_mode == 'unwritable':
            readonly = root / 'readonly'
            readonly.mkdir(mode=0o555)
            environment['TMPDIR'] = str(readonly)
        elif options.tmpdir_mode == 'missing':
            environment['TMPDIR'] = str(root / 'nonexistent' / 'tmp')
        # Positive control for the harness: the old implementation really
        # would fail here, even on hosts whose mksh falls back to /tmp.
        probe = subprocess.run(prefix + [options.shell, '-c', 'cat <<EOF\nprobe\nEOF\n'],
                               env=environment, text=True, capture_output=True, timeout=5)
        assert probe.returncode != 0 and 'temporary file' in probe.stderr, (probe.stdout, probe.stderr)
    if 'TMPDIR' in environment:
        environment['DISPLAY_TEST_EXPECTED_TMPDIR'] = environment['TMPDIR']
    wrapper_command = prefix + [options.shell, '-c', 'export DISPLAY_TEST_CALLER_PID=$$; exec "$@"',
                        'phone-display-test', options.shell, str(wrapper)]
    count = 0
    def run(*args, code=0, env=None):
        global count
        result = subprocess.run(wrapper_command + list(args), env=environment if env is None else env,
                                text=True, capture_output=True, timeout=15)
        assert result.returncode == code, (args, result.returncode, result.stdout, result.stderr)
        count += 1
        return result.stdout
    def calls():
        return [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []

    for command in ('start', 'id', 'status', 'capture', 'stop', 'removal-read', 'removal-status', 'removal-stop'):
        for bad in ('', '../default', '/maps', 'Maps', '1maps', '-maps', 'map x', 'map/x', 'a_b', 'a' * 33):
            before = calls()
            run(command, bad, code=2)
            assert calls() == before, 'invalid key reached an Android executable'
    run('list', 'maps', code=2)
    run('start', 'maps', 'unexpected', code=2)
    sentinel = root / 'sentinel'
    sentinel.write_text('preserve me')
    sentinel.chmod(0o600)
    lock = display / 'lifecycle.lock'
    lock.symlink_to(sentinel)
    before = calls()
    run('start', code=1)
    assert calls() == before
    assert sentinel.read_text() == 'preserve me' and sentinel.stat().st_mode & 0o777 == 0o600
    lock.unlink()
    assert json.loads(run('start'))['screenKey'] == 'default'
    assert ['setprop', 'ctl.start', 'taku_display'] in calls()
    assert not any(call[0] == 'setsid' for call in calls())
    for key in ('xiaohongshu', 'maps', 'meituan'):
        before = len(calls())
        assert json.loads(run('start', key))['screenKey'] == key
        assert ['setsid', str(host), key] in calls()[before:]
        assert (display / 'screens' / key / 'host.log').read_text() == 'host started\n'
        assert not any(call[0] in ('getprop', 'setprop') for call in calls()[before:]), 'named slot touched init'
    runtime_tmp.mkdir(mode=0o700)
    broker_env = dict(environment, DISPLAY_TEST_SECURE_EXEC='1', DISPLAY_TEST_EXPECTED_TMPDIR=str(runtime_tmp))
    task = json.loads(run('start', 'task-123', env=broker_env))
    runtime_tmp.rmdir()
    assert ['setsid', str(host), 'task-123'] in calls()
    assert json.loads(run('status', 'task-123')) == task
    before = len(calls())
    assert json.loads(run('start', 'task-123')) == task
    assert not any(call[0] == 'setsid' for call in calls()[before:]), 'live task started a second host'
    run('capture', 'task-123', task['generation'])
    run('removal-stop', 'task-123', task['generation'])
    assert json.loads(run('removal-status', 'task-123', task['generation']))['state'] == 'gone'
    run('status', 'task-123', code=1)
    assert {p.name for p in state.iterdir()} == {'default', 'xiaohongshu', 'maps', 'meituan'}
    generation = (state / 'maps').read_text()
    assert json.loads(run('removal-read', 'maps'))['screenKey'] == 'maps'
    assert json.loads(run('removal-status', 'maps', generation))['state'] == 'current'
    assert json.loads(run('removal-status', 'maps', 'old-generation'))['state'] == 'replaced'
    assert json.loads(run('removal-status', 'absent', generation))['state'] == 'gone'
    run('removal-status', 'maps', code=2)
    run('removal-stop', 'default', generation, code=2)
    before = len(calls())
    assert len(json.loads(run('list'))['screens']) == 4
    assert len(calls()) == before + 1, 'list modified host state'
    run('capture', 'maps', '6c7f2455-6e82-4342-a4df-64d3f6f03e5a')
    assert calls()[-1][-3:] == ['capture', 'maps', '6c7f2455-6e82-4342-a4df-64d3f6f03e5a']
    # sh -c must receive caller data as argv, never as executable source.
    generation_data = '$(touch ' + str(root / 'injected') + '); "quoted"'
    run('capture', 'maps', generation_data)
    assert calls()[-1][-1] == generation_data and not (root / 'injected').exists()
    before = len(calls())
    run('stop', 'maps', (state / 'maps').read_text())
    assert {p.name for p in state.iterdir()} == {'default', 'xiaohongshu', 'meituan'}
    assert not any(call[0] in ('getprop', 'setprop') for call in calls()[before:]), 'named stop touched default init'
    run('stop')
    assert ['setprop', 'ctl.stop', 'taku_display'] in calls()
    assert {p.name for p in state.iterdir()} == {'xiaohongshu', 'meituan'}
    events = root / 'events'
    events.mkdir()
    for key in ('default', 'maps'):
        run('start', key)
        old_generation = (state / key).read_text()
        stop_environment = dict(environment, DISPLAY_TEST_BLOCK_STOP=key, DISPLAY_TEST_EVENTS=str(events))
        if key == 'maps':
            stop_environment['DISPLAY_TEST_REMOVAL_STOP'] = '1'
        stopping = subprocess.Popen(wrapper_command + ['removal-stop' if key == 'maps' else 'stop', key, old_generation],
                                    env=stop_environment, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        deadline = time.monotonic() + 10
        while not (events / ('stopped-' + key)).exists():
            assert time.monotonic() < deadline and stopping.poll() is None, 'stop did not reach race barrier'
            time.sleep(0.01)
        starting = subprocess.Popen(wrapper_command + ['start', key], env=environment,
                                    text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        time.sleep(0.3)
        assert starting.poll() is None and not (state / key).exists(), 'start bypassed lifecycle lock'
        # An unrelated slot must still be usable while this slot is stopping.
        assert json.loads(run('start', 'meituan'))['screenKey'] == 'meituan'
        (events / ('release-' + key)).touch()
        stop_output = stopping.communicate(timeout=10)
        start_output = starting.communicate(timeout=10)
        assert stopping.returncode == 0, stop_output
        assert starting.returncode == 0, start_output
        new_generation = (state / key).read_text()
        assert new_generation != old_generation, 'restart did not produce a new host'
        before = len(calls())
        run('stop', key, old_generation, code=1)
        assert (state / key).read_text() == new_generation, 'stale stop killed the replacement host'
        assert not any(call[0] == 'setprop' for call in calls()[before:]), 'stale stop reached init'
        count += 2
    # BUG-0076 regression: verify invocations also succeed with TMPDIR completely unset
    # and never touch TMPDIR at all.
    assert json.loads(run('start', 'no-tmp', env=environment_no_tmp))['screenKey'] == 'no-tmp'
    assert json.loads(run('status', 'no-tmp', env=environment_no_tmp))['screenKey'] == 'no-tmp'
    assert run('id', 'no-tmp', env=environment_no_tmp).strip() == '42'
    run('stop', 'no-tmp', (state / 'no-tmp').read_text(), env=environment_no_tmp)
    run('--locked', code=2, env=environment_no_tmp)
    print(f'phone-display wrapper: {count} invocations passed (shell={options.shell}, TMPDIR={options.tmpdir_mode}, uid={os.geteuid()}, no device)')
