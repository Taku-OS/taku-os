import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
import {setImmediate as nextTurn} from 'node:timers/promises';

const runtime = {current: null, native: null};
globalThis[Symbol.for('taku.live-talk.lifecycle-test')] = runtime;
const mock = source => `data:text/javascript,${encodeURIComponent(`const runtime = globalThis[Symbol.for('taku.live-talk.lifecycle-test')];\n${source}`)}`;
const hookUrl = new URL('./useLiveTalk.ts', import.meta.url).href;
const react = mock(`
  export const useRef = initial => runtime.current.ref(initial);
  export const useState = initial => runtime.current.state(initial);
  export const useCallback = (callback, dependencies) => runtime.current.memo(callback, dependencies);
  export const useEffect = (effect, dependencies) => runtime.current.effect(effect, dependencies);
`);
const expo = mock('export const requireOptionalNativeModule = () => new Proxy({}, {get: (_target, key) => runtime.native[key]});');
runtime.appState = {currentState: 'active', listeners: new Set()};
const reactNative = mock(`
  export const AppState = {
    get currentState() { return runtime.appState.currentState; },
    addEventListener: (_event, listener) => { runtime.appState.listeners.add(listener); return {remove: () => runtime.appState.listeners.delete(listener)}; },
  };
`);
registerHooks({resolve(specifier, context, nextResolve) {
  if (context.parentURL === hookUrl && specifier === 'react') return {url: react, shortCircuit: true};
  if (context.parentURL === hookUrl && specifier === 'expo') return {url: expo, shortCircuit: true};
  if (context.parentURL === hookUrl && specifier === 'react-native') return {url: reactNative, shortCircuit: true};
  return nextResolve(specifier, context);
}});
const {useLiveTalk} = await import('./useLiveTalk.ts');
const same = (a, b) => a.length === b.length && a.every((value, index) => Object.is(value, b[index]));
let sequence = 0;
const snapshot = (threadId, active = true, revision = ++sequence, sessionId = 'live-1') => ({liveTalk: {
  sessionId, sequence: revision, threadId, lifecycle: active ? 'active' : 'closed', provider: 'fal-grok', muted: false,
  capturing: true, levels: [], playback: {state: 'stopped'}, input: null, output: null, task: null, error: null,
}});

function environment(t, threadId = '') {
  const actions = [], stops = [], selected = [], listeners = new Set();
  let current = snapshot(null, false), initialResolve;
  const initial = new Promise(resolve => { initialResolve = resolve; });
  runtime.native = {
    liveState: () => initial,
    liveAction: async (method, params) => { actions.push([method, JSON.parse(params)]); return '{"ok":true}'; },
    // The emergency stop has its own native function (its own queue); it is recorded as the action it performs.
    liveRobotStop: async params => { actions.push(['assistant/live-robot-stop', JSON.parse(params)]); stops.push(JSON.parse(params)); return '{"ok":true}'; },
    addListener: (_event, listener) => { listeners.add(listener); return {remove: () => listeners.delete(listener)}; },
  };
  const select = id => { selected.push(id); host.threadId = id; host.dirty = true; };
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
      this.result = useLiveTalk(this.threadId, this.loading, select);
      runtime.current = null;
      for (const effect of this.queued.splice(0)) effect();
    },
    remove() { for (const slot of this.slots) slot.cleanup?.(); },
  };
  host.render(); t.after(() => host.remove());
  return {
    host, actions, stops, selected, listeners,
    emit(value) { current = value; for (const listener of listeners) listener({json: JSON.stringify(current)}); },
    initial(value) { initialResolve(JSON.stringify(value)); },
    async settle() {
      for (let i = 0; i < 10; i++) { await nextTurn(); if (!host.dirty) return; host.render(); }
      assert.fail('Live Talk hook did not settle');
    },
  };
}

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

test('robot mode: the snapshot carries the robot link, and E-Stop and the camera go to the native session', async t => {
  const env = environment(t, 'current');
  // Before any snapshot there is no session to name: the stop is still sent, without one.
  await env.host.result.robotStop();
  assert.deepEqual(env.actions.splice(0), [['assistant/live-robot-stop', {}]]);
  const live = snapshot('current');
  env.emit({liveTalk: {...live.liveTalk, provider: 'moss-live'}}); await env.settle();
  assert.equal(env.host.result.state.robot, undefined);
  env.emit({liveTalk: {...snapshot('current').liveTalk, provider: 'moss-live', robot: null}}); await env.settle();
  assert.equal(env.host.result.state.robot, null);
  const moving = {state: 'moving', reason: '', motion: 'robot_execute_motion'};
  env.emit({liveTalk: {...snapshot('current').liveTalk, provider: 'moss-live', robot: moving,
    video: {source: 'camera', active: true, masked: false, reason: null, phase: 'active'}}}); await env.settle();
  assert.deepEqual(env.host.result.state.robot, moving);
  assert.equal(env.host.result.state.video.source, 'camera');
  await env.host.result.setVideo('camera');
  await env.host.result.robotStop();
  assert.deepEqual(env.actions, [
    ['assistant/live-set-video', {sessionId: 'live-1', source: 'camera'}],
    ['assistant/live-robot-stop', {sessionId: 'live-1'}],
  ]);
  // The page showing another conversation still stops the robot of the running session: one press, one call.
  env.host.threadId = 'another'; env.host.render(); await env.settle();
  assert.equal(env.host.result.active, false);
  await env.host.result.setVideo('camera');
  await env.host.result.robotStop();
  assert.deepEqual(env.actions.slice(2), [['assistant/live-robot-stop', {sessionId: 'live-1'}]]);
  // Every stop went through the dedicated native function, none through the shared liveAction queue.
  assert.equal(env.stops.length, 3);
});

test('E-Stop never waits behind another native call', async t => {
  const env = environment(t, 'current');
  env.emit(snapshot('current')); await env.settle();
  // A live-text still waiting for Taku Audio holds the shared queue.
  let release;
  runtime.native.liveAction = () => new Promise(resolve => { release = () => resolve('{"ok":true}'); });
  const pending = env.host.result.setVideo('camera');
  await env.host.result.robotStop();
  assert.deepEqual(env.stops, [{sessionId: 'live-1'}]);
  release(); await pending;
});

test('the snapshot says robot mode is on for the conversation and when a stop did not get through', async t => {
  const env = environment(t, 'current');
  env.emit({liveTalk: {...snapshot('current').liveTalk, lifecycle: 'disconnected', provider: 'moss-live', robot: null, robotMode: true,
    robotStopError: 'ROBOT_UNREACHABLE', cameraEpoch: 3}}); await env.settle();
  assert.equal(env.host.result.state.robotMode, true);
  assert.equal(env.host.result.state.robot, null);
  assert.equal(env.host.result.state.robotStopError, 'ROBOT_UNREACHABLE');
  assert.equal(env.host.result.state.cameraEpoch, 3);
});

test('a refused E-Stop rejects with the native code instead of looking sent', async t => {
  const env = environment(t, 'current');
  env.emit(snapshot('current')); await env.settle();
  runtime.native.liveRobotStop = async () => '{"ok":false,"code":"ROBOT_UNREACHABLE","message":"The robot gateway did not answer"}';
  await assert.rejects(env.host.result.robotStop(), error => error.code === 'ROBOT_UNREACHABLE');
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
  env.emit(snapshot('new')); await env.settle();
  assert.deepEqual(env.selected, []);
  env.host.loading = false; env.host.render(); await env.settle();
  assert.deepEqual(env.selected, ['new']);
});

test('switching conversations keeps Live Talk running for its own thread', async t => {
  const env = environment(t, 'current');
  env.emit(snapshot('current')); await env.settle();
  await env.host.result.toggleMic();
  env.host.threadId = 'next'; env.host.render(); await env.settle();
  assert.equal(env.host.result.active, false);
  // Another conversation cannot stop or mute a session it does not own.
  env.host.result.stop(); await env.host.result.toggleMic(); await env.settle();
  assert.deepEqual(env.actions, [['assistant/live-set-mic', {sessionId: 'live-1', muted: true}]]);
  env.host.threadId = 'current'; env.host.render(); await env.settle();
  assert.equal(env.host.result.active, true);
  assert.equal(env.host.result.state.sessionId, 'live-1');
});

test('a late closed snapshot cannot overwrite a newer session', async t => {
  const env = environment(t, 'current');
  const previous = snapshot('current', false, undefined, 'old');
  env.emit(snapshot('current', true, undefined, 'new')); await env.settle();
  env.emit(previous); await env.settle();
  env.host.result.stop(); await env.settle();
  assert.deepEqual(env.actions, [['assistant/live-stop', {sessionId: 'new'}]]);
});

const coldSnapshot = (threadId, extra = {}) => {
  const value = snapshot(threadId);
  return {liveTalk: {...value.liveTalk, standbyState: 'cold_standby', wakeMode: 'keyword', wakeWord: 'Hey Taku', ...extra}};
};
const wakes = actions => actions.filter(([method]) => method === 'assistant/live-standby');
const appState = async (env, next) => {
  runtime.appState.currentState = next;
  for (const listener of [...runtime.appState.listeners]) listener(next);
  await env.settle();
};

test('opening the Live page in cold standby reconnects once, not again on the next cold standby', async t => {
  const env = environment(t, 'current');
  env.emit(coldSnapshot('current')); await env.settle();
  assert.deepEqual(wakes(env.actions), [['assistant/live-standby', {sessionId: 'live-1', mode: 'wake'}]]);
  env.emit(snapshot('current')); await env.settle();
  // The user stays on the page without talking and the session falls back into cold standby.
  env.emit(coldSnapshot('current')); await env.settle();
  env.emit(coldSnapshot('current')); await env.settle();
  assert.equal(wakes(env.actions).length, 1);
});

test('returning to the foreground on the Live page reconnects a cold standby once', async t => {
  const env = environment(t, 'current');
  env.emit(snapshot('current')); await env.settle();
  env.emit(coldSnapshot('current')); await env.settle();
  assert.equal(wakes(env.actions).length, 0, 'a cold standby reached while on the page is not woken');
  await appState(env, 'background');
  await appState(env, 'active');
  assert.equal(wakes(env.actions).length, 1);
  env.emit(coldSnapshot('current')); await env.settle();
  assert.equal(wakes(env.actions).length, 1);
});

test('a locked phone waits for unlock before waking', async t => {
  const env = environment(t, 'current');
  env.emit(coldSnapshot('current', {lockScreenMode: true})); await env.settle();
  assert.equal(wakes(env.actions).length, 0);
  env.emit(coldSnapshot('current', {lockScreenMode: false})); await env.settle();
  assert.equal(wakes(env.actions).length, 1, 'unlocking on the page reconnects');
});

test('a muted session does not wake on entry', async t => {
  const muted = environment(t, 'current');
  muted.emit(coldSnapshot('current', {muted: true})); await muted.settle();
  muted.emit(coldSnapshot('current')); await muted.settle();
  assert.equal(wakes(muted.actions).length, 0);
});

test('another chat does not wake the Live session', async t => {
  const other = environment(t, 'another');
  other.emit(coldSnapshot('current')); await other.settle();
  assert.equal(wakes(other.actions).length, 0);
});

test('in the background the page waits for the foreground before waking', async t => {
  const hidden = environment(t, 'current');
  await appState(hidden, 'background');
  hidden.emit(coldSnapshot('current')); await hidden.settle();
  assert.equal(wakes(hidden.actions).length, 0);
  await appState(hidden, 'active');
  assert.equal(wakes(hidden.actions).length, 1);
});

test('tapping reconnects a cold standby; outside cold standby it does nothing', async t => {
  const env = environment(t, 'current');
  env.emit(snapshot('current')); await env.settle();
  await env.host.result.wake();
  assert.equal(wakes(env.actions).length, 0);
  env.emit(coldSnapshot('current')); await env.settle();
  await env.host.result.wake();
  assert.deepEqual(wakes(env.actions), [['assistant/live-standby', {sessionId: 'live-1', mode: 'wake'}]]);
});
