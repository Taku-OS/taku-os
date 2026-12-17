import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join, posix} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';

const builder = fileURLToPath(new URL('../tooling/app-kit/figurine-app/build.sh', import.meta.url));
const receipt = /^taku-figurine-app:(org\.agentos\.localapp\.figurine\.f[0-9a-f]{32})\n$/;

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'figurine build '));
  t.after(() => rmSync(root, {recursive: true, force: true}));
  writeFileSync(join(root, 'model.glb'), 'glb');
  writeFileSync(join(root, 'crop.jpg'), 'jpg');
  return root;
}

test('preflight and build reject a tool directory override before creating a project', t => {
  const root = fixture(t);
  for (const args of [['--check-env'], ['--title', 'Nailong', '--model', 'model.glb']]) {
    const result = spawnSync('sh', [builder, ...args], {
      cwd: root, encoding: 'utf8', env: {PATH: process.env.PATH, TOOLCHAIN_DIR: root},
    });
    assert.equal(result.status, 2, result.stderr);
    assert.match(result.stderr, /APP_KIT_STATUS=unsupported_directory/);
    assert.deepEqual(readdirSync(root).sort(), ['crop.jpg', 'model.glb']);
  }
});

test('usage errors exit 2 without touching the device', t => {
  const root = fixture(t);
  for (const args of [[], ['--title', 'Nailong'], ['--model', 'model.glb'], ['--title', 'Nailong', '--model', 'missing.glb'],
    ['--check-env', '--title', 'Nailong'], ['--title', 'Nailong', '--model', 'model.glb', '--extra'],
    ['--title', 'Nailong', '--check-env'], ['--offer'], ['--offer', ''], ['--offer', 'a"b'],
    ['--offer', 'org.agentos.localapp.figurine.fA'], ['--offer', 'pkg', '--title', 'Nailong']]) {
    const result = spawnSync('sh', [builder, ...args], {cwd: root, encoding: 'utf8', env: {PATH: process.env.PATH}});
    assert.equal(result.status, 2, `${args.join(' ')}: ${result.stderr}`);
    assert.match(result.stderr, /^Usage: /);
  }
});

// Runs the real script with the verified toolchain, Android commands and Assistant stubbed out.
// The Assistant stub answers ok or the given error code; every call is logged to $TMPDIR/assistant.
function build(root, args, {offer = 'ok', delivery = 'ok', thread = 'thread-1'} = {}) {
  const native = join(root, 'native');
  mkdirSync(native, {recursive: true});
  writeFileSync(join(native, 'aapt'), `#!/bin/sh
project=$(dirname "$(dirname "$3")")
echo "package: name='$(basename "$project")'"
`, {mode: 0o755});
  const nativeBuilder = join(root, 'native-project.sh');
  writeFileSync(nativeBuilder, `package_native_project() {
  mkdir -p "$1/build"
  { cat "$1/AndroidManifest.xml" "$1/assets/figurine/inputs"; echo; find "$1/res" "$1/assets" -type f | sed "s|^$1/||" | sort; } \
    > "$1/build/aligned.apk"
}
`);
  const commands = `
getprop() { echo 36; }
dalvikvm() {
  while [ "$#" -gt 0 ]; do
    if [ "$1" = --output ]; then touch "$2/classes.dex"; break; fi
    shift
  done
}
app_process() {
  shift 2
  mkdir -p "$4/assets/figurine" "$4/res/values"
  printf '%s|%s|%s' "$1" "$2" "$3" > "$4/assets/figurine/inputs"
  if [ -n "$3" ]; then mkdir -p "$4/res/drawable-nodpi"; touch "$4/res/drawable-nodpi/figurine_icon_foreground.png"; fi
}
content() {
  printf '%s\\n' "$*" >> "$TMPDIR/assistant"
  case "$*" in *nativeFigurineDelivery*) answer=$TEST_DELIVERY;; *) answer=$TEST_OFFER;; esac
  if [ "$answer" = ok ]; then echo 'Result: Bundle[{result={"ok":true,"result":{}}}]'
  else echo "Result: Bundle[{result={\\"ok\\":false,\\"code\\":\\"$answer\\",\\"message\\":\\"$answer\\"}}]"; fi
}
`;
  const script = readFileSync(builder, 'utf8')
    .replace('set -eu\n', `set -eu\n${commands}`)
    .replace('check_build_environment "$KIT/.." -n\n', 'toolchain_dir=$TMPDIR/compiler\n')
    .replace('check_build_environment "$KIT/.."\n', 'root=$TMPDIR; toolchain_dir=$TMPDIR/compiler; native_dir=$TMPDIR/native; native_lib=$native_dir/lib\n')
    .replace('BUILDER="$KIT/../native-project.sh"', 'BUILDER="$TMPDIR/native-project.sh"')
    .replace('export PATH="/apex/com.android.art/bin:/system/bin:/system_ext/bin"', '');
  return spawnSync('sh', ['-c', script, builder, ...args], {
    cwd: root, encoding: 'utf8',
    env: {PATH: process.env.PATH, TMPDIR: root, TEST_OFFER: offer, TEST_DELIVERY: delivery,
      ...(thread ? {CODEX_THREAD_ID: thread} : {})},
  });
}

const assistantCall = (method, arg) =>
  `call --user 0 --uri content://org.agentos.assistant.agent-gateway --method ${method} --arg ${arg}\n`;

test('preflight is ready only while the island can show the ready card', t => {
  const root = fixture(t);
  const ready = build(root, ['--check-env']);
  assert.equal(ready.status, 0, ready.stderr);
  assert.match(ready.stdout, /APP_KIT_STATUS=ready\n$/);
  assert.equal(readFileSync(join(root, 'assistant'), 'utf8'), assistantCall('nativeFigurineDelivery', '{}'));
  for (const [code, setting] of [['FIGURINE_NOTIFICATIONS_OFF', 'notifications'], ['FIGURINE_ISLAND_OFF', 'island'],
    ['FIGURINE_ISLAND_UNAVAILABLE', null]]) {
    const result = build(root, ['--check-env'], {delivery: code});
    assert.equal(result.status, 78, result.stderr);
    assert.equal(result.stdout, '');
    assert.match(result.stderr, /APP_KIT_STATUS=delivery_unavailable\n$/);
    if (setting) assert.match(result.stderr, new RegExp(`^FIGURINE_DELIVERY_OFF=${setting}$`, 'm'));
    else assert.doesNotMatch(result.stderr, /FIGURINE_DELIVERY_OFF/);
  }
});

test('packages one uninstalled APK per figurine and offers it to the Assistant', t => {
  const root = fixture(t);
  const result = build(root, ['--title', 'Nailong "Pal"', '--model', 'model.glb', '--reference', 'crop.jpg']);
  assert.equal(result.status, 0, result.stderr);
  const [, pkg] = result.stdout.match(receipt);
  assert.equal(readFileSync(join(root, 'assistant'), 'utf8'),
    assistantCall('nativeFigurineReady', `{"package":"${pkg}","owner":"thread-1"}`));
  const apk = readFileSync(join(root, 'light-app-lab/figurine', pkg + '.apk'), 'utf8');
  assert.match(apk, new RegExp(`package="${pkg.replaceAll('.', '\\.')}"`));
  assert.match(apk, /android:targetSdkVersion="36"/);
  // The validator gets absolute paths, whatever directory the Agent ran the build from.
  assert.ok(apk.includes(`\nNailong "Pal"|${realpathSync(root)}/model.glb|${realpathSync(root)}/crop.jpg\n`));
  for (const file of ['assets/viewer/index.html', 'assets/viewer/fonts/HankenGrotesk.woff2',
    'assets/viewer/fonts/HankenGrotesk-OFL.txt', 'assets/viewer/vendor/three/LICENSE',
    'assets/viewer/vendor/three/build/three.module.min.js', 'res/drawable-nodpi/figurine_icon_foreground.png',
    'res/mipmap-anydpi-v26/ic_launcher.xml']) {
    assert.ok(apk.includes('\n' + file + '\n'), file);
  }
  assert.ok(!apk.includes('res/drawable/figurine_icon_foreground.xml'));
  assert.deepEqual(readdirSync(join(root, 'light-app-lab/generated')), []);
});

test('builds without a reference use the fixed icon and an invalid thread is not sent as the owner', t => {
  const root = fixture(t);
  const result = build(root, ['--title', 'Nailong', '--model', 'model.glb'], {thread: 'bad thread'});
  assert.equal(result.status, 0, result.stderr);
  const [, pkg] = result.stdout.match(receipt);
  assert.match(readFileSync(join(root, 'assistant'), 'utf8'), new RegExp(`--arg \\{"package":"${pkg.replaceAll('.', '\\.')}"\\}\\n$`));
  const apk = readFileSync(join(root, 'light-app-lab/figurine', pkg + '.apk'), 'utf8');
  assert.ok(apk.includes('\nres/drawable/figurine_icon_foreground.xml\n'));
  assert.ok(!apk.includes('drawable-nodpi'));
});

test('a card the island cannot show keeps the package for another offer', t => {
  const root = fixture(t);
  const held = /^taku-figurine-app-held:(org\.agentos\.localapp\.figurine\.f[0-9a-f]{32})\n$/;
  for (const [offer, status, setting] of [['FIGURINE_ISLAND_OFF', 78, 'island'],
    ['FIGURINE_NOTIFICATIONS_OFF', 78, 'notifications'], ['FIGURINE_ISLAND_UNAVAILABLE', 1, null]]) {
    const result = build(root, ['--title', 'Nailong', '--model', 'model.glb'], {offer});
    assert.equal(result.status, status, result.stderr);
    const [, pkg] = result.stdout.match(held);
    assert.ok(existsSync(join(root, 'light-app-lab/figurine', pkg + '.apk')));
    if (setting) assert.match(result.stderr, new RegExp(`^FIGURINE_DELIVERY_OFF=${setting}$`, 'm'));
    else assert.match(result.stderr, /The Assistant could not show the ready card: .*FIGURINE_ISLAND_UNAVAILABLE/);
  }
  assert.deepEqual(readdirSync(join(root, 'light-app-lab/generated')), []);
});

test('--offer shows a kept package again without building', t => {
  const root = fixture(t);
  const pkg = 'org.agentos.localapp.figurine.f0123456789abcdef0123456789abcdef';
  const refused = build(root, ['--offer', pkg], {offer: 'FIGURINE_ISLAND_OFF'});
  assert.equal(refused.status, 78, refused.stderr);
  assert.equal(refused.stdout, '');
  assert.match(refused.stderr, /^FIGURINE_DELIVERY_OFF=island$/m);
  const offered = build(root, ['--offer', pkg]);
  assert.equal(offered.status, 0, offered.stderr);
  assert.equal(offered.stdout, `taku-figurine-app:${pkg}\n`);
  assert.equal(readFileSync(join(root, 'assistant'), 'utf8'),
    assistantCall('nativeFigurineReady', `{"package":"${pkg}","owner":"thread-1"}`).repeat(2));
  assert.ok(!existsSync(join(root, 'light-app-lab')), 'Nothing is built');
});

test('the viewer resolves every module offline and its CSP admits exactly the import map', () => {
  const template = fileURLToPath(new URL('../tooling/app-kit/figurine-app/template/', import.meta.url));
  const html = readFileSync(join(template, 'index.html'), 'utf8');
  const map = html.match(/<script type="importmap">(.*?)<\/script>/s)[1];
  const digest = createHash('sha256').update(map).digest('base64');
  assert.match(html, new RegExp(`script-src 'self' 'sha256-${digest.replace(/[+/]/g, '\\$&')}';`));
  const {imports} = JSON.parse(map);
  const resolve = (specifier, from) => {
    if (specifier.startsWith('.')) return posix.normalize(posix.join(posix.dirname(from), specifier));
    const prefix = Object.keys(imports).find(key => key === specifier || (key.endsWith('/') && specifier.startsWith(key)));
    assert.ok(prefix, `${from} imports ${specifier} outside the import map`);
    return posix.normalize(imports[prefix] + specifier.slice(prefix.length));
  };
  const pending = ['main.js'], seen = new Set();
  while (pending.length) {
    const file = pending.pop();
    if (seen.has(file)) continue;
    seen.add(file);
    const source = readFileSync(join(template, file), 'utf8');
    const specifiers = file.endsWith('.min.js')
      ? [...source.matchAll(/from"(\.\/[^"]+)"/g)]
      : [...source.matchAll(/^(?:import\b.*?|\}\s*)from\s*['"]([^'"]+)['"];?\s*$/gm)];
    for (const [, specifier] of specifiers) {
      const target = resolve(specifier, file);
      assert.ok(existsSync(join(template, target)), `${file} imports missing ${target}`);
      pending.push(target);
    }
  }
  assert.ok(seen.has('vendor/three/build/three.core.min.js') && seen.has('vendor/three/addons/loaders/GLTFLoader.js'));
});
