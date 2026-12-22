import test from 'node:test';
import assert from 'node:assert/strict';
import {switchReplies, toggleApp} from './keyboardWrites.ts';

/** Both owners, recording every write; [fail] names the writes that are refused. */
function owners(fail = {}) {
  const writes = [];
  const state = {enabled: false, ime: false};
  return {
    writes, state,
    keyboard: async request => {
      writes.push(request);
      if (fail.keyboard?.(request)) throw new Error('keyboard refused');
      if ('enabled' in request) state.enabled = request.enabled;
      return {...state};
    },
    setImeAccess: async enabled => {
      writes.push({ime: enabled});
      if (fail.ime) throw new Error('access refused');
      state.ime = enabled;
    },
  };
}

test('turning suggestions on also turns on the keyboard AI access', async () => {
  const both = owners();
  const next = await switchReplies(both, true, true);
  assert.deepEqual(both.writes, [{action: 'configure', enabled: true}, {ime: true}]);
  assert.equal(next.enabled, true);
  assert.deepEqual(both.state, {enabled: true, ime: true});
  // With access already on, or when turning off, only the keyboard changes.
  const allowed = owners();
  await switchReplies(allowed, true, false);
  await switchReplies(allowed, false, false);
  assert.deepEqual(allowed.writes, [{action: 'configure', enabled: true}, {action: 'configure', enabled: false}]);
});

test('a refused keyboard write never touches AI access', async () => {
  const both = owners({keyboard: () => true});
  await assert.rejects(switchReplies(both, true, true), /keyboard refused/);
  assert.deepEqual(both.writes, [{action: 'configure', enabled: true}]);
  assert.deepEqual(both.state, {enabled: false, ime: false});
});

test('a refused AI access write turns the keyboard back off and reports the access error', async () => {
  const both = owners({ime: true});
  await assert.rejects(switchReplies(both, true, true), /access refused/);
  assert.deepEqual(both.writes, [{action: 'configure', enabled: true}, {ime: true}, {action: 'configure', enabled: false}]);
  assert.deepEqual(both.state, {enabled: false, ime: false});
});

test('when the roll-back also fails, the access error is still the one reported', async () => {
  const both = owners({ime: true, keyboard: request => request.enabled === false});
  await assert.rejects(switchReplies(both, true, true), /access refused/);
  assert.equal(both.state.enabled, true, 'the page refreshes both owners to show this');
});

test('an app toggle names one package for the keyboard to apply to its latest list', async () => {
  const both = owners();
  await toggleApp(both, 'com.example.chat', true);
  assert.deepEqual(both.writes, [{action: 'setApp', package: 'com.example.chat', allowed: true}]);
});
