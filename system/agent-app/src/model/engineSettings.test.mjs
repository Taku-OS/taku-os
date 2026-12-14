import test from 'node:test';
import assert from 'node:assert/strict';
import {currentSelection, rememberSettingsChat, settingsChat, switchRequest} from './engineSettings.ts';

const task = {threadId: 'thread-b', title: 'Plan the trip', main: false};
const main = {threadId: 'thread-a', title: 'TAKU', main: true};
const binding = {threadId: task.threadId, runtime: 'codex', revision: 'task-rev'};

test('the settings route can address the originating task without exposing its title or ID', () => {
  const key = rememberSettingsChat('nonce-task', task);
  assert.equal(key, 'nonce-task');
  assert.deepEqual(settingsChat(key), task);
  assert.equal(settingsChat(), undefined);
  assert.equal(settingsChat(task.threadId), undefined);
  assert.equal(switchRequest(task.threadId, binding, 'agy_acp'), null);
  assert.deepEqual(switchRequest(key, binding, 'agy_acp'), {operation: 'selectRuntime', threadId: 'thread-b',
    runtime: 'agy_acp', expectedRevision: 'task-rev', shareHistory: true});
  assert.equal(switchRequest(key, binding, 'codex'), null);
});

test('delayed reads, stale confirmations and empty chats cannot redirect changes to TAKU or defaults', () => {
  const first = rememberSettingsChat('nonce-1', task);
  assert.equal(currentSelection(first, {...binding, revision: ''}), undefined);
  assert.equal(currentSelection(first, {...binding, runtime: 'unknown'}), undefined);
  const next = rememberSettingsChat('nonce-2', main);
  assert.equal(switchRequest(first, binding, 'claude_acp'), null);
  assert.equal(switchRequest(next, binding, 'claude_acp'), null);
  assert.equal(currentSelection(next, binding), undefined);
  const own = {...binding, threadId: main.threadId};
  assert.equal(switchRequest(next, own, 'agy_acp').threadId, main.threadId);
  const fresh = rememberSettingsChat('empty', {...main, threadId: ''});
  assert.equal(settingsChat(fresh), undefined);
  assert.equal(switchRequest(next, own, 'agy_acp'), null);
});

test('a registered ACP binding can switch without ever becoming the Codex default', () => {
  const key = rememberSettingsChat('fourth',task);
  const picked = {...binding,runtime:'sample_acp'};
  assert.equal(currentSelection(key,picked), picked);
  assert.equal(switchRequest(key,picked,'codex').threadId,task.threadId);
  assert.equal(switchRequest(key,binding,'sample_acp').operation,'selectRuntime');
  assert.equal(switchRequest(key,binding,'../../other'),null);
});
