// SPDX-License-Identifier: Apache-2.0
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {run} from '../examples/extensions/screen-owner/index.mjs';

const root = new URL('../', import.meta.url);
const fake = (displays, tasks = {tasks: [], source: 'existing-task-broker'}) => ({
  call: async method => {
    const value = {'displays.status': displays, 'tasks.status': tasks}[method];
    if (value instanceof Error) throw value;
    return value;
  }
});
const error = (code, message) => Object.assign(new Error(message), {code, retryable: false});
const withAgent = {displayIds: [0, 11], background: {displayId: 11, active: true}};
const only0 = {displayIds: [0], background: null};

test('act: active agent display, nothing requested', async () => {
  const r = await run(fake(withAgent), {});
  assert.deepEqual([r.verdict, r.displayId], ['act', 11]);
  assert.match(r.why, /display 0 stays with the person/);
});
test('act: explicit non-default display', async () => {
  const r = await run(fake(withAgent), {displayId: 11, package: 'com.example.app'});
  assert.deepEqual([r.verdict, r.displayId], ['act', 11]);
});
test('wait: target is display 0', async () => {
  const r = await run(fake(withAgent), {displayId: 0, personApp: 'com.example.chat'});
  assert.deepEqual([r.verdict, r.displayId], ['wait', 0]);
  assert.match(r.why, /com\.example\.chat/);
});
test('wait: target package already on display 0', async () => {
  const r = await run(fake(withAgent), {package: 'com.example.chat', personApp: 'com.example.chat'});
  assert.equal(r.verdict, 'wait');
  assert.match(r.why, /already on display 0/);
});
test('wait: only display 0 exists', async () => {
  const r = await run(fake(only0), {});
  assert.equal(r.verdict, 'wait');
  assert.match(r.why, /Create an agent display/);
});
test('wait: registered agent display exists but is inactive', async () => {
  const r = await run(fake({displayIds: [0], background: {displayId: 11, active: false}}), {});
  assert.equal(r.verdict, 'wait');
});
test('unknown: displays.status fails; error preserved, no invented display', async () => {
  const r = await run(fake(error('DEVICE_REQUIRED', 'Provide Android transport')), {});
  assert.equal(r.verdict, 'unknown');
  assert.equal(r.displayId, null);
  assert.equal(r.errors['displays.status'].code, 'DEVICE_REQUIRED');
  assert.equal(r.observations['displays.status'], undefined);
});
test('unknown: display 0 missing from listing, or requested display absent', async () => {
  assert.equal((await run(fake({displayIds: [11]}), {})).verdict, 'unknown');
  assert.equal((await run(fake(withAgent), {displayId: 7})).verdict, 'unknown');
});
test('tasks.status error is kept but does not block a verdict', async () => {
  const r = await run(fake(withAgent, error('PERMISSION_DENIED', 'root needed')), {});
  assert.equal(r.verdict, 'act');
  assert.equal(r.errors['tasks.status'].code, 'PERMISSION_DENIED');
});
test('registry declares only registered read-only methods', async () => {
  const registry = JSON.parse(await readFile(new URL('spec/extensions.json', root), 'utf8'));
  const entry = registry.find(item => item.id === 'screen-owner');
  assert.equal(entry.entrypoint, 'examples/extensions/screen-owner/index.mjs');
  assert.deepEqual(entry.capabilities, ['displays.status', 'tasks.status']);
  await readFile(new URL(entry.entrypoint, root));
});
