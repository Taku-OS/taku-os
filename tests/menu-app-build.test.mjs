import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';

const builder = fileURLToPath(new URL('../tooling/app-kit/menu-app/build.sh', import.meta.url));
const compilerFiles = ['ecj.jar', 'd8.dex', 'android.jar', 'android.classes.jar'];
const nativeTools = ['aapt', 'aapt2', 'zipalign'];

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'menu build '));
  t.after(() => rmSync(root, {recursive: true, force: true}));
  const compiler = join(root, 'compiler');
  const native = join(root, 'native');
  writeFileSync(join(root, 'menu.json'), '{}');
  const run = arg => spawnSync('sh', [builder, arg], {
    cwd: root, encoding: 'utf8',
    env: {PATH: `${native}:${process.env.PATH}`, TMPDIR: root, APP_KIT_TOOLCHAIN_DIR: compiler, APP_KIT_NATIVE_DIR: native},
  });
  return {root, compiler, native, run};
}

function provisionToolchain(compiler, native) {
  mkdirSync(compiler);
  mkdirSync(join(native, 'lib'), {recursive: true});
  for (const name of compilerFiles) writeFileSync(join(compiler, name), '');
  writeFileSync(join(native, 'app_process'), '#!/bin/sh\n[ "$3" = --check ]\n', {mode: 0o755});
  for (const name of nativeTools) writeFileSync(join(native, name), '#!/bin/sh\nexit 99\n', {mode: 0o755});
}

test('preflight and build report every missing dependency before creating a project', t => {
  const {root, compiler, native, run} = fixture(t);
  const expected = [
    ...compilerFiles.map(name => 'APP_KIT_MISSING=toolchain_file PATH=' + join(compiler, name)),
    ...nativeTools.map(name => 'APP_KIT_MISSING=executable PATH=' + join(native, name)),
    'APP_KIT_MISSING=library_dir PATH=' + join(native, 'lib'),
  ];
  for (const arg of ['--check-env', 'menu.json']) {
    const result = run(arg);
    assert.equal(result.status, 69, result.stderr);
    assert.equal(result.stdout, '');
    const lines = result.stderr.trimEnd().split('\n');
    assert.deepEqual(lines.filter(line => line.startsWith('APP_KIT_MISSING=')), expected);
    assert.ok(lines.includes('APP_KIT_STATUS=missing_files'));
    assert.match(result.stderr, /install-toolchain.sh --install/);
    assert.deepEqual(readdirSync(root), ['menu.json']);
  }
});

test('preflight accepts custom tool directories and requires executable native files', t => {
  const {root, compiler, native, run} = fixture(t);
  provisionToolchain(compiler, native);
  const before = readdirSync(root, {recursive: true}).sort();
  const ready = run('--check-env');
  assert.equal(ready.status, 0, ready.stderr);
  assert.equal(ready.stdout.trimEnd(), 'APP_KIT_STATUS=files_present');
  assert.equal(ready.stderr, '');
  assert.deepEqual(readdirSync(root, {recursive: true}).sort(), before);

  const systemClient = join(native, 'app_process');
  writeFileSync(systemClient, '#!/bin/sh\nexit 1\n');
  const unavailable = run('--check-env');
  assert.equal(unavailable.status, 78, unavailable.stderr);
  assert.match(unavailable.stderr, /APP_KIT_STATUS=installer_unavailable/);

  rmSync(join(native, 'zipalign'));
  writeFileSync(join(native, 'zipalign'), '', {mode: 0o644});
  const incomplete = run('--check-env');
  assert.equal(incomplete.status, 69, incomplete.stderr);
  assert.deepEqual(incomplete.stderr.split('\n').filter(line => line.startsWith('APP_KIT_MISSING=')),
    ['APP_KIT_MISSING=executable PATH=' + join(native, 'zipalign')]);
});

test('build reports elapsed stages on stderr and returns only the verified receipt', t => {
  const {root, compiler, native} = fixture(t);
  provisionToolchain(compiler, native);

  // The Android commands advance a fixture clock at each real build boundary.
  const clock = join(root, 'uptime');
  const nativeBuilder = join(root, 'build-native.sh');
  writeFileSync(nativeBuilder, 'echo 21.00 > "$TMPDIR/uptime"\n');
  writeFileSync(join(native, 'aapt'), `#!/bin/sh
project=$(dirname "$(dirname "$3")")
echo "package: name='$(basename "$project")'"
`);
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
    .replace('BUILDER="$KIT/../build-native.sh"', 'BUILDER="$TMPDIR/build-native.sh"')
    .replace('export PATH="/apex/com.android.art/bin:/system/bin:/system_ext/bin"', commands)
    .replace('/proc/uptime', '"$TEST_UPTIME"');
  const run = clockPath => spawnSync('sh', ['-c', script, builder, 'menu.json'], {
    cwd: root, encoding: 'utf8',
    env: {PATH: `${native}:${process.env.PATH}`, TMPDIR: root, TAKU_AGENTOS_ROOT: root, TEST_UPTIME: clockPath,
      APP_KIT_TOOLCHAIN_DIR: compiler, APP_KIT_NATIVE_DIR: native},
  });
  const receipt = /^taku-menu-app:org\.agentos\.localapp\.menu\.m[0-9a-f]{32}\n$/;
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
