import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';

const builder = fileURLToPath(new URL('../tooling/app-kit/menu-app/build.sh', import.meta.url));
function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'menu build '));
  t.after(() => rmSync(root, {recursive: true, force: true}));
  writeFileSync(join(root, 'menu.json'), '{}');
  const run = arg => spawnSync('sh', [builder, arg], {
    cwd: root, encoding: 'utf8', env: {PATH: process.env.PATH, TAKU_AGENTOS_ROOT: root},
  });
  return {root, run};
}

test('preflight and build report missing signing files before creating a project', t => {
  const {root, run} = fixture(t);
  for (const arg of ['--check-env', 'menu.json']) {
    const result = run(arg);
    assert.equal(result.status, 78, result.stderr);
    assert.equal(result.stdout, '');
    for (const name of ['debug.pk8', 'debug.x509.pem']) {
      assert.ok(result.stderr.includes('APP_KIT_MISSING=signing_file PATH=' + join(root, 'app-kit-signing', name)));
    }
    assert.match(result.stderr, /APP_KIT_STATUS=missing_signing_identity/);
    assert.deepEqual(readdirSync(root), ['menu.json']);
  }
});

test('build reports elapsed stages on stderr and returns only the verified receipt', t => {
  const {root} = fixture(t);
  const native = join(root, 'native');
  mkdirSync(native);

  // The Android commands advance a fixture clock at each real build boundary.
  const clock = join(root, 'uptime');
  const nativeBuilder = join(root, 'build-native.sh');
  writeFileSync(nativeBuilder, 'build_native_project() { echo 21.00 > "$TMPDIR/uptime"; }\n');
  writeFileSync(join(native, 'aapt'), `#!/bin/sh
project=$(dirname "$(dirname "$3")")
echo "package: name='$(basename "$project")'"
`, {mode: 0o755});
  const commands = `
getprop() { echo 36; }
dalvikvm() {
  while [ "$#" -gt 0 ]; do
    if [ "$1" = --output ]; then
      touch "$2/classes.dex"
      echo 11.50 > "$TMPDIR/uptime"
      break
    fi
    shift
  done
}
app_process() { echo 14.25 > "$TMPDIR/uptime"; }
pm() { echo "package:$PACKAGE"; }
cmd() { echo 22.00 > "$TMPDIR/uptime"; echo "$PACKAGE/.MainActivity"; }
`;
  const script = readFileSync(builder, 'utf8')
    // The toolchain suite exercises the real lock, identity and executable probes.
    .replace('check_build_environment "$KIT/.."\n', 'root=$TMPDIR; toolchain_dir=$TMPDIR/compiler; native_dir=$TMPDIR/native\n')
    .replace('BUILDER="$KIT/../native-project.sh"', 'BUILDER="$TMPDIR/build-native.sh"')
    .replace('export PATH="/apex/com.android.art/bin:/system/bin:/system_ext/bin"', commands)
    .replace('/proc/uptime', '"$TEST_UPTIME"');
  const run = clockPath => spawnSync('sh', ['-c', script, builder, 'menu.json'], {
    cwd: root, encoding: 'utf8',
    env: {PATH: process.env.PATH, TMPDIR: root, TAKU_AGENTOS_ROOT: root, TEST_UPTIME: clockPath},
  });
  const receipt = /^taku-menu-app:org\.agentos\.generated\.menu\.m[0-9a-f]{32}\n$/;
  writeFileSync(clock, '10.00 0.00\n');
  const timed = run(clock);
  assert.equal(timed.status, 0, timed.stderr);
  assert.match(timed.stdout, receipt);
  assert.deepEqual(timed.stderr.trimEnd().split('\n'), [
    'Menu timing: prepare-validator 1500 ms', 'Menu timing: prepare-assets 2750 ms',
    'Menu timing: package-and-install 6750 ms', 'Menu timing: verify-installation 1000 ms',
    'Menu timing: total 12000 ms',
  ]);

  const untimed = run(join(root, 'missing-clock'));
  assert.equal(untimed.status, 0, untimed.stderr);
  assert.match(untimed.stdout, receipt);
  assert.equal(untimed.stderr, '');
});
