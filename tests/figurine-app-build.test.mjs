import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, rmSync, utimesSync, writeFileSync} from 'node:fs';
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

// The host has no Android `content` command, so a directory override must stop preflight before
// it asks the Assistant anything.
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
    ['--title', 'Nailong', '--check-env']]) {
    const result = spawnSync('sh', [builder, ...args], {cwd: root, encoding: 'utf8', env: {PATH: process.env.PATH}});
    assert.equal(result.status, 2, `${args.join(' ')}: ${result.stderr}`);
    assert.match(result.stderr, /^Usage: /);
  }
});

// What the Assistant answers nativeFigurineDelivery, as `content call` prints it: Android's JSON
// writes each slash as \/. 'old' is an Assistant without the method, which refuses the shell.
const actions = '["figurine\\/read","figurine\\/view","figurine\\/island"]';
const deliveries = {
  ready: `echo 'Result: Bundle[{result={"ok":true,"result":{"ready":true,"contractVersion":1,"actions":${actions},"chatCard":true}}}]'`,
  chat: `echo 'Result: Bundle[{result={"ok":true,"result":{"ready":false,"contractVersion":1,"actions":${actions},"chatCard":false,"reason":"CHAT_CARD_UNSUPPORTED"}}}]'`,
  locked: `echo 'Result: Bundle[{result={"ok":true,"result":{"ready":false,"contractVersion":1,"actions":${actions},"chatCard":true,"reason":"USER_LOCKED"}}}]'`,
  contract2: `echo 'Result: Bundle[{result={"ok":true,"result":{"ready":true,"contractVersion":12,"actions":${actions},"chatCard":true}}}]'`,
  noIsland: `echo 'Result: Bundle[{result={"ok":true,"result":{"ready":true,"contractVersion":1,"actions":["figurine\\/read","figurine\\/view"],"chatCard":true}}}]'`,
  malformed: `echo 'Result: Bundle[{result={"ok":true,"result":{"ready":true}}}]'`,
  refused: `echo 'Result: Bundle[{result={"ok":false,"code":"RUNTIME_UNAVAILABLE","message":"RUNTIME_UNAVAILABLE"}}]'`,
  old: `echo 'Error while accessing provider:org.agentos.assistant.agent-gateway' >&2; echo 'java.lang.SecurityException: Signed Agent UI required' >&2; return 1`,
  garbled: `echo 'Result: null'`,
  timeout: 'return 124',
};

// Runs the real script with the verified toolchain, Android commands and Assistant stubbed out.
// The Assistant stub logs each call and its input to $TMPDIR/assistant. It answers
// nativeFigurineDelivery as [delivery] says, and the reminder ok or the given error code, or hangs
// in a sleep whose PID it writes to $TMPDIR/hang. With reminder 'missing' the device has no
// `content` command. With an unavailable installer, the build environment check fails as it does.
function build(root, args, {reminder = 'ok', delivery = 'ready', installer = true, thread = 'thread-1', input = '', shell = 'sh'} = {}) {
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
pm() {
  [ "$*" = 'list packages org.agentos.localapp.figurine.f' ] && [ ! -e "$TMPDIR/pm-unavailable" ] || return 1
  cat "$TMPDIR/installed" 2>/dev/null || true
}
grep() {
  if [ "$1" = -qxF ] && [ -e "$TMPDIR/grep-broken" ]; then return 2; fi
  command grep "$@"
}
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
}
timeout() { shift; "$@"; }
${reminder === 'missing' ? '' : `content() {
  { printf '%s\\n' "$*"; printf 'stdin=%s\\n' "$(cat)"; } >> "$TMPDIR/assistant"
  case "$*" in *nativeFigurineDelivery*) ${deliveries[delivery]}; return;; esac
  if [ "$TEST_REMINDER" = hang ]; then sleep 10 & echo "$!" > "$TMPDIR/hang"; wait "$!"
  elif [ "$TEST_REMINDER" = ok ]; then echo 'Result: Bundle[{result={"ok":true,"result":{}}}]'
  else echo "Result: Bundle[{result={\\"ok\\":false,\\"code\\":\\"$TEST_REMINDER\\"}}]"; echo "$TEST_REMINDER" >&2; fi
}`}
`;
  const script = readFileSync(builder, 'utf8')
    .replace('set -eu\n', `set -eu\n${commands}`)
    .replace('. "$KIT/../build-environment.sh"\n', installer ? '. "$KIT/../build-environment.sh"\n'
      : `. "$KIT/../build-environment.sh"\ncheck_build_environment() { echo 'APP_KIT_STATUS=installer_unavailable' >&2; exit 78; }\n`)
    .replace('check_build_environment "$KIT/.." -n\n', installer ? 'toolchain_dir=$TMPDIR/compiler\n' : 'check_build_environment "$KIT/.." -n\n')
    .replace('check_build_environment "$KIT/.."\n', 'root=$TMPDIR; toolchain_dir=$TMPDIR/compiler; native_dir=$TMPDIR/native; native_lib=$native_dir/lib\n')
    .replace('BUILDER="$KIT/../native-project.sh"', 'BUILDER="$TMPDIR/native-project.sh"')
    .replace('export PATH="/apex/com.android.art/bin:/system/bin:/system_ext/bin"', '');
  return spawnSync(shell, ['-c', script, builder, ...args], {
    cwd: root, encoding: 'utf8', input,
    env: {PATH: process.env.PATH, TMPDIR: root, TEST_REMINDER: reminder, ...(thread ? {CODEX_THREAD_ID: thread} : {})},
  });
}

const reminderCall = pkg =>
  `call --user 0 --uri content://org.agentos.assistant.agent-gateway --method nativeFigurineReady --arg {"package":"${pkg}"}\nstdin=\n`;

// The reminder runs on after the build has exited, so what it writes lands a moment later.
async function reminderWrote(file, complete) {
  for (let attempt = 0; attempt < 100 && !(existsSync(file) && complete(readFileSync(file, 'utf8'))); attempt++) {
    await new Promise(resolve => setTimeout(resolve, 100));
  }
  return readFileSync(file, 'utf8');
}
const assistantLog = root => reminderWrote(join(root, 'assistant'), log => log.includes('stdin='));

// Shells differ in what a background command keeps of the caller's pipes (dash keeps a saved
// copy while a redirected function runs), so the reminder is checked under each installed one.
const shells = [...new Map(['sh', 'dash', 'mksh'].flatMap(shell => {
  const found = spawnSync('sh', ['-c', `command -v ${shell}`], {encoding: 'utf8'}).stdout.trim();
  return found ? [[realpathSync(found), shell]] : [];
})).values()];

const deliveryCall = 'call --user 0 --uri content://org.agentos.assistant.agent-gateway --method nativeFigurineDelivery --arg {}\nstdin=\n';

// Preflight asks the Assistant once, read only, and never reminds, builds or stages anything.
function preflightOnly(root, label) {
  assert.ok(!existsSync(join(root, 'light-app-lab')), label);
  const log = existsSync(join(root, 'assistant')) ? readFileSync(join(root, 'assistant'), 'utf8') : '';
  assert.ok(log === '' || log === deliveryCall, `${label}: ${log}`);
  assert.doesNotMatch(log, /nativeFigurineReady/, label);
}

test('preflight checks that the Assistant and the chat deliver the figurine card, then the build environment', t => {
  const root = fixture(t);
  const ready = build(root, ['--check-env']);
  assert.equal(ready.status, 0, ready.stderr);
  assert.match(ready.stdout, /^FIGURINE_VIEW_STATUS=ready\n(.*\n)*APP_KIT_STATUS=ready\n$/);
  assert.equal(readFileSync(join(root, 'assistant'), 'utf8'), deliveryCall);
  preflightOnly(root, 'ready');
});

test('preflight exits 76 when the Assistant cannot deliver the figurine card', t => {
  for (const [delivery, reminder] of [['old'], ['timeout'], ['malformed'], ['refused'], ['garbled'], ['locked'],
    ['contract2'], ['noIsland'], ['ready', 'missing']]) {
    const label = reminder === 'missing' ? 'no content command' : delivery;
    const root = fixture(t);
    const result = build(root, ['--check-env'], {delivery, reminder});
    assert.equal(result.status, 76, `${label}: ${result.stderr}`);
    assert.match(result.stderr, /FIGURINE_VIEW_STATUS=assistant_unsupported\n/, label);
    assert.doesNotMatch(result.stdout, /STATUS=ready/, label);
    preflightOnly(root, label);
  }
});

test('preflight exits 76 when the chat cannot show the figurine card', t => {
  const root = fixture(t);
  const result = build(root, ['--check-env'], {delivery: 'chat'});
  assert.equal(result.status, 76, result.stderr);
  assert.match(result.stderr, /FIGURINE_VIEW_STATUS=chat_unsupported\n/);
  assert.doesNotMatch(result.stdout, /STATUS=ready/);
  preflightOnly(root, 'chat');
});

test('an unavailable installer still exits 78 once the Assistant and the chat are ready', t => {
  const root = fixture(t);
  const result = build(root, ['--check-env'], {installer: false});
  assert.equal(result.status, 78, result.stderr);
  assert.equal(result.stdout, 'FIGURINE_VIEW_STATUS=ready\n');
  assert.match(result.stderr, /APP_KIT_STATUS=installer_unavailable/);
  preflightOnly(root, 'installer');
});

test('a build never asks about delivery: preflight did', t => {
  const root = fixture(t);
  const result = build(root, ['--title', 'Nailong', '--model', 'model.glb'], {delivery: 'old'});
  assert.equal(result.status, 0, result.stderr);
  assert.doesNotMatch(result.stdout, /FIGURINE_VIEW_STATUS/);
});

test('packages one uninstalled APK per figurine', t => {
  const root = fixture(t);
  const result = build(root, ['--title', 'Nailong "Pal"', '--model', 'model.glb', '--reference', 'crop.jpg']);
  assert.equal(result.status, 0, result.stderr);
  const [, pkg] = result.stdout.match(receipt);
  assert.deepEqual(readdirSync(join(root, 'light-app-lab/figurine')).sort(), [pkg + '.apk', pkg + '.owner']);
  const apk = readFileSync(join(root, 'light-app-lab/figurine', pkg + '.apk'), 'utf8');
  assert.match(apk, new RegExp(`package="${pkg.replaceAll('.', '\\.')}"`));
  assert.match(apk, /android:targetSdkVersion="36"/);
  // Each figurine's Agent interface answers at its own authority; the template's metadata keeps its name.
  assert.ok(apk.includes(`android:authorities="${pkg}.agent"`));
  assert.ok(apk.includes('android:name="org.agentos.generated.figurine.TEMPLATE_VERSION"'));
  // The validator gets absolute paths, whatever directory the Agent ran the build from.
  assert.ok(apk.includes(`\nNailong "Pal"|${realpathSync(root)}/model.glb|${realpathSync(root)}/crop.jpg\n`));
  for (const file of ['assets/viewer/index.html', 'assets/viewer/fonts/HankenGrotesk.woff2',
    'assets/viewer/fonts/HankenGrotesk-OFL.txt', 'assets/viewer/vendor/three/LICENSE',
    'assets/viewer/vendor/three/build/three.module.min.js', 'res/drawable/figurine_icon_foreground.xml',
    'res/drawable-nodpi/figurine_icon_background.png', 'res/drawable-nodpi/figurine_icon_plinth.png',
    'res/drawable-nodpi/figurine_icon_subject.png', 'res/drawable-nodpi/figurine_icon_monochrome.png',
    'res/mipmap-anydpi-v26/ic_launcher.xml']) {
    assert.ok(apk.includes('\n' + file + '\n'), file);
  }
  assert.deepEqual(readdirSync(join(root, 'light-app-lab/generated')), []);
});

// Staged APKs a day old or more, one fresh, and files only resembling the builder's APK names.
function stage(root) {
  const ready = join(root, 'light-app-lab/figurine');
  mkdirSync(ready, {recursive: true});
  const pkg = digit => 'org.agentos.localapp.figurine.f' + digit.repeat(32);
  const staged = {installed: pkg('1') + '.apk', uninstalled: pkg('2') + '.apk', fresh: pkg('3') + '.apk',
    short: 'org.agentos.localapp.figurine.f1234.apk', upper: pkg('A') + '.apk', other: pkg('4') + '.apk.part'};
  const dayOld = new Date(Date.now() - 2 * 24 * 3600 * 1000);
  for (const [kind, name] of Object.entries(staged)) {
    writeFileSync(join(ready, name), 'apk');
    if (kind !== 'fresh') utimesSync(join(ready, name), dayOld, dayOld);
  }
  // Each figurine APK's owner and island records, which go only with its APK.
  const records = {};
  for (const kind of ['installed', 'uninstalled', 'fresh']) {
    const digit = {installed: '1', uninstalled: '2', fresh: '3'}[kind];
    for (const [suffix, extension] of [['Owner', '.owner'], ['Island', '.island'], ['IslandNext', '.island.new']]) {
      const name = pkg(digit) + extension;
      writeFileSync(join(ready, name), suffix === 'Owner' ? 'thread-0' : 'card');
      utimesSync(join(ready, name), dayOld, dayOld);
      records[kind + suffix] = name;
    }
  }
  writeFileSync(join(root, 'installed'), `package:${pkg('1')}\npackage:com.example.other\n`);
  return {ready, staged: {...staged, ...records}};
}

test('a build removes only day-old staged APKs of figurines nobody installed', t => {
  const root = fixture(t);
  const {ready, staged} = stage(root);
  const result = build(root, ['--title', 'Nailong', '--model', 'model.glb']);
  assert.equal(result.status, 0, result.stderr);
  const [, pkg] = result.stdout.match(receipt);
  const removed = [staged.uninstalled, staged.uninstalledOwner, staged.uninstalledIsland, staged.uninstalledIslandNext];
  const kept = Object.values(staged).filter(name => !removed.includes(name));
  assert.deepEqual(readdirSync(ready).sort(), [...kept, pkg + '.apk', pkg + '.owner'].sort());
});

test('a build removes no staged APK while the installed packages cannot be read', t => {
  const root = fixture(t);
  const {ready, staged} = stage(root);
  writeFileSync(join(root, 'pm-unavailable'), '');
  const result = build(root, ['--title', 'Nailong', '--model', 'model.glb']);
  assert.equal(result.status, 0, result.stderr);
  const [, pkg] = result.stdout.match(receipt);
  assert.deepEqual(readdirSync(ready).sort(), [...Object.values(staged), pkg + '.apk', pkg + '.owner'].sort());
});

test('a build removes no staged APK when checking whether one is installed fails', t => {
  const root = fixture(t);
  const {ready, staged} = stage(root);
  writeFileSync(join(root, 'grep-broken'), '');
  const result = build(root, ['--title', 'Nailong', '--model', 'model.glb']);
  assert.equal(result.status, 0, result.stderr);
  const [, pkg] = result.stdout.match(receipt);
  assert.deepEqual(readdirSync(ready).sort(), [...Object.values(staged), pkg + '.apk', pkg + '.owner'].sort());
});

test('builds without a reference keep the layered icon', t => {
  const root = fixture(t);
  const result = build(root, ['--title', 'Nailong', '--model', 'model.glb']);
  assert.equal(result.status, 0, result.stderr);
  const [, pkg] = result.stdout.match(receipt);
  const apk = readFileSync(join(root, 'light-app-lab/figurine', pkg + '.apk'), 'utf8');
  assert.ok(apk.includes('\nres/drawable/figurine_icon_foreground.xml\n'));
  assert.ok(apk.includes('\nres/drawable-nodpi/figurine_icon_subject.png\n'));
});

test('records the building thread as the owner and reminds the user once the receipt is out', async t => {
  const root = fixture(t);
  const result = build(root, ['--title', 'Nailong', '--model', 'model.glb'], {thread: 'thread-1:a/b_c.d-e'});
  assert.equal(result.status, 0, result.stderr);
  const [, pkg] = result.stdout.match(receipt);
  assert.equal(readFileSync(join(root, 'light-app-lab/figurine', pkg + '.owner'), 'utf8'), 'thread-1:a/b_c.d-e');
  assert.equal(await assistantLog(root), reminderCall(pkg));
});

test('an invalid or absent thread leaves no owner record', t => {
  for (const thread of ['bad thread', 'thread;rm', '']) {
    const root = fixture(t);
    const result = build(root, ['--title', 'Nailong', '--model', 'model.glb'], {thread});
    assert.equal(result.status, 0, `${thread}: ${result.stderr}`);
    const [, pkg] = result.stdout.match(receipt);
    assert.deepEqual(readdirSync(join(root, 'light-app-lab/figurine')), [pkg + '.apk'], thread);
  }
});

test('a reminder that fails, hangs or has no tool never holds back or adds to the receipt', async t => {
  for (const shell of shells) for (const reminder of ['RUNTIME_UNAVAILABLE', 'hang', 'missing']) {
    const label = `${shell} ${reminder}`;
    const root = fixture(t);
    const started = Date.now();
    const result = build(root, ['--title', 'Nailong', '--model', 'model.glb'], {reminder, shell});
    assert.equal(result.status, 0, `${label}: ${result.stderr}`);
    assert.ok(Date.now() - started < 5000, `${label}: the build returned without waiting for the reminder`);
    const [, pkg] = result.stdout.match(receipt);
    assert.doesNotMatch(result.stderr, /RUNTIME_UNAVAILABLE/, label);
    assert.ok(existsSync(join(root, 'light-app-lab/figurine', pkg + '.apk')), label);
    assert.deepEqual(readdirSync(join(root, 'light-app-lab/generated')), [], label);
    if (reminder === 'hang') {
      // The receipt came back while the reminder still hangs; ending it leaves no process behind.
      const hung = Number(await reminderWrote(join(root, 'hang'), pid => pid.endsWith('\n')));
      assert.doesNotThrow(() => process.kill(hung, 0), `${label}: the reminder was still running`);
      process.kill(hung);
    }
  }
});

test('the reminder reads nothing the build was given on its input', async t => {
  const root = fixture(t);
  const result = build(root, ['--title', 'Nailong', '--model', 'model.glb'], {input: 'meant for the caller\n'});
  assert.equal(result.status, 0, result.stderr);
  const [, pkg] = result.stdout.match(receipt);
  assert.equal(await assistantLog(root), reminderCall(pkg));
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
