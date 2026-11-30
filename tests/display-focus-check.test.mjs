// SPDX-License-Identifier: Apache-2.0
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {spawnSync} from 'node:child_process';

const script = path.resolve('tooling/diagnostics/focus-check.sh');
const fixtures = path.resolve('tests/fixtures/display-focus');

// A fake adb that serves the dumpsys fixtures for the focused display kept in $STATE.
// FAKE_STEAL=1 makes any `input -d` move focus to display 3, which is the behavior under test.
const FAKE_ADB = `#!/bin/sh
if [ "$1" = "-s" ]; then echo "$2" >> "$LOG"; shift 2; fi
[ "$1" = shell ] || exit 9
shift
case "$*" in
  "dumpsys window") [ -n "\${FAKE_GARBAGE:-}" ] && echo "Window manager not running" || cat "$FIX/window-focus-$(cat "$STATE").txt" ;;
  "dumpsys input") [ -n "\${FAKE_GARBAGE:-}" ] || cat "$FIX/input-focus-$(cat "$STATE").txt" ;;
  "input -d "*) echo "$*" >> "$LOG"; [ -z "\${FAKE_FAIL:-}" ] || exit 1; [ -z "\${FAKE_STEAL:-}" ] || echo 3 > "$STATE" ;;
  *) exit 9 ;;
esac
`;

function run(args, {start = '0', env = {}} = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'focus-check-test-'));
  try {
    const adb = path.join(dir, 'adb');
    const state = path.join(dir, 'state');
    const log = path.join(dir, 'log');
    fs.writeFileSync(adb, FAKE_ADB, {mode: 0o755});
    fs.writeFileSync(state, start);
    fs.writeFileSync(log, '');
    const result = spawnSync('sh', [script, ...args], {
      encoding: 'utf8',
      env: {...process.env, ADB: adb, STATE: state, LOG: log, FIX: fixtures, TAKU_FOCUS_SETTLE: '0', ...env},
    });
    return {...result, log: fs.readFileSync(log, 'utf8')};
  } finally {
    fs.rmSync(dir, {recursive: true, force: true});
  }
}

test('display 0 keeping focus passes and the input is sent to the requested display', () => {
  const r = run(['3', 'tap', '100', '100']);
  assert.equal(r.status, 0, r.stderr);
  assert.match(r.stdout, /before: mTopFocusedDisplayId=0 input FocusedDisplayId=0/);
  assert.match(r.stdout, /after:  mTopFocusedDisplayId=0 input FocusedDisplayId=0/);
  assert.match(r.log, /input -d 3 tap 100 100/);
});

test('input that moves focus off display 0 fails with exit 1', () => {
  const r = run(['3', 'tap', '100', '100'], {env: {FAKE_STEAL: '1'}});
  assert.equal(r.status, 1);
  assert.match(r.stdout, /after:  mTopFocusedDisplayId=3 input FocusedDisplayId=3/);
  assert.match(r.stderr, /moved focus off display 0/);
});

test('a key event that moves focus also fails', () => {
  const r = run(['3', 'keyevent', '4'], {env: {FAKE_STEAL: '1'}});
  assert.equal(r.status, 1);
});

test('refuses to compare when display 0 was not focused to begin with', () => {
  const r = run(['3', 'tap', '1', '1'], {start: '3'});
  assert.equal(r.status, 2);
  assert.equal(r.log, '', 'no input may be sent when the precondition fails');
});

test('unreadable dumpsys is exit 3, not a pass', () => {
  const r = run(['3', 'tap', '1', '1'], {env: {FAKE_GARBAGE: '1'}});
  assert.equal(r.status, 3);
});

test('a failing input command is exit 4', () => {
  const r = run(['3', 'tap', '1', '1'], {env: {FAKE_FAIL: '1'}});
  assert.equal(r.status, 4);
});

test('serial is passed through and bad usage is rejected', () => {
  assert.equal(run(['-s', 'test-serial', '3', 'keyevent', '4']).log.split('\n')[0], 'test-serial');
  assert.equal(run([]).status, 64);
  assert.equal(run(['3']).status, 64);
  assert.equal(run(['abc', 'tap', '1', '1']).status, 64);
  assert.equal(run(['0', 'tap', '1', '1']).status, 64);
});
