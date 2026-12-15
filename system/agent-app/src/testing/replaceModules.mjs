/* global Bun */
import {mock} from 'bun:test';
import {mkdtempSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';

/**
 * Replaces modules for the code a test file exercises: each [specifier, url, options] entry swaps
 * the module named by `specifier` for the module at `url` (usually a `data:` module of test
 * doubles). `bun test --parallel` (the package's test script) gives every test file its own module
 * registry, so a replacement never reaches another file. A relative specifier is resolved from
 * `base`, the test file's `import.meta.url`, and matches every import of that module.
 *
 * Bun replaces a module for every importer. With `{overlay: true}` the replacement is the real
 * module with only the doubled exports swapped, for doubles meant for the code under test that
 * other modules in its graph import too (React hooks, a store's selector hook).
 * Call it before the first import of the code under test.
 */
export async function replaceModules(base, replacements) {
  const scratch = mkdtempSync(join(tmpdir(), 'taku-test-doubles-'));
  try {
    for (const [index, [specifier, url, {overlay = false} = {}]] of replacements.entries()) {
      // The file Bun's resolver picks, so the replacement matches imports written without an extension.
      const target = specifier.startsWith('.') ? Bun.resolveSync(specifier, dirname(fileURLToPath(base))) : specifier;
      const doubles = await load(url, join(scratch, `${index}.mjs`));
      const replacement = overlay ? {...(await import(target)), ...doubles} : doubles;
      mock.module(target, () => replacement);
    }
  } finally {
    rmSync(scratch, {recursive: true, force: true});
  }
}

// Bun 1.4.5 guesses a `data:` module's format from its text and reads some ES modules (a leading
// `const`, a rest parameter) as CommonJS, losing their named exports. A `.mjs` file is always ESM.
async function load(url, file) {
  if (!url.startsWith('data:')) return import(url);
  writeFileSync(file, decodeURIComponent(url.slice(url.indexOf(',') + 1)));
  return import(file);
}
