import test from 'node:test';
import assert from 'node:assert/strict';
import {settleEntryWake} from './liveEntryWake.ts';

const cold = {
  sessionId: 's1', sequence: 1, generation: 1, threadId: 't1', lifecycle: 'active', provider: 'moss-live',
  muted: false, capturing: false, speech: false, playback: {state: 'stopped', responseId: null},
  input: null, output: null, levels: [], task: null, error: null, standbyState: 'cold_standby', lockScreenMode: false,
};

test('entering the page wakes a cold, unmuted, unlocked standby', () => {
  assert.equal(settleEntryWake(cold), 'wake');
});

test('an entry waits for the first snapshot and for unlock', () => {
  assert.equal(settleEntryWake(null), 'wait');
  assert.equal(settleEntryWake(undefined), 'wait');
  assert.equal(settleEntryWake({...cold, lockScreenMode: true}), 'wait');
});

test('an entry ends without waking when there is nothing to wake', () => {
  assert.equal(settleEntryWake({...cold, standbyState: 'active'}), 'skip');
  assert.equal(settleEntryWake({...cold, standbyState: 'hot_standby'}), 'skip');
  assert.equal(settleEntryWake({...cold, standbyState: undefined}), 'skip');
  assert.equal(settleEntryWake({...cold, muted: true}), 'skip');
  assert.equal(settleEntryWake({...cold, lifecycle: 'closed'}), 'skip');
});
