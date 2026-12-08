#!/usr/bin/env python3
"""Run npm check scripts as their individual commands, side by side on every core.

Each named package.json script is a plain `a && b && c` chain; its commands are independent
and run as separate processes, longest first by the durations in
scripts/check-durations.json (unknown commands count as long), one per core. Each
command's output is printed whole when it finishes. The run fails if any command fails,
and every command still runs so one failure does not hide another.

  python3 scripts/run-checks.py test check:images          # what `npm run verify` runs
  python3 scripts/run-checks.py --jobs 1 check:ota         # one at a time
  python3 scripts/run-checks.py --shuffle check:images     # random order: flushes shared state
  python3 scripts/run-checks.py --record check:images      # also rewrite the durations file
"""
import argparse
import concurrent.futures
import json
import os
import random
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DURATIONS = ROOT / 'scripts/check-durations.json'


def commands(names):
    scripts = json.loads((ROOT / 'package.json').read_text(encoding='utf-8'))['scripts']
    found = []
    for name in names:
        if name not in scripts:
            raise SystemExit(f'No package.json script: {name}')
        found += [(name, part.strip()) for part in scripts[name].split(' && ')]
    return found


def run(command):
    start = time.monotonic()
    result = subprocess.run(['bash', '-c', command], cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    return result.returncode, result.stdout.decode('utf-8', 'replace'), time.monotonic() - start


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('scripts', nargs='+')
    parser.add_argument('--jobs', type=int, default=os.cpu_count() or 1)
    parser.add_argument('--shuffle', action='store_true')
    parser.add_argument('--record', action='store_true')
    args = parser.parse_args()
    known = json.loads(DURATIONS.read_text(encoding='utf-8')) if DURATIONS.exists() else {}
    todo = commands(args.scripts)
    if args.shuffle:
        seed = int(os.environ.get('TAKU_CHECK_SEED') or random.randrange(1 << 30))
        print(f'Shuffled with TAKU_CHECK_SEED={seed}', flush=True)
        random.Random(seed).shuffle(todo)
    else:
        todo.sort(key=lambda item: -known.get(item[1], 1e9))
    started = time.monotonic()
    failed, seen = [], {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.jobs)) as pool:
        futures = {pool.submit(run, command): (name, command) for name, command in todo}
        for future in concurrent.futures.as_completed(futures):
            name, command = futures[future]
            code, output, seconds = future.result()
            seen[command] = round(seconds, 1)
            mark = 'ok' if code == 0 else f'FAILED ({code})'
            print(f'::group::{mark} {seconds:5.1f}s [{name}] {command}' if os.environ.get('GITHUB_ACTIONS')
                  else f'--- {mark} {seconds:5.1f}s [{name}] {command}', flush=True)
            if output:
                print(output, end='' if output.endswith('\n') else '\n', flush=True)
            if os.environ.get('GITHUB_ACTIONS'):
                print('::endgroup::', flush=True)
            if code:
                failed.append(command)
    print(f'{len(todo)} commands, {args.jobs} at a time, {time.monotonic() - started:.1f}s', flush=True)
    if args.record:
        DURATIONS.write_text(json.dumps(dict(sorted({**known, **seen}.items())), indent=1) + '\n', encoding='utf-8')
    for command in failed:
        print(f'FAILED: {command}', file=sys.stderr)
    return 1 if failed else 0


if __name__ == '__main__':
    sys.exit(main())
