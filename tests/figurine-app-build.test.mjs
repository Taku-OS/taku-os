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

// Runs the real script with the verified toolchain and Android commands stubbed out.
function build(root, args) {
  const native = join(root, 'native');
  mkdirSync(native, {recursive: true});
  writeFileSync(join(native, 'aapt'), `#!/bin/sh
project=$(dirname "$(dirname "$3")")
echo "package: name='$(basename "$project")'"
`, {mode: 0o755});
  const nativeBuilder = join(root, 'native-project.sh');
  writeFileSync(nativeBuilder, `package_native_project() {
  mkdir -p "$1/build"
  { cat "$1/AndroidManifest.xml" "$1/assets/figurine/inputs"; echo; find "$1/res" "$1/assets" "$1/src" -type f | sed "s|^$1/||" | sort; } \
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
  case " $* " in *' -d '*) printf '%s\\n' "$@" | sed -n 's|^.*/src/\\([^/]*\\.java\\)$|\\1|p' > "$TMPDIR/validator-sources";; esac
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
`;
  const script = readFileSync(builder, 'utf8')
    .replace('set -eu\n', `set -eu\n${commands}`)
    .replace('check_build_environment "$KIT/.." -n\n', 'toolchain_dir=$TMPDIR/compiler\n')
    .replace('check_build_environment "$KIT/.."\n', 'root=$TMPDIR; toolchain_dir=$TMPDIR/compiler; native_dir=$TMPDIR/native; native_lib=$native_dir/lib\n')
    .replace('BUILDER="$KIT/../native-project.sh"', 'BUILDER="$TMPDIR/native-project.sh"')
    .replace('export PATH="/apex/com.android.art/bin:/system/bin:/system_ext/bin"', '');
  return spawnSync('sh', ['-c', script, builder, ...args], {
    cwd: root, encoding: 'utf8',
    env: {PATH: process.env.PATH, TMPDIR: root},
  });
}

test('preflight checks only the build environment', t => {
  const root = fixture(t);
  const ready = build(root, ['--check-env']);
  assert.equal(ready.status, 0, ready.stderr);
  assert.match(ready.stdout, /APP_KIT_STATUS=ready\n$/);
  assert.ok(!existsSync(join(root, 'light-app-lab')));
});

test('packages one uninstalled APK per figurine', t => {
  const root = fixture(t);
  const result = build(root, ['--title', 'Nailong "Pal"', '--model', 'model.glb', '--reference', 'crop.jpg']);
  assert.equal(result.status, 0, result.stderr);
  const [, pkg] = result.stdout.match(receipt);
  assert.deepEqual(readdirSync(join(root, 'light-app-lab/figurine')), [pkg + '.apk']);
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
  // The validator renders the icon on the phone; neither it nor the renderer ships in the app.
  const renderer = ['FigurineInput.java', 'GlbScene.java', 'FigurineIcon.java', 'IconShader.java'];
  assert.deepEqual(readFileSync(join(root, 'validator-sources'), 'utf8').trim().split('\n'), renderer);
  assert.ok(apk.includes('\nsrc/MainActivity.java\n'));
  for (const source of renderer) assert.ok(!apk.includes('\nsrc/' + source + '\n'), source);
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
  writeFileSync(join(root, 'installed'), `package:${pkg('1')}\npackage:com.example.other\n`);
  return {ready, staged};
}

test('a build removes only day-old staged APKs of figurines nobody installed', t => {
  const root = fixture(t);
  const {ready, staged} = stage(root);
  const result = build(root, ['--title', 'Nailong', '--model', 'model.glb']);
  assert.equal(result.status, 0, result.stderr);
  const [, pkg] = result.stdout.match(receipt);
  const kept = Object.values(staged).filter(name => name !== staged.uninstalled);
  assert.deepEqual(readdirSync(ready).sort(), [...kept, pkg + '.apk'].sort());
});

test('a build removes no staged APK while the installed packages cannot be read', t => {
  const root = fixture(t);
  const {ready, staged} = stage(root);
  writeFileSync(join(root, 'pm-unavailable'), '');
  const result = build(root, ['--title', 'Nailong', '--model', 'model.glb']);
  assert.equal(result.status, 0, result.stderr);
  const [, pkg] = result.stdout.match(receipt);
  assert.deepEqual(readdirSync(ready).sort(), [...Object.values(staged), pkg + '.apk'].sort());
});

test('a build removes no staged APK when checking whether one is installed fails', t => {
  const root = fixture(t);
  const {ready, staged} = stage(root);
  writeFileSync(join(root, 'grep-broken'), '');
  const result = build(root, ['--title', 'Nailong', '--model', 'model.glb']);
  assert.equal(result.status, 0, result.stderr);
  const [, pkg] = result.stdout.match(receipt);
  assert.deepEqual(readdirSync(ready).sort(), [...Object.values(staged), pkg + '.apk'].sort());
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
