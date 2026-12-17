import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {validateManifest} from '../../../sdk/plugins/manifest-v1.mjs';

test('v1 accepts the Focus Mode example', async () => {
  const manifest = JSON.parse(await readFile(new URL('../../../examples/godmode/focus-mode/manifest.json', import.meta.url), 'utf8'));
  assert.deepEqual(validateManifest(manifest), []);
  assert.equal(manifest.id, 'org.taku.focus-mode');
  assert.equal(manifest.skills[0], 'skills/focus-mode/SKILL.md');
});
