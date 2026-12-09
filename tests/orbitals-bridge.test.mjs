// SPDX-License-Identifier: Apache-2.0
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {normalizeOrbConfig, run} from '../examples/extensions/orbitals-bridge/index.mjs';

const root = new URL('../', import.meta.url);
const fake = displays => ({
  call: async method => {
    if (method !== 'displays.status') throw new Error(`Unexpected call: ${method}`);
    if (displays instanceof Error) throw displays;
    return displays;
  }
});
const error = (code, message) => Object.assign(new Error(message), {code, retryable: false});
const withAgent = {displayIds: [0, 11], background: {displayId: 11, active: true}};

test('normalizeOrbConfig enforces Orbitals allowlists and clamps sizeDp', () => {
  assert.deepEqual(normalizeOrbConfig({orb: 'evil', theme: 'bogus', sizeDp: 9999, followAppTheme: true}), {
    action: 'z0live.action.SET_ORB_CONFIG',
    targetPackage: 'app.zer0.z0live',
    orb: 'jarvis-orb',
    theme: 'jarvis',
    sizeDp: 260,
    followAppTheme: true,
  });
  assert.deepEqual(normalizeOrbConfig({orb: 'ICE-ORB', theme: 'GLASS', sizeDp: 12}), {
    action: 'z0live.action.SET_ORB_CONFIG',
    targetPackage: 'app.zer0.z0live',
    orb: 'ice-orb',
    theme: 'glass',
    sizeDp: 96,
    followAppTheme: false,
  });
});

test('run builds Blackboard + AODL element and routes to active agent display', async () => {
  const r = await run(fake(withAgent), {
    orb: 'thinking-orbs',
    theme: 'synth',
    sizeDp: 180,
    topology: 'parallel',
    epoch: 4,
    lanes: {'fast-1': 'thinking', 'large-1': 'answered', 'bad id!': 'thinking', 'fast-2': 'invalid'},
  });
  assert.equal(r.element, 'parallel');
  assert.deepEqual(r.blackboard, {epoch: 4, entries: [], lanes: {'fast-1': 'thinking', 'large-1': 'answered'}});
  assert.equal(r.orbConfig.orb, 'thinking-orbs');
  assert.deepEqual([r.surfaceRoute.verdict, r.surfaceRoute.displayId], ['act', 11]);
});

test('unknown topology fails closed to unknown and display 0 waits', async () => {
  const r = await run(fake(withAgent), {topology: 'custom-graph', displayId: 0});
  assert.equal(r.element, 'unknown');
  assert.deepEqual([r.surfaceRoute.verdict, r.surfaceRoute.displayId], ['wait', 0]);
});

test('displays.status error yields unknown route without inventing display', async () => {
  const r = await run(fake(error('DEVICE_REQUIRED', 'Provide Android transport')), {});
  assert.equal(r.surfaceRoute.verdict, 'unknown');
  assert.equal(r.surfaceRoute.displayId, null);
  assert.equal(r.errors['displays.status'].code, 'DEVICE_REQUIRED');
});

test('registry declares only displays.status with standard shell permission', async () => {
  const registry = JSON.parse(await readFile(new URL('spec/extensions.json', root), 'utf8'));
  const entry = registry.find(item => item.id === 'orbitals-bridge');
  assert.equal(entry.entrypoint, 'examples/extensions/orbitals-bridge/index.mjs');
  assert.deepEqual(entry.capabilities, ['displays.status']);
  assert.deepEqual(entry.permissions, ['authorized-adb-shell-or-on-device-shell']);
  await readFile(new URL(entry.entrypoint, root));
});
