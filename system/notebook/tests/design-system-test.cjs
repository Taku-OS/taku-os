// The page takes its look from system/design-system, and both builds package the same files for it.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const read = file => fs.readFileSync(file, 'utf8');
const matches = (text, pattern) => [...text.matchAll(pattern)].map(match => match[1]);
const unique = values => [...new Set(values)].sort();
const notebook = 'system/notebook';
const html = read(`${notebook}/assets/library/library.html`);
const css = read(`${notebook}/assets/library/library.css`);
const js = read(`${notebook}/assets/library/library.js`);
const activity = read(`${notebook}/src/org/agentos/notebook/NotebookLibraryActivity.java`);
const tokens = read('system/design-system/generated/tokens.css');

// Tokens: one source, linked before Notebook's own rules.
assert.deepEqual(matches(html, /<link rel="stylesheet" href="([^"]+)">/g), ['tokens.css', 'library.css']);
const files = fs.readdirSync(`${notebook}/assets`, {recursive: true}).map(file => path.basename(file));
assert(!files.some(file => /tokens|\.(woff2?|ttf|otf)$/.test(file)), 'Notebook keeps no copy of tokens or fonts');
const rules = css.replace(/\/\*[\s\S]*?\*\//g, '');
const defined = new Set(matches(tokens, /(--taku-[\w-]+)\s*:/g));
assert.deepEqual(unique(matches(rules + js, /var\((--taku-[\w-]+)/g)).filter(name => !defined.has(name)), [], 'Every token used exists');
assert.deepEqual(rules.replace(/url\([^)]*\)/g, '').match(/#[\da-f]{3,8}\b(?=[^{}]*[;}])|\b(?:rgb|hsl)a?\(/gi), null, 'Colors come from tokens');
assert(!/<select|<option/.test(js), 'No system picker');
assert(!/setCustomValidity|reportValidity/.test(js), 'No browser validation bubble');

// Appearance: native names it; until then the page paints no canvas of its own.
assert(!/data-taku-theme|color-scheme/.test(html), 'The page starts without a fixed appearance');
assert.match(css, /:root\[data-taku-theme\] body \{ background: var\(--taku-backgrounds-canvas\)/);
assert(!/prefers-color-scheme/.test(css), 'Notebook follows its own setting, not Android’s');

// Icons: shared glyphs stay identical to the source, and every icon used is drawn.
const icons = JSON.parse(read('system/design-system/icons/icons.json')).icons;
const [shared, own] = html.split('Glyphs the shared icon set does not have.');
const symbols = matches(html, /<symbol id="icon-([\w-]+)"/g);
for (const name of matches(shared, /<symbol id="icon-([\w-]+)"/g)) {
  const glyph = icons[name].paths.map(({d, evenOdd}) => `<path${evenOdd ? ' fill-rule="evenodd"' : ''} d="${d}"/>`).join('');
  assert(shared.includes(`<symbol id="icon-${name}" viewBox="0 0 24 24">${glyph}</symbol>`), `${name} matches icons.json`);
}
assert.deepEqual(matches(own, /<symbol id="icon-([\w-]+)"/g).filter(name => icons[name]), [], 'Shared glyphs are not redrawn');
const folderIcons = matches(js.slice(js.indexOf('const folderIcons'), js.indexOf(']);', js.indexOf('const folderIcons'))), /, '([\w-]+)'\]/g);
const used = [...folderIcons, ...matches(js, /\bicon\('([\w-]+)'/g), ...matches(js, /iconButton\('[\w-]+', [^,]+, '([\w-]+)'/g), ...matches(js, /menuItem\('([\w-]+)'/g), 'folder'];
assert.deepEqual(unique(used), unique(symbols), 'Every icon used is drawn, and none is left over');

// Requests: the activity serves exactly what the page asks for.
const served = matches(activity, /"\/([\w.-]+)", new Asset\(/g);
assert.deepEqual(unique(served), unique(['library.html', ...matches(html, /(?:href|src)="([\w.-]+\.(?:css|js))"/g)]));
const fonts = activity.match(/FONTS = Set\.of\(([\s\S]*?)\);/)[1];
assert.deepEqual(unique(matches(css, /url\("font\/(\w+)\.ttf"\)/g)), unique(matches(fonts, /"(\w+)"/g)));
for (const font of matches(fonts, /"(\w+)"/g)) assert(fs.existsSync(`system/design-system/res/font/${font}.ttf`), font);

// Packaging: Soong and the host build of Taku Memory, which contains Notebook, take tokens, components and license texts from the same places.
const soong = read(`${notebook}/Android.bp`);
const script = read('system/memory/compile.sh') + read('system/memory/build.sh');
const group = (file, name) => read(file).match(new RegExp(`filegroup \\{\\n    name: "${name}",[\\s\\S]*?\\n\\}`))?.[0] ?? assert.fail(`${file} has no ${name}`);
assert.match(soong, /static_libs: \["taku-design-system"\]/);
for (const [file, name, base, asset] of [
  ['system/design-system/Android.bp', 'taku-design-system-tokens-css', 'generated', 'tokens.css'],
  ['system/design-system/Android.bp', 'taku-design-system-licenses', '', 'licenses/*.txt'],
  ['Android.bp', 'taku-kotlin-licenses', 'system/assistant/assets', 'licenses/Kotlin-*.txt'],
]) {
  const files = group(file, name);
  const source = path.posix.join(base, asset);
  assert(soong.includes(`":${name}"`), `Notebook includes ${name}`);
  assert(files.includes(`srcs: ["${source}"]`), `Soong packages ${source}`);
  assert.equal(files.match(/\bpath:\s*"([^"]*)"/)?.[1] ?? '', base, `Soong asset path for ${asset}`);
  assert(script.includes(path.posix.relative(notebook, path.posix.join(path.posix.dirname(file), source))), `The host build packages ${asset}`);
}
for (const source of ['design-system/res', 'design-system/generated/android/res', 'design-system/android/src/org/agentos/design/*.kt',
  'design-system/android/glass/org/agentos/design/glass/*.kt', 'design-system/generated/android/src/org/agentos/design/*.kt', 'kotlin-stdlib.jar']) {
  assert(script.includes(source), `The host build links ${source}`);
}

// Native windows: one themed context, no fixed light theme and no colors of their own.
assert.match(read(`${notebook}/AndroidManifest.xml`), /<application [^>]*android:theme="@style\/NotebookTheme"/);
const native = ['NotebookLibraryActivity', 'NotebookActionActivity', 'NotebookScreenshotOverlay', 'NotebookAppearance']
  .map(name => read(`${notebook}/src/org/agentos/notebook/${name}.java`)).join('\n');
assert(!/0x[\da-f]{8}|AlertDialog|Color\.(?:WHITE|BLACK)/i.test(native), 'Native views use shared colors and dialogs');
console.log(`Notebook design system: ${symbols.length} icons, ${unique(matches(rules, /var\((--taku-[\w-]+)/g)).length} tokens and both packages checked`);
