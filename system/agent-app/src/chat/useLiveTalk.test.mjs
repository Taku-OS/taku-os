import test from 'node:test';
import assert from 'node:assert/strict';
import {replaceModules} from '../testing/replaceModules.mjs';
import {setImmediate as nextTurn} from 'node:timers/promises';

const runtime = {current: null, native: null};
globalThis[Symbol.for('taku.live-talk.lifecycle-test')] = runtime;
const mock = source => `data:text/javascript,${encodeURIComponent(`const runtime = globalThis[Symbol.for('taku.live-talk.lifecycle-test')];\n${source}`)}`;
const react = mock(`
  export const useRef = initial => runtime.current.ref(initial);
  export const useState = initial => runtime.current.state(initial);
  export const useCallback = (callback, dependencies) => runtime.current.memo(callback, dependencies);
  export const useEffect = (effect, dependencies) => runtime.current.effect(effect, dependencies);
`);
const expo = mock('export const requireOptionalNativeModule = () => new Proxy({}, {get: (_target, key) => runtime.native[key]});');
await replaceModules(import.meta.url, [['react', react, {overlay: true}], ['expo', expo]]);
const {NEW_TASK} = await import('../model/singleChat.ts');
const same = (a, b) => a.length === b.length && a.every((value, index) => Object.is(value, b[index]));
let useLiveTalk, modules = 0;
// Call ownership lives in the module, so each test loads its own.
test.beforeEach(async () => { ({useLiveTalk} = await import(`./useLiveTalk.ts?test=${++modules}`)); });
let sequence = 0;
const snapshot = (threadId, active = true, revision = ++sequence, sessionId = 'live-1') => ({liveTalk: {
  sessionId, sequence: revision, threadId, lifecycle: active ? 'active' : 'closed', provider: 'fal-grok', muted: false,
  capturing: true, levels: [], playback: {state: 'stopped'}, input: null, output: null, task: null, error: null,
}});

function environment(t, threadId = '', beforeTaskCall = async () => async () => {}) {
  const actions = [], selected = [], followed = [], latest = [], listeners = new Set();
  let current = snapshot(null, false), initialResolve;
  const initial = new Promise(resolve => { initialResolve = resolve; });
  runtime.native = {
    liveState: () => initial,
    liveAction: async (method, params) => { actions.push([method, JSON.parse(params)]); return '{"ok":true}'; },
    addListener: (_event, listener) => { listeners.add(listener); return {remove: () => listeners.delete(listener)}; },
  };
  const select = (id, key) => { selected.push(id); host.threadId = id; host.pageKey = key; host.dirty = true; };
  const follow = (id, isLatestCall) => { followed.push(id); latest.push(isLatestCall); select(id); };
  const host = {
    threadId, loading: false, slots: [], queued: [], index: 0, dirty: true, result: null,
    ref(initialValue) { return this.slots[this.index++] ??= {current: initialValue}; },
    state(initialValue) {
      const index = this.index++;
      const slot = this.slots[index] ??= {value: initialValue, set: value => { slot.value = value; this.dirty = true; }};
      return [slot.value, slot.set];
    },
    memo(value, dependencies) {
      const index = this.index++, previous = this.slots[index];
      if (previous && same(previous.dependencies, dependencies)) return previous.value;
      this.slots[index] = {value, dependencies}; return value;
    },
    effect(effect, dependencies) {
      const index = this.index++, previous = this.slots[index];
      if (previous && same(previous.dependencies, dependencies)) return;
      const slot = this.slots[index] = {dependencies, cleanup: previous?.cleanup};
      this.queued.push(() => { slot.cleanup?.(); slot.cleanup = effect(); });
    },
    render: function useLiveTalkRender() {
      this.index = 0; this.dirty = false; runtime.current = this;
      this.result = useLiveTalk(this.threadId, this.loading, select, beforeTaskCall, this.pageKey, follow);
      runtime.current = null;
      for (const effect of this.queued.splice(0)) effect();
    },
    remove() { for (const slot of this.slots) slot.cleanup?.(); },
  };
  host.render(); t.after(() => host.remove());
  return {
    host, actions, selected, followed, latest, listeners,
    emit(value) { current = value; for (const listener of listeners) listener({json: JSON.stringify(current)}); },
    initial(value) { initialResolve(JSON.stringify(value)); },
    async settle() {
      for (let i = 0; i < 10; i++) { await nextTurn(); if (!host.dirty) return; host.render(); }
      assert.fail('Live Talk hook did not settle');
    },
  };
}

test('a late conversation binding after hangup still selects the hosted chat', async t => {
  const env = environment(t);
  await env.host.result.start();
  env.emit(snapshot(null)); await env.settle();
  env.emit(snapshot(null, false)); await env.settle();
  env.emit(snapshot('saved-chat', false)); await env.settle();
  assert.deepEqual(env.selected, ['saved-chat']);
  assert.equal(env.host.result.active, false);
});

test('empty chat survives null thread and adopts its first lazily created conversation without stopping', async t => {
  const env = environment(t);
  await env.host.result.start();
  const connecting = snapshot(null);
  env.emit({liveTalk: {...connecting.liveTalk, lifecycle: 'connecting', provider: null}}); await env.settle();
  assert.equal(env.host.result.active, true);
  assert.equal(env.host.result.state.provider, null);
  assert.deepEqual(env.actions, [['assistant/live-start', {threadId: ''}]]);
  const connected = snapshot('first-thread');
  env.emit({liveTalk: {...connected.liveTalk, provider: 'gemini-live'}}); await env.settle();
  assert.equal(env.host.result.state.provider, 'gemini-live');
  assert.deepEqual(env.selected, ['first-thread']);
  assert.equal(env.host.result.active, true);
  assert.equal(env.actions.length, 1);
});

test('mounted old chat cannot cancel or redirect the native Keep talking handoff', async t => {
  const env = environment(t, 'old-thread');
  env.emit(snapshot(null)); await env.settle();
  env.emit(snapshot('new-thread')); await env.settle();
  assert.deepEqual(env.actions, []);
  assert.deepEqual(env.selected, []);
  // Native onOpenThread arrives after the 820ms transition.
  env.host.threadId = 'new-thread'; env.host.render(); await env.settle();
  assert.equal(env.host.result.active, true);
  assert.deepEqual(env.actions, []);
});

test('explicit stop ends Live Talk while unmount only removes its subscription', async t => {
  const env = environment(t, 'current');
  env.emit(snapshot('current')); await env.settle();
  env.host.result.stop(); await env.settle();
  assert.deepEqual(env.actions, [['assistant/live-stop', {sessionId: 'live-1'}]]);
  env.host.remove(); await env.settle();
  assert.equal(env.listeners.size, 0);
  assert.equal(env.actions.length, 1);
});

test('delayed initial state cannot overwrite a native handoff event', async t => {
  const env = environment(t, 'old');
  const initial = snapshot('old', false);
  env.emit(snapshot('new')); await env.settle();
  env.initial(initial); await env.settle();
  assert.equal(env.host.result.state.threadId, 'new');
  assert.equal(env.host.result.active, false);
  assert.deepEqual(env.actions, []);
});

test('inactive and loading empty chats do not adopt stale conversations', async t => {
  const env = environment(t);
  env.emit(snapshot('old', false)); await env.settle();
  assert.deepEqual(env.selected, []);
  env.host.loading = true; env.host.render();
  env.emit(snapshot(null)); await env.settle();
  env.emit(snapshot('new')); await env.settle();
  assert.deepEqual(env.selected, []);
  env.host.loading = false; env.host.render(); await env.settle();
  assert.deepEqual(env.selected, ['new']);
});

test('a start ignores the ended call before it and adopts its own', async t => {
  const env = environment(t);
  await env.host.result.start();
  // The view has seen no call yet, so the ended one is new to it.
  env.initial(snapshot('old', false, undefined, 'ended-call')); await env.settle();
  assert.deepEqual(env.selected, []);
  await show(env, 'other-thread');
  env.emit(snapshot(null, true, undefined, 'own-call')); await env.settle();
  await show(env, '');
  assert.equal(env.host.result.active, true);
  env.emit(snapshot('new', true, undefined, 'own-call')); await env.settle();
  assert.deepEqual(env.selected, ['new']);
});

test('a call that ended while the view was replaced does not open its conversation', async t => {
  const env = environment(t);
  await env.host.result.start();
  env.emit(snapshot(null)); await env.settle();
  env.host.remove(); env.host.slots = []; env.host.render();
  env.emit(snapshot('old', false)); await env.settle();
  assert.deepEqual(env.selected, []);
});

test('a start whose call has already ended in the reply claims no later call', async t => {
  const env = environment(t);
  runtime.native.liveAction = async () => JSON.stringify({ok: true, result: snapshot(null, false, undefined, 'failed-call')});
  await env.host.result.start(); await env.settle();
  env.emit(snapshot('island-thread', true, undefined, 'island-call')); await env.settle();
  assert.deepEqual(env.selected, []);
  assert.deepEqual([env.host.result.active, env.host.result.floating], [false, true]);
});

test('an empty chat never adopts the conversation of a detached Live session', async t => {
  const env = environment(t);
  // Live Talk keeps running for its own conversation from the island; the user opens an empty chat.
  env.emit({liveTalk: {...snapshot('island-thread').liveTalk, generation: 1}}); await env.settle();
  assert.deepEqual(env.selected, []);
  // A later snapshot of the same session (new sequence) still does not pull the empty chat into it.
  env.emit({liveTalk: {...snapshot('island-thread').liveTalk, generation: 1, muted: true}}); await env.settle();
  assert.deepEqual(env.selected, []);
  // Nor does the empty chat show it full screen: the call stays the floating card.
  assert.equal(env.host.result.active, false);
  assert.equal(env.host.result.floating, true);
});

test('a new empty chat does not take over the session an earlier empty chat adopted', async t => {
  const env = environment(t);
  await env.host.result.start();
  env.emit(snapshot(null)); await env.settle();
  env.emit(snapshot('first-thread')); await env.settle();
  assert.deepEqual(env.selected, ['first-thread']);
  assert.equal(env.host.result.active, true);
  // The user taps New chat while the call keeps running for first-thread.
  env.host.threadId = ''; env.host.render(); await env.settle();
  assert.equal(env.host.result.active, false);
  assert.deepEqual(env.selected, ['first-thread']);
});

test('switching conversations shows floating card and keeps Live controls usable across threads', async t => {
  const env = environment(t, 'current');
  env.emit(snapshot('current')); await env.settle();
  assert.equal(env.host.result.fullscreen, true);
  assert.equal(env.host.result.floating, false);
  env.host.result.minimize(); await env.settle();
  assert.equal(env.host.result.fullscreen, false);
  assert.equal(env.host.result.floating, true);
  await env.host.result.toggleMic();
  env.host.threadId = 'next'; env.host.render(); await env.settle();
  assert.equal(env.host.result.active, false);
  assert.equal(env.host.result.open, true);
  assert.equal(env.host.result.floating, true);
  // Floating card controls act on the open call even while viewing another thread.
  env.host.result.expand(); await env.settle();
  assert.deepEqual(env.selected, ['current']);
  assert.equal(env.host.result.fullscreen, true);
  env.host.result.stop(); await env.settle();
  assert.deepEqual(env.actions, [
    ['assistant/live-set-mic', {sessionId: 'live-1', muted: true}],
    ['assistant/live-stop', {sessionId: 'live-1'}],
  ]);
});

test('a late closed snapshot cannot overwrite a newer session', async t => {
  const env = environment(t, 'current');
  const previous = snapshot('current', false, undefined, 'old');
  env.emit(snapshot('current', true, undefined, 'new')); await env.settle();
  env.emit(previous); await env.settle();
  env.host.result.stop(); await env.settle();
  assert.deepEqual(env.actions, [['assistant/live-stop', {sessionId: 'new'}]]);
});

test('a call started in TAKU\'s empty conversation is not the New task page\'s, and expanding it goes back', async t => {
  const env = environment(t);
  await env.host.result.start();
  env.emit(snapshot(null)); await env.settle();
  env.host.threadId = NEW_TASK; env.host.render(); await env.settle();
  assert.deepEqual([env.host.result.active, env.host.result.floating], [false, true]);
  env.emit(snapshot('taku-thread')); await env.settle();
  assert.deepEqual(env.selected, [], 'the page does not adopt TAKU\'s conversation');
  env.host.result.expand(); await env.settle();
  assert.deepEqual(env.selected, ['taku-thread']);
});

test('New task starts a call without a thread and adopts the one created for it', async t => {
  const env = environment(t, NEW_TASK);
  await env.host.result.start();
  assert.deepEqual(env.actions, [['assistant/live-start', {threadId: ''}]]);
  env.emit(snapshot(null)); await env.settle();
  assert.equal(env.host.result.active, true);
  env.emit(snapshot('task-thread')); await env.settle();
  assert.deepEqual(env.selected, ['task-thread']);
  assert.deepEqual(env.followed, ['task-thread'], 'binding is automatic, not a user selection');
});

const show = async (env, conversation) => { env.host.threadId = conversation; env.host.render(); await env.settle(); };

for (const remount of [false, true]) {
  test(`a binding belongs to the latest call until the next one starts${remount ? ', also across a palette remount' : ''}`, async t => {
    const env = environment(t, NEW_TASK);
    await env.host.result.start();
    env.emit(snapshot(null, true, undefined, 'call-a')); await env.settle();
    env.emit(snapshot(null, false, undefined, 'call-a')); await env.settle();
    env.emit(snapshot('thread-a', false, undefined, 'call-a')); await env.settle();
    const [isLatestCall] = env.latest;
    assert.equal(isLatestCall(), true, 'a thread bound just after hangup');
    if (remount) { env.host.remove(); env.host.slots = []; }
    await show(env, NEW_TASK);
    await env.host.result.start();
    assert.equal(isLatestCall(), false, 'the next call is starting');
    env.emit(snapshot(null, true, undefined, 'call-b')); await env.settle();
    assert.equal(isLatestCall(), false);
    assert.deepEqual(env.followed, ['thread-a']);
  });
}

for (const seen of ['before', 'after']) {
  test(`a call started on New task and first seen ${seen} leaving it stays New task's when TAKU's empty conversation opens`, async t => {
    const env = environment(t, NEW_TASK);
    await env.host.result.start();
    if (seen === 'before') { env.emit(snapshot(null)); await env.settle(); env.host.result.minimize(); await env.settle(); }
    await show(env, 'old-thread');
    if (seen === 'after') { env.emit(snapshot(null)); await env.settle(); }
    await show(env, '');
    assert.deepEqual([env.host.result.active, env.host.result.floating], [false, true]);
    env.emit(snapshot('task-thread')); await env.settle();
    assert.deepEqual(env.selected, [], 'TAKU does not adopt the task\'s conversation');
    await show(env, NEW_TASK);
    assert.deepEqual(env.selected, [], 'nor does the next new task, now that the call has its own');
    env.host.result.expand(); await env.settle();
    assert.deepEqual([env.selected, env.host.result.fullscreen], [['task-thread'], true]);
  });
}

test('expanding a New task call without a thread from elsewhere goes back to its page', async t => {
  const env = environment(t, NEW_TASK);
  await env.host.result.start();
  env.emit(snapshot(null)); await env.settle();
  await show(env, 'old-thread');
  env.host.result.expand(); await env.settle();
  assert.deepEqual([env.selected, env.host.result.fullscreen], [[NEW_TASK], true]);
  env.emit(snapshot('task-thread')); await env.settle();
  assert.deepEqual(env.selected, [NEW_TASK, 'task-thread']);
});

test('the next call belongs to the empty chat it starts in, once New task\'s has ended', async t => {
  const env = environment(t, NEW_TASK);
  await env.host.result.start();
  env.emit(snapshot(null)); await env.settle();
  await show(env, '');
  env.emit(snapshot(null, false)); await env.settle();
  await env.host.result.start();
  env.emit(snapshot(null, true, undefined, 'live-2')); await env.settle();
  assert.equal(env.host.result.active, true);
  env.emit(snapshot('taku-thread', true, undefined, 'live-2')); await env.settle();
  assert.deepEqual(env.selected, ['taku-thread']);
});

test('a New task call starts only after its thread is kept from becoming TAKU; other calls do not wait', async t => {
  const order = [];
  const env = environment(t, NEW_TASK, async () => { order.push(env.actions.length); throw new Error('disk full'); });
  await assert.rejects(env.host.result.start(), /disk full/);
  assert.deepEqual([order, env.actions], [[0], []]);
  await show(env, '');
  await env.host.result.start();
  assert.deepEqual([order.length, env.actions.length], [1, 1]);
  env.emit(snapshot(null)); await env.settle();
  assert.equal(env.host.result.active, true, 'the refused start claims nothing');
});

const refusal = code => async () => JSON.stringify({ok: false, code, message: 'no'});
for (const [name, answer, outcome] of [
  ...['PERMISSION_DENIED', 'UNAVAILABLE', 'DEVICE_LOCKED', 'HOST_REQUIRED', 'VOICE_UNAVAILABLE', 'SESSION_CHANGED']
    .map(code => [`refused as ${code}`, refusal(code), 'refused']),
  // The request may still run, or failed after the call began.
  ...['TIMEOUT', 'INVALID_ARGUMENT', 'SOMETHING_NEW'].map(code => [`failed as ${code}`, refusal(code), 'unnamed']),
  ['without an answer', async () => null, 'unnamed'],
  ['whose bridge call threw', async () => { throw new Error('binder died'); }, 'unnamed'],
]) {
  test(`a New task call ${name} settles its thread as ${outcome}, once, before the failure is shown`, async t => {
    const outcomes = [];
    const env = environment(t, NEW_TASK, async () => async result => { outcomes.push(result); });
    runtime.native.liveAction = answer;
    await assert.rejects(env.host.result.start());
    assert.deepEqual(outcomes, [outcome]);
  });
}

test('a New task call that started settles its thread as one still to come', async t => {
  const outcomes = [];
  const env = environment(t, NEW_TASK, async () => async result => { outcomes.push(result); });
  await env.host.result.start();
  assert.deepEqual(outcomes, ['unnamed']);
});

for (const remount of [false, true]) {
  test(`a call stays with its exact New task page${remount ? ' across a palette remount' : ''}`, async t => {
    const env = environment(t, NEW_TASK);
    env.host.pageKey = 'new-task/1'; env.host.render();
    await env.host.result.start();
    const active = snapshot(null, true, undefined, 'page-call');
    env.emit(active); await env.settle();
    assert.equal(env.host.result.active, true);
    if (remount) {
      env.host.remove(); env.host.slots = [];
      env.host.threadId = '';
      env.host.render(); env.initial(active);
    } else {
      env.host.pageKey = 'new-task/2'; env.host.render();
    }
    await env.settle();
    assert.deepEqual([env.host.result.active, env.host.result.floating], [false, true]);
    env.emit(snapshot('task-thread', true, undefined, 'page-call')); await env.settle();
    assert.deepEqual(env.selected, []);
  });
}

test('expanding an unbound call from another task returns to the original page', async t => {
  const env = environment(t, NEW_TASK);
  env.host.pageKey = 'new-task/1'; env.host.render();
  await env.host.result.start();
  env.emit(snapshot(null, true, undefined, 'expand-call')); await env.settle();
  env.host.pageKey = 'new-task/2'; env.host.render();
  env.host.result.expand(); await env.settle();
  assert.deepEqual([env.host.pageKey, env.host.result.fullscreen], ['new-task/1', true]);
  env.emit(snapshot('task-thread', true, undefined, 'expand-call')); await env.settle();
  assert.deepEqual(env.followed, ['task-thread']);
});
