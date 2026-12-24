/// <reference types="node" />

import {mkdir, rename, writeFile} from 'node:fs/promises';
import {resolve} from 'node:path';
import process from 'node:process';
import {fileURLToPath} from 'node:url';
import {FEED_CATALOG} from '../src/feed/feedCatalog.ts';
import {cardInstructions, finalizeInstructions} from '../src/feed/feedGeneration.ts';

/**
 * Writes what the card-writing models are told into the `taku-home` module's APK assets, next to
 * the other `feed/` assets (`scripts/prepare-feed-assets.cjs` reads the same directory), so native
 * code opens `feed/contract/card-instructions.txt` without starting React Native.
 */
const LIMIT = 60000;
const output = resolve(process.argv[2] ?? fileURLToPath(new URL('../modules/taku-home/android/src/main/assets/feed/contract', import.meta.url)));
const files: Record<string, string> = {
  'catalog.txt': FEED_CATALOG,
  'card-instructions.txt': cardInstructions(),
  'finalize-instructions.txt': finalizeInstructions(),
};
for (const [name, text] of Object.entries(files)) {
  if (!text.trim() || text.length > LIMIT) throw new Error(`${name} must hold 1 to ${LIMIT} characters, has ${text.length}`);
}
await mkdir(output, {recursive: true});
for (const [name, text] of Object.entries(files)) {
  const temporary = resolve(output, `${name}.${process.pid}.tmp`);
  await writeFile(temporary, text, 'utf8');
  await rename(temporary, resolve(output, name));
}
console.info(`Feed contract exported to ${output} (${Object.entries(files).map(([name, text]) => `${name} ${text.length}`).join(', ')}).`);
