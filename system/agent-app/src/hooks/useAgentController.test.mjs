import test from 'node:test';
import assert from 'node:assert/strict';
import {replaceModules} from '../testing/replaceModules.mjs';

const runtime = {current: null};
globalThis[Symbol.for('taku.controller.route-test')] = runtime;
const mock = source => `data:text/javascript,${encodeURIComponent(`const runtime = globalThis[Symbol.for('taku.controller.route-test')];\n${source}`)}`;
await replaceModules(import.meta.url, [
  ['react', mock(`export const useState = initial => runtime.current.state(initial);
    export const useRef = initial => runtime.current.ref(initial);
    export const useMemo = (compute, dependencies) => runtime.current.memo(compute, dependencies);
    export const useCallback = (callback, dependencies) => runtime.current.memo(() => callback, dependencies);
    export const useEffect = (effect, dependencies) => runtime.current.effect(effect, dependencies);`), {overlay: true}],
  ['react-native', mock(`export const AppState = {currentState: 'active', addEventListener() {return {remove() {}};}};
    export const BackHandler = {addEventListener() {return {remove() {}};}};`)],
  ['expo-localization', mock(`export const useLocales = () => [{languageCode: 'en'}];`)],
  ['../native/composerPicker', mock(`export const pickComposerAttachment = async (...args) => runtime.pick ? runtime.pick(...args) : null;
    export const onComposerAttachment = listener => {
      runtime.attachmentListeners.add(listener);
      return {remove() {runtime.attachmentListeners.delete(listener);}};
    };`)],
  ['@react-native-async-storage/async-storage', mock(`export default {
    getItem: async key => {await runtime.heldReads.get(key); return runtime.storage.get(key) || null;}, // as the library: an empty string reads back as null
    getAllKeys: async () => {runtime.keyScans++; return [...runtime.storage.keys()];},
    setItem: async (key, value) => {await runtime.heldWrites.get(key); if (runtime.failWrite === key) throw new Error('disk full'); runtime.storage.set(key, value);},
    removeItem: async key => {await runtime.heldWrites.get(key); runtime.events.push(['remove', key]); runtime.storage.delete(key);},
    // As the library: one transaction, whose keys change together or not at all.
    multiSet: async pairs => {
      for (const [key] of pairs) await runtime.heldWrites.get(key);
      if (pairs.some(([key]) => runtime.failWrite === key)) throw new Error('disk full');
      for (const [key, value] of pairs) runtime.storage.set(key, value);
    },
    multiRemove: async keys => {
      for (const key of keys) await runtime.heldWrites.get(key);
      for (const key of keys) {runtime.events.push(['remove', key]); runtime.storage.delete(key);}
    },
  };`)],
  ['../native/agent', mock(`export const callAgent = (...args) => runtime.callAgent(...args);
    export const newRequestId = () => 'request-' + ++runtime.sequence;
    export const launchThreadId = () => runtime.threadId;
    export const launchPanelTarget = async () => runtime.target && !runtime.consumed.has(runtime.target.launchId) ? {...runtime.target} : null;
    export const isPanelLaunchConsumed = id => runtime.consumed.has(id);
    export const consumePanelLaunch = async id => {
      if (runtime.failConsumption) throw new Error('disk full');
      runtime.consumed.add(id); runtime.events.push(['consume', id]);
    };
    export const onOpenThread = listener => {runtime.openListeners.add(listener); return {remove() {runtime.openListeners.delete(listener);}};};
    export const conversationRoute = () => String(runtime.route);
    export const selectConversation = (id, since) => {
      if (since !== String(runtime.route)) return ''; // as native: a request that arrived since keeps its place
      runtime.events.push(['selectConversation', id]); runtime.target = null; runtime.threadId = id || '';
      return String(++runtime.route);
    };
    export const setHandoffCandidate = report => {runtime.handoffs.push(report.threadId || null); runtime.sending = report.sending;};
    export const subscribeSession = (threadId, cursor, listener) => {
      const subscriber = {threadId, listener};
      runtime.subscribers.add(subscriber);
      return {remove() {runtime.subscribers.delete(subscriber);}};
    };
    export const watchConversationVisible = listener => {
      runtime.visibility.add(listener); listener(true);
      return {remove() {runtime.visibility.delete(listener);}};
    };
    export const closeAgent = async () => {};
    export class AgentGatewayError extends Error {constructor(message, code = 'GATEWAY_UNAVAILABLE') {super(message); this.code = code;}};`)],
]);
const {AgentGatewayError} = await import('../native/agent');
const {NEW_TASK} = await import('../model/singleChat.ts');
let useAgentController, processes = 0;
/** Attempts to create a thread live in the module, as long as the app's process: each test, and each restart in one, loads its own. */
const startProcess = async () => { ({useAgentController} = await import(`./useAgentController.ts?process=${++processes}`)); };
test.beforeEach(startProcess);
const restartProcess = async host => { host.unmount(); await startProcess(); };

const target = {panelId: 'panel-a', sourceVersion: 3, originThreadId: 'thread-a', launchId: 'launch-a'};
const pendingKey = id => `taku.agent.pending.v1.${id}`;
const draftKey = id => `taku.agent.draft.v1.${id}`;
const accepted = (args, panelId) => ({threadId: panelId === 'panel-b' ? 'thread-b' : 'thread-a',
  requestId: args.requestId, state: 'queued', ...(panelId ? {panelId} : {})});
const deferred = () => {let resolve; const promise = new Promise(yes => {resolve = yes;}); return {promise, resolve};};

function reset(t) {
  Object.assign(runtime, {sequence: 0, route: 0, keyScans: 0, pick: null, storage: new Map(), drafts: new Map(), receipts: new Map(), pending: new Map(), handedOver: new Map(), consumed: new Set(),
    events: [], calls: [], lookups: [], completed: [], handoffs: [], subscribers: new Set(), openListeners: new Set(), attachmentListeners: new Set(), visibility: new Set(), target: {...target}, threadId: 'thread-a',
    failConsumption: false, failWrite: null, heldWrites: new Map(), heldReads: new Map(), mounts: [], receipt: async (args, panelId) => accepted(args, panelId), panelVersion: undefined, panelUpdate: undefined});
  runtime.callAgent = async (action, params = {}) => {
    const threadId = params.threadId;
    const snapshot = () => runtime.drafts.get(threadId) || {threadId, revision: '', text: '', attachments: []};
    const awaited = () => runtime.pending.has(threadId) ? [runtime.pending.get(threadId)] : [];
    if (action === 'composer/read') return {pendingReceipts: awaited(), ...snapshot()};
    if (action === 'composer/write' || action === 'composer/import') {
      const next = {...snapshot(), text: params.text, revision: `draft-${++runtime.sequence}`};
      runtime.drafts.set(threadId, next);
      return next;
    }
    if (action === 'composer/preserveDraft') {
      const current = snapshot();
      const recovery = current.recovery ?? [];
      const next = recovery.some(item => item.id === params.recoveryId) ? current : {...current, recovery: [...recovery,
        {id: params.recoveryId, text: params.text, status: 'saved-draft', attachments: []}]};
      runtime.drafts.set(threadId, next);
      return next;
    }
    if (action === 'composer/handoff') {
      assert.ok(params.text.trim(), 'as native: a handoff has text');
      const current = snapshot(), {recovery = [], ...displaced} = current;
      const handed = `${threadId}/${params.text}`, earlier = runtime.handedOver.get(params.handoffId);
      if (earlier !== undefined && earlier !== handed) throw new AgentGatewayError('Handoff differs', 'REQUEST_ID_REUSED');
      if (earlier !== undefined) return {...current, pendingReceipts: awaited()};
      if (runtime.pending.has(threadId)) throw new AgentGatewayError('Pending', 'PENDING_DIFFERENT');
      runtime.handedOver.set(params.handoffId, handed);
      // As native: the same text with nothing attached is the same draft, at the same revision.
      if (displaced.text === params.text && !displaced.attachments.length && !displaced.plugins?.length && !displaced.quote) return current;
      const kept = displaced.text.trim() || displaced.attachments.length || displaced.plugins?.length || displaced.quote;
      const next = {threadId, text: params.text, attachments: [], plugins: [], quote: null, revision: `draft-${++runtime.sequence}`,
        recovery: kept ? [...recovery, {id: `displaced-${runtime.sequence}`, text: displaced.text, status: 'saved-draft', attachments: displaced.attachments}] : recovery};
      runtime.drafts.set(threadId, next);
      return next;
    }
    if (action === 'panels' && params.operation === 'get') {
      const panel = {panelId: params.args.panelId, originThreadId: 'thread-a', matterId: 'thread-a/card', sourceVersion: runtime.panelVersion ?? 3,
        metadataRevision: 1, title: 'Plan', position: 0};
      return {panel, sourceState: {state: 'current'}, updateReceipt: runtime.panelUpdate ?? null, capabilities: {canOpen: true, canContinue: true, canUnpin: true}, listRevision: 1};
    }
    if (action === 'composer/plugin/add' || action === 'composer/plugin/remove') {
      const current = snapshot();
      assert.equal(params.expectedRevision, current.revision);
      const others = (current.plugins ?? []).filter(plugin => plugin.id !== params.pluginId);
      const plugins = action === 'composer/plugin/add' ? [...others, {id: params.pluginId, name: params.pluginId.toUpperCase()}] : others;
      const next = {...current, plugins, revision: `draft-${++runtime.sequence}`};
      runtime.drafts.set(threadId, next);
      return next;
    }
    if (action === 'composer/submit') {
      const args = {...params, text: snapshot().text};
      assert.equal(params.revision, snapshot().revision);
      runtime.calls.push(args);
      const receipt = await runtime.receipt(args, args.panelId);
      runtime.receipts.set(args.requestId, receipt);
      if (!['queued', 'accepted', 'notSent'].includes(receipt.state)) runtime.pending.set(threadId, args);
      if (receipt.state === 'queued') {
        runtime.completed.push({...args, threadId: receipt.threadId});
        if (snapshot().revision === params.revision) runtime.drafts.set(threadId, {...snapshot(), text: '', revision: `draft-${++runtime.sequence}`});
      }
      return receipt;
    }
    if (action === 'composer/receipt') {
      runtime.lookups.push(params);
      if (params.action) return runtime.receipt(params, params.panelId);
      return runtime.receipts.get(params.requestId) || {threadId, requestId: params.requestId, state: 'missing'};
    }
    if (action === 'composer/settle') {
      const receipt = runtime.receipts.get(params.requestId);
      if (!receipt) throw new AgentGatewayError('No such request', 'REQUEST_UNAVAILABLE');
      if (['queued', 'accepted', 'notSent'].includes(receipt.state) && runtime.pending.get(threadId)?.requestId === params.requestId) runtime.pending.delete(threadId);
      return receipt;
    }
    if (action === 'createThread') { runtime.events.push(['createThread']); return {thread: {id: 'thread-new'}}; }
    if (action === 'composer/move') {
      const moved = {...snapshot(), threadId: params.targetThreadId, revision: `draft-${++runtime.sequence}`};
      runtime.drafts.delete(threadId); runtime.drafts.set(params.targetThreadId, moved);
      return moved;
    }
    if (action === 'listThreads') return {threads: [{id: 'thread-a'}, {id: 'thread-b'}]};
    if (action === 'readSession') return {native: {ready: true}, historyComplete: true,
      thread: {id: params.threadId, turns: runtime.completed.filter(item => item.threadId === params.threadId).map(item => ({
        id: `turn-${item.requestId}`, status: 'completed', items: [
          {id: `user-${item.requestId}`, type: 'userMessage', content: [{type: 'text', text: item.text}]},
          {id: `answer-${item.requestId}`, type: 'agentMessage', text: 'Completed'},
        ],
      }))}};
    return {};
  };
  t.after(() => {for (const mounted of runtime.mounts) mounted.unmount();});
}

function mount() {
  const useController = useAgentController;
  const host = {
    slots: [], queued: [], index: 0, dirty: true, active: true, result: null,
    state(initial) {
      const at = this.index++;
      if (!this.slots[at]) this.slots[at] = {value: typeof initial === 'function' ? initial() : initial};
      const slot = this.slots[at];
      return [slot.value, next => {
        const value = typeof next === 'function' ? next(slot.value) : next;
        if (!Object.is(value, slot.value)) {slot.value = value; this.dirty = true;}
      }];
    },
    ref(initial) {
      const at = this.index++;
      if (!this.slots[at]) this.slots[at] = {current: initial};
      return this.slots[at];
    },
    memo(compute, dependencies) {
      const at = this.index++, previous = this.slots[at];
      if (!previous || dependencies.some((value, i) => !Object.is(value, previous.dependencies[i])))
        this.slots[at] = {value: compute(), dependencies};
      return this.slots[at].value;
    },
    effect(effect, dependencies) {
      const at = this.index++, previous = this.slots[at];
      if (previous && dependencies.every((value, i) => Object.is(value, previous.dependencies[i]))) return;
      this.slots[at] = {dependencies, cleanup: previous?.cleanup};
      this.queued.push(() => {this.slots[at].cleanup?.(); this.slots[at].cleanup = effect();});
    },
    Render() {
      this.index = 0; this.dirty = false; runtime.current = this;
      this.result = useController(); runtime.current = null;
      for (const effect of this.queued.splice(0)) effect();
    },
    unmount() {
      if (!this.active) return;
      this.active = false;
      for (const slot of this.slots) slot.cleanup?.();
    },
  };
  runtime.mounts.push(host);
  host.Render();
  return host;
}

async function flush(host) {
  for (let i = 0; i < 20; i++) {
    await new Promise(resolve => setImmediate(resolve));
    if (host.active && host.dirty) host.Render();
  }
}
async function send(host, text) {
  assert.equal(host.result.onDraftChange(text), true);
  await flush(host);
  host.result.onSend();
  await flush(host);
}
/** A Panel opened from outside reaches the native side, which reads it before telling the chat ([announce]). */
function arrive(next) {
  runtime.route++;
  runtime.target = {...next}; runtime.threadId = next.originThreadId;
}
function open(next) { arrive(next); announce(next); }
function announce(next) {
  for (const listener of runtime.openListeners) listener(next.originThreadId, {...next});
}

test('an accepted continuation consumes the restored launch before retiring its pending receipt', async t => {
  reset(t);
  const first = mount(); await flush(first);
  await send(first, 'Update the panel');
  assert.equal(runtime.calls[0].action, 'continue');
  assert.equal(runtime.consumed.has('launch-a'), true);
  assert.ok(runtime.events.findIndex(event => event[0] === 'consume') < runtime.events.findIndex(event => event[0] === 'remove'));
  assert.equal(runtime.storage.has(pendingKey('thread-a')), false);
  await restartProcess(first);
  const restored = mount(); await flush(restored);
  await send(restored, 'An ordinary follow-up');
  assert.equal(runtime.calls.at(-1).action, 'sendMessage');
});

test('a reconciled accepted pending continuation consumes its original launch after restart', async t => {
  reset(t);
  runtime.target.sourceVersion = 4;
  const pending = {threadId: 'thread-a', requestId: 'interrupted-request', text: 'Update before restart', action: 'continue',
    panel: {panelId: 'panel-a', expectedSourceVersion: 3, launchId: 'launch-a'}, baselineBlockIds: [], baselineTurnIds: []};
  runtime.storage.set(pendingKey('thread-a'), JSON.stringify(pending));
  runtime.storage.set(draftKey('thread-a'), pending.text);
  const restored = mount(); await flush(restored);
  assert.equal(runtime.calls.length, 0);
  assert.equal(runtime.lookups[0].requestId, pending.requestId);
  assert.equal(runtime.lookups[0].expectedSourceVersion, 3);
  assert.equal(runtime.consumed.has('launch-a'), true);
  assert.equal(runtime.storage.has(pendingKey('thread-a')), false);
  await send(restored, 'A later ordinary turn');
  assert.equal(runtime.calls.at(-1).action, 'sendMessage');
});

test('a send in flight names its conversation for the island handoff, and an idle one clears it', async t => {
  reset(t); runtime.target = null;
  const gate = deferred(); runtime.receipt = () => gate.promise;
  const host = mount(); await flush(host);
  assert.equal(runtime.handoffs.at(-1), null);
  assert.equal(host.result.onDraftChange('Plan the trip'), true); await flush(host);
  host.result.onSend(); await flush(host);
  assert.equal(runtime.handoffs.at(-1), 'thread-a');
  assert.equal(runtime.sending, true, 'native knows a send is in flight');
  gate.resolve(accepted(runtime.calls[0])); await flush(host);
  runtime.completed.push({threadId: 'thread-a', requestId: runtime.calls[0].requestId, text: 'Plan the trip'});
  host.result.onRefresh(); await flush(host);
  assert.equal(runtime.handoffs.at(-1), null);
  assert.equal(runtime.sending, false);
  host.unmount();
  assert.equal(runtime.handoffs.at(-1), null);
});

for (const rows of [[], [{id: 'task-1', name: 'takuos1.2.0 迁移验证'}]]) {
  test(`the first listing stays unknown until it returns ${rows.length ? 'a task' : 'an empty list'}`, async t => {
    reset(t);
    runtime.storage.set(primaryKey, 'thread-a');
    const gate = deferred(), gateway = runtime.callAgent;
    runtime.callAgent = (action, params) => action === 'listThreads' ? gate.promise : gateway(action, params);
    const host = mount(); await flush(host);
    assert.equal(host.result.loading, false, 'the open conversation does not wait for the list');
    assert.equal(host.result.threads, null);
    assert.equal(host.result.historyError, '');
    gate.resolve({data: rows}); await flush(host);
    assert.deepEqual(host.result.threads.map(thread => thread.title), rows.map(row => row.name));
  });
}

test('a missing history list reports a load error and a retry can confirm an empty list', async t => {
  reset(t);
  const gateway = runtime.callAgent;
  let response = {};
  runtime.callAgent = async (action, params) => action === 'listThreads' ? response : gateway(action, params);
  const host = mount(); await flush(host);
  assert.equal(host.result.threads, null);
  assert.ok(host.result.historyError);
  response = {threads: []};
  host.result.onOpenHistory(); await flush(host);
  assert.deepEqual(host.result.threads, []);
  assert.equal(host.result.historyError, '');
});

test('opening a panel during the first draft move keeps the send but supersedes its navigation', async t => {
  freshTakuChat(t);
  const host = mount(); await flush(host);
  const gate = deferred(), gateway = runtime.callAgent;
  let moving = false;
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/move') { moving = true; await gate.promise; }
    return gateway(action, params);
  };
  runtime.receipt = async ({threadId, requestId}) => ({threadId, requestId, state: 'queued'});
  await send(host, 'First request');
  assert.equal(moving, true);
  open(target);
  gate.resolve(); await flush(host);
  assert.deepEqual(runtime.completed.map(item => [item.threadId, item.text]), [['thread-new', 'First request']]);
  assert.equal(host.result.primaryThreadId, 'thread-new');
  assert.equal(runtime.threadId, target.originThreadId);
  assert.deepEqual(runtime.target, target);
  assert.equal(host.result.draftSessionId, target.originThreadId);
  assert.deepEqual(host.result.panelTarget, target);
  assert.equal(host.result.pendingSubmission, null);
  assert.equal(host.result.error, '');
});

test('every outside open is counted, reopening the selected conversation included', async t => {
  reset(t); runtime.target = null;
  const host = mount(); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a');
  assert.equal(host.result.externalOpens, 0);
  // The chat hears of each open as it arrives, before the count renders.
  let heard = 0;
  const stopHearing = host.result.onExternalOpen(() => { heard += 1; });
  // The island card reopens the conversation that is already selected: no thread change to watch.
  runtime.threadId = 'thread-a';
  for (const listener of runtime.openListeners) listener('thread-a', null);
  assert.equal(heard, 1);
  await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a');
  assert.equal(host.result.externalOpens, 1);
  // A refused Panel route still asks the chat to come forward and show its error.
  for (const listener of runtime.openListeners) listener('thread-a', null, new Error('Panel target unavailable'));
  assert.equal(heard, 2);
  await flush(host);
  assert.equal(host.result.externalOpens, 2);
  stopHearing();
  for (const listener of runtime.openListeners) listener('thread-a', null);
  assert.equal(heard, 2);
});

test('a deliberate same-panel reopen remains a fresh continuation after acceptance', async t => {
  reset(t);
  const host = mount(); await flush(host);
  await send(host, 'First panel edit');
  open({...target, launchId: 'launch-reopened'}); await flush(host);
  await send(host, 'Second panel edit');
  assert.deepEqual(runtime.calls.map(call => call.action), ['continue', 'continue']);
  assert.deepEqual([...runtime.consumed], ['launch-a', 'launch-reopened']);
});

for (const next of [{...target, launchId: 'launch-same-panel'},
  {panelId: 'panel-b', sourceVersion: 0, originThreadId: 'thread-b', launchId: 'launch-other-panel'}]) {
  test(`an old acceptance preserves newer navigation ${next.launchId}`, async t => {
    reset(t);
    const gate = deferred(); runtime.receipt = () => gate.promise;
    const host = mount(); await flush(host);
    await send(host, 'The older panel edit');
    const sent = runtime.calls[0];
    assert.equal(JSON.parse(runtime.storage.get(pendingKey('thread-a'))).panel.launchId, 'launch-a');
    open(next); await flush(host);
    gate.resolve(accepted(sent, 'panel-a')); await flush(host);
    assert.deepEqual([...runtime.consumed], ['launch-a']);
    runtime.receipt = async (args, panelId) => accepted(args, panelId);
    await send(host, 'Edit the newly selected panel');
    assert.equal(runtime.calls.at(-1).action, 'continue');
    assert.equal(runtime.calls.at(-1).panelId, next.panelId);
    assert.equal(runtime.consumed.has(next.launchId), true);
  });
}

for (const state of ['notSent', 'deliveryUnknown']) {
  test(`${state} retains the continuation target through controller restoration`, async t => {
    reset(t);
    runtime.receipt = async (args, panelId) => ({...accepted(args, panelId), state, code: 'SOURCE_CHANGED'});
    const first = mount(); await flush(first);
    await send(first, 'Keep this panel edit');
    assert.equal(runtime.consumed.size, 0);
    assert.equal(first.result.draft, 'Keep this panel edit');
    assert.equal(runtime.storage.has(pendingKey('thread-a')), state !== 'notSent');
    await restartProcess(first);
    if (state === 'deliveryUnknown') {
      const request = runtime.calls[0];
      runtime.receipts.set(request.requestId, accepted(request, request.panelId));
    }
    runtime.receipt = async (args, panelId) => accepted(args, panelId);
    const restored = mount(); await flush(restored);
    if (state === 'notSent') await send(restored, 'Retry the panel edit');
    assert.equal(runtime.calls.at(-1).action, 'continue');
    assert.equal(runtime.consumed.has('launch-a'), true);
  });
}

test('a thrown continuation request preserves the target and original pending identity', async t => {
  reset(t);
  runtime.receipt = async () => {throw new Error('gateway unavailable');};
  const host = mount(); await flush(host);
  await send(host, 'Keep after failure');
  assert.equal(runtime.consumed.size, 0);
  assert.equal(host.result.draft, 'Keep after failure');
  const stored = JSON.parse(runtime.storage.get(pendingKey('thread-a')));
  assert.equal(stored.panel.launchId, 'launch-a');
  assert.equal(runtime.calls.every(call => call.requestId === stored.requestId), true);
});

test('failed durable consumption keeps pending evidence for the accepted receipt', async t => {
  reset(t); runtime.failConsumption = true;
  const host = mount(); await flush(host);
  await send(host, 'Keep until consumption commits');
  assert.equal(runtime.consumed.size, 0);
  assert.equal(runtime.storage.has(pendingKey('thread-a')), true);
  runtime.failConsumption = false;
  host.result.onRetrySubmission(); await flush(host);
  assert.equal(runtime.consumed.has('launch-a'), true);
  assert.equal(runtime.storage.has(pendingKey('thread-a')), false);
});

test('a controller that read its target before an older controller consumed it sends an ordinary turn', async t => {
  reset(t);
  const remounted = mount(); await flush(remounted);
  runtime.consumed.add('launch-a');
  await send(remounted, 'Send after the older controller retired its receipt');
  assert.equal(runtime.calls.at(-1).action, 'sendMessage');
});

test('reconciling an old saved receipt preserves a newer same-panel launch after restart', async t => {
  reset(t);
  runtime.target = {...target, launchId: 'launch-new'};
  const pending = {threadId: 'thread-a', requestId: 'old-request', text: 'An earlier edit', action: 'continue',
    panel: {panelId: 'panel-a', expectedSourceVersion: 3, launchId: 'launch-a'}, baselineBlockIds: [], baselineTurnIds: []};
  runtime.storage.set(pendingKey('thread-a'), JSON.stringify(pending));
  const restored = mount(); await flush(restored);
  assert.deepEqual([...runtime.consumed], ['launch-a']);
  await send(restored, 'The explicitly reopened panel edit');
  assert.equal(runtime.calls.at(-1).action, 'continue');
  assert.equal(runtime.consumed.has('launch-new'), true);
});

test('a crash after consumption but before pending cleanup reconciles the same receipt', async t => {
  reset(t);
  runtime.consumed.add('launch-a');
  const pending = {threadId: 'thread-a', requestId: 'accepted-before-crash', text: 'Already accepted', action: 'continue',
    panel: {panelId: 'panel-a', expectedSourceVersion: 3, launchId: 'launch-a'}, baselineBlockIds: [], baselineTurnIds: []};
  runtime.storage.set(pendingKey('thread-a'), JSON.stringify(pending));
  runtime.storage.set(draftKey('thread-a'), pending.text);
  const restored = mount(); await flush(restored);
  assert.equal(runtime.calls.length, 0);
  assert.equal(runtime.lookups[0].requestId, pending.requestId);
  assert.equal(restored.result.draft, '');
  assert.equal(runtime.storage.has(pendingKey('thread-a')), false);
  await send(restored, 'An ordinary message after cleanup');
  assert.equal(runtime.calls.at(-1).action, 'sendMessage');
});

test('an unresolved legacy draft stays out of the composer until its receipt confirms failure', async t => {
  reset(t);
  const pending = {threadId: 'thread-a', requestId: 'legacy-send', text: 'Unconfirmed draft', action: 'sendMessage'};
  runtime.storage.set(pendingKey(pending.threadId), JSON.stringify(pending));
  runtime.storage.set(draftKey(pending.threadId), pending.text);
  runtime.receipt = async () => ({...pending, state: 'missing'});
  const host = mount(); await flush(host);
  assert.equal(host.result.draft, '');
  runtime.receipt = async () => ({...pending, state: 'notSent', code: 'MODEL_UNAVAILABLE'});
  host.result.onRetrySubmission(); await flush(host);
  assert.equal(host.result.draft, pending.text);
  assert.equal(runtime.storage.has(pendingKey(pending.threadId)), false);
  assert.deepEqual(runtime.calls, []);
});

for (const matches of [true, false]) {
  test(`an unconfirmed delivery ${matches ? 'uses the gateway text of the same request' : 'gives way to the request the gateway waits for instead'}`, async t => {
    reset(t);
    const pending = {threadId: 'thread-a', action: 'sendMessage', requestId: 'old-id', draftRevision: 'r1',
      text: 'Ask\n\n[taku.menu-context/1]\nlegacy OCR', attachmentIds: ['photo'], baselineTurnIds: ['prior-turn']};
    runtime.storage.set(pendingKey('thread-a'), JSON.stringify(pending));
    runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'r1', text: '', attachments: [],
      pendingReceipts: [{...pending, revision: 'r1', text: 'Ask', requestId: matches ? 'old-id' : 'other-id'}]});
    runtime.receipts.set('old-id', {threadId: 'thread-a', requestId: 'old-id', state: 'deliveryUnknown'});
    const host = mount(); await flush(host);
    const {baselineTurnIds, ...native} = pending;
    assert.deepEqual(host.result.pendingSubmission, matches ? {...native, baselineTurnIds, text: 'Ask'} : {...native, requestId: 'other-id', text: 'Ask'});
    assert.deepEqual(host.result.optimisticSubmissions.map(item => [item.requestId, item.text]), [[matches ? 'old-id' : 'other-id', 'Ask']]);
    assert.equal(runtime.storage.has(pendingKey('thread-a')), matches);
  });
}

test('an accepted legacy receipt preserves a different follow-up draft', async t => {
  reset(t);
  const pending = {threadId: 'thread-a', requestId: 'legacy-send', text: 'Already delivered', action: 'sendMessage'};
  const followup = 'A new unsent edit';
  runtime.storage.set(pendingKey(pending.threadId), JSON.stringify(pending));
  runtime.storage.set(draftKey(pending.threadId), followup);
  const host = mount(); await flush(host);
  assert.equal(host.result.draft, followup);
  assert.deepEqual(runtime.calls, []);
});

test('an archived unconfirmed message survives an interrupted migration without a resend', async t => {
  reset(t);
  const requestId = '85036b24-6662-4b42-9da2-de71f7a30d04';
  const key = `taku.agent.unconfirmed.v1.thread-a.${requestId}`;
  const text = 'Keep the unconfirmed message after upgrading';
  runtime.storage.set(key, JSON.stringify({threadId: 'thread-a', requestId, text}));
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    const result = await gateway(action, params);
    if (action === 'composer/preserveDraft') throw new Error('Reply was lost after persistence');
    return result;
  };
  const first = mount(); await flush(first);
  assert.equal(runtime.storage.has(key), true);
  await restartProcess(first);
  runtime.callAgent = gateway;
  const restored = mount(); await flush(restored);
  assert.equal(runtime.storage.has(key), false);
  assert.deepEqual(runtime.drafts.get('thread-a')?.recovery.map(item => [item.id, item.text]), [[requestId, text]]);
  assert.deepEqual(runtime.calls, []);
});

test('a recovered attachment event reloads the current saved draft and unsubscribes on unmount', async t => {
  reset(t);
  const host = mount(); await flush(host);
  const attachment = {id: 'photo-a', name: 'Photo.jpg', mime: 'image/jpeg', size: 1234};
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'after-picker', text: 'Saved caption', attachments: [attachment]});
  assert.equal(runtime.attachmentListeners.size, 1);
  for (const listener of runtime.attachmentListeners) listener('thread-a');
  await flush(host);
  assert.equal(host.result.draft, 'Saved caption');
  assert.equal(host.result.draftRevision, 'after-picker');
  assert.deepEqual(host.result.attachments, [attachment]);
  host.unmount();
  assert.equal(runtime.attachmentListeners.size, 0);
});

test('while the draft could not be restored, draft actions keep its error and do nothing (BUG-0058)', async t => {
  reset(t);
  const callAgent = runtime.callAgent, actions = [];
  let readFails = true;
  runtime.callAgent = async (action, params) => {
    actions.push(action);
    if (action === 'composer/read' && readFails) throw Object.assign(new Error('Agent restarted'), {code: 'RUNTIME_UNAVAILABLE'});
    return callAgent(action, params);
  };
  const host = mount(); await flush(host);
  const restoreError = host.result.error;
  assert.match(restoreError, /draft could not be restored/);
  assert.equal(host.result.draftReady, false);
  for (const act of [() => host.result.onRestoreFailedTask('task-1'), () => host.result.onSend()]) {
    act(); await flush(host);
    assert.equal(host.result.error, restoreError, 'the restore error stays instead of uncovering an older one');
    assert.equal(host.result.busy, false);
  }
  assert.ok(!actions.includes('composer/restoreTask') && !actions.includes('composer/submit'), actions.join());
  readFails = false;
  host.result.onRefresh(); await flush(host);
  assert.equal(host.result.draftReady, true);
  assert.equal(host.result.error, '');
});

test('an attachment event for another conversation does not reload the selected draft', async t => {
  reset(t);
  const host = mount(); await flush(host);
  const reads = [];
  const callAgent = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/read') reads.push(params.threadId);
    return callAgent(action, params);
  };
  for (const listener of runtime.attachmentListeners) listener('thread-b');
  await flush(host);
  assert.deepEqual(reads, []);
  assert.equal(host.result.draft, '');
  assert.deepEqual(host.result.attachments, []);
});

test('a refusal before reservation reports not sent whatever its code and keeps the draft', async t => {
  reset(t); runtime.target = null;
  const {AgentGatewayError} = await import('../native/agent');
  runtime.receipt = async () => {throw new AgentGatewayError('Busy', 'BUSY');};
  const host = mount(); await flush(host);
  await send(host, 'Send while busy');
  assert.equal(runtime.storage.has(pendingKey('thread-a')), false);
  assert.equal(host.result.draft, 'Send while busy');
  runtime.receipt = async (args, panelId) => accepted(args, panelId);
  await send(host, 'Send while busy');
  assert.equal(runtime.completed.length, 1);
  assert.notEqual(runtime.calls[0].requestId, runtime.calls[1].requestId);
});

for (const [name, second] of [['edited', 'Check the screen again'], ['unchanged', 'Check the screen']]) {
  test(`a chat whose runtime was installed after a failed start answers the ${name} message and takes the next one`, async t => {
    reset(t); runtime.target = null;
    const gateway = runtime.callAgent;
    let installed = false, failed = null;
    runtime.receipt = async args => ({...accepted(args), taskId: String(runtime.calls.length)});
    runtime.callAgent = async (action, params = {}) => {
      const result = await gateway(action, params);
      // The gateway accepts the first message; its task then ends without a native turn.
      if (action === 'composer/submit' && !installed) failed = runtime.completed.pop();
      return action === 'readSession' && failed && !runtime.completed.length ? {...result, request: {prompt: failed.text},
        task: {id: '1', state: 'failed', published: true, turnStarted: false, message: 'Not installed.', messageCode: 'RUNTIME_NOT_INSTALLED'}} : result;
    };
    const host = mount(); await flush(host);
    await send(host, 'Check the screen');
    assert.equal(host.result.session.taskFailure.messageCode, 'RUNTIME_NOT_INSTALLED');
    installed = true;
    await send(host, second);
    await send(host, 'And the next one');
    assert.deepEqual(runtime.calls.map(call => call.text), ['Check the screen', second, 'And the next one']);
    assert.equal(host.result.error, '');
  });
}

test('retrying the receipt of a start failure whose card was closed does not hold back the next messages', async t => {
  reset(t); runtime.target = null;
  const gateway = runtime.callAgent;
  let failed = null, settleFails = true;
  runtime.receipt = async args => ({...accepted(args), taskId: String(runtime.calls.length)});
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'composer/settle' && settleFails) throw new AgentGatewayError('Reply was lost');
    if (action === 'composer/dismissTask') { failed = null; return {}; }
    const result = await gateway(action, params);
    if (action === 'composer/submit' && runtime.calls.length === 1) failed = runtime.completed.pop();
    return action === 'readSession' && failed ? {...result, request: {prompt: failed.text},
      task: {id: '1', state: 'failed', published: true, turnStarted: false, message: 'Not installed.', messageCode: 'RUNTIME_NOT_INSTALLED'}} : result;
  };
  const host = mount(); await flush(host);
  await send(host, 'Check the screen');
  host.result.onRefresh(); await flush(host);
  assert.equal(host.result.session.taskFailure.messageCode, 'RUNTIME_NOT_INSTALLED');
  host.result.onDismissFailedTask('1'); await flush(host);
  assert.equal(host.result.session.taskFailure, null);
  assert.ok(host.result.pendingSubmission);
  settleFails = false;
  host.result.onRetrySubmission(); await flush(host);
  assert.equal(host.result.pendingSubmission, null);
  const [retried] = host.result.optimisticSubmissions;
  assert.deepEqual([retried.state, retried.nonDeliverable, retried.errorCode], ['failed', true, 'RUNTIME_NOT_INSTALLED']);
  await send(host, 'Check the screen again');
  await send(host, 'And the next one');
  assert.deepEqual(runtime.calls.map(call => call.text), ['Check the screen', 'Check the screen again', 'And the next one']);
  assert.equal(host.result.error, '');
});

const settlements = {
  'a retry': async host => { host.result.onRetrySubmission(); await flush(host); },
  'a refresh': async host => { host.result.onRefresh(); await flush(host); },
  'reopening the chat': async host => {
    host.result.onSelectThread('thread-b'); await flush(host);
    host.result.onSelectThread('thread-a'); await flush(host);
  },
};
for (const [settlement, settle] of Object.entries(settlements)) for (const [name, second] of [['edited', 'Check the screen again'], ['unchanged', 'Check the screen']]) {
  test(`a start failure closed before a restart and settled by ${settlement} does not claim or hold back the ${name} message or the next one`, async t => {
    reset(t); runtime.target = null;
    const gateway = runtime.callAgent;
    const taskFailure = {messageCode: 'RUNTIME_NOT_INSTALLED', message: 'Not installed.'};
    let failed = null, closed = false, settleFails = true;
    runtime.receipt = async args => ({...accepted(args), taskId: String(runtime.calls.length)});
    runtime.callAgent = async (action, params = {}) => {
      if (action === 'composer/settle' && settleFails) throw new AgentGatewayError('Reply was lost');
      if (action === 'composer/dismissTask') { closed = true; return {}; }
      const result = await gateway(action, params);
      if (action === 'composer/submit' && runtime.calls.length === 1) failed = runtime.completed.pop();
      // The task's own record outlives its card and the app's process (ComposerDelivery.receipt).
      if (action === 'composer/receipt' && result.taskId === '1') return {...result, taskFailure};
      return action === 'readSession' && failed && !closed ? {...result, request: {prompt: failed.text},
        task: {id: '1', state: 'failed', published: true, turnStarted: false, ...taskFailure}} : result;
    };
    const first = mount(); await flush(first);
    await send(first, 'Check the screen');
    first.result.onRefresh(); await flush(first);
    first.result.onDismissFailedTask('1'); await flush(first);
    assert.equal(first.result.session.taskFailure, null);
    await restartProcess(first);
    const host = mount(); await flush(host);
    assert.equal(host.result.session.taskFailure, null);
    assert.equal(host.result.pendingSubmission.requestId, runtime.calls[0].requestId);
    const outcome = () => host.result.optimisticSubmissions.map(row => [row.state, row.nonDeliverable, row.errorCode]);
    assert.deepEqual(outcome(), [['failed', true, 'RUNTIME_NOT_INSTALLED']], 'the receipt already names the failure');
    await settle(host);
    assert.ok(host.result.pendingSubmission, 'the settlement still fails');
    assert.deepEqual(outcome(), [['failed', true, 'RUNTIME_NOT_INSTALLED']]);
    settleFails = false;
    await settle(host);
    assert.equal(host.result.pendingSubmission, null);
    assert.deepEqual(outcome(), [['failed', true, 'RUNTIME_NOT_INSTALLED']]);
    await send(host, second);
    await send(host, 'And the next one');
    assert.deepEqual(runtime.calls.map(call => call.text), ['Check the screen', second, 'And the next one']);
    assert.deepEqual(outcome(), [['failed', true, 'RUNTIME_NOT_INSTALLED'], ['settled', undefined, undefined], ['settled', undefined, undefined]]);
    assert.deepEqual(host.result.optimisticSubmissions.map(row => row.userBlockId?.split('/').at(-1)),
      [undefined, ...runtime.calls.slice(1).map(call => `user-${call.requestId}`)]);
    assert.equal(host.result.error, '');
  });
}

test('a transport failure before reservation stays unconfirmed and retry resubmits the same request', async t => {
  reset(t); runtime.target = null;
  const {AgentGatewayError} = await import('../native/agent');
  runtime.receipt = async () => {throw new AgentGatewayError('Timed out', 'GATEWAY_UNAVAILABLE');};
  const host = mount(); await flush(host);
  await send(host, 'Send over a flaky link');
  const stored = JSON.parse(runtime.storage.get(pendingKey('thread-a')));
  runtime.receipt = async (args, panelId) => accepted(args, panelId);
  host.result.onRetrySubmission(); await flush(host);
  assert.deepEqual(runtime.calls.map(call => call.requestId), [stored.requestId, stored.requestId]);
  assert.equal(runtime.completed.length, 1);
  assert.equal(runtime.storage.has(pendingKey('thread-a')), false);
});

const primaryKey = 'taku.agent.primaryThread.v1';
/** The chat opened by itself (no Panel, no island route), with a gateway that can create a thread. */
function plainChat(t) {
  reset(t);
  runtime.target = null; runtime.threadId = '';
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'createThread') return {thread: {id: 'thread-new'}};
    if (action === 'composer/move') {
      const source = runtime.drafts.get(params.threadId) || {threadId: params.threadId, revision: '', text: '', attachments: []};
      const moved = {...source, threadId: params.targetThreadId, revision: `draft-${++runtime.sequence}`};
      runtime.drafts.delete(params.threadId);
      runtime.drafts.set(params.targetThreadId, moved);
      return moved;
    }
    return gateway(action, params);
  };
}

/**
 * The chat opened by itself on a device where TAKU was started afresh: this app and the assistant
 * both record that TAKU has no thread yet, and the assistant's record follows setMainThread.
 */
function freshTakuChat(t) {
  plainChat(t);
  runtime.storage.set(primaryKey, 'none');
  let mainThread = '';
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'setMainThread') mainThread = params.threadId;
    return action === 'listThreads' ? {...await gateway(action, params), mainThread} : gateway(action, params);
  };
}

test('TAKU carries on in a new conversation: the old one becomes a Task and the first message claims the new thread', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const host = mount(); await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.isMainChat], ['thread-a', 'thread-a', true]);
  host.result.onStartMainAfresh('Plan my week');
  await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.isMainChat], ['', '', true]);
  assert.equal(host.result.draft, 'Plan my week', 'the request that failed comes along as a draft');
  assert.equal(runtime.storage.get(primaryKey), 'none', 'recorded, so a restart does not promote a Task');
  assert.equal(runtime.calls.length, 0, 'nothing is sent for the user');
  host.result.onSend();
  await flush(host);
  assert.deepEqual([runtime.calls.at(-1).threadId, runtime.calls.at(-1).text], ['thread-new', 'Plan my week']);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.isMainChat], ['thread-new', 'thread-new', true]);
  assert.equal(runtime.storage.get(primaryKey), 'thread-new');
  assert.equal(runtime.threadId, 'thread-new', 'native follows the created conversation');
});

/** The broker's record of a request, carried out unless told otherwise. */
const removalReceipt = ({threadId, target}, {completed = true, ...extra} = {}) =>
  ({threadId, requestId: 'r1', target, accepted: true, completed, targetReached: completed, outcome: '', ...extra});

test('a deleted Task leaves the list once the broker took it, and an open one gives way to TAKU; a refused one changes nothing', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const gateway = runtime.callAgent, submitted = [];
  let accepted = false;
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'manageAssistant' && params.operation === 'threads/list') return {data: []};
    if (action === 'manageAssistant') { submitted.push(params); return removalReceipt(params, {accepted, completed: accepted}); }
    if (action === 'listThreads') return {threads: [{id: 'thread-a'}, ...(accepted ? [] : [{id: 'thread-b'}])]};
    return gateway(action, params);
  };
  const host = mount(); await flush(host);
  host.result.onSelectThread('thread-b'); await flush(host);
  await assert.rejects(host.result.onDeleteTask('thread-b'), {code: 'REMOVAL_NOT_SAVED'}); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.threads.map(row => row.id)], ['thread-b', ['thread-a', 'thread-b']]);
  accepted = true;
  await host.result.onDeleteTask('thread-b'); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.isMainChat, host.result.threads.map(row => row.id)], ['thread-a', true, ['thread-a']]);
  assert.deepEqual(submitted.map(({operation, action, target}) => [operation, action, target]),
    [['sessions/removals', 'submit', 'delete'], ['sessions/removals', 'submit', 'delete']]);
});

test('archiving the open Task shows TAKU at once; undoing puts it back in the list and stays there, with nothing sent; settled, it goes to the broker, and restored it is back', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const gateway = runtime.callAgent, submitted = [];
  let turn = '';
  const put = () => submitted.at(-1)?.target === 'archive';
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'manageAssistant' && params.operation === 'threads/list') return {data: put() ? [{id: 'thread-b'}] : []};
    if (action === 'manageAssistant') { submitted.push(params); return removalReceipt(params); }
    if (action === 'readSession' && params.statusOnly) return {native: {ready: true, activeTurnId: turn}, task: {}};
    if (action === 'listThreads') return {threads: [{id: 'thread-a'}, ...(put() ? [] : [{id: 'thread-b'}])]};
    return gateway(action, params);
  };
  const host = mount(); await flush(host);
  const view = () => [host.result.draftSessionId, host.result.threads.map(row => row.id), host.result.undoableArchive];
  const threadB = () => host.result.threads.find(row => row.id === 'thread-b'), archived = () => host.result.archivedThreads.map(row => row.id);
  host.result.onSelectThread('thread-b'); await flush(host);
  host.result.onArchiveTask(threadB()); await flush(host);
  assert.deepEqual(view(), ['thread-a', ['thread-a'], 'thread-b']);
  host.result.onUndoArchive(); await flush(host);
  assert.deepEqual([view(), submitted], [['thread-a', ['thread-a', 'thread-b'], ''], []]);
  turn = 'turn-1';
  host.result.onArchiveTask(threadB()); await host.result.onSettleArchive(); await flush(host);
  assert.deepEqual([host.result.threads.length, submitted, host.result.archiveRefusal], [2, [], {reason: 'atWork'}], 'it started again while it waited');
  turn = '';
  host.result.onArchiveTask(threadB()); await host.result.onSettleArchive(); await flush(host);
  assert.deepEqual([view(), archived(), submitted.map(({threadId, target, requireIdle}) => [threadId, target, requireIdle])], [['thread-a', ['thread-a'], ''], ['thread-b'], [['thread-b', 'archive', true]]]);
  await host.result.onRestoreTask(host.result.archivedThreads[0]); await flush(host);
  assert.deepEqual([view(), archived(), submitted.at(-1)], [['thread-a', ['thread-a', 'thread-b'], ''], [],
    {operation: 'sessions/removals', action: 'submit', threadId: 'thread-b', target: 'restore'}]);
});

test('an archive goes out only for a Task read as idle just before, and one the broker refuses is taken back', async t => {
  const waiting = {key: 'q-1', method: 'phone/askUser', params: {threadId: 'thread-b'}}, idle = {native: {ready: true, activeTurnId: '', requests: []}, task: {}};
  for (const [name, read, code, reason] of [
    ['not ready', {native: {ready: false, activeTurnId: ''}}, '', 'unconfirmed'],
    ['no status', {}, '', 'unconfirmed'],
    ['unreadable', null, '', 'unconfirmed'],
    ['a turn waits for the user', {native: {ready: true, activeTurnId: 'turn-1', requests: [waiting]}}, '', 'atWork'],
    ['queued', {native: {ready: true}, task: {id: '7', state: 'queued', published: true}}, '', 'atWork'],
    ['running', {native: {ready: true}, task: {id: '7', state: 'running', published: true}}, '', 'atWork'],
    ['a turn started since', idle, 'THREAD_BUSY', 'atWork'],
    ['a message was queued since', idle, 'THREAD_QUEUED', 'atWork'],
    ['the broker cannot tell', idle, 'SESSION_IDLE_UNCONFIRMED', 'unconfirmed'],
  ]) await t.test(name, async t => {
    plainChat(t);
    runtime.storage.set(primaryKey, 'thread-a');
    const gateway = runtime.callAgent, submitted = [];
    runtime.callAgent = async (action, params = {}) => {
      if (action === 'manageAssistant' && params.operation === 'threads/list') return {data: []};
      if (action === 'manageAssistant') { submitted.push(params.requireIdle); throw new AgentGatewayError(code, code); }
      if (action === 'readSession' && params.statusOnly) {
        if (!read) throw new AgentGatewayError('Offline');
        return read;
      }
      return gateway(action, params);
    };
    const host = mount(); await flush(host);
    host.result.onArchiveTask(host.result.threads.find(row => row.id === 'thread-b')); await flush(host);
    assert.deepEqual(host.result.threads.map(row => row.id), ['thread-a']);
    await host.result.onSettleArchive(); await flush(host);
    assert.deepEqual([submitted, host.result.threads.map(row => row.id), host.result.archivedThreads, host.result.archiveRefusal],
      [code ? [true] : [], ['thread-a', 'thread-b'], [], {reason}]);
  });
});

test('a message to an archived Task brings it back first and goes out once it is; it is not sent while that is refused', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const gateway = runtime.callAgent, order = [];
  let refuse = true, back = false;
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'composer/submit') { order.push('message'); return gateway(action, params); }
    if (action !== 'manageAssistant') return gateway(action, params);
    if (params.operation === 'threads/list') return {data: back ? [] : [{id: 'thread-b'}]};
    order.push(`${params.action} ${params.target ?? params.requestId}`);
    if (params.action === 'get') back = true;
    return removalReceipt({...params, target: 'restore'}, {accepted: !refuse, completed: back});
  };
  const host = mount(); await flush(host);
  host.result.onOpenHistory(); await flush(host);
  host.result.onSelectThread('thread-b'); await flush(host);
  await send(host, 'One more thing');
  assert.deepEqual([order.splice(0), host.result.archivedThreads.length, host.result.draft], [['submit restore'], 1, 'One more thing']);
  refuse = false;
  host.result.onSend(); await flush(host);
  assert.deepEqual([order, host.result.archivedThreads], [['submit restore'], []], 'the broker takes no message for it before it is done');
  await new Promise(resolve => setTimeout(resolve, 350)); await flush(host);
  assert.deepEqual(order, ['submit restore', 'get r1', 'message']);
});

/** Task thread-b is archived; the broker answers its restore, and what became of it, when the test says so. */
async function restoring(t) {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const gateway = runtime.callAgent, submit = deferred(), get = deferred(), asked = [];
  let listed = true;
  runtime.callAgent = async (action, params = {}) => {
    if (action !== 'manageAssistant') return gateway(action, params);
    if (params.operation === 'threads/list') return {data: listed ? [{id: 'thread-b'}] : []};
    asked.push(params.action);
    if (params.action === 'get') return get.promise;
    const answer = await submit.promise;
    if (answer instanceof Error) throw answer;
    return answer;
  };
  runtime.drafts.set('thread-b', {threadId: 'thread-b', revision: 'draft-b', text: '', attachments: [{id: 'photo', name: 'photo.jpg', mime: 'image/jpeg', size: 1}]});
  const host = mount(); await flush(host);
  host.result.onOpenHistory(); await flush(host);
  const restored = host.result.onRestoreTask(host.result.archivedThreads[0]).catch(() => 'refused'); await flush(host);
  assert.deepEqual([host.result.archivedThreads, host.result.threads.map(row => row.id)], [[], ['thread-a', 'thread-b']], 'back at once');
  host.result.onSelectThread('thread-b'); await flush(host);
  await send(host, 'One more thing');
  assert.equal(host.result.busy, true);
  return {host, submit, get, asked, restored, unlist: () => { listed = false; },
    waited: async () => { await new Promise(resolve => setTimeout(resolve, 350)); await flush(host); }};
}

test('a message to a Task shown as restored waits until that restore is verified, then goes out once', async t => {
  const {host, submit, get, asked, restored, unlist, waited} = await restoring(t);
  assert.deepEqual([asked, runtime.calls], [['submit'], []]);
  submit.resolve(removalReceipt({threadId: 'thread-b', target: 'restore'}, {completed: false}));
  await restored; await waited();
  assert.deepEqual([asked, runtime.calls], [['submit', 'get'], []], 'taken is not verified');
  unlist();
  get.resolve(removalReceipt({threadId: 'thread-b', target: 'restore'})); await flush(host);
  assert.deepEqual([asked, runtime.calls.map(({threadId, text, attachmentIds}) => [threadId, text, attachmentIds])],
    [['submit', 'get'], [['thread-b', 'One more thing', ['photo']]]]);
});

test('a message waiting for a restore that fails or gives way to a deletion is not sent and stays the draft, attachment included', async t => {
  for (const end of ['refused', 'deleted at once', 'deleted later', 'no record', 'too long']) await t.test(end, async t => {
    const timers = end === 'too long' ? heldTimers(t, [30_000]) : null;
    const {host, submit, get, restored, waited} = await restoring(t);
    const restore = {threadId: 'thread-b', target: 'restore'}, deletion = {threadId: 'thread-b', target: 'delete'};
    if (end === 'refused') submit.resolve(new AgentGatewayError('Busy', 'SESSION_REMOVAL_IN_PROGRESS'));
    else if (end === 'deleted at once') submit.resolve(removalReceipt(deletion));
    else submit.resolve(removalReceipt(restore, {completed: false}));
    await restored; await waited();
    if (end === 'deleted later') get.resolve(removalReceipt(deletion));
    if (end === 'no record') get.resolve(removalReceipt(restore, {targetReached: false, outcome: 'no_record'}));
    if (timers) { assert.equal(host.result.busy, true); await timers.fire(30_000); }
    await flush(host);
    assert.deepEqual([runtime.calls, host.result.busy, host.result.draft, host.result.attachments.map(({id}) => id), host.result.pendingSubmission],
      [[], false, 'One more thing', ['photo'], null]);
  });
});

test('the archived Tasks are read when the sidebar opens, and stay when a read fails', async t => {
  plainChat(t);
  const gateway = runtime.callAgent;
  let offline = false;
  runtime.callAgent = async (action, params = {}) => {
    if (action !== 'manageAssistant') return gateway(action, params);
    assert.deepEqual(params, {operation: 'threads/list', archived: true});
    if (offline) throw new Error('offline');
    return {data: [{id: 'thread-z'}]};
  };
  const host = mount(); await flush(host);
  assert.deepEqual(host.result.archivedThreads, []);
  host.result.onOpenHistory(); await flush(host);
  const read = host.result.archivedThreads;
  assert.deepEqual(read.map(row => row.id), ['thread-z']);
  offline = true;
  host.result.onOpenHistory(); await flush(host);
  assert.equal(host.result.archivedThreads, read);
});

test('a pin shows before the broker saved it and a refused one goes back', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const gateway = runtime.callAgent, sent = [];
  let saved = false, answer;
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'manageAssistant') { sent.push(params); return new Promise((resolve, reject) => { answer = {resolve, reject}; }); }
    if (action === 'listThreads') return {threads: [{id: 'thread-a'}, {id: 'thread-b', pinnedToTop: saved}]};
    return gateway(action, params);
  };
  const host = mount(); await flush(host);
  const pinned = () => host.result.threads.filter(row => row.pinnedToTop).map(row => row.id);
  const refused = host.result.onPinTaskToTop('thread-b', true); await flush(host);
  assert.deepEqual(pinned(), ['thread-b']);
  answer.reject(new Error('PIN_NOT_SAVED'));
  await assert.rejects(refused); await flush(host);
  assert.deepEqual(pinned(), []);
  const taken = host.result.onPinTaskToTop('thread-b', true);
  saved = true; answer.resolve({});
  await taken; await flush(host);
  assert.deepEqual(pinned(), ['thread-b']);
  assert.deepEqual(sent.at(-1), {operation: 'thread/pinToTop/set', threadId: 'thread-b', pinned: true});
});

test('a draft already waiting in the new conversation is kept', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  runtime.drafts.set('', {threadId: '', revision: 'draft-kept', text: 'Already here', attachments: []});
  const host = mount(); await flush(host);
  host.result.onStartMainAfresh('Plan my week');
  await flush(host);
  assert.equal(host.result.draft, 'Already here');
  assert.equal(runtime.drafts.get('').text, 'Already here');
});

for (const [kind, content] of Object.entries({
  text: {text: 'Already here'},
  photo: {attachments: [{id: 'other-photo', name: 'Other.jpg', mime: 'image/jpeg', size: 12}]},
  plugin: {plugins: [{id: 'weather', name: 'Weather'}]},
})) {
  test(`Continue afresh leaves a failed attachment task for an existing ${kind} draft`, async t => {
    plainChat(t);
    runtime.storage.set(primaryKey, 'thread-a');
    const draft = {threadId: '', revision: 'saved', text: '', attachments: [], plugins: [], ...content};
    runtime.drafts.set('', draft);
    const gateway = runtime.callAgent;
    let restores = 0;
    runtime.callAgent = async (action, params = {}) => {
      if (action === 'composer/restoreTask') { restores++; throw new Error('DRAFT_NOT_EMPTY'); }
      const result = await gateway(action, params);
      if (action === 'readSession') return {...result, request: {prompt: 'Try again', hasAttachments: true}, task: {id: '123', state: 'failed'}};
      return result;
    };
    const host = mount(); await flush(host);
    host.result.onStartMainAfresh('Try again', '123'); await flush(host);
    assert.equal(restores, 0);
    assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.error], ['', '', '']);
    assert.equal(host.result.draft, draft.text);
    assert.deepEqual(runtime.drafts.get(''), draft);
    assert.equal(runtime.storage.get(primaryKey), 'none');
  });
}

test('a text-only failed request keeps a plugin-only draft in the new conversation', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const plugin = {id: 'weather', name: 'Weather'};
  runtime.drafts.set('', {threadId: '', revision: 'plugin-only', text: '', attachments: [], plugins: [plugin]});
  const host = mount(); await flush(host);
  host.result.onStartMainAfresh('Carry this text'); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.draft], ['', '']);
  assert.deepEqual(runtime.drafts.get('').plugins, [plugin]);
});

test('Continue afresh keeps a failed menu photo and its hidden OCR through editing and sending', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const prompt = 'BUILD A MENU APP';
  const photo = {id: 'menu-photo', name: 'menu.jpg', mime: 'image/jpeg', size: 42};
  const gateway = runtime.callAgent;
  runtime.receipt = async ({threadId, requestId}) => ({threadId, requestId, state: 'queued'});
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'readSession' && params.threadId === 'thread-a') {
      return {...await gateway(action, params), request: {prompt, hasAttachments: true}, task: {id: '123', state: 'failed'}};
    }
    if (action === 'composer/restoreTask') {
      assert.deepEqual(params, {threadId: 'thread-a', expectedRevision: '', taskId: '123', afresh: true});
      const stored = {threadId: '', revision: 'restored', text: prompt, attachments: [photo]};
      runtime.drafts.set('', stored);
      return stored;
    }
    return gateway(action, params);
  };
  const host = mount(); await flush(host);
  host.result.onStartMainAfresh(host.result.session.taskFailure.prompt, '123'); await flush(host);
  assert.equal(host.result.draftSessionId, '');
  assert.equal(host.result.draft, prompt);
  assert.deepEqual(host.result.attachments, [photo]);
  host.result.onDraftChange('Build an ordering app'); await flush(host);
  assert.equal(host.result.draft, 'Build an ordering app');
  host.result.onSend(); await flush(host);
  assert.equal(runtime.calls.at(-1).threadId, 'thread-new');
  assert.equal(runtime.calls.at(-1).text, 'Build an ordering app');
  assert.deepEqual(runtime.calls.at(-1).attachmentIds, [photo.id]);
});

test('while TAKU has no thread, a Task stays a Task and going back opens the empty conversation', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const host = mount(); await flush(host);
  host.result.onStartMainAfresh();
  await flush(host);
  host.result.onSelectThread('thread-b');
  await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.isMainChat], ['thread-b', false]);
  host.result.onSelectMainChat();
  await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.isMainChat], ['', '', true]);
  await restartProcess(host);
  // After a restart TAKU is still on its empty conversation.
  const restarted = mount(); await flush(restarted);
  assert.deepEqual([restarted.result.primaryThreadId, restarted.result.draftSessionId, restarted.result.isMainChat], ['', '', true]);
});

test('plugins attached with @ live in the native draft and ride with the submission', async t => {
  reset(t); runtime.target = null;
  const host = mount(); await flush(host);
  assert.equal(host.result.onDraftChange('Design a launch card'), true); await flush(host);
  host.result.onAddPlugin('figma'); await flush(host);
  host.result.onAddPlugin('notion'); await flush(host);
  host.result.onRemovePlugin('notion'); await flush(host);
  assert.deepEqual(host.result.plugins, [{id: 'figma', name: 'FIGMA'}]);
  assert.equal(host.result.draft, 'Design a launch card');
  host.result.onSend(); await flush(host);
  assert.equal(runtime.calls.length, 1);
  assert.deepEqual(runtime.calls[0].pluginIds, ['figma']);
  assert.equal(runtime.calls[0].text, 'Design a launch card');
});

test('a Market plugin refused as BUSY is not taken as attached and is added once the draft can take it', async t => {
  reset(t); runtime.target = null;
  let refuse = true;
  const actions = recordCalls(action => action === 'composer/plugin/add' && refuse ? busy() : undefined);
  const host = mount(); await flush(host);
  host.result.onIncomingPlugin('figma'); await flush(host);
  assert.equal(count(actions, 'composer/plugin/add'), 1);
  assert.deepEqual(host.result.plugins, []);
  assert.match(host.result.error, /Agent is busy/);
  refuse = false;
  await foreground(host);
  assert.equal(count(actions, 'composer/plugin/add'), 2);
  assert.deepEqual(host.result.plugins, [{id: 'figma', name: 'FIGMA'}]);
  assert.equal(host.result.error, '', 'the added plugin clears the refusal it replaces');
  await foreground(host);
  assert.equal(count(actions, 'composer/plugin/add'), 2, 'an added plugin is not added again');
});

test('a further edit after an accepted continuation keeps updating the same Panel at its new version', async t => {
  reset(t);
  const host = mount(); await flush(host);
  await send(host, 'Set Count to 2');
  assert.equal(runtime.calls[0].action, 'continue');
  assert.equal(runtime.calls[0].expectedSourceVersion, 3);
  assert.equal(host.result.panelTarget?.panelId, 'panel-a');
  runtime.panelVersion = 4;
  await send(host, 'Now set Count to 3');
  assert.equal(runtime.calls[1].action, 'continue');
  assert.equal(runtime.calls[1].panelId, 'panel-a');
  assert.equal(runtime.calls[1].expectedSourceVersion, 4);
  host.result.onDetachPanel(); await flush(host);
  await send(host, 'An ordinary message');
  assert.equal(runtime.calls[2].action, 'sendMessage');
  assert.equal(host.result.panelTarget, null);
});

test('a further Panel edit waits for the previous update and refuses while it is still applying', async t => {
  reset(t);
  const host = mount(); await flush(host);
  await send(host, 'Set Count to 2');
  runtime.panelUpdate = {outcome: 'pending'};
  const realTimeout = globalThis.setTimeout;
  globalThis.setTimeout = (fn, _ms, ...rest) => realTimeout(fn, 0, ...rest);
  t.after(() => { globalThis.setTimeout = realTimeout; });
  await send(host, 'Now set Count to 3');
  assert.equal(runtime.calls.length, 1);
  assert.equal(host.result.draft, '');
  // The send is still waiting on the update here. Let it reach its refusal inside this test: left
  // running, it would record an unconfirmed message in the next test's state.
  const refused = () => host.result.optimisticSubmissions.find(request => request.state === 'failed');
  for (const deadline = Date.now() + 5000; !refused() && Date.now() < deadline;) {
    await new Promise(resolve => realTimeout(resolve, 5));
    await flush(host);
  }
  assert.equal(refused()?.error, 'The last Panel change is still being applied. Send again in a moment.');
  assert.equal(runtime.calls.length, 1);
  assert.equal(host.result.draft, 'Now set Count to 3');
});

/** Moves the controller's clock forward (draft restore pauses); the real clock comes back after the test. */
function clock(t) {
  const real = Date.now;
  let offset = 0;
  Date.now = () => real() + offset;
  t.after(() => { Date.now = real; });
  return ms => { offset += ms; };
}
/** Lets timers due at once (a read scheduled with no pause) run, then renders. */
async function settle(host) {
  await new Promise(resolve => setTimeout(resolve, 5));
  await flush(host);
}
/** The conversation Activity stops and starts again, as on leaving the app and coming back. */
async function foreground(host) {
  for (const listener of runtime.visibility) listener(false);
  await flush(host);
  for (const listener of runtime.visibility) listener(true);
  await flush(host);
}
/** Records every gateway action; [answer] may take one over. */
function recordCalls(answer = () => undefined) {
  const gateway = runtime.callAgent, actions = [];
  runtime.callAgent = (action, params = {}) => {
    actions.push([action, params]);
    return answer(action, params) ?? gateway(action, params);
  };
  return actions;
}
const busy = () => Promise.reject(new AgentGatewayError('Gateway busy', 'BUSY'));
const count = (actions, name) => actions.filter(([action]) => action === name).length;

test('a draft read refused as BUSY is restored again on its own, clearing its error without sending anything', async t => {
  reset(t); runtime.target = null;
  const advance = clock(t);
  let refuse = true;
  const actions = recordCalls(action => action === 'composer/read' && refuse ? busy() : undefined);
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'saved', text: 'My saved words', attachments: []});
  const host = mount(); await flush(host);
  assert.match(host.result.error, /draft could not be restored/);
  assert.equal(host.result.draftReady, false);
  refuse = false;
  // A session read right away does not shorten the pause after the failure.
  await foreground(host);
  assert.equal(count(actions, 'composer/read'), 1);
  advance(1000);
  await foreground(host);
  assert.equal(count(actions, 'composer/read'), 2);
  assert.equal(host.result.draftReady, true);
  assert.equal(host.result.error, '');
  assert.equal(host.result.draft, 'My saved words');
  assert.equal(count(actions, 'composer/submit'), 0);
});

test('a draft that keeps failing is retried three times, each after a longer pause, then left to Refresh', async t => {
  reset(t); runtime.target = null;
  const advance = clock(t);
  const actions = recordCalls(action => action === 'composer/read' ? busy() : undefined);
  const host = mount(); await flush(host);
  for (const pause of [1000, 2000, 4000, 8000, 16000]) {
    advance(pause - 1);
    await foreground(host);
    const before = count(actions, 'composer/read');
    advance(1);
    await foreground(host);
    assert.ok(count(actions, 'composer/read') - before <= 1);
  }
  assert.equal(count(actions, 'composer/read'), 4, 'the first read and three retries');
  assert.match(host.result.error, /draft could not be restored/);
  assert.equal(host.result.draftReady, false);
});

test('triggers while a draft retry runs join it instead of reading again', async t => {
  reset(t); runtime.target = null;
  const advance = clock(t);
  const gate = deferred();
  let reads = 0;
  const actions = recordCalls(action => {
    if (action !== 'composer/read') return undefined;
    return ++reads === 1 ? busy() : reads === 2 ? gate.promise : undefined;
  });
  const host = mount(); await flush(host);
  advance(1000);
  await foreground(host);
  assert.equal(host.result.restoring, true);
  await foreground(host);
  await foreground(host);
  assert.equal(count(actions, 'composer/read'), 2);
  gate.resolve({threadId: 'thread-a', revision: 'saved', text: 'Back again', attachments: []});
  await flush(host);
  assert.equal(host.result.draft, 'Back again');
  assert.equal(host.result.draftReady, true);
  assert.equal(host.result.restoring, false);
  assert.equal(count(actions, 'composer/read'), 2);
});

test('a draft retry that finishes after switching conversations is dropped', async t => {
  reset(t); runtime.target = null;
  const advance = clock(t);
  const gate = deferred();
  let reads = 0;
  recordCalls((action, params) => {
    if (action !== 'composer/read' || params.threadId !== 'thread-a') return undefined;
    return ++reads === 1 ? busy() : gate.promise;
  });
  runtime.drafts.set('thread-b', {threadId: 'thread-b', revision: 'b', text: 'Draft of B', attachments: []});
  const host = mount(); await flush(host);
  advance(1000);
  await foreground(host);
  host.result.onSelectThread('thread-b'); await flush(host);
  gate.resolve({threadId: 'thread-a', revision: 'a', text: 'Late draft of A', attachments: []});
  await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-b');
  assert.equal(host.result.draft, 'Draft of B');
  assert.equal(host.result.draftReady, true);
  assert.equal(host.result.error, '');
});

test('Ask Taku from Home waits for the draft and is appended once its restore succeeds', async t => {
  reset(t); runtime.target = null;
  const advance = clock(t);
  let refuse = true;
  recordCalls(action => action === 'composer/read' && refuse ? busy() : undefined);
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'saved', text: 'My note', attachments: []});
  const host = mount(); await flush(host);
  host.result.onIncomingDraft('Plan dinner'); await flush(host);
  assert.equal(host.result.draftReady, false);
  assert.equal(runtime.drafts.get('thread-a').text, 'My note', 'the Home request stays queued');
  refuse = false;
  advance(1000);
  host.result.onIncomingDraft('Book a table'); // its arrival retries the draft restore
  await flush(host);
  assert.equal(host.result.draftReady, true);
  assert.equal(host.result.draft, 'My note\n\nPlan dinner\n\nBook a table');
  assert.equal(runtime.drafts.get('thread-a').text, 'My note\n\nPlan dinner\n\nBook a table');
  await foreground(host);
  assert.equal(host.result.draft, 'My note\n\nPlan dinner\n\nBook a table', 'each request is applied once');
});

test('a pending first frame asked for when opening is not asked for again on coming back to the app', async t => {
  reset(t); runtime.target = null;
  const full = deferred();
  const reads = [];
  recordCalls((action, params) => {
    if (action !== 'readSession') return undefined;
    reads.push(params);
    const thread = {id: 'thread-a', turns: []};
    if (reads.length === 1) return Promise.resolve({thread, native: {ready: false}, nativeStatus: 'pending', historyComplete: true});
    if (reads.length === 2) return full.promise.then(() => ({thread, native: {ready: true}, historyComplete: true}));
    return Promise.resolve({thread, native: {ready: true}, historyComplete: true});
  });
  const host = mount(); await flush(host); await settle(host);
  assert.equal(reads.length, 2, 'the full read after the pending first frame is running');
  await foreground(host); await settle(host);
  assert.ok(reads.length > 2, 'coming back reads the session again');
  assert.equal(reads.filter(params => params.firstFrame).length, 1, 'one first frame per opening');
  host.result.onRefresh(); await flush(host); await settle(host);
  assert.equal(reads.filter(params => params.firstFrame).length, 2, 'a refresh opens the conversation again');
  full.resolve();
});

test('a pending first frame shows the history, holds sends and read marks, and is read in full once', async t => {
  reset(t); runtime.target = null;
  const full = deferred();
  const reads = [];
  const actions = recordCalls((action, params) => {
    if (action !== 'readSession') return undefined;
    reads.push(params);
    const thread = {id: 'thread-a', turns: [{id: 'turn-old', status: 'completed', items: [{id: 'old', type: 'agentMessage', text: 'Earlier answer'}]}]};
    if (reads.length === 1) return Promise.resolve({thread, native: {ready: false}, nativeStatus: 'pending', historyComplete: true});
    if (reads.length === 2) return full.promise.then(() => ({thread, native: {ready: true}, historyComplete: true}));
    return undefined;
  });
  const host = mount(); await flush(host); await settle(host);
  assert.deepEqual(reads.map(({threadId, ...options}) => options), [{refresh: false, firstFrame: true}, {refresh: false}]);
  assert.equal(host.result.session.blocks[0].text, 'Earlier answer');
  assert.equal(host.result.session.nativePending, true);
  assert.equal(host.result.error, '', 'a pending first frame is no runtime error');
  assert.equal(count(actions, 'markThreadRead'), 0);
  assert.equal(host.result.onDraftChange('Reply now'), true); await flush(host);
  host.result.onSend(); await flush(host);
  assert.equal(count(actions, 'composer/submit'), 0, 'an existing conversation takes no message while its state is pending');
  assert.equal(host.result.busy, false);
  full.resolve(); await settle(host);
  assert.equal(host.result.session.nativePending, false);
  assert.equal(host.result.session.ready, true);
  assert.equal(count(actions, 'markThreadRead'), 1);
  assert.equal(reads.length, 2, 'no further first frame');
  host.result.onSend(); await flush(host);
  assert.equal(count(actions, 'composer/submit'), 1);
});

test('a failed full read after a pending first frame shows its error and backs off', async t => {
  reset(t); runtime.target = null;
  const reads = [];
  recordCalls((action, params) => {
    if (action !== 'readSession') return undefined;
    reads.push(params);
    if (reads.length === 1) return Promise.resolve({thread: {id: 'thread-a', turns: []}, native: {ready: false}, nativeStatus: 'pending'});
    return Promise.reject(new AgentGatewayError('Runtime unavailable', 'RUNTIME_UNAVAILABLE'));
  });
  const host = mount(); await flush(host); await settle(host);
  assert.equal(reads.length, 2);
  assert.match(host.result.error, /Agent service is unavailable/);
  assert.equal(reads.every(params => params.refresh !== true), true, 'a pending first frame never refreshes history');
});

test('the empty new conversation sends its first message normally', async t => {
  freshTakuChat(t);
  const actions = recordCalls();
  const host = mount(); await flush(host);
  assert.equal(host.result.draftSessionId, '');
  await send(host, 'Hello');
  assert.equal(count(actions, 'composer/submit'), 1);
  assert.equal(runtime.calls.at(-1).threadId, 'thread-new');
});

test('TAKU opens from this app\'s copy at once; sends there wait for the assistant to confirm it', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const list = deferred();
  const actions = recordCalls(action => action === 'listThreads' ? list.promise : undefined);
  const host = mount(); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a');
  assert.equal(host.result.loading, false);
  assert.ok(actions.some(([action, params]) => action === 'readSession' && params.threadId === 'thread-a'));
  assert.equal(count(actions, 'readMainThread'), 0, 'the listing carries the record');
  assert.deepEqual(actions.find(([action]) => action === 'resumeThread')[1], {threadId: 'thread-a', selectOnly: true});
  await send(host, 'Is this TAKU?');
  assert.equal(count(actions, 'composer/submit'), 0);
  assert.equal(host.result.draft, 'Is this TAKU?');
  list.resolve({data: [{id: 'thread-a'}, {id: 'thread-b'}], mainThread: 'thread-a'}); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a');
  host.result.onSend(); await flush(host);
  assert.equal(count(actions, 'composer/submit'), 1);
  assert.equal(runtime.calls.at(-1).threadId, 'thread-a');
});

test('TAKU moved elsewhere since this app last saw it: the opened copy gives way to the assistant\'s record', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  runtime.drafts.set('thread-b', {threadId: 'thread-b', revision: 'b', text: '', attachments: []});
  const host = mount(); await flush(host);
  runtime.callAgent = (gateway => async (action, params) => action === 'listThreads'
    ? {data: [{id: 'thread-a'}, {id: 'thread-b'}], mainThread: 'thread-b'} : gateway(action, params))(runtime.callAgent);
  await restartProcess(host);
  const restarted = mount(); await flush(restarted);
  assert.deepEqual([restarted.result.primaryThreadId, restarted.result.draftSessionId], ['thread-b', 'thread-b']);
  assert.equal(runtime.storage.get(primaryKey), 'thread-b');
  await send(restarted, 'Into TAKU');
  assert.equal(runtime.calls.at(-1).threadId, 'thread-b');
});

test('an explicit route opens and sends without waiting for the conversation list', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  runtime.threadId = 'thread-b';
  const list = deferred();
  const actions = recordCalls(action => action === 'listThreads' ? list.promise : undefined);
  const host = mount(); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-b');
  await send(host, 'Routed here');
  assert.equal(count(actions, 'composer/submit'), 1);
  assert.equal(runtime.calls.at(-1).threadId, 'thread-b');
  list.resolve({data: [{id: 'thread-a'}, {id: 'thread-b'}], mainThread: 'thread-a'}); await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId], ['thread-a', 'thread-b']);
});

test('a listing that arrives late never replaces the TAKU conversation set meanwhile', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const list = deferred();
  recordCalls(action => action === 'listThreads' ? list.promise : undefined);
  const host = mount(); await flush(host);
  host.result.onStartMainAfresh(); await flush(host);
  assert.equal(host.result.primaryThreadId, '');
  list.resolve({data: [{id: 'thread-a'}], mainThread: 'thread-a'}); await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId], ['', '']);
  assert.equal(runtime.storage.get(primaryKey), 'none');
});

test('an older assistant without the listing\'s record is asked for it on its own', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const actions = recordCalls(action => action === 'readMainThread' ? Promise.resolve({threadId: 'thread-b'}) : undefined);
  const host = mount(); await flush(host);
  assert.equal(count(actions, 'readMainThread'), 1);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId], ['thread-b', 'thread-b']);
});

test('a listing that arrives late without a record never writes the replaced TAKU conversation back', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const list = deferred();
  const actions = recordCalls(action => action === 'listThreads' ? list.promise : undefined);
  const host = mount(); await flush(host);
  host.result.onStartMainAfresh(); await flush(host);
  list.resolve({data: [{id: 'thread-a'}], mainThread: null}); await flush(host);
  assert.deepEqual(actions.filter(([action]) => action === 'setMainThread').map(([, params]) => params.threadId), ['']);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId], ['', '']);
});

test('an older install\'s TAKU is still carried over to an assistant without a record', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const actions = recordCalls(action => action === 'listThreads' ? Promise.resolve({data: [{id: 'thread-a'}], mainThread: null}) : undefined);
  const host = mount(); await flush(host);
  assert.deepEqual(actions.filter(([action]) => action === 'setMainThread').map(([, params]) => params.threadId), ['thread-a']);
  assert.equal(host.result.draftSessionId, 'thread-a');
});

test('Ask Taku from Home waits while TAKU is opened from this app\'s copy and goes into the conversation the listing names', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'a', text: 'Notes in A', attachments: []});
  runtime.drafts.set('thread-b', {threadId: 'thread-b', revision: 'b', text: '', attachments: []});
  const list = deferred();
  recordCalls(action => action === 'listThreads' ? list.promise : undefined);
  const host = mount(); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.draftReady], ['thread-a', true]);
  host.result.onIncomingDraft('Plan dinner');
  host.result.onIncomingPlugin('figma');
  await flush(host);
  assert.equal(runtime.drafts.get('thread-a').text, 'Notes in A', 'nothing goes into the unconfirmed conversation');
  assert.equal(runtime.drafts.get('thread-a').plugins, undefined);
  assert.equal(host.result.draft, 'Notes in A');
  list.resolve({data: [{id: 'thread-a'}, {id: 'thread-b'}], mainThread: 'thread-b'}); await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId], ['thread-b', 'thread-b']);
  assert.equal(host.result.draft, 'Plan dinner');
  assert.deepEqual(host.result.plugins, [{id: 'figma', name: 'FIGMA'}]);
  assert.equal(runtime.drafts.get('thread-b').text, 'Plan dinner');
  assert.equal(runtime.drafts.get('thread-a').text, 'Notes in A');
});

test('Ask Taku from Home goes into the opened conversation once the listing confirms it', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const list = deferred();
  recordCalls(action => action === 'listThreads' ? list.promise : undefined);
  const host = mount(); await flush(host);
  host.result.onIncomingDraft('Plan dinner'); await flush(host);
  assert.equal(host.result.draft, '');
  list.resolve({data: [{id: 'thread-a'}, {id: 'thread-b'}], mainThread: 'thread-a'}); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a');
  assert.equal(host.result.draft, 'Plan dinner');
});

test('a sidebar listing that names TAKU first is never undone by the startup listing returning later without a record', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const startup = deferred();
  let listings = 0;
  const actions = recordCalls(action => action === 'listThreads' && listings++ === 0 ? startup.promise
    : action === 'listThreads' ? Promise.resolve({data: [{id: 'thread-a'}, {id: 'thread-b'}], mainThread: 'thread-b'}) : undefined);
  const host = mount(); await flush(host);
  host.result.onOpenHistory(); await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId], ['thread-b', 'thread-b']);
  startup.resolve({data: [{id: 'thread-a'}, {id: 'thread-b'}], mainThread: null}); await flush(host);
  assert.equal(actions.some(([action, params]) => action === 'setMainThread' && params.threadId === 'thread-a'), false);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId], ['thread-b', 'thread-b']);
  assert.equal(runtime.storage.get(primaryKey), 'thread-b');
});

test('Home text and a plugin wait through a superseded startup listing and go into the conversation the latest listing names', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'a', text: 'Notes in A', attachments: []});
  runtime.drafts.set('thread-b', {threadId: 'thread-b', revision: 'b', text: '', attachments: []});
  const lists = [deferred(), deferred()];
  let listings = 0;
  const actions = recordCalls(action => action === 'listThreads' ? lists[listings++].promise : undefined);
  const host = mount(); await flush(host);
  host.result.onIncomingDraft('Plan dinner');
  host.result.onIncomingPlugin('figma');
  host.result.onOpenHistory();
  await flush(host);
  const named = {data: [{id: 'thread-a'}, {id: 'thread-b'}], mainThread: 'thread-b'};
  lists[0].resolve(named); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a', 'a superseded listing moves nothing');
  assert.equal(host.result.draft, 'Notes in A');
  assert.deepEqual(runtime.drafts.get('thread-a'), {threadId: 'thread-a', revision: 'a', text: 'Notes in A', attachments: []});
  assert.equal(runtime.drafts.get('thread-b').text, '');
  assert.equal(count(actions, 'composer/plugin/add'), 0);
  lists[1].resolve(named); await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId], ['thread-b', 'thread-b']);
  assert.equal(host.result.draft, 'Plan dinner');
  assert.deepEqual(host.result.plugins, [{id: 'figma', name: 'FIGMA'}]);
  assert.equal(runtime.drafts.get('thread-b').text, 'Plan dinner');
  assert.deepEqual(runtime.drafts.get('thread-a'), {threadId: 'thread-a', revision: 'a', text: 'Notes in A', attachments: []});
});

test('Home text waits while neither the listing nor the assistant\'s record can be read, and goes in once a listing confirms TAKU', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'a', text: 'Notes in A', attachments: []});
  let unreachable = true;
  const actions = recordCalls(action => action === 'listThreads' ? unreachable ? busy() : Promise.resolve({data: [{id: 'thread-a'}], mainThread: 'thread-a'})
    : action === 'readMainThread' && unreachable ? busy() : undefined);
  const host = mount(); await flush(host);
  assert.equal(count(actions, 'readMainThread'), 1, 'the assistant is asked on its own when the list fails');
  host.result.onIncomingDraft('Plan dinner'); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a');
  assert.equal(host.result.draft, 'Notes in A');
  assert.equal(runtime.drafts.get('thread-a').text, 'Notes in A', 'nothing goes into the unconfirmed conversation');
  unreachable = false;
  host.result.onOpenHistory(); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a');
  assert.equal(host.result.draft, 'Notes in A\n\nPlan dinner');
  assert.equal(runtime.drafts.get('thread-a').text, 'Notes in A\n\nPlan dinner');
});

test('a first message whose new conversation cannot restore its draft yet clears the bar once the restore succeeds', async t => {
  freshTakuChat(t);
  const advance = clock(t);
  let refuse = true;
  const actions = recordCalls((action, params) => action === 'composer/read' && params.threadId === 'thread-new' && refuse ? busy() : undefined);
  const host = mount(); await flush(host);
  await send(host, 'Hello there');
  assert.equal(count(actions, 'createThread'), 1);
  assert.equal(host.result.draftSessionId, 'thread-new');
  assert.equal(host.result.draftReady, false);
  assert.match(host.result.error, /draft could not be restored/);
  refuse = false;
  advance(1000);
  await foreground(host);
  assert.equal(host.result.error, '');
  assert.equal(host.result.draftReady, true);
  assert.equal(host.result.draft, 'Hello there');
  assert.equal(count(actions, 'composer/submit'), 0, 'nothing is sent on its own');
});

const setMainThreads = actions => actions.filter(([action]) => action === 'setMainThread').map(([, params]) => params.threadId);

test('a retry while TAKU is opened from this app\'s copy sends nothing; the request stays with its conversation and is retried there once chosen', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'a', text: 'Book a table', attachments: []});
  runtime.drafts.set('thread-b', {threadId: 'thread-b', revision: 'b', text: '', attachments: []});
  const unconfirmed = JSON.stringify({threadId: 'thread-a', text: 'Book a table', requestId: 'request-old', action: 'sendMessage', draftRevision: 'a', attachmentIds: []});
  runtime.storage.set(pendingKey('thread-a'), unconfirmed);
  const list = deferred();
  const actions = recordCalls(action => action === 'listThreads' ? list.promise : undefined);
  const submits = () => actions.filter(([action]) => action === 'composer/submit').map(([, params]) => [params.threadId, params.requestId]);
  const host = mount(); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.pendingSubmission?.requestId], ['thread-a', 'request-old']);
  assert.equal(host.result.deliveryHeld, true, 'the screen holds Retry back');
  host.result.onRetrySubmission(); await flush(host);
  assert.deepEqual(submits(), []);
  list.resolve({data: [{id: 'thread-a'}, {id: 'thread-b'}], mainThread: 'thread-b'}); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-b');
  host.result.onRetrySubmission(); await flush(host);
  assert.deepEqual(submits(), []);
  assert.equal(runtime.storage.get(pendingKey('thread-a')), unconfirmed, 'the unconfirmed request is kept');
  host.result.onSelectThread('thread-a'); await flush(host);
  assert.deepEqual([host.result.pendingSubmission?.requestId, host.result.deliveryHeld], ['request-old', false]);
  host.result.onRetrySubmission(); await flush(host);
  assert.deepEqual(submits(), [['thread-a', 'request-old']]);
  assert.equal(runtime.storage.has(pendingKey('thread-a')), false);
});

test('TAKU\'s copy the listing no longer has is never written back: the startup rule picks TAKU and Home text waits for it', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'a', text: 'Notes in A', attachments: []});
  runtime.drafts.set('thread-b', {threadId: 'thread-b', revision: 'b', text: '', attachments: []});
  const list = deferred();
  const actions = recordCalls(action => action === 'listThreads' ? list.promise : undefined);
  const host = mount(); await flush(host);
  host.result.onIncomingDraft('Plan dinner'); await flush(host);
  assert.equal(runtime.drafts.get('thread-a').text, 'Notes in A');
  list.resolve({data: [{id: 'thread-b'}], mainThread: null}); await flush(host);
  assert.deepEqual(setMainThreads(actions), ['thread-b']);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId], ['thread-b', 'thread-b']);
  assert.equal(runtime.storage.get(primaryKey), 'thread-b');
  assert.equal(host.result.draft, 'Plan dinner');
  assert.equal(runtime.drafts.get('thread-b').text, 'Plan dinner');
  assert.equal(runtime.drafts.get('thread-a').text, 'Notes in A');
});

test('TAKU\'s copy gone from an empty listing leaves TAKU without a thread, and Home text goes into its empty conversation', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'a', text: 'Notes in A', attachments: []});
  const list = deferred();
  const actions = recordCalls(action => action === 'listThreads' ? list.promise : undefined);
  const host = mount(); await flush(host);
  host.result.onIncomingDraft('Plan dinner'); await flush(host);
  list.resolve({data: [], mainThread: null}); await flush(host);
  assert.deepEqual(setMainThreads(actions), ['']);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId], ['', '']);
  assert.equal(runtime.storage.get(primaryKey), 'none');
  assert.equal(host.result.draft, 'Plan dinner');
  assert.equal(runtime.drafts.get('thread-a').text, 'Notes in A');
});

test('an older install\'s TAKU the listing still has is carried over once and takes Home text once confirmed', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'a', text: 'Notes in A', attachments: []});
  const list = deferred();
  const actions = recordCalls(action => action === 'listThreads' ? list.promise : undefined);
  const host = mount(); await flush(host);
  host.result.onIncomingDraft('Plan dinner'); await flush(host);
  assert.equal(host.result.draft, 'Notes in A');
  list.resolve({data: [{id: 'thread-a'}, {id: 'thread-b'}], mainThread: null}); await flush(host);
  assert.deepEqual(setMainThreads(actions), ['thread-a']);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId], ['thread-a', 'thread-a']);
  assert.equal(host.result.draft, 'Notes in A\n\nPlan dinner');
  host.result.onOpenHistory(); await flush(host);
  assert.deepEqual(setMainThreads(actions), ['thread-a'], 'carried over once');
});

test('a Market plugin refused in one conversation is never added to another, and goes in once its own is open again', async t => {
  reset(t); runtime.target = null;
  let refuse = true;
  const actions = recordCalls(action => action === 'composer/plugin/add' && refuse ? busy() : undefined);
  const adds = () => actions.filter(([action]) => action === 'composer/plugin/add').map(([, params]) => params.threadId);
  runtime.drafts.set('thread-b', {threadId: 'thread-b', revision: 'b', text: '', attachments: []});
  const host = mount(); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a');
  host.result.onIncomingPlugin('figma'); await flush(host);
  assert.deepEqual(adds(), ['thread-a']);
  refuse = false;
  host.result.onSelectThread('thread-b'); await flush(host);
  await foreground(host);
  assert.deepEqual(adds(), ['thread-a'], 'nothing is added to B');
  assert.deepEqual([host.result.draftSessionId, host.result.plugins], ['thread-b', []]);
  assert.equal(runtime.drafts.get('thread-b').plugins, undefined);
  host.result.onSelectThread('thread-a'); await flush(host);
  assert.deepEqual(adds(), ['thread-a', 'thread-a']);
  assert.deepEqual(host.result.plugins, [{id: 'figma', name: 'FIGMA'}]);
  await foreground(host);
  assert.equal(adds().length, 2, 'an added plugin is not added again');
});

/** Holds back the timers of the given [delays] for the test to fire; every other timer runs as usual. */
function heldTimers(t, delays) {
  const real = {setTimeout: globalThis.setTimeout, clearTimeout: globalThis.clearTimeout};
  const held = new Map();
  globalThis.setTimeout = (fire, ms, ...args) => {
    if (!delays.includes(ms)) return real.setTimeout(fire, ms, ...args);
    const id = {heldFor: ms};
    held.set(id, fire);
    return id;
  };
  globalThis.clearTimeout = id => { if (!held.delete(id)) real.clearTimeout(id); };
  t.after(() => { Object.assign(globalThis, real); });
  return {
    pending: () => [...held.keys()].map(id => id.heldFor),
    fire(ms) { for (const [id, fire] of held) if (id.heldFor === ms) { held.delete(id); fire(); } },
  };
}

test('a new conversation whose draft read was refused is restored by its own timer, with nothing else asking', async t => {
  freshTakuChat(t);
  const timers = heldTimers(t, [1000, 2000, 4000]);
  let refuse = true;
  const actions = recordCalls((action, params) => action === 'composer/read' && params.threadId === '' && refuse ? busy() : undefined);
  runtime.drafts.set('', {threadId: '', revision: 'new', text: 'Half a thought', attachments: []});
  const host = mount(); await flush(host);
  assert.equal(host.result.draftSessionId, '');
  assert.equal(host.result.draftReady, false);
  assert.match(host.result.error, /draft could not be restored/);
  assert.deepEqual(timers.pending(), [1000]);
  refuse = false;
  timers.fire(1000); await flush(host);
  assert.equal(count(actions, 'composer/read'), 2);
  assert.equal(host.result.draftReady, true);
  assert.equal(host.result.error, '');
  assert.equal(host.result.draft, 'Half a thought');
  assert.equal(count(actions, 'composer/submit'), 0);
  assert.deepEqual(timers.pending(), [], 'nothing is scheduled after it succeeded');
});

test('the retry a refused draft read scheduled ends when the conversation changes or the screen goes away', async t => {
  freshTakuChat(t);
  const timers = heldTimers(t, [1000, 2000, 4000]);
  const actions = recordCalls((action, params) => action === 'composer/read' && params.threadId === '' ? busy() : undefined);
  const newReads = () => actions.filter(([action, params]) => action === 'composer/read' && params.threadId === '').length;
  const host = mount(); await flush(host);
  assert.deepEqual(timers.pending(), [1000]);
  // Off screen, the conversation switched to runs no polls of its own.
  for (const listener of runtime.visibility) listener(false);
  await flush(host);
  host.result.onSelectThread('thread-b'); await flush(host);
  assert.deepEqual(timers.pending(), [], 'switching cancels it');
  assert.equal(host.result.draftReady, true);
  host.result.onSelectThread(''); await flush(host);
  assert.deepEqual(timers.pending(), [1000]);
  host.unmount();
  assert.deepEqual(timers.pending(), [], 'leaving cancels it');
  assert.equal(newReads(), 2);
  assert.equal(count(actions, 'composer/submit'), 0);
});

test('an unconfirmed request in an existing conversation is neither retried nor released before its first session read returns', async t => {
  reset(t); runtime.target = null;
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'a', text: 'Book a table', attachments: []});
  const unconfirmed = JSON.stringify({threadId: 'thread-a', text: 'Book a table', requestId: 'request-old', action: 'sendMessage', draftRevision: 'a', attachmentIds: []});
  runtime.storage.set(pendingKey('thread-a'), unconfirmed);
  const firstRead = deferred(), gateway = runtime.callAgent;
  let reads = 0;
  const actions = recordCalls((action, params) => action === 'readSession' && reads++ === 0 ? firstRead.promise.then(() => gateway(action, params)) : undefined);
  const submits = () => actions.filter(([action]) => action === 'composer/submit').map(([, params]) => [params.threadId, params.requestId]);
  const host = mount(); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.draftReady, host.result.loading], ['thread-a', true, true]);
  assert.equal(host.result.pendingSubmission?.requestId, 'request-old');
  assert.equal(host.result.deliveryHeld, true, 'the screen holds Retry and Continue back');
  host.result.onRetrySubmission(); await flush(host);
  host.result.onContinueWithoutResending(); await flush(host);
  assert.deepEqual(submits(), []);
  assert.equal(host.result.pendingSubmission?.requestId, 'request-old', 'the unconfirmed request is not released');
  assert.equal(runtime.storage.get(pendingKey('thread-a')), unconfirmed);
  firstRead.resolve(); await flush(host);
  assert.deepEqual([host.result.loading, host.result.deliveryHeld], [false, false]);
  host.result.onRetrySubmission(); await flush(host);
  assert.deepEqual(submits(), [['thread-a', 'request-old']]);
  assert.equal(runtime.storage.has(pendingKey('thread-a')), false);
});

/** A streamed snapshot of [threadId] with one earlier answer, as the session relay sends it on subscribing. */
function streamSnapshot(threadId) {
  const turns = [{id: 'turn-old', status: 'completed', items: [{id: 'old', type: 'agentMessage', text: 'Earlier answer'}]}];
  const events = [{schema: 'taku.session-events/1', brokerEpoch: 'epoch', threadId, seq: 0, method: 'session/snapshot', params: {thread: {id: threadId, turns}}}];
  for (const {threadId: subscribed, listener} of runtime.subscribers) if (subscribed === threadId) listener({events});
}
/** An existing conversation whose first session read waits for [firstRead]: actions shows each gateway call. */
function firstReadWaits(t, firstRead) {
  reset(t); runtime.target = null;
  const gateway = runtime.callAgent;
  let reads = 0;
  return recordCalls((action, params) => action === 'readSession' && reads++ === 0 ? firstRead.promise.then(() => gateway(action, params)) : undefined);
}

test('a streamed snapshot before the first session read shows the history but sends nothing until that read returns', async t => {
  const firstRead = deferred();
  const actions = firstReadWaits(t, firstRead);
  const host = mount(); await flush(host);
  assert.equal(host.result.onDraftChange('Reply now'), true); await flush(host);
  streamSnapshot('thread-a'); await flush(host);
  assert.equal(host.result.session.blocks[0].text, 'Earlier answer');
  assert.deepEqual([host.result.loading, host.result.session.ready, host.result.deliveryHeld], [false, false, true]);
  host.result.onSend(); await flush(host);
  assert.equal(count(actions, 'composer/submit'), 0, 'the snapshot carries no runtime state');
  firstRead.resolve(); await flush(host);
  assert.equal(host.result.deliveryHeld, false);
  host.result.onSend(); await flush(host);
  assert.equal(count(actions, 'composer/submit'), 1);
});

test('a streamed snapshot before the first session read neither retries nor releases an unconfirmed request', async t => {
  const firstRead = deferred();
  const actions = firstReadWaits(t, firstRead);
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'a', text: 'Book a table', attachments: []});
  const unconfirmed = JSON.stringify({threadId: 'thread-a', text: 'Book a table', requestId: 'request-old', action: 'sendMessage', draftRevision: 'a', attachmentIds: []});
  runtime.storage.set(pendingKey('thread-a'), unconfirmed);
  const host = mount(); await flush(host);
  streamSnapshot('thread-a'); await flush(host);
  assert.deepEqual([host.result.loading, host.result.session.ready, host.result.deliveryHeld], [false, false, true]);
  host.result.onRetrySubmission(); await flush(host);
  host.result.onContinueWithoutResending(); await flush(host);
  assert.deepEqual([count(actions, 'composer/submit'), count(actions, 'composer/release')], [0, 0]);
  assert.equal(host.result.pendingSubmission?.requestId, 'request-old');
  assert.equal(runtime.storage.get(pendingKey('thread-a')), unconfirmed);
  firstRead.resolve(); await flush(host);
  assert.equal(host.result.deliveryHeld, false);
  host.result.onRetrySubmission(); await flush(host);
  assert.deepEqual(actions.filter(([action]) => action === 'composer/submit').map(([, params]) => params.requestId), ['request-old']);
});

test('without a route or a copy of TAKU, a sidebar listing that settles on no TAKU thread takes Home text and a plugin before the startup listing returns', async t => {
  plainChat(t);
  const lists = [deferred(), deferred()];
  let listings = 0;
  const actions = recordCalls(action => action === 'listThreads' ? lists[listings++].promise : undefined);
  const host = mount(); await flush(host);
  host.result.onIncomingDraft('Plan dinner');
  host.result.onIncomingPlugin('figma');
  host.result.onOpenHistory(); await flush(host);
  assert.equal(host.result.deliveryHeld, true);
  const none = {data: [{id: 'thread-a'}], mainThread: ''};
  lists[1].resolve(none); await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.draftReady, host.result.deliveryHeld], ['', '', true, false]);
  assert.equal(host.result.draft, 'Plan dinner');
  assert.deepEqual(host.result.plugins, [{id: 'figma', name: 'FIGMA'}]);
  lists[0].resolve(none); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.draft], ['', 'Plan dinner'], 'the startup listing opens nothing again');
  assert.equal(count(actions, 'composer/plugin/add'), 1);
});

test('without a route or a copy of TAKU, Home text and a plugin wait through a superseded startup listing and go into the conversation the latest listing names', async t => {
  plainChat(t);
  runtime.drafts.set('thread-b', {threadId: 'thread-b', revision: 'b', text: '', attachments: []});
  const lists = [deferred(), deferred()];
  let listings = 0;
  const actions = recordCalls(action => action === 'listThreads' ? lists[listings++].promise : undefined);
  const intoEmpty = () => actions.filter(([action, params]) => params.threadId === '' && ['composer/write', 'composer/import', 'composer/plugin/add'].includes(action));
  const host = mount(); await flush(host);
  host.result.onIncomingDraft('Plan dinner');
  host.result.onIncomingPlugin('figma');
  host.result.onOpenHistory();
  await flush(host);
  const named = {data: [{id: 'thread-a'}, {id: 'thread-b'}], mainThread: 'thread-b'};
  lists[0].resolve(named); await flush(host);
  assert.equal(host.result.draftSessionId, '');
  assert.equal(host.result.deliveryHeld, true, 'the empty conversation takes nothing before TAKU is settled');
  host.result.onSend(); await flush(host);
  assert.deepEqual(intoEmpty(), []);
  assert.equal(count(actions, 'composer/submit'), 0);
  lists[1].resolve(named); await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.deliveryHeld], ['thread-b', 'thread-b', false]);
  assert.equal(host.result.draft, 'Plan dinner');
  assert.deepEqual(host.result.plugins, [{id: 'figma', name: 'FIGMA'}]);
  assert.equal(runtime.drafts.get('thread-b').text, 'Plan dinner');
  assert.deepEqual(intoEmpty(), [], 'nothing went into the empty conversation');
});

test('without a route or a copy of TAKU, a listing that settles on no TAKU thread lets Home text into the empty conversation', async t => {
  plainChat(t);
  const list = deferred();
  const actions = recordCalls(action => action === 'listThreads' ? list.promise : undefined);
  const host = mount(); await flush(host);
  host.result.onIncomingDraft('Plan dinner'); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.draft, host.result.deliveryHeld], ['', '', true]);
  list.resolve({data: [], mainThread: null}); await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.deliveryHeld], ['', '', false]);
  assert.equal(host.result.draft, 'Plan dinner');
  assert.deepEqual(setMainThreads(actions), [], 'a device that never had TAKU records nothing');
});

test('a listing that answers after the screen went away records no TAKU conversation', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const list = deferred();
  const actions = recordCalls(action => action === 'listThreads' ? list.promise : undefined);
  const host = mount(); await flush(host);
  host.unmount();
  list.resolve({data: [{id: 'thread-a'}], mainThread: null}); await flush(host);
  assert.deepEqual(setMainThreads(actions), []);
});

const photo = id => ({id, name: `${id}.jpg`, mime: 'image/jpeg', size: 12});
/**
 * A gateway as strict as the real one about new conversations: every createThread is another
 * thread, listed from then on, and `composer/move` leaves only from a draft without a thread, at its
 * current revision, into a draft nothing was written to. [main] is the assistant's record of TAKU's
 * conversation (null: never recorded). The picker attaches one photo per use.
 */
function newTaskGateway(t, {main = 'thread-a', threads = ['thread-a', 'thread-b']} = {}) {
  reset(t);
  runtime.target = null; runtime.threadId = '';
  if (main !== null) runtime.storage.set(primaryKey, main || 'none');
  const listed = [...threads], gateway = runtime.callAgent;
  let created = 0;
  const empty = threadId => ({threadId, revision: '', text: '', attachments: []});
  runtime.receipt = async ({threadId, requestId}) => ({threadId, requestId, state: 'queued'});
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'createThread') {
      const id = `created-${++created}`;
      listed.unshift(id);
      return {thread: {id}};
    }
    if (action === 'setMainThread') { main = params.threadId; return {}; }
    if (action === 'listThreads') return {threads: listed.map(id => ({id})), mainThread: main && !listed.includes(main) ? null : main};
    if (action === 'composer/move') {
      const source = runtime.drafts.get(params.threadId) ?? empty(params.threadId);
      assert.ok(['', NEW_TASK].includes(params.threadId), 'the native draft of a conversation cannot be moved');
      if (source.revision !== params.revision) throw new AgentGatewayError('Draft changed', 'DRAFT_REVISION_CONFLICT');
      if (runtime.drafts.has(params.targetThreadId)) throw new AgentGatewayError('Occupied', 'DRAFT_TARGET_OCCUPIED');
      const moved = {...source, threadId: params.targetThreadId, revision: `draft-${++runtime.sequence}`};
      runtime.drafts.set(params.threadId, {...empty(params.threadId), revision: `draft-${++runtime.sequence}`});
      runtime.drafts.set(params.targetThreadId, moved);
      return moved;
    }
    if (action === 'composer/removeAttachment') {
      const draft = runtime.drafts.get(params.threadId);
      const next = {...draft, attachments: draft.attachments.filter(item => item.id !== params.attachmentId), revision: `draft-${++runtime.sequence}`};
      runtime.drafts.set(params.threadId, next);
      return next;
    }
    if (action === 'composer/submit') {
      const receipt = await gateway(action, params);
      const draft = runtime.drafts.get(params.threadId);
      runtime.drafts.set(params.threadId, {...draft, attachments: [], plugins: []});
      return receipt;
    }
    return gateway(action, params);
  };
  let photos = 0;
  runtime.pick = async (_kind, threadId, revision) => {
    const draft = runtime.drafts.get(threadId) ?? empty(threadId);
    assert.equal(revision, draft.revision);
    const next = {...draft, attachments: [...draft.attachments, photo(`photo-${++photos}`)], revision: `draft-${++runtime.sequence}`};
    runtime.drafts.set(threadId, next);
    return {ok: true, result: next};
  };
  return recordCalls();
}
const newTask = async host => { host.result.onNewTask(); await flush(host); };
const page = host => [host.result.draftSessionId, host.result.isMainChat, host.result.draft];
const words = id => runtime.drafts.get(id)?.text ?? '';

test('New task shows an empty page at once and creates nothing until a message is sent', async t => {
  const actions = newTaskGateway(t);
  const host = mount(); await flush(host);
  await type(host, 'For TAKU');
  runtime.keyScans = 0;
  host.result.onNewTask(); host.Render();
  assert.deepEqual(page(host), [NEW_TASK, false, ''], 'the page is there before any gateway answer');
  assert.equal(host.result.loading, false);
  await flush(host);
  assert.equal(host.result.draftReady, true);
  assert.equal(host.result.deliveryHeld, false);
  assert.equal(runtime.keyScans, 0);
  assert.equal(runtime.threadId, '', 'native selects no thread');
  host.result.onSelectMainChat(); await flush(host);
  assert.deepEqual(page(host), ['thread-a', true, 'For TAKU']);
  await newTask(host);
  host.result.onSelectThread('thread-b'); await flush(host);
  assert.deepEqual(page(host), ['thread-b', false, '']);
  assert.equal(count(actions, 'createThread'), 0);
  assert.deepEqual(host.result.threads.map(thread => thread.id), ['thread-a', 'thread-b']);
  for (const [action, {threadId}] of actions)
    if (!action.startsWith('composer/')) assert.notEqual(threadId, NEW_TASK, `${action} never sees the page as a thread`);
});

async function type(host, text) {
  assert.equal(host.result.onDraftChange(text), true);
  await flush(host);
}

test('the first message of a new task creates its thread, and TAKU stays TAKU', async t => {
  const actions = newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  const firstPage = host.result.conversationKey;
  runtime.keyScans = 0;
  await send(host, 'Book a table');
  assert.equal(count(actions, 'createThread'), 1);
  assert.deepEqual(runtime.calls.map(call => [call.threadId, call.text]), [['created-1', 'Book a table']]);
  assert.deepEqual([...page(host), host.result.primaryThreadId], ['created-1', false, '', 'thread-a']);
  assert.equal(host.result.conversationKey, firstPage, 'the page becomes the conversation');
  assert.equal(runtime.keyScans, 0, 'a new thread has no old drafts to look for');
  assert.equal(runtime.threadId, 'created-1');
  assert.equal(count(actions, 'setMainThread'), 0);
  await newTask(host);
  assert.deepEqual(page(host), [NEW_TASK, false, '']);
  assert.notEqual(host.result.conversationKey, firstPage, 'the next page is another conversation');
  assert.deepEqual(host.result.optimisticSubmissions, []);
  await send(host, 'Rent a car');
  assert.equal(runtime.calls.at(-1).threadId, 'created-2');
});

test('an existing conversation still looks for drafts an earlier version left', async t => {
  newTaskGateway(t);
  runtime.storage.set(draftKey('thread-b'), 'Old words');
  const host = mount(); await flush(host);
  runtime.keyScans = 0;
  host.result.onSelectThread('thread-b'); await flush(host);
  assert.equal(host.result.draft, 'Old words');
  assert.equal(runtime.storage.has(draftKey('thread-b')), false);
  assert.equal(runtime.keyScans, 1);
});

for (const timing of ['before', 'after']) {
  test(`on a fresh device a new task sent ${timing} the first listing never becomes TAKU, now or after a restart`, async t => {
    newTaskGateway(t, {main: null, threads: []});
    const gate = deferred(), gateway = runtime.callAgent;
    // The listing answers with what exists as it returns.
    runtime.callAgent = async (action, params) => {
      if (action === 'listThreads' && timing === 'before') await gate.promise;
      return gateway(action, params);
    };
    const host = mount(); await flush(host);
    await newTask(host);
    await send(host, 'Book a table');
    assert.deepEqual([host.result.draftSessionId, host.result.primaryThreadId], ['created-1', '']);
    assert.equal(runtime.storage.get(primaryKey), 'none', 'recorded before any listing');
    gate.resolve(); await flush(host);
    host.result.onOpenHistory(); await flush(host);
    assert.deepEqual([host.result.draftSessionId, host.result.primaryThreadId, host.result.isMainChat], ['created-1', '', false]);
    await restartProcess(host);
    runtime.threadId = ''; // a new process has no route
    const restarted = mount(); await flush(restarted);
    assert.deepEqual([...page(restarted), restarted.result.primaryThreadId], ['', true, '', '']);
    await send(restarted, 'Hello TAKU');
    assert.deepEqual([restarted.result.draftSessionId, restarted.result.primaryThreadId], ['created-2', 'created-2']);
  });
}

test('an older install\'s conversation, not the new task, becomes TAKU when the listing arrives late', async t => {
  newTaskGateway(t, {main: null, threads: ['thread-old']});
  const gate = deferred(), gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'listThreads') await gate.promise;
    return gateway(action, params);
  };
  const host = mount(); await flush(host);
  await newTask(host);
  await send(host, 'Book a table');
  gate.resolve(); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.primaryThreadId], ['created-1', 'thread-old']);
  assert.equal(runtime.storage.get(primaryKey), 'thread-old');
});

test('New task opened before startup finished still learns which conversation is TAKU', async t => {
  newTaskGateway(t);
  const host = mount();
  host.result.onNewTask(); await flush(host);
  assert.deepEqual([...page(host), host.result.primaryThreadId], [NEW_TASK, false, '', 'thread-a']);
  assert.ok(host.result.threads);
});

test('text, plugins, attachments and dictation of a new task go with it and stay out of TAKU and Home\'s draft', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await type(host, 'For TAKU');
  await newTask(host);
  await type(host, 'Plan');
  assert.equal(await host.result.onDictationDraftChange('Plan a trip', {threadId: NEW_TASK, revision: host.result.draftRevision, text: 'Plan'}), true);
  await flush(host);
  host.result.onAddPlugin('maps'); await flush(host);
  await host.result.onPickAttachment('image'); await flush(host);
  await host.result.onPickAttachment('image'); await flush(host);
  host.result.onRemoveAttachment('photo-1'); await flush(host);
  assert.deepEqual(host.result.attachments, [photo('photo-2')]);
  assert.equal(runtime.drafts.has(''), false, 'nothing of the page is in the draft Home shows and sends');
  host.result.onSelectMainChat(); await flush(host);
  assert.deepEqual([...page(host), host.result.attachments, host.result.plugins], ['thread-a', true, 'For TAKU', [], []]);
  // The page is as it was left, also after a restart.
  await restartProcess(host);
  const restarted = mount(); await flush(restarted);
  await newTask(restarted);
  assert.deepEqual([restarted.result.draft, restarted.result.attachments, restarted.result.plugins],
    ['Plan a trip', [photo('photo-2')], [{id: 'maps', name: 'MAPS'}]]);
  restarted.result.onSend(); await flush(restarted);
  const sent = runtime.calls.at(-1);
  assert.deepEqual([sent.threadId, sent.text, sent.attachmentIds, sent.pluginIds], ['created-1', 'Plan a trip', ['photo-2'], ['maps']]);
  await newTask(restarted);
  assert.deepEqual([restarted.result.draft, restarted.result.attachments, restarted.result.plugins], ['', [], []]);
  restarted.result.onSelectMainChat(); await flush(restarted);
  assert.deepEqual(page(restarted), ['thread-a', true, 'For TAKU']);
});

test('while TAKU has no thread, its unsent message and the new task\'s are kept and sent apart', async t => {
  newTaskGateway(t, {main: ''});
  const host = mount(); await flush(host);
  await type(host, 'For TAKU');
  await newTask(host);
  assert.deepEqual(page(host), [NEW_TASK, false, '']);
  await type(host, 'For the task');
  await host.result.onPickAttachment('image'); await flush(host);
  host.result.onSelectMainChat(); await flush(host);
  assert.deepEqual([...page(host), host.result.attachments], ['', true, 'For TAKU', []]);
  await host.result.onPickAttachment('image'); await flush(host);
  assert.deepEqual(host.result.attachments, [photo('photo-2')], 'both hold a photo of their own');
  await newTask(host);
  assert.deepEqual(host.result.attachments, [photo('photo-1')]);
  host.result.onSend(); await flush(host);
  let sent = runtime.calls.at(-1);
  assert.deepEqual([sent.threadId, sent.text, sent.attachmentIds], ['created-1', 'For the task', ['photo-1']]);
  assert.equal(host.result.primaryThreadId, '');
  host.result.onSelectMainChat(); await flush(host);
  assert.deepEqual(page(host), ['', true, 'For TAKU']);
  host.result.onSend(); await flush(host);
  sent = runtime.calls.at(-1);
  assert.deepEqual([sent.threadId, sent.text, sent.attachmentIds], ['created-2', 'For TAKU', ['photo-2']]);
  assert.equal(host.result.primaryThreadId, 'created-2');
});

test('a new task whose thread cannot be created keeps its message for another attempt', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  await host.result.onPickAttachment('image'); await flush(host);
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'createThread') throw new AgentGatewayError('Runtime unavailable', 'RUNTIME_UNAVAILABLE');
    return gateway(action, params);
  };
  await send(host, 'Book a table');
  assert.deepEqual([...page(host), host.result.attachments], [NEW_TASK, false, 'Book a table', [photo('photo-1')]]);
  assert.match(host.result.error, /Agent service is unavailable/);
  runtime.callAgent = gateway;
  host.result.onSend(); await flush(host);
  assert.deepEqual([runtime.calls.at(-1).threadId, runtime.calls.at(-1).attachmentIds], ['created-1', ['photo-1']]);
  await newTask(host);
  assert.deepEqual(host.result.optimisticSubmissions, [], 'the failed attempt does not come back on the next page');
});

test('Ask Taku from Home and a Market plugin go into the page on screen only', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  host.result.onIncomingDraft('From Home'); host.result.onIncomingPlugin('maps'); await flush(host);
  assert.deepEqual([host.result.draft, host.result.plugins.map(plugin => plugin.id)], ['From Home', ['maps']]);
  assert.deepEqual([words(''), words('thread-a')], ['', '']);
});

test('conversations chosen during a send open when it ends, the latest choice winning', async t => {
  const actions = newTaskGateway(t);
  const gate = deferred(), deliver = runtime.receipt;
  runtime.receipt = async args => { await gate.promise; return deliver(args); };
  const host = mount(); await flush(host);
  await send(host, 'Plan the trip');
  await newTask(host);
  assert.equal(host.result.draftSessionId, 'thread-a', 'the send keeps its conversation until it is delivered');
  host.result.onSelectThread('thread-b');
  await newTask(host);
  gate.resolve(); await flush(host);
  assert.deepEqual(page(host), [NEW_TASK, false, '']);
  assert.equal(host.result.error, '');
  assert.deepEqual(runtime.calls.map(call => call.threadId), ['thread-a']);
  assert.equal(count(actions, 'createThread'), 0);
});

test('leaving during a new task\'s first send keeps the send and goes where the user chose', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  const gate = deferred(), gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'createThread') await gate.promise;
    return gateway(action, params);
  };
  await send(host, 'Book a table');
  await newTask(host);
  gate.resolve(); await flush(host);
  assert.deepEqual(runtime.calls.map(call => [call.threadId, call.text]), [['created-1', 'Book a table']]);
  assert.deepEqual([...page(host), host.result.optimisticSubmissions], [NEW_TASK, false, '', []]);
  assert.equal(host.result.primaryThreadId, 'thread-a');
});

test('TAKU chosen again during its first send opens the thread that send created', async t => {
  newTaskGateway(t, {main: ''});
  const host = mount(); await flush(host);
  const gate = deferred(), gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'createThread') await gate.promise;
    return gateway(action, params);
  };
  await send(host, 'Hello');
  await newTask(host);
  host.result.onSelectMainChat();
  gate.resolve(); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.isMainChat, runtime.threadId], ['created-1', true, 'created-1']);
});

test('a panel opened from outside replaces the new task page, also one still waiting for a send', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  await type(host, 'Half a thought');
  const next = {panelId: 'panel-b', sourceVersion: 4, originThreadId: 'thread-b', launchId: 'launch-b'};
  open(next); await flush(host);
  assert.deepEqual([...page(host), host.result.panelTarget], ['thread-b', false, '', next]);
  host.result.onSelectMainChat(); await flush(host);
  const gate = deferred(), deliver = runtime.receipt;
  runtime.receipt = async args => { await gate.promise; return deliver(args); };
  await send(host, 'Plan the trip');
  await newTask(host);
  const later = {...next, launchId: 'launch-c'};
  open(later);
  gate.resolve(); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.panelTarget], ['thread-b', later]);
  assert.deepEqual(runtime.target, later, 'the native route is kept');
  await newTask(host);
  assert.deepEqual([host.result.draft, host.result.panelTarget], ['Half a thought', null]);
});

test('a panel that fails to open during a send drops the waiting new task and blocks sends until resolved', async t => {
  newTaskGateway(t);
  const gate = deferred(), deliver = runtime.receipt;
  runtime.receipt = async args => { await gate.promise; return deliver(args); };
  const host = mount(); await flush(host);
  await send(host, 'Plan the trip');
  await newTask(host);
  for (const listener of runtime.openListeners) listener('', null, new AgentGatewayError('Panel unavailable', 'PANEL_NOT_FOUND'));
  gate.resolve(); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a');
  assert.match(host.result.error, /This panel no longer exists/);
  await send(host, 'Should stay blocked');
  assert.equal(runtime.calls.length, 1);
});

test('a photo pick cancelled on the New task page leaves TAKU\'s and Home\'s photo where it is', async t => {
  newTaskGateway(t, {main: ''});
  const host = mount(); await flush(host);
  await host.result.onPickAttachment('image'); await flush(host);
  await newTask(host);
  runtime.pick = null;
  await host.result.onPickAttachment('image'); await flush(host);
  await send(host, 'Only words');
  assert.deepEqual([runtime.calls[0].threadId, runtime.calls[0].attachmentIds], ['created-1', []]);
  assert.deepEqual(runtime.drafts.get('').attachments, [photo('photo-1')]);
  host.result.onSelectMainChat(); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.attachments], ['', [photo('photo-1')]]);
});

test('sending a new task touches nothing of the draft Home edits meanwhile, its saved drafts included', async t => {
  const actions = newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  await host.result.onPickAttachment('image'); await flush(host);
  const home = {threadId: '', revision: 'home-1', text: 'Written in Home', attachments: [photo('home-photo')],
    recovery: [{id: 'saved', text: 'Saved in Home', status: 'saved-draft', attachments: []}]};
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/move') runtime.drafts.set('', home);
    return gateway(action, params);
  };
  actions.length = 0;
  await send(host, 'Book a table');
  assert.deepEqual([runtime.calls[0].text, runtime.calls[0].attachmentIds], ['Book a table', ['photo-1']]);
  assert.equal(runtime.drafts.get(''), home);
  assert.equal(actions.some(([action, params]) => action.startsWith('composer/') && params.threadId === ''), false);
});

test('TAKU continues in a new conversation with the failed photo while New task keeps its own', async t => {
  newTaskGateway(t);
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/restoreTask') {
      const restored = {threadId: '', revision: 'restored-1', text: 'Try again', attachments: [photo('failed-photo')]};
      runtime.drafts.set('', restored);
      return restored;
    }
    const result = await gateway(action, params);
    return action === 'readSession' && params.threadId === 'thread-a'
      ? {...result, request: {prompt: 'Try again', hasAttachments: true}, task: {id: '123', state: 'failed'}} : result;
  };
  const host = mount(); await flush(host);
  await newTask(host);
  await host.result.onPickAttachment('image'); await flush(host);
  host.result.onSelectMainChat(); await flush(host);
  host.result.onStartMainAfresh('Try again', '123'); await flush(host);
  assert.deepEqual([...page(host), host.result.attachments, host.result.error], ['', true, 'Try again', [photo('failed-photo')], '']);
  await newTask(host);
  assert.deepEqual(host.result.attachments, [photo('photo-1')]);
});

/** Runs the gateway's [action], then loses its answer; with [silent] no draft can be read either while it is set. */
function loseAnswer(action, connection = {}) {
  const gateway = runtime.callAgent;
  let lost = false;
  runtime.callAgent = async (called, params) => {
    if (called === 'composer/read' && connection.silent) throw new AgentGatewayError('No answer');
    const result = await gateway(called, params);
    if (called !== action || lost) return result;
    lost = true;
    connection.silent = connection.goesSilent;
    throw new AgentGatewayError('No answer');
  };
}

test('a first message whose move got no answer goes on in the thread that took it, with its photo', async t => {
  const actions = newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  await host.result.onPickAttachment('image'); await flush(host);
  loseAnswer('composer/move');
  await send(host, 'Book a table');
  assert.equal(count(actions, 'createThread'), 1);
  assert.deepEqual(runtime.calls.map(call => [call.threadId, call.text, call.attachmentIds]), [['created-1', 'Book a table', ['photo-1']]]);
  assert.deepEqual([host.result.draftSessionId, host.result.error], ['created-1', '']);
});

for (const [name, main, open] of [['a new task', 'thread-a', newTaskPage => newTaskPage()], ['TAKU', '', () => {}]]) {
  test(`when the gateway falls silent as ${name}'s first message moves, the page finds it again and the retry sends all of it`, async t => {
    const actions = newTaskGateway(t, {main});
    t.mock.timers.enable({apis: ['setTimeout', 'Date']});
    const host = mount(); await flush(host);
    await open(() => newTask(host));
    const source = host.result.draftSessionId;
    await host.result.onPickAttachment('image'); await flush(host);
    const connection = {goesSilent: true};
    loseAnswer('composer/move', connection);
    await send(host, 'Book a table');
    assert.deepEqual([host.result.draftSessionId, host.result.draft, host.result.draftReady], [source, 'Book a table', false]);
    assert.equal(host.result.onDraftChange('Lost edit'), false, 'nothing is edited before the draft is found');
    host.result.onSend(); await flush(host);
    assert.equal(runtime.calls.length, 0);
    connection.silent = false;
    t.mock.timers.tick(1000); await flush(host);
    assert.deepEqual([host.result.draftSessionId, host.result.draft, host.result.attachments, host.result.optimisticSubmissions],
      ['created-1', 'Book a table', [photo('photo-1')], []]);
    assert.equal(runtime.threadId, 'created-1');
    host.result.onSend(); await flush(host);
    assert.equal(count(actions, 'createThread'), 1);
    assert.deepEqual(runtime.calls.map(call => [call.threadId, call.text, call.attachmentIds]), [['created-1', 'Book a table', ['photo-1']]]);
    assert.equal(host.result.primaryThreadId, main || 'created-1');
  });
}

test('New task left while its move is unsettled opens on its message, not on an empty page', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  await host.result.onPickAttachment('image'); await flush(host);
  const connection = {goesSilent: true};
  loseAnswer('composer/move', connection);
  await send(host, 'Book a table');
  host.result.onSelectMainChat(); await flush(host);
  connection.silent = false;
  await newTask(host);
  assert.deepEqual([...page(host), host.result.attachments], ['created-1', false, 'Book a table', [photo('photo-1')]]);
  await newTask(host);
  assert.deepEqual([...page(host), host.result.attachments], [NEW_TASK, false, '', []]);
});

test('a first message that did not move is retried, also edited, in the thread already created', async t => {
  const actions = newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  await host.result.onPickAttachment('image'); await flush(host);
  const gateway = runtime.callAgent;
  runtime.callAgent = (action, params) => action === 'composer/move' ? busy() : gateway(action, params);
  await send(host, 'Book a table');
  assert.deepEqual([...page(host), host.result.attachments], [NEW_TASK, false, 'Book a table', [photo('photo-1')]]);
  runtime.callAgent = gateway;
  await send(host, 'Book a table for two');
  assert.equal(count(actions, 'createThread'), 1);
  assert.deepEqual(runtime.calls.map(call => [call.threadId, call.text, call.attachmentIds]), [['created-1', 'Book a table for two', ['photo-1']]]);
});

test('a first message whose earlier thread is gone gets another, which TAKU claims in its place', async t => {
  newTaskGateway(t, {main: ''});
  const host = mount(); await flush(host);
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/move' && params.targetThreadId === 'created-1') throw new AgentGatewayError('Gone', 'THREAD_UNAVAILABLE');
    return gateway(action, params);
  };
  await send(host, 'Hello');
  assert.deepEqual([host.result.primaryThreadId, host.result.draft], ['created-1', 'Hello']);
  host.result.onSend(); await flush(host);
  assert.deepEqual([runtime.calls.at(-1).threadId, host.result.primaryThreadId, host.result.isMainChat], ['created-2', 'created-2', true]);
});

test('no thread is created for a new task while the record that TAKU has none cannot be written', async t => {
  const actions = newTaskGateway(t, {main: null, threads: []});
  const host = mount(); await flush(host);
  await newTask(host);
  runtime.failWrite = primaryKey;
  await send(host, 'Book a table');
  assert.equal(count(actions, 'createThread'), 0);
  assert.deepEqual([...page(host), runtime.storage.has(primaryKey)], [NEW_TASK, false, 'Book a table', false]);
  assert.ok(host.result.error);
  await assert.rejects(host.result.onBeforeTaskCall(), /disk full/);
  runtime.failWrite = null;
  host.result.onSend(); await flush(host);
  assert.equal(runtime.calls.at(-1).threadId, 'created-1');
});

test('a listing that shows the new task before createThread answers never makes it TAKU', async t => {
  newTaskGateway(t, {main: null, threads: []});
  const list = deferred(), answer = deferred(), gateway = runtime.callAgent;
  let recorded;
  runtime.callAgent = async (action, params) => {
    if (action === 'listThreads') await list.promise;
    if (action !== 'createThread') return gateway(action, params);
    recorded = runtime.storage.get(primaryKey);
    const created = await gateway(action, params);
    await answer.promise;
    return created;
  };
  const host = mount(); await flush(host);
  await newTask(host);
  await send(host, 'Book a table');
  assert.equal(recorded, 'none', 'on disk before the thread exists');
  list.resolve(); await flush(host);
  assert.deepEqual(host.result.threads.map(thread => thread.id), ['created-1']);
  assert.equal(host.result.primaryThreadId, '');
  answer.resolve(); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.isMainChat, host.result.primaryThreadId], ['created-1', false, '']);
  assert.equal(runtime.storage.get(primaryKey), 'none');
});

test('a new task whose createThread answer is lost is not TAKU either, now or after a restart', async t => {
  newTaskGateway(t, {main: null, threads: []});
  const list = deferred();
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'listThreads') await list.promise;
    return gateway(action, params);
  };
  loseAnswer('createThread');
  const host = mount(); await flush(host);
  await newTask(host);
  await send(host, 'Book a table');
  list.resolve(); await flush(host);
  assert.deepEqual(host.result.threads.map(thread => thread.id), ['created-1']);
  assert.deepEqual([...page(host), host.result.primaryThreadId], [NEW_TASK, false, 'Book a table', '']);
  await restartProcess(host);
  runtime.threadId = '';
  const restarted = mount(); await flush(restarted);
  assert.deepEqual([...page(restarted), restarted.result.primaryThreadId], ['', true, '', '']);
});

for (const restarted of [false, true]) {
  test(`the conversation of a call started on New task is not TAKU on a fresh device${restarted ? ', also after a restart' : ''}`, async t => {
    newTaskGateway(t, {main: null, threads: []});
    const list = deferred(), gateway = runtime.callAgent;
    runtime.callAgent = async (action, params) => {
      if (action === 'listThreads') await list.promise;
      return gateway(action, params);
    };
    let host = mount(); await flush(host);
    await newTask(host);
    const settle = await host.result.onBeforeTaskCall();
    assert.equal(runtime.storage.get(primaryKey), 'none');
    await runtime.callAgent('createThread'); // the call's own
    await settle('unnamed');
    host.result.onSelectThread('created-1'); await flush(host);
    if (restarted) {
      await restartProcess(host); runtime.threadId = '';
      host = mount();
    }
    list.resolve(); await flush(host);
    assert.deepEqual([host.result.draftSessionId, host.result.primaryThreadId], [restarted ? '' : 'created-1', '']);
    host.result.onSelectMainChat(); await flush(host);
    assert.deepEqual(page(host), ['', true, '']);
  });
}

const outside = {panelId: 'panel-b', sourceVersion: 4, originThreadId: 'thread-b', launchId: 'launch-b'};

test('a Panel the native side is still reading survives the new task that was waiting for a send', async t => {
  newTaskGateway(t);
  const gate = deferred(), deliver = runtime.receipt;
  runtime.receipt = async args => { await gate.promise; return deliver(args); };
  const host = mount(); await flush(host);
  await send(host, 'Plan the trip');
  await newTask(host);
  arrive(outside);
  gate.resolve(); await flush(host);
  assert.deepEqual(page(host), [NEW_TASK, false, '']);
  assert.deepEqual([runtime.target, runtime.threadId], [outside, 'thread-b'], 'the native route is kept');
  announce(outside); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.panelTarget], ['thread-b', outside]);
});

test('a conversation chosen after a Panel arrived replaces it, though the Panel is announced later', async t => {
  newTaskGateway(t);
  const gate = deferred(), deliver = runtime.receipt;
  runtime.receipt = async args => { await gate.promise; return deliver(args); };
  const host = mount(); await flush(host);
  await send(host, 'Plan the trip');
  arrive(outside);
  await newTask(host);
  assert.equal(runtime.target, null, 'native drops the older request as the choice is made');
  gate.resolve(); await flush(host);
  assert.deepEqual([...page(host), host.result.panelTarget], [NEW_TASK, false, '', null]);
});

test('a Panel the native side is still reading survives a new task\'s first send', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  const gate = deferred(), gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'createThread') await gate.promise;
    return gateway(action, params);
  };
  await send(host, 'Book a table');
  arrive(outside);
  gate.resolve(); await flush(host);
  assert.equal(runtime.calls[0].threadId, 'created-1');
  assert.deepEqual(runtime.target, outside);
  announce(outside); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.panelTarget], ['thread-b', outside]);
});

for (const announced of [true, false]) {
  test(`a Panel ${announced ? 'opened' : 'still being read'} while TAKU continues in a new conversation keeps its editing target`, async t => {
    newTaskGateway(t);
    const host = mount(); await flush(host);
    const gate = deferred(), gateway = runtime.callAgent;
    let held = false;
    runtime.callAgent = async (action, params) => {
      if (action === 'composer/read' && params.threadId === '' && !held) { held = true; await gate.promise; }
      return gateway(action, params);
    };
    host.result.onStartMainAfresh('Carry on'); await flush(host);
    assert.equal(held, true);
    arrive(outside);
    if (announced) announce(outside);
    gate.resolve(); await flush(host);
    assert.deepEqual([runtime.target, runtime.threadId], [outside, 'thread-b']);
    if (!announced) { announce(outside); await flush(host); }
    assert.deepEqual([host.result.draftSessionId, host.result.panelTarget, host.result.primaryThreadId], ['thread-b', outside, '']);
    await send(host, 'Change the panel');
    assert.deepEqual([runtime.calls.at(-1).action, runtime.calls.at(-1).panelId], ['continue', 'panel-b']);
  });
}

test('a Panel that fails to open while TAKU continues in a new conversation still says so', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  host.result.onStartMainAfresh();
  for (const listener of runtime.openListeners) listener('', null, new AgentGatewayError('Panel unavailable', 'PANEL_NOT_FOUND'));
  await flush(host);
  assert.match(host.result.error, /This panel no longer exists/);
});

for (const [name, leave] of [
  ['opened again', async host => newTask(host)],
  ['left and opened again', async host => { host.result.onSelectThread('thread-b'); await flush(host); await newTask(host); }],
  ['sent and opened again', async host => { await send(host, 'Book a table'); await newTask(host); }],
]) {
  test(`a Market plugin refused on the New task page is not added once the page is ${name}`, async t => {
    const actions = newTaskGateway(t);
    const host = mount(); await flush(host);
    await newTask(host);
    const gateway = runtime.callAgent;
    let refuse = true;
    runtime.callAgent = (action, params) => {
      if (action !== 'composer/plugin/add' || !refuse) return gateway(action, params);
      actions.push([action, params]);
      return busy();
    };
    host.result.onIncomingPlugin('maps'); await flush(host);
    assert.ok(count(actions, 'composer/plugin/add') >= 1);
    await leave(host);
    refuse = false;
    for (const listener of runtime.visibility) { listener(false); await flush(host); listener(true); await flush(host); }
    assert.deepEqual(host.result.plugins, []);
    await send(host, 'Rent a car');
    assert.deepEqual(runtime.calls.at(-1).pluginIds ?? [], []);
  });
}

test('a Market plugin refused on the New task page is still added to that same page', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  const gateway = runtime.callAgent;
  let refuse = true;
  runtime.callAgent = (action, params) => action === 'composer/plugin/add' && refuse ? busy() : gateway(action, params);
  host.result.onIncomingPlugin('maps'); await flush(host);
  const key = host.result.conversationKey;
  refuse = false;
  host.result.onRefresh(); await flush(host);
  for (const listener of runtime.visibility) { listener(false); await flush(host); listener(true); await flush(host); }
  assert.deepEqual([host.result.plugins.map(plugin => plugin.id), host.result.conversationKey], [['maps'], key]);
});

test('an occupied thread with identical words never takes a new task retry', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  const gateway = runtime.callAgent;
  runtime.callAgent = (action, params) => action === 'composer/move' ? busy() : gateway(action, params);
  await send(host, 'Continue');
  runtime.callAgent = gateway;
  host.result.onSelectThread('created-1'); await flush(host);
  await send(host, 'Other conversation');
  await type(host, 'Continue');
  await newTask(host);
  host.result.onSend(); await flush(host);
  assert.deepEqual(runtime.calls.map(call => [call.threadId, call.text]), [['created-1', 'Other conversation'], ['created-2', 'Continue']]);
  assert.equal(words('created-1'), 'Continue');
});

for (const restart of [false, true]) {
  test(`a lost move survives leaving during its recovery read${restart ? ' and restarting' : ''}`, async t => {
    const actions = newTaskGateway(t);
    t.mock.timers.enable({apis: ['setTimeout', 'Date']});
    let host = mount(); await flush(host);
    await newTask(host);
    await host.result.onPickAttachment('image'); await flush(host);
    const connection = {goesSilent: true};
    loseAnswer('composer/move', connection);
    await send(host, 'Dinner');
    const gate = deferred(), gateway = runtime.callAgent;
    let reading = false;
    runtime.callAgent = async (action, params) => {
      if (action === 'composer/read' && params.threadId === 'created-1') { reading = true; await gate.promise; }
      return gateway(action, params);
    };
    connection.silent = false;
    t.mock.timers.tick(1000); await flush(host);
    assert.ok(reading);
    host.result.onSelectMainChat(); await flush(host);
    gate.resolve(); await flush(host);
    assert.equal(host.result.draftSessionId, 'thread-a');
    if (restart) { await restartProcess(host); runtime.threadId = ''; host = mount(); await flush(host); }
    await newTask(host);
    assert.deepEqual([...page(host), host.result.attachments], ['created-1', false, 'Dinner', [photo('photo-1')]]);
    host.result.onSend(); await flush(host);
    assert.equal(count(actions, 'createThread'), 1);
    assert.deepEqual(runtime.calls.map(call => [call.threadId, call.attachmentIds]), [['created-1', ['photo-1']]]);
  });
}

test('a lost creation before an archived primary is checked stays a task after restart', async t => {
  newTaskGateway(t, {main: 'archived', threads: []});
  const gate = deferred(), gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'listThreads') await gate.promise;
    return gateway(action, params);
  };
  loseAnswer('createThread');
  const host = mount(); await flush(host);
  await newTask(host); await send(host, 'New task');
  await restartProcess(host); runtime.threadId = '';
  gate.resolve();
  const restarted = mount(); await flush(restarted);
  assert.deepEqual(restarted.result.threads.map(row => row.id), ['created-1']);
  assert.equal(restarted.result.primaryThreadId, '');
});

test('a refused first creation leaves an upgrade free to adopt its existing conversation', async t => {
  newTaskGateway(t, {main: null, threads: ['existing']});
  const gate = deferred(), gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'listThreads') await gate.promise;
    if (action === 'createThread') return busy();
    return gateway(action, params);
  };
  const host = mount(); await flush(host);
  await newTask(host); await send(host, 'New task');
  assert.equal(runtime.storage.has(primaryKey), false);
  gate.resolve(); await flush(host);
  assert.equal(host.result.primaryThreadId, 'existing');
  assert.equal(runtime.storage.get(primaryKey), 'existing');
});

/** An upgrade whose conversation list answers only once [list] resolves. */
function delayedListing(t, options) {
  const actions = newTaskGateway(t, options), list = deferred(), gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'listThreads') await list.promise;
    return gateway(action, params);
  };
  return {actions, list};
}

for (const listed of ['while the start is pending', 'after the refusal']) {
  test(`a refused Live start leaves an upgrade free to adopt its existing conversation, listed ${listed}`, async t => {
    const {actions, list} = delayedListing(t, {main: null, threads: ['existing']});
    const host = mount(); await flush(host);
    await newTask(host);
    const settle = await host.result.onBeforeTaskCall();
    assert.equal(runtime.storage.get(primaryKey), 'none', 'on disk before the call can create a thread');
    if (listed === 'while the start is pending') {
      list.resolve(); await flush(host);
      assert.deepEqual([host.result.primaryThreadId, setMainThreads(actions)], ['', []], 'nothing is settled before the start is');
    }
    await settle('refused');
    list.resolve(); await flush(host);
    assert.deepEqual([host.result.primaryThreadId, runtime.storage.get(primaryKey), setMainThreads(actions)],
      ['existing', 'existing', ['existing']]);
    assert.equal(host.result.draftSessionId, NEW_TASK, 'the page stays');
  });
}

test('a refused Live start takes back the guard of an archived TAKU conversation', async t => {
  const {list} = delayedListing(t, {main: 'archived', threads: ['existing']});
  const host = mount(); await flush(host);
  await newTask(host);
  const settle = await host.result.onBeforeTaskCall();
  await settle('refused');
  await restartProcess(host); runtime.threadId = '';
  list.resolve();
  const restarted = mount(); await flush(restarted);
  assert.equal(restarted.result.primaryThreadId, 'existing');
});

for (const restarted of [false, true]) {
  test(`a Live start whose outcome is unknown keeps its conversation from becoming TAKU${restarted ? ' after a restart' : ''}`, async t => {
    const {list} = delayedListing(t, {main: null, threads: []});
    let host = mount(); await flush(host);
    await newTask(host);
    const settle = await host.result.onBeforeTaskCall();
    await runtime.callAgent('createThread');
    await settle('unnamed');
    if (restarted) { await restartProcess(host); runtime.threadId = ''; host = mount(); }
    list.resolve(); await flush(host);
    assert.deepEqual([host.result.threads.map(row => row.id), host.result.primaryThreadId, runtime.storage.get(primaryKey)],
      [['created-1'], '', 'none']);
  });
}

for (const main of [null, 'archived']) {
  for (const listed of ['before', 'after']) {
    test(`a start refused after the controller was mounted again gives TAKU (${main ?? 'unrecorded'}) back its older conversation, listed ${listed} the refusal`, async t => {
      const {actions, list} = delayedListing(t, {main, threads: ['newest', 'existing']});
      runtime.storage.set('taku.agent.selected.v1', 'existing');
      const first = mount(); await flush(first);
      await newTask(first);
      const settle = await first.result.onBeforeTaskCall();
      first.unmount();
      const second = mount(); await flush(second);
      if (listed === 'before') {
        list.resolve(); await flush(second);
        assert.deepEqual(setMainThreads(actions), [], 'nothing is settled before the start is');
      }
      await settle('refused'); await flush(second);
      list.resolve(); await flush(second);
      assert.deepEqual([second.result.primaryThreadId, runtime.storage.get(primaryKey), setMainThreads(actions)],
        ['existing', 'existing', ['existing']]);
    });
  }

  test(`a start of unknown outcome keeps its conversation from becoming TAKU (${main ?? 'unrecorded'}) after the controller was mounted again`, async t => {
    const {list} = delayedListing(t, {main, threads: []});
    const first = mount(); await flush(first);
    await newTask(first);
    const settle = await first.result.onBeforeTaskCall();
    first.unmount();
    const second = mount(); await flush(second);
    list.resolve();
    await runtime.callAgent('createThread');
    await settle('unnamed'); await flush(second);
    assert.deepEqual([second.result.threads.map(row => row.id), second.result.primaryThreadId], [['created-1'], '']);
    await restartProcess(second); runtime.threadId = '';
    const restarted = mount(); await flush(restarted);
    assert.equal(restarted.result.primaryThreadId, '');
  });
}

test('a start refused after TAKU got its conversation in a newly mounted controller leaves that record', async t => {
  const {list} = delayedListing(t, {main: null, threads: []});
  const first = mount(); await flush(first);
  await newTask(first);
  const settle = await first.result.onBeforeTaskCall();
  first.unmount();
  const second = mount(); await flush(second);
  second.result.onStartMainAfresh(); await flush(second);
  await send(second, 'Hello TAKU');
  await settle('refused');
  list.resolve(); await flush(second);
  assert.deepEqual([second.result.primaryThreadId, runtime.storage.get(primaryKey)], ['created-1', 'created-1']);
});

for (const refused of [false, true]) {
  test(`a refused Live start leaves the guard to a first message still ${refused ? 'to be refused' : 'creating its thread'}`, async t => {
    const {list} = delayedListing(t, {main: null, threads: ['existing']});
    const answer = deferred(), gateway = runtime.callAgent;
    runtime.callAgent = async (action, params) => {
      if (action !== 'createThread') return gateway(action, params);
      await answer.promise;
      if (refused) return busy();
      await gateway(action, params);
      throw new AgentGatewayError('No answer');
    };
    const host = mount(); await flush(host);
    await newTask(host);
    const settle = await host.result.onBeforeTaskCall();
    await send(host, 'Book a table');
    await settle('refused');
    assert.equal(runtime.storage.get(primaryKey), 'none', 'the message still needs it');
    list.resolve(); await flush(host);
    assert.equal(host.result.primaryThreadId, '', 'nothing is settled before the message is');
    answer.resolve(); await flush(host);
    assert.deepEqual([host.result.primaryThreadId, runtime.storage.get(primaryKey)], refused ? ['existing', 'existing'] : ['', 'none']);
  });
}

const latestCall = () => true;

test('a Live binding leaves a newer Panel in place while native reads it', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  arrive(outside);
  host.result.onLiveThread('live-thread', latestCall); await flush(host);
  assert.deepEqual(runtime.target, outside);
  announce(outside); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.panelTarget], ['thread-b', outside]);
});

test('a Live binding follows its own page when no other route arrived', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  host.result.onLiveThread('live-thread', latestCall); await flush(host);
  assert.deepEqual([host.result.draftSessionId, runtime.threadId, host.result.primaryThreadId], ['live-thread', 'live-thread', 'thread-a']);
});

/**
 * New task with the attachment picker open, which a Live binding arrives behind: [cancel] closes the
 * picker, [choose] picks a photo. [page] opens the page it happens on.
 */
async function bindBehindPicker(t, {page = newTask, main, isLatestCall = latestCall} = {}) {
  const actions = newTaskGateway(t, {main});
  const picker = deferred(), choosePhoto = runtime.pick;
  runtime.pick = async (...args) => await picker.promise ? choosePhoto(...args) : null;
  const host = mount(); await flush(host);
  await page(host);
  const source = host.result.draftSessionId;
  const picked = host.result.onPickAttachment('image'); await flush(host);
  assert.equal(host.result.busy, true);
  host.result.onLiveThread('live-thread', isLatestCall); await flush(host);
  assert.equal(host.result.draftSessionId, source, 'the picker keeps its page');
  const close = async chosen => { picker.resolve(chosen); await flush(host); await picked; await flush(host); };
  return {host, actions, cancel: () => close(false), choose: () => close(true)};
}

test('a Live binding that arrives behind the attachment picker opens once the picker is cancelled', async t => {
  const {host, cancel} = await bindBehindPicker(t);
  await cancel();
  assert.deepEqual([host.result.draftSessionId, runtime.threadId, host.result.busy], ['live-thread', 'live-thread', false]);
  await send(host, 'And a taxi');
  assert.deepEqual(runtime.calls.map(call => call.threadId), ['live-thread'], 'the next message goes on in the call\'s conversation');
  host.result.onSelectThread('thread-b'); await flush(host);
  await host.result.onPickAttachment('image'); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-b', 'a binding opens once');
});

for (const outcome of ['cancel', 'choose']) {
  test(`a binding whose call was replaced behind the attachment picker opens nothing (${outcome})`, async t => {
    let latest = 'call-a';
    const picker = await bindBehindPicker(t, {isLatestCall: () => latest === 'call-a'}), {host} = picker;
    latest = 'call-b';
    await picker[outcome]();
    assert.deepEqual([host.result.draftSessionId, runtime.threadId], [NEW_TASK, '']);
    assert.deepEqual(host.result.attachments, outcome === 'choose' ? [photo('photo-1')] : [], 'the photo stays on its page');
    host.result.onLiveThread('thread-of-b', () => latest === 'call-b'); await flush(host);
    assert.equal(host.result.draftSessionId, 'thread-of-b', 'the page is the newer call\'s');
    const attached = outcome === 'choose' ? ['photo-1'] : [];
    assert.deepEqual([host.result.attachments, host.result.busy, host.result.error], [attached.map(photo), false, ''], 'the photo goes along');
    await send(host, 'What is this?');
    assert.deepEqual(runtime.calls.map(call => [call.threadId, call.attachmentIds]), [['thread-of-b', attached]]);
  });
}

for (const bound of ['during', 'after']) {
  test(`a call that takes the page over while the draft moves into the earlier call's conversation wins, bound ${bound} the move`, async t => {
    let latest = 'call-a';
    const {host, choose} = await bindBehindPicker(t, {isLatestCall: () => latest === 'call-a'});
    const moving = deferred(), gateway = runtime.callAgent;
    runtime.callAgent = async (action, params) => {
      const result = await gateway(action, params);
      if (action === 'composer/move') await moving.promise;
      return result;
    };
    const bindNewer = async () => { host.result.onLiveThread('thread-of-b', () => latest === 'call-b'); await flush(host); };
    const chosen = choose(); await flush(host);
    assert.deepEqual(runtime.drafts.get('live-thread')?.attachments, [photo('photo-1')], 'the move reached the gateway');
    latest = 'call-b';
    if (bound === 'during') await bindNewer();
    moving.resolve(); await chosen;
    if (bound === 'after') {
      assert.deepEqual([host.result.draftSessionId, runtime.threadId, host.result.attachments, host.result.draftReady], [NEW_TASK, '', [], true]);
      await bindNewer();
    }
    assert.deepEqual([host.result.draftSessionId, runtime.threadId, host.result.error], ['thread-of-b', 'thread-of-b', '']);
    await send(host, 'What is this?');
    assert.deepEqual(runtime.calls.map(call => call.threadId), ['thread-of-b']);
    assert.deepEqual(runtime.drafts.get('live-thread').attachments, [photo('photo-1')], 'the photo is kept where it went');
  });
}

for (const occupied of [false, true]) {
  test(`a draft on an idle New task page ${occupied ? 'stays there when the call\'s conversation already has one' : 'goes into the call\'s conversation'}`, async t => {
    newTaskGateway(t);
    const host = mount(); await flush(host);
    await newTask(host);
    await type(host, 'Book a table');
    if (occupied) runtime.drafts.set('live-thread', {threadId: 'live-thread', revision: 'live-1', text: 'Written there', attachments: []});
    host.result.onLiveThread('live-thread', latestCall); await flush(host);
    assert.deepEqual([host.result.draftSessionId, host.result.draft, host.result.busy], [occupied ? NEW_TASK : 'live-thread', 'Book a table', false]);
    assert.equal(/already has content/.test(host.result.error), occupied);
  });
}

for (const [name, page, main] of [['New task', newTask, 'thread-a'], ['TAKU\'s empty conversation', async () => {}, '']]) {
  test(`a photo chosen on ${name} goes with the page into the call's conversation and is sent there`, async t => {
    const {host, choose} = await bindBehindPicker(t, {page, main});
    await choose();
    assert.deepEqual([host.result.draftSessionId, host.result.attachments, host.result.busy, host.result.error],
      ['live-thread', [photo('photo-1')], false, '']);
    await send(host, 'What is this?');
    assert.deepEqual(runtime.calls.map(call => [call.threadId, call.attachmentIds]), [['live-thread', ['photo-1']]]);
    await newTask(host);
    assert.deepEqual([host.result.draftSessionId, host.result.attachments], [NEW_TASK, []], 'the next page is empty');
  });
}

test('a photo stays on New task when the call\'s conversation already has a draft, and is sent from there', async t => {
  const {host, choose} = await bindBehindPicker(t);
  const occupied = {threadId: 'live-thread', revision: 'live-1', text: 'Written there', attachments: []};
  runtime.drafts.set('live-thread', occupied);
  await choose();
  assert.deepEqual([host.result.draftSessionId, host.result.attachments, host.result.draftReady], [NEW_TASK, [photo('photo-1')], true]);
  assert.match(host.result.error, /already has content/);
  assert.equal(runtime.drafts.get('live-thread'), occupied);
  await send(host, 'What is this?');
  assert.deepEqual(runtime.calls.map(call => [call.threadId, call.attachmentIds]), [['created-1', ['photo-1']]]);
  assert.equal(runtime.drafts.get('live-thread'), occupied);
});

test('a photo whose move was refused stays on New task', async t => {
  const {host, choose} = await bindBehindPicker(t), gateway = runtime.callAgent;
  runtime.callAgent = (action, params) => action === 'composer/move' ? busy() : gateway(action, params);
  await choose();
  assert.deepEqual([host.result.draftSessionId, host.result.attachments], [NEW_TASK, [photo('photo-1')]]);
  assert.ok(host.result.error);
});

test('a photo whose move got no answer is found again in the call\'s conversation', async t => {
  t.mock.timers.enable({apis: ['setTimeout', 'Date']});
  const {host, choose} = await bindBehindPicker(t), connection = {goesSilent: true};
  loseAnswer('composer/move', connection);
  await choose();
  assert.deepEqual([host.result.draftSessionId, host.result.draftReady], [NEW_TASK, false]);
  connection.silent = false;
  t.mock.timers.tick(1000); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.attachments], ['live-thread', [photo('photo-1')]]);
});

test('a photo chosen before a Panel from outside arrived stays on New task', async t => {
  const {host, choose, actions} = await bindBehindPicker(t);
  arrive(outside);
  await choose();
  assert.deepEqual([host.result.attachments, count(actions, 'composer/move')], [[photo('photo-1')], 0]);
  announce(outside); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.panelTarget], ['thread-b', outside]);
});

for (const [name, supersede, opened, native] of [
  ['another conversation', host => host.result.onSelectThread('thread-b'), 'thread-b', 'thread-b'],
  ['another New task page', host => host.result.onNewTask(), NEW_TASK, ''],
  ['a Panel from outside', () => open(outside), 'thread-b', 'thread-b'],
  ['a Panel native still reads', () => arrive(outside), NEW_TASK, 'thread-b'],
]) {
  test(`${name} opened after a Live binding arrived behind the attachment picker wins over it`, async t => {
    const {host, cancel} = await bindBehindPicker(t);
    const key = host.result.conversationKey;
    supersede(host); await flush(host);
    await cancel();
    assert.deepEqual([host.result.draftSessionId, runtime.threadId], [opened, native]);
    if (name === 'another New task page') assert.notEqual(host.result.conversationKey, key);
    if (name === 'a Panel native still reads') { announce(outside); await flush(host); }
    if (name.startsWith('a Panel')) assert.deepEqual([host.result.draftSessionId, host.result.panelTarget], ['thread-b', outside]);
  });
}

/** Holds every [action] until the returned gate opens, then answers with [answer] or as the gateway does. */
function hold(action, answer) {
  const gate = deferred(), gateway = runtime.callAgent;
  runtime.callAgent = async (called, params) => {
    if (called !== action) return gateway(called, params);
    await gate.promise;
    return answer ? answer(params) : gateway(called, params);
  };
  return gate;
}
const refuse = () => { throw new AgentGatewayError('Runtime busy', 'BUSY'); };
const composerOf = host => [host.result.draft, host.result.attachments.map(item => item.id), host.result.plugins.map(item => item.id), host.result.quote?.id ?? null];
const savedDrafts = id => (runtime.drafts.get(id)?.recovery ?? []).map(entry => [entry.text, entry.attachments.map(item => item.id)]);

test('Send empties the composer in the render that shows the message, and what it carried is sent', async t => {
  newTaskGateway(t);
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'draft-a', text: 'Plan the trip', attachments: [photo('photo-a')],
    plugins: [{id: 'maps', name: 'Maps'}], quote: {id: 'reply-1', kind: 'reply', text: 'Where to?'}});
  const host = mount(); await flush(host);
  assert.deepEqual(composerOf(host), ['Plan the trip', ['photo-a'], ['maps'], 'reply-1']);
  const saving = hold('composer/submit');
  host.result.onSend(); host.Render();
  assert.deepEqual(composerOf(host), ['', [], [], null], 'before any gateway answer');
  assert.deepEqual(host.result.optimisticSubmissions.map(request => [request.text, request.state, request.quote?.id]), [['Plan the trip', 'sending', 'reply-1']]);
  assert.deepEqual([host.result.sending, host.result.acceptsNext], [true, true]);
  await flush(host);
  assert.deepEqual(composerOf(host), ['', [], [], null]);
  assert.equal(words('thread-a'), 'Plan the trip', 'the saved draft holds the message until it is delivered');
  saving.resolve(); await flush(host);
  assert.deepEqual(runtime.calls.map(call => [call.text, call.attachmentIds, call.pluginIds, call.quoteId]), [['Plan the trip', ['photo-a'], ['maps'], 'reply-1']]);
  assert.equal(host.result.draft, '');
  assert.deepEqual([host.result.sending, host.result.acceptsNext, host.result.busy, host.result.error], [false, false, false, '']);
});

test('a keystroke still being saved when Send is tapped is sent whole and does not come back', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  const saving = hold('composer/write');
  assert.equal(host.result.onDraftChange('Plan the trip'), true); host.Render();
  host.result.onSend(); host.Render();
  assert.equal(host.result.draft, '');
  saving.resolve(); await flush(host);
  assert.deepEqual(runtime.calls.map(call => call.text), ['Plan the trip']);
  assert.equal(host.result.draft, '');
});

for (const step of ['composer/submit', 'composer/settle']) {
  test(`text typed while ${step} is pending outlives the delivery and is the next message`, async t => {
    newTaskGateway(t);
    const host = mount(); await flush(host);
    const gate = hold(step);
    await send(host, 'First');
    await type(host, 'Sec');
    await type(host, 'Second');
    assert.equal(host.result.draft, 'Second');
    gate.resolve(); await flush(host);
    assert.equal(host.result.draft, 'Second');
    assert.equal(words('thread-a'), 'Second', 'and it is saved');
    assert.deepEqual([savedDrafts('thread-a'), host.result.error], [[], '']);
    host.result.onRefresh(); await flush(host);
    host.result.onSend(); await flush(host);
    assert.deepEqual(runtime.calls.map(call => call.text), ['First', 'Second']);
    assert.equal(host.result.draft, '');
  });
}

test('a send that fails with nothing typed since gives the message back, attachments included', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await host.result.onPickAttachment('image'); await flush(host);
  const gate = hold('composer/submit', refuse);
  await send(host, 'Plan the trip');
  assert.deepEqual(composerOf(host), ['', [], [], null]);
  await type(host, 'Never mind'); await type(host, '');
  gate.resolve(); await flush(host);
  assert.deepEqual(composerOf(host), ['Plan the trip', ['photo-1'], [], null]);
  assert.deepEqual(savedDrafts('thread-a'), []);
  assert.ok(host.result.error);
});

test('a refused send leaves newer text alone and keeps its message with the saved drafts', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await host.result.onPickAttachment('image'); await flush(host);
  const gate = hold('composer/submit', refuse);
  await send(host, 'Plan the trip');
  await type(host, 'Something else');
  gate.resolve(); await flush(host);
  assert.deepEqual(composerOf(host), ['Something else', [], [], null], 'the photo stays with the message it was sent with');
  assert.equal(words('thread-a'), 'Something else');
  assert.deepEqual(savedDrafts('thread-a'), [['Plan the trip', ['photo-1']]]);
  assert.deepEqual(host.result.recovery.map(entry => entry.text), ['Plan the trip']);
  assert.equal(host.result.optimisticSubmissions[0].state, 'failed');
});

test('newer text whose save fails after a failed send stays on screen and is saved by the next edit', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  const gate = hold('composer/submit', refuse), gateway = runtime.callAgent;
  await send(host, 'Plan the trip');
  await type(host, 'Something');
  runtime.callAgent = (action, params) => action === 'composer/handoff' ? busy() : gateway(action, params);
  gate.resolve(); await flush(host);
  assert.equal(host.result.draft, 'Something');
  runtime.callAgent = gateway;
  await type(host, 'Something else');
  assert.deepEqual([host.result.draft, words('thread-a')], ['Something else', 'Something else']);
  assert.deepEqual(savedDrafts('thread-a'), [['Plan the trip', []]]);
});

test('a send that fails after the user chose another conversation returns to its own only', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  host.result.onSelectThread('thread-b'); await flush(host);
  await type(host, 'For B');
  host.result.onSelectThread('thread-a'); await flush(host);
  const gate = hold('composer/submit', refuse);
  await send(host, 'For A');
  host.result.onSelectThread('thread-b'); await flush(host);
  gate.resolve(); await flush(host);
  assert.deepEqual(page(host), ['thread-b', false, 'For B']);
  assert.equal(words('thread-b'), 'For B');
  host.result.onSelectThread('thread-a'); await flush(host);
  assert.equal(host.result.draft, 'For A');
});

for (const step of ['createThread', 'composer/move', 'composer/read', 'composer/submit']) {
  test(`text typed while a new task's first send waits for ${step} goes with the page into its conversation`, async t => {
    newTaskGateway(t);
    runtime.drafts.set('', {threadId: '', revision: 'draft-home', text: 'For Home', attachments: []});
    const host = mount(); await flush(host);
    await type(host, 'For TAKU');
    await newTask(host);
    await type(host, 'Book a table');
    const gate = hold(step);
    host.result.onSend(); host.Render();
    assert.equal(host.result.draft, '');
    await flush(host);
    await type(host, 'For two');
    gate.resolve(); await flush(host);
    assert.deepEqual(runtime.calls.map(call => [call.threadId, call.text]), [['created-1', 'Book a table']]);
    assert.deepEqual(page(host), ['created-1', false, 'For two']);
    assert.deepEqual([words('created-1'), words(NEW_TASK), words(''), words('thread-a')], ['For two', '', 'For Home', 'For TAKU']);
    await newTask(host);
    assert.deepEqual(page(host), [NEW_TASK, false, '']);
  });
}

for (const typed of ['', 'For two']) {
  test(`a new task whose first send is refused before it moves keeps its page ${typed ? 'on the newer text' : 'on the message'}`, async t => {
    newTaskGateway(t);
    const host = mount(); await flush(host);
    await newTask(host);
    const gate = hold('composer/move', refuse);
    await send(host, 'Book a table');
    if (typed) await type(host, typed);
    gate.resolve(); await flush(host);
    assert.deepEqual(page(host), [NEW_TASK, false, typed || 'Book a table']);
    assert.deepEqual([words(NEW_TASK), savedDrafts(NEW_TASK)], [typed || 'Book a table', typed ? [['Book a table', []]] : []]);
    assert.deepEqual([words(''), words('thread-a')], ['', '']);
    host.result.onSelectMainChat(); await flush(host);
    assert.deepEqual(page(host), ['thread-a', true, '']);
  });
}

test('text typed before a new task\'s move went unanswered is not written until the message is found', async t => {
  const actions = newTaskGateway(t);
  t.mock.timers.enable({apis: ['setTimeout', 'Date']});
  const host = mount(); await flush(host);
  await newTask(host);
  const connection = {goesSilent: true};
  loseAnswer('composer/move', connection);
  const gate = hold('createThread');
  await send(host, 'Book a table');
  await type(host, 'For two');
  gate.resolve(); await flush(host);
  assert.deepEqual([...page(host), host.result.draftReady], [NEW_TASK, false, 'For two', false]);
  assert.equal(count(actions, 'composer/handoff'), 0);
  connection.silent = false;
  t.mock.timers.tick(1000); await flush(host);
  assert.deepEqual(page(host), ['created-1', false, 'For two']);
  assert.deepEqual([words('created-1'), savedDrafts('created-1'), words(NEW_TASK)], ['For two', [['Book a table', []]], '']);
});

/**
 * Submissions as ComposerState keeps them: one reserved request per conversation, naming the exact
 * draft revision, which only that request's receipt clears. [outcome] is what the next submit does:
 * 'lost' never reaches the gateway, the others are its receipt's state.
 */
function submissionGateway(t) {
  const actions = newTaskGateway(t), gateway = runtime.callAgent;
  const native = {outcome: 'deliveryUnknown', requests: new Map(), pending: runtime.pending};
  const receiptOf = ({threadId, requestId}) => ({threadId, requestId, state: native.requests.get(requestId)?.state ?? 'missing'});
  const finish = ({threadId, requestId}) => {
    const request = native.requests.get(requestId);
    if (request.state !== 'queued' || native.pending.get(threadId)?.requestId !== requestId) return;
    native.pending.delete(threadId);
    const draft = runtime.drafts.get(threadId);
    if (draft.revision === request.revision)
      runtime.drafts.set(threadId, {...draft, text: '', attachments: [], revision: `draft-${++runtime.sequence}`});
  };
  runtime.callAgent = async (action, params = {}) => {
    const {threadId, requestId} = params;
    if (action === 'composer/submit') {
      if (native.outcome === 'lost') throw new AgentGatewayError('Timed out');
      if (!native.requests.has(requestId)) {
        const draft = runtime.drafts.get(threadId);
        if (draft.revision !== params.revision) throw new AgentGatewayError('Draft changed', 'DRAFT_REVISION_CONFLICT');
        if (native.pending.has(threadId)) throw new AgentGatewayError('Pending', 'PENDING_DIFFERENT');
        native.requests.set(requestId, {revision: draft.revision, text: draft.text, attachments: draft.attachments, state: native.outcome});
        native.pending.set(threadId, {...params, text: draft.text});
        finish(params);
      }
      return receiptOf(params);
    }
    if (action === 'composer/receipt') return receiptOf(params);
    if (action === 'composer/settle' || action === 'composer/release') {
      const request = native.requests.get(requestId);
      if (!request) throw new AgentGatewayError('No such request', 'REQUEST_UNAVAILABLE');
      finish(params);
      if (action === 'composer/settle') return receiptOf(params);
      const draft = runtime.drafts.get(threadId);
      if (native.pending.get(threadId)?.requestId === requestId) {
        native.pending.delete(threadId);
        if (draft.text !== request.text || draft.attachments.length !== request.attachments.length)
          runtime.drafts.set(threadId, {...draft, recovery: [...draft.recovery ?? [], {id: requestId, text: request.text, status: 'saved-draft', attachments: request.attachments}]});
      }
      return runtime.drafts.get(threadId);
    }
    return gateway(action, params);
  };
  /** Sends [text] with [next] typed before the answer comes, which leaves the outcome unknown. */
  native.leaveUnknown = async (host, text, next) => {
    const gate = deferred(), submit = runtime.callAgent;
    runtime.callAgent = async (action, params) => {
      if (action === 'composer/submit') await gate.promise;
      return submit(action, params);
    };
    await send(host, text);
    if (next) await type(host, next);
    gate.resolve(); await flush(host);
    runtime.callAgent = submit;
    assert.equal(host.result.pendingSubmission?.text, text);
  };
  return Object.assign(native, {actions});
}
const nextTextStored = id => runtime.storage.has(`taku.agent.nextText.v1.${id}`);

for (const next of ['好', '再来一条']) {
  test(`「${next}」 typed after 「好」, whose delivery is confirmed only later, is kept as the next message`, async t => {
    const native = submissionGateway(t);
    const host = mount(); await flush(host);
    await native.leaveUnknown(host, '好', next);
    const [requestId] = native.requests.keys();
    assert.deepEqual([host.result.draft, words('thread-a'), count(native.actions, 'composer/handoff')], [next, '好', 0], 'the saved draft still is the message sent');
    native.requests.get(requestId).state = 'queued';
    host.result.onRetrySubmission(); await flush(host);
    assert.deepEqual([host.result.draft, words('thread-a'), host.result.pendingSubmission, host.result.error], [next, next, null, '']);
    assert.deepEqual([savedDrafts('thread-a'), nextTextStored('thread-a')], [[], false], 'a delivered message leaves no saved draft');
    assert.equal(native.requests.size, 1);
  });
}

test('a message that never reached the gateway is retried at its own revision, whatever was typed since', async t => {
  const native = submissionGateway(t);
  native.outcome = 'lost';
  const host = mount(); await flush(host);
  await host.result.onPickAttachment('image'); await flush(host);
  await native.leaveUnknown(host, 'First', 'Second');
  await type(host, 'Second, longer');
  native.outcome = 'queued';
  host.result.onRetrySubmission(); await flush(host);
  assert.deepEqual([...native.requests.values()].map(request => [request.text, request.attachments, request.state]), [['First', [photo('photo-1')], 'queued']]);
  assert.deepEqual([host.result.draft, words('thread-a'), host.result.error], ['Second, longer', 'Second, longer', '']);
  assert.deepEqual([savedDrafts('thread-a'), nextTextStored('thread-a')], [[], false]);
});

test('a retry that is refused puts the message with the saved drafts once and keeps the newer text', async t => {
  const native = submissionGateway(t);
  native.outcome = 'lost';
  const host = mount(); await flush(host);
  await native.leaveUnknown(host, 'First', 'Second');
  const gateway = runtime.callAgent;
  runtime.callAgent = (action, params) => action === 'composer/submit' ? refuse() : gateway(action, params);
  host.result.onRetrySubmission(); await flush(host);
  assert.deepEqual([host.result.draft, words('thread-a'), host.result.pendingSubmission], ['Second', 'Second', null]);
  assert.deepEqual(savedDrafts('thread-a'), [['First', []]]);
});

for (const outcome of ['deliveryUnknown', 'lost']) {
  test(`going on without resending a message (${outcome}) keeps one copy of it`, async t => {
    const native = submissionGateway(t);
    native.outcome = outcome;
    const host = mount(); await flush(host);
    await native.leaveUnknown(host, 'First', 'Second');
    assert.deepEqual(savedDrafts('thread-a'), []);
    host.result.onContinueWithoutResending(); await flush(host);
    assert.deepEqual([host.result.draft, words('thread-a'), host.result.pendingSubmission], ['Second', 'Second', null]);
    assert.deepEqual([savedDrafts('thread-a'), nextTextStored('thread-a')], [[['First', []]], false]);
  });
}

test('text typed after an unconfirmed message outlives a restart, and one whose delivery is confirmed by then leaves nothing behind', async t => {
  const native = submissionGateway(t);
  let host = mount(); await flush(host);
  await native.leaveUnknown(host, 'First', 'Second');
  await restartProcess(host); host = mount(); await flush(host);
  assert.deepEqual([host.result.draft, words('thread-a'), host.result.pendingSubmission?.text], ['Second', 'First', 'First']);
  native.requests.get(host.result.pendingSubmission.requestId).state = 'queued';
  await restartProcess(host); host = mount(); await flush(host);
  assert.deepEqual([host.result.draft, words('thread-a'), host.result.pendingSubmission], ['Second', 'Second', null]);
  assert.deepEqual([savedDrafts('thread-a'), nextTextStored('thread-a')], [[], false]);
});

test('while a message is unconfirmed its saved draft takes no attachment, and Send does not take newer text for it', async t => {
  const native = submissionGateway(t);
  const host = mount(); await flush(host);
  await native.leaveUnknown(host, '好', '好');
  const {revision} = runtime.drafts.get('thread-a');
  await host.result.onPickAttachment('image'); await flush(host);
  assert.ok(host.result.error);
  host.result.onSend(); await flush(host);
  assert.deepEqual([host.result.draft, host.result.pendingSubmission?.text, runtime.drafts.get('thread-a').revision], ['好', '好', revision]);
  assert.equal(native.requests.size, 1);
});

test('an unconfirmed message edited and changed back is still that message', async t => {
  const native = submissionGateway(t);
  const host = mount(); await flush(host);
  await native.leaveUnknown(host, 'First', '');
  assert.equal(host.result.draft, 'First');
  await type(host, 'First, longer');
  assert.deepEqual([words('thread-a'), nextTextStored('thread-a')], ['First', true]);
  await type(host, 'First');
  assert.equal(nextTextStored('thread-a'), false);
  native.requests.get(host.result.pendingSubmission.requestId).state = 'queued';
  host.result.onSend(); await flush(host);
  assert.deepEqual([host.result.draft, words('thread-a'), host.result.pendingSubmission], ['', '', null]);
});

for (const [name, answer] of [['refused', refuse], ['unconfirmed', () => { throw new AgentGatewayError('No answer'); }]]) {
  test(`text typed during a new task's first send, then left for TAKU, is saved when the send ends ${name}`, async t => {
    newTaskGateway(t);
    let host = mount(); await flush(host);
    await newTask(host);
    const moving = hold('composer/move'), submitting = hold('composer/submit', answer);
    await send(host, 'Book a table');
    await type(host, 'For two');
    host.result.onSelectMainChat(); await flush(host);
    moving.resolve(); await flush(host);
    submitting.resolve(); await flush(host);
    assert.deepEqual(page(host), ['thread-a', true, '']);
    await restartProcess(host); runtime.threadId = ''; host = mount(); await flush(host);
    host.result.onSelectThread('created-1'); await flush(host);
    assert.equal(host.result.draft, 'For two');
    assert.deepEqual([words('created-1'), savedDrafts('created-1')],
      name === 'refused' ? ['For two', [['Book a table', []]]] : ['Book a table', []]);
  });
}

test('text typed before a move went unanswered is saved once the message is found, though its conversation cannot be opened', async t => {
  newTaskGateway(t);
  t.mock.timers.enable({apis: ['setTimeout', 'Date']});
  const host = mount(); await flush(host);
  await newTask(host);
  const connection = {goesSilent: true};
  loseAnswer('composer/move', connection);
  const creating = hold('createThread');
  await send(host, 'Book a table');
  await type(host, 'For two');
  creating.resolve(); await flush(host);
  connection.silent = false;
  const gateway = runtime.callAgent;
  let found = false;
  runtime.callAgent = async (action, params) => {
    if (action !== 'composer/read' || params.threadId !== 'created-1') return gateway(action, params);
    if (found) return busy();
    found = true;
    return gateway(action, params);
  };
  t.mock.timers.tick(1000); await flush(host);
  assert.equal(host.result.draftReady, false);
  host.result.onSelectMainChat(); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a');
  assert.deepEqual([nextTextStored(NEW_TASK), nextTextStored('created-1')], [false, true]);
  runtime.callAgent = gateway;
  host.result.onSelectThread('created-1'); await flush(host);
  assert.equal(host.result.draft, 'For two');
  assert.deepEqual([words('created-1'), savedDrafts('created-1'), nextTextStored('created-1')], ['For two', [['Book a table', []]], false]);
});

const nextText = id => JSON.parse(runtime.storage.get(`taku.agent.nextText.v1.${id}`) ?? '{}').text;
const moveStored = source => runtime.storage.has(`taku.agent.firstMove.v1.${source}`);
/** Leaves and returns to the app. */
async function returnToApp(host) {
  for (const listener of runtime.visibility) listener(false);
  await flush(host);
  for (const listener of runtime.visibility) listener(true);
  await flush(host);
}
for (const [answered, state] of [['is delivered', 'queued'], ['stays unknown', 'deliveryUnknown']]) {
  test(`text typed during a send is stored at once and found after a restart, when the message ${answered}`, async t => {
    const native = submissionGateway(t);
    native.outcome = state;
    let host = mount(); await flush(host);
    const submit = runtime.callAgent;
    runtime.callAgent = async (action, params) => {
      const result = await submit(action, params);
      return action === 'composer/submit' ? new Promise(() => {}) : result;
    };
    await send(host, 'First');
    await type(host, 'Sec'); await type(host, 'Second');
    assert.equal(nextText('thread-a'), 'Second', 'before the send has returned');
    runtime.callAgent = submit;
    await restartProcess(host); host = mount(); await flush(host);
    assert.deepEqual([host.result.draft, host.result.pendingSubmission?.text], ['Second', state === 'queued' ? undefined : 'First']);
    assert.deepEqual([words('thread-a'), savedDrafts('thread-a'), nextTextStored('thread-a')],
      state === 'queued' ? ['Second', [], false] : ['First', [], true]);
  });
}

test('an unconfirmed message emptied and typed again is another message, which the late receipt leaves alone', async t => {
  const native = submissionGateway(t);
  let host = mount(); await flush(host);
  await native.leaveUnknown(host, '好', '');
  await type(host, ''); await type(host, '好');
  assert.equal(nextText('thread-a'), '好');
  await restartProcess(host); host = mount(); await flush(host);
  await type(host, '好的'); await type(host, '好');
  native.requests.get(host.result.pendingSubmission.requestId).state = 'queued';
  host.result.onRetrySubmission(); await flush(host);
  assert.deepEqual([host.result.draft, words('thread-a'), host.result.pendingSubmission, savedDrafts('thread-a')], ['好', '好', null, []]);
});

for (const how of ['delivered', 'given up while its receipt is missing']) {
  for (const back of ['the conversation', 'the app']) {
    test(`a message ${how} in Home no longer holds the draft on return to ${back}`, async t => {
      const native = submissionGateway(t);
      const host = mount(); await flush(host);
      await native.leaveUnknown(host, 'First', 'Second');
      const {requestId} = host.result.pendingSubmission, key = {threadId: 'thread-a', requestId};
      if (back === 'the conversation') { host.result.onSelectThread('thread-b'); await flush(host); }
      if (how === 'delivered') {
        native.requests.get(requestId).state = 'queued';
        await runtime.callAgent('composer/settle', key);
      } else {
        native.requests.get(requestId).state = 'missing';
        await runtime.callAgent('composer/release', key);
      }
      if (back === 'the conversation') { host.result.onSelectThread('thread-a'); await flush(host); }
      else await returnToApp(host);
      assert.deepEqual([host.result.pendingSubmission, host.result.draft, words('thread-a'), host.result.error], [null, 'Second', 'Second', '']);
      assert.deepEqual([runtime.storage.has(pendingKey('thread-a')), nextTextStored('thread-a')], [false, false]);
      assert.equal(await host.result.onAddPlugin('map'), true);
      if (how === 'delivered') runtime.completed.push({threadId: 'thread-a', requestId, text: 'First'});
      host.result.onRefresh(); await flush(host);
      native.outcome = 'queued';
      host.result.onSend(); await flush(host);
      assert.deepEqual([...native.requests.values()].map(request => request.text), ['First', 'Second']);
    });
  }
}

test('a request native never registered, or whose state cannot be read, keeps the draft and its card', async t => {
  const native = submissionGateway(t);
  native.outcome = 'lost';
  const host = mount(); await flush(host);
  await native.leaveUnknown(host, 'First', 'Second');
  await returnToApp(host);
  assert.deepEqual([host.result.pendingSubmission?.text, host.result.draft, words('thread-a')], ['First', 'Second', 'First']);
  const gateway = runtime.callAgent;
  for (const silent of ['composer/settle', 'composer/read']) {
    runtime.callAgent = (action, params) => action === silent ? busy() : gateway(action, params);
    await returnToApp(host);
    assert.deepEqual([host.result.pendingSubmission?.text, host.result.draft, words('thread-a')], ['First', 'Second', 'First'], silent);
  }
});

test('another request native waits for takes the settled one\'s place, with its own card', async t => {
  const native = submissionGateway(t);
  const host = mount(); await flush(host);
  await native.leaveUnknown(host, 'First', 'Second');
  native.requests.get(host.result.pendingSubmission.requestId).state = 'queued';
  await runtime.callAgent('composer/settle', {threadId: 'thread-a', requestId: host.result.pendingSubmission.requestId});
  await runtime.callAgent('composer/write', {threadId: 'thread-a', text: 'From Home'});
  native.outcome = 'deliveryUnknown';
  await runtime.callAgent('composer/submit', {threadId: 'thread-a', requestId: 'home-request', action: 'sendMessage', attachmentIds: [], revision: runtime.drafts.get('thread-a').revision});
  await returnToApp(host);
  assert.deepEqual([host.result.pendingSubmission?.requestId, host.result.draft, words('thread-a')], ['home-request', 'Second', 'From Home']);
  assert.equal(await host.result.onAddPlugin('map'), false);
  host.result.onContinueWithoutResending(); await flush(host);
  assert.deepEqual([host.result.pendingSubmission, host.result.draft, words('thread-a'), savedDrafts('thread-a')], [null, 'Second', 'Second', [['From Home', []]]]);
});

test('a message Home submits just before the next one is handed over keeps the draft, and the next one waits for it', async t => {
  const native = submissionGateway(t);
  const host = mount(); await flush(host);
  await native.leaveUnknown(host, 'First', 'Second');
  native.requests.get(host.result.pendingSubmission.requestId).state = 'queued';
  const gateway = runtime.callAgent;
  let raced = false;
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/handoff' && !raced) {
      raced = true;
      const {revision} = await gateway('composer/write', {threadId: 'thread-a', text: 'From Home'});
      await gateway('composer/submit', {threadId: 'thread-a', requestId: 'home-request', action: 'sendMessage', attachmentIds: [], revision});
    }
    return gateway(action, params);
  };
  await returnToApp(host);
  assert.equal(raced, true);
  assert.deepEqual([host.result.pendingSubmission?.requestId, host.result.draft, words('thread-a'), nextText('thread-a')], ['home-request', 'Second', 'From Home', 'Second']);
  native.requests.get('home-request').state = 'queued';
  await returnToApp(host);
  assert.deepEqual([host.result.pendingSubmission, host.result.draft, words('thread-a'), savedDrafts('thread-a')], [null, 'Second', 'Second', []]);
});

test('a plugin is refused before the @query is touched while a message is unconfirmed, and replaces only that once taken', async t => {
  const native = submissionGateway(t);
  const host = mount(); await flush(host);
  await native.leaveUnknown(host, 'First', 'Second @map');
  const pick = () => host.result.onAddPlugin('map', {text: 'Second @map', without: 'Second '});
  assert.equal(host.result.canChangeExtras(), false);
  assert.equal(await pick(), false); await flush(host);
  assert.deepEqual([host.result.draft, nextText('thread-a'), count(native.actions, 'composer/plugin/add')], ['Second @map', 'Second @map', 0]);
  assert.match(host.result.error, /still needs confirmation/);
  let picked = 0;
  runtime.pick = async () => { picked++; return null; };
  await host.result.onPickAttachment('image'); await flush(host);
  assert.equal(picked, 0, 'the picker does not open');
  native.requests.get(host.result.pendingSubmission.requestId).state = 'queued';
  host.result.onRetrySubmission(); await flush(host);
  assert.equal(host.result.canChangeExtras(), true);
  const gateway = runtime.callAgent;
  runtime.callAgent = (action, params) => action === 'composer/plugin/add' ? busy() : gateway(action, params);
  assert.equal(await pick(), false); await flush(host);
  assert.equal(host.result.draft, 'Second @map', 'refused by native');
  runtime.callAgent = gateway;
  const adding = hold('composer/plugin/add'), changed = pick();
  await type(host, 'Second @maps');
  adding.resolve();
  assert.equal(await changed, true); await flush(host);
  assert.equal(host.result.draft, 'Second @maps', 'edited meanwhile');
  await type(host, 'Second @map');
  assert.equal(await pick(), true); await flush(host);
  assert.deepEqual([host.result.draft, words('thread-a'), host.result.plugins.map(plugin => plugin.id)], ['Second ', 'Second ', ['map']]);
});

test('a plugin from the Plugin Market waits until the unconfirmed message is settled', async t => {
  const native = submissionGateway(t);
  const host = mount(); await flush(host);
  await native.leaveUnknown(host, 'First', 'Second');
  host.result.onIncomingPlugin('map'); await flush(host);
  assert.equal(count(native.actions, 'composer/plugin/add'), 0);
  native.requests.get(host.result.pendingSubmission.requestId).state = 'queued';
  host.result.onRetrySubmission(); await flush(host);
  assert.deepEqual([host.result.draft, host.result.plugins.map(plugin => plugin.id)], ['Second', ['map']]);
});

test('a new task\'s first send stays a send for the page it left, which takes no more text', async t => {
  newTaskGateway(t);
  const host = mount(); await flush(host);
  await newTask(host);
  const moving = hold('composer/move'), submitting = hold('composer/submit');
  await send(host, 'Book a table');
  assert.deepEqual([host.result.sending, host.result.acceptsNext], [true, true]);
  host.result.onSelectMainChat(); await flush(host);
  moving.resolve(); await flush(host);
  assert.deepEqual([host.result.sending, host.result.acceptsNext], [true, false]);
  assert.equal(host.result.onDraftChange('Lost'), false);
  submitting.resolve(); await flush(host);
  assert.deepEqual([host.result.sending, host.result.acceptsNext, ...page(host)], [false, false, 'thread-a', true, '']);
});

test('a retry is a send too: the entry takes the next message until it ends', async t => {
  const native = submissionGateway(t);
  const host = mount(); await flush(host);
  await native.leaveUnknown(host, 'First', '');
  const gate = hold('composer/receipt');
  host.result.onRetrySubmission(); await flush(host);
  assert.deepEqual([host.result.sending, host.result.acceptsNext, host.result.draft], [true, true, '']);
  await type(host, 'First');
  native.requests.get(host.result.pendingSubmission.requestId).state = 'queued';
  gate.resolve(); await flush(host);
  assert.deepEqual([host.result.sending, host.result.draft, words('thread-a'), savedDrafts('thread-a')], [false, 'First', 'First', []]);
});

/** Where the app is killed as a first message moves and the next one is brought along. */
const interruptions = ['before the move', 'after the move', 'after the target key', 'after the source key'];
for (const [entry, main] of [['TAKU\'s empty conversation', ''], ['New task', 'thread-a']]) {
  const source = main ? NEW_TASK : '';
  for (const at of interruptions) for (const reopened of ['source', 'target']) {
    test(`text typed during a first send from ${entry} survives a restart ${at} and is handed over once, ${reopened} opened first`, async t => {
      const actions = newTaskGateway(t, {main});
      let host = mount(); await flush(host);
      if (main) await newTask(host);
      const native = runtime.callAgent, moved = at !== 'before the move';
      runtime.callAgent = async (action, params) => {
        if (action !== 'composer/move') return native(action, params);
        if (moved) await native(action, params);
        return new Promise(() => {});
      };
      await send(host, 'Book a table');
      await type(host, 'For two');
      const move = JSON.parse(runtime.storage.get(`taku.agent.firstMove.v1.${source}`));
      assert.deepEqual([move.source, move.target, typeof move.sourceRevision, Boolean(move.handoffId)], [source, 'created-1', 'string', true]);
      assert.equal(nextText(source), 'For two');
      runtime.callAgent = native;
      const sourceKey = `taku.agent.nextText.v1.${source}`;
      if (at === 'after the target key' || at === 'after the source key')
        runtime.storage.set('taku.agent.nextText.v1.created-1', JSON.stringify({...JSON.parse(runtime.storage.get(sourceKey)), handoffId: move.handoffId}));
      if (at === 'after the source key') runtime.storage.delete(sourceKey);
      await restartProcess(host); runtime.threadId = ''; host = mount(); await flush(host);
      const open = async which => {
        if (which === 'target') host.result.onSelectThread('created-1');
        else if (main) host.result.onNewTask();
        else host.result.onSelectThread('');
        await flush(host);
      };
      for (const which of reopened === 'source' ? ['source', 'target', 'source'] : ['target', 'source', 'target']) await open(which);
      const holder = moved ? 'created-1' : source, other = moved ? source : 'created-1';
      assert.deepEqual([words(holder), savedDrafts(holder)], ['For two', [['Book a table', []]]]);
      assert.deepEqual([words(other), savedDrafts(other)], ['', []]);
      assert.equal(actions.filter(([action, params]) => action === 'composer/handoff' && params.text === 'For two').length, 1);
      assert.deepEqual([moveStored(source), nextTextStored(source), nextTextStored('created-1')], [false, false, false]);
      if (at === 'after the target key') assert.equal(actions.find(([action]) => action === 'composer/handoff')[1].handoffId, move.handoffId);
    });
  }
}

/** Holds every write and removal of [id]'s next message until the returned gate opens. */
function holdNextText(id) {
  const gate = deferred();
  runtime.heldWrites.set(`taku.agent.nextText.v1.${id}`, gate.promise);
  return gate;
}
for (const [entry, main] of [['TAKU\'s empty conversation', ''], ['New task', 'thread-a']]) {
  const source = main ? NEW_TASK : '';
  /** A first send from [entry] whose move is under way, with 'For two' typed after it. */
  const sendFirst = async t => {
    newTaskGateway(t, {main});
    const host = mount(); await flush(host);
    if (main) await newTask(host);
    const moving = hold('composer/move');
    await send(host, 'Book a table');
    await type(host, 'For two');
    return {host, moving};
  };

  test(`text typed on ${entry} while the next message is stored with the new thread belongs to that thread`, async t => {
    const {host, moving} = await sendFirst(t);
    const storing = holdNextText('created-1'), submitting = hold('composer/submit');
    moving.resolve(); await flush(host);
    await type(host, 'For two at eight');
    assert.deepEqual([host.result.draftSessionId, host.result.draft], [source, 'For two at eight']);
    assert.deepEqual([nextText(source), nextTextStored('created-1')], ['For two at eight', false]);
    storing.resolve(); await flush(host);
    assert.deepEqual([host.result.draftSessionId, host.result.draft], ['created-1', 'For two at eight']);
    assert.deepEqual([nextTextStored(source), nextText('created-1')], [false, 'For two at eight']);
    submitting.resolve(); await flush(host);
    assert.deepEqual(runtime.calls.map(call => [call.threadId, call.text]), [['created-1', 'Book a table']]);
    assert.deepEqual([host.result.draft, words('created-1'), words(source)], ['For two at eight', 'For two at eight', '']);
  });

  const reopen = async host => {
    runtime.heldWrites.clear(); runtime.heldReads.clear(); runtime.failWrite = null;
    await restartProcess(host); runtime.threadId = ''; host = mount(); await flush(host);
    // TAKU opens in the thread its first message claimed.
    if (main) await newTask(host);
    return host;
  };
  const assertLastInputRecovered = host => {
    assert.deepEqual([host.result.draftSessionId, host.result.draft], ['created-1', 'For two at eight']);
    assert.deepEqual([words('created-1'), savedDrafts('created-1')], ['For two at eight', [['Book a table', []]]]);
    assert.deepEqual([moveStored(source), nextTextStored(source), nextTextStored('created-1')], [false, false, false]);
  };

  for (const outcome of ['stalled', 'failed']) for (const typed of ['before', 'after']) {
    test(`the last text typed on ${entry} ${typed} the new thread takes over survives a restart when storing it there ${outcome}`, async t => {
      const {host, moving} = await sendFirst(t);
      t.mock.timers.enable({apis: ['setTimeout', 'Date']});
      const storingSource = holdNextText(source), storingTarget = holdNextText('created-1');
      await type(host, 'For two at');
      if (typed === 'before') await type(host, 'For two at eight');
      moving.resolve(); await flush(host);
      if (typed === 'after') await type(host, 'For two at eight');
      storingSource.resolve(); await flush(host);
      if (outcome === 'failed') {
        runtime.failWrite = 'taku.agent.nextText.v1.created-1';
        storingTarget.resolve(); await flush(host);
      }
      assert.equal(host.result.draft, 'For two at eight');
      assert.deepEqual([nextText(source), nextTextStored('created-1'), moveStored(source)], ['For two at eight', false, true]);
      assertLastInputRecovered(await reopen(host));
    });
  }

  test(`text typed on ${entry} once the new thread has stored the next message wins over the older copy left behind`, async t => {
    const {host, moving} = await sendFirst(t);
    holdNextText(source);
    moving.resolve(); await flush(host);
    await type(host, 'For two at eight');
    assert.deepEqual([nextText(source), nextText('created-1'), moveStored(source)], ['For two', 'For two at eight', true]);
    assertLastInputRecovered(await reopen(host));
  });

  test(`an older copy in the new thread gives way to the last text typed on ${entry}`, async t => {
    const {host, moving} = await sendFirst(t);
    const storingTarget = holdNextText('created-1');
    moving.resolve(); await flush(host);
    await type(host, 'For two at eight');
    // The write under way gets through with the text it began with; the one that follows it does not.
    holdNextText('created-1');
    storingTarget.resolve(); await flush(host);
    assert.deepEqual([nextText(source), nextText('created-1'), moveStored(source)], ['For two at eight', 'For two', true]);
    assertLastInputRecovered(await reopen(host));
  });

  for (const [what, typed] of [['typed', 'For two at eight'], ['emptied', '']]) {
    for (const outcome of ['stalled', 'failed']) {
      test(`the next message ${what} on ${entry} while its copy there is being removed survives a restart when storing it in the new thread ${outcome}`, async t => {
        const {host, moving} = await sendFirst(t);
        t.mock.timers.enable({apis: ['setTimeout', 'Date']});
        await type(host, 'For two at');
        const removingSource = holdNextText(source);
        moving.resolve(); await flush(host);
        assert.deepEqual([nextText(source), nextText('created-1')], ['For two at', 'For two at'], 'only the removal is left');
        if (outcome === 'stalled') holdNextText('created-1');
        else runtime.failWrite = 'taku.agent.nextText.v1.created-1';
        await type(host, typed);
        removingSource.resolve(); await flush(host);
        assert.deepEqual([host.result.draft, runtime.calls], [typed, []], 'the first message waits for the move to end');
        assert.deepEqual([nextText(source), nextText('created-1'), moveStored(source)], [typed, 'For two at', true]);
        const reopened = await reopen(host);
        if (typed) return assertLastInputRecovered(reopened);
        // Nothing follows the message not sent, which is the draft again.
        assert.deepEqual([reopened.result.draftSessionId, reopened.result.draft, savedDrafts('created-1')], ['created-1', 'Book a table', []]);
        assert.deepEqual([moveStored(source), nextTextStored(source), nextTextStored('created-1')], [false, false, false]);
      });
    }

    test(`the next message ${what} on ${entry} while its copy there is being removed goes on in the new thread, which leaves nothing behind`, async t => {
      const {host, moving} = await sendFirst(t);
      const submitting = hold('composer/submit'), removingSource = holdNextText(source);
      moving.resolve(); await flush(host);
      const storingTarget = holdNextText('created-1');
      await type(host, typed);
      removingSource.resolve(); await flush(host);
      storingTarget.resolve(); await flush(host);
      assert.deepEqual([host.result.draftSessionId, host.result.draft, nextText('created-1')], ['created-1', typed, typed]);
      assert.deepEqual([moveStored(source), nextTextStored(source)], [false, false]);
      submitting.resolve(); await flush(host);
      assert.deepEqual(runtime.calls.map(call => [call.threadId, call.text]), [['created-1', 'Book a table']]);
      assert.deepEqual([host.result.draft, words('created-1'), nextTextStored('created-1')], [typed, typed, false]);
    });
  }

  for (const restarted of [false, true]) {
    test(`text typed anew after a refused first send from ${entry} outlives the emptied text still being settled${restarted ? ', also across a restart' : ''}`, async t => {
      const {host, moving} = await sendFirst(t);
      const submitting = hold('composer/submit', refuse);
      moving.resolve(); await flush(host);
      await type(host, '');
      const lookingUp = deferred();
      runtime.heldReads.set('taku.agent.firstMove.v1.', lookingUp.promise);
      submitting.resolve(); await flush(host);
      await type(host, 'For two at eight');
      assert.equal(nextText('created-1'), 'For two at eight');
      if (!restarted) {
        lookingUp.resolve(); await flush(host);
        assertLastInputRecovered(host);
      }
      const reopened = await reopen(host);
      // The move is over, so New task is another page by now.
      reopened.result.onSelectThread('created-1'); await flush(reopened);
      assertLastInputRecovered(reopened);
    });
  }
}

test('text that could not follow its message into the new thread yet is handed over by neither page', async t => {
  const actions = newTaskGateway(t);
  t.mock.timers.enable({apis: ['setTimeout', 'Date']});
  const host = mount(); await flush(host);
  await newTask(host);
  const moving = hold('composer/move');
  await send(host, 'Book a table');
  await type(host, 'For two');
  runtime.failWrite = 'taku.agent.nextText.v1.created-1';
  moving.resolve(); await flush(host);
  assert.deepEqual([count(actions, 'composer/submit'), count(actions, 'composer/handoff'), moveStored(NEW_TASK)], [0, 0, true]);
  assert.equal(nextText(NEW_TASK), 'For two');
  runtime.failWrite = null;
  t.mock.timers.tick(1000); await flush(host);
  assert.deepEqual(page(host), ['created-1', false, 'For two']);
  assert.deepEqual([words('created-1'), savedDrafts('created-1'), count(actions, 'composer/handoff'), moveStored(NEW_TASK)], ['For two', [['Book a table', []]], 1, false]);
});

test('unchanged workspace, session, and thread polls keep stable references without churning controller state', async t => {
  t.mock.timers.enable({apis: ['setTimeout', 'Date']});
  reset(t);
  const host = mount();
  await flush(host);
  const baseline = host.result;
  const {session, threads, workspaces, attachments, plugins, recovery, onSend, onDraftChange, onSelectThread, onRefresh} = baseline;

  // Advance timers through several 1s workspace polls and a 3.5s idle readSession poll.
  t.mock.timers.tick(1000); await flush(host);
  t.mock.timers.tick(1000); await flush(host);
  t.mock.timers.tick(2000); await flush(host);
  host.result.onOpenHistory(); await flush(host);

  assert.equal(host.result.session, session, 'identical readSession poll keeps SessionView identity');
  assert.equal(host.result.workspaces, workspaces, 'identical getWorkspaces poll keeps workspaces array identity');
  assert.equal(host.result.threads, threads, 'identical listThreads poll keeps threads array identity');
  assert.equal(host.result.attachments, attachments);
  assert.equal(host.result.plugins, plugins);
  assert.equal(host.result.recovery, recovery);
  assert.equal(host.result.onSend, onSend);
  assert.equal(host.result.onDraftChange, onDraftChange);
  assert.equal(host.result.onSelectThread, onSelectThread);
  assert.equal(host.result.onRefresh, onRefresh);
});
