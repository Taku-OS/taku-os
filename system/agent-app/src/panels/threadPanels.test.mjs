import test from 'node:test';
import assert from 'node:assert/strict';
import {replaceModules} from '../testing/replaceModules.mjs';

// The gateway, the directory's change signal and AppState are the only device I/O these modules touch.
const runtime = {calls: [], callAgent: async () => ({}), changed: new Set(), appState: new Set()};
globalThis[Symbol.for('taku.thread-panels.test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.thread-panels.test')];";
const mock = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
await replaceModules(import.meta.url, [
  ['../native/agent', mock(`export const callAgent = (method, params) => { runtime.calls.push([method, params]); return runtime.callAgent(method, params); };
    export const newRequestId = () => 'request';
    export const subscribeMatter = () => ({remove() {}});
    export class AgentGatewayError extends Error { constructor(message, code = 'GATEWAY_UNAVAILABLE') { super(message); this.code = code; } }`)],
  ['./host', mock(`export const onPanelsChanged = listener => { runtime.changed.add(listener); return {remove() { runtime.changed.delete(listener); }}; };`)],
  ['react-native', mock(`export const AppState = {currentState: 'active', addEventListener(_event, listener) {
    runtime.appState.add(listener); return {remove() { runtime.appState.delete(listener); }}; }};`)],
]);

const {turnPanels, watchTurnPanels} = await import('./threadPanels.ts');
const {readPanelCard} = await import('./panelCard.ts');

const settle = () => new Promise(resolve => setTimeout(resolve, 20));
const record = (panelId, patch = {}) => ({panelId, originThreadId: 'thread', matterId: `nsh:${panelId}`, sourceVersion: 1,
  metadataRevision: 0, title: panelId, position: 0, createdAt: 1, updatedAt: 1, ...patch});
const busy = () => Object.assign(new Error('busy'), {code: 'BUSY'});
const view = (panelId, patch = {}) => ({presentationRef: `panel:${panelId}`, projectId: `project-${panelId}`, projectRevision: 2,
  artifactKey: `artifact-${panelId}`, buildId: `build-${panelId}`, fallbackText: 'A list', ...patch});
/** Answers the directory with [panels], whatever they are when it is asked. */
const directory = panels => async (method, params) => {
  if (method !== 'panels') return {};
  if (params.operation === 'describe') return {version: 'taku.panels/1'};
  return {items: panels(), nextCursor: null, listRevision: 1};
};

test.beforeEach(() => { runtime.calls = []; });

test('the replies of a conversation follow the directory for the panels their turns made', async () => {
  let panels = [record('a', {createdTurnId: 'turn-1'})];
  runtime.callAgent = directory(() => panels);
  let told = 0;
  const stop = watchTurnPanels(() => { told++; });
  await settle();
  assert.equal(told, 1);
  const shown = turnPanels('thread', 'turn-1');
  assert.deepEqual(shown.map(({panel, made}) => [panel.panelId, made]), [['a', true]]);
  assert.equal(turnPanels('thread', 'turn-1'), shown, 'the same list until the directory changes');
  assert.equal(turnPanels('thread', 'turn-2'), turnPanels('thread', 'turn-9'), 'and one empty list for every other reply');
  assert.equal(turnPanels('', 'turn-1').length, 0);

  // The answer of a later turn changed the panel, and Home says the directory changed.
  panels = [record('a', {createdTurnId: 'turn-1', updatedTurnId: 'turn-2', sourceVersion: 2})];
  for (const changed of [...runtime.changed]) changed();
  await settle();
  assert.equal(told, 2);
  assert.deepEqual(turnPanels('thread', 'turn-2').map(({panel, made}) => [panel.panelId, panel.sourceVersion, made]), [['a', 2, false]]);

  // The panel was deleted while the app was away.
  panels = [];
  for (const returned of [...runtime.appState]) returned('active');
  await settle();
  assert.equal(turnPanels('thread', 'turn-1').length, 0);

  stop();
  assert.equal(runtime.changed.size + runtime.appState.size, 0, 'nothing is watched once no reply is shown');
});

test('a directory that cannot be read leaves the replies as they are and is read again', async () => {
  let panels = [record('a', {createdTurnId: 'turn-1'})];
  runtime.callAgent = directory(() => panels);
  const stop = watchTurnPanels(() => {});
  await settle();
  runtime.callAgent = async () => { throw Object.assign(new Error('gone'), {code: 'GATEWAY_UNAVAILABLE'}); };
  for (const changed of [...runtime.changed]) changed();
  await settle();
  assert.equal(turnPanels('thread', 'turn-1').length, 1);
  panels = [record('a', {createdTurnId: 'turn-1'}), record('b', {createdTurnId: 'turn-1', position: 1})];
  runtime.callAgent = directory(() => panels);
  for (const changed of [...runtime.changed]) changed();
  await settle();
  assert.equal(turnPanels('thread', 'turn-1').length, 2);
  stop();
});

test('a panel\'s project is read again while the gateway has no room, and carries its build', async () => {
  let asked = 0;
  runtime.callAgent = async method => {
    assert.equal(method, 'genui/views/get');
    if (++asked < 3) throw busy();
    return view('a');
  };
  const pauses = [];
  const card = await readPanelCard(record('a'), async ms => { pauses.push(ms); });
  assert.deepEqual(pauses, [150, 300]);
  assert.deepEqual(card, {state: 'nsh', nshProject: {schema: 'taku.nsh-genui/1', presentationRef: 'panel:a', projectId: 'project-a',
    projectRevision: 2, artifactKey: 'artifact-a', buildId: 'build-a', fallbackText: 'A list'}});
  assert.deepEqual(runtime.calls[0], ['genui/views/get', {presentationRef: 'panel:a'}]);
});

test('only the Assistant\'s own answer makes an NSH panel missing; a failed read says nothing about it', async () => {
  runtime.callAgent = async () => view('a', {projectId: '', artifactKey: '', projectRevision: 0});
  assert.deepEqual(await readPanelCard(record('a')), {state: 'missing'});
  assert.deepEqual(runtime.calls.map(call => call[0]), ['genui/views/get'], 'such a panel has no matter to read');

  runtime.callAgent = async () => { throw busy(); };
  await assert.rejects(readPanelCard(record('a'), async () => {}), error => error.code === 'BUSY');
  assert.equal(runtime.calls.length, 5, 'four attempts, as Home makes');
  runtime.callAgent = async () => { throw Object.assign(new Error('gone'), {code: 'GATEWAY_UNAVAILABLE'}); };
  await assert.rejects(readPanelCard(record('a')), error => error.code === 'GATEWAY_UNAVAILABLE');
});

test('a panel pinned from a matter shows that when it has no project of its own', async () => {
  runtime.callAgent = async method => {
    if (method === 'genui/views/get') throw Object.assign(new Error('gone'), {code: 'RUNTIME_ERROR'});
    return {snapshot: {}};
  };
  assert.deepEqual(await readPanelCard(record('a', {matterId: 'thread/card'})), {state: 'missing'});
  assert.deepEqual(runtime.calls.map(call => [call[0], call[1].matterId ?? call[1].presentationRef]),
    [['genui/views/get', 'panel:a'], ['readMatter', 'thread/card']]);
});

test('a list of panels reads two at a time', async () => {
  let running = 0, most = 0;
  runtime.callAgent = async (_method, params) => {
    most = Math.max(most, ++running);
    await settle();
    running--;
    return view(params.presentationRef.slice('panel:'.length));
  };
  const cards = await Promise.all(['a', 'b', 'c', 'd', 'e'].map(id => readPanelCard(record(id))));
  assert.equal(most, 2);
  assert.deepEqual(cards.map(card => card.nshProject.projectId), ['project-a', 'project-b', 'project-c', 'project-d', 'project-e']);
  // A read that fails gives its place up like one that succeeds.
  runtime.callAgent = async () => { throw new Error('gone'); };
  await Promise.allSettled(['a', 'b', 'c'].map(id => readPanelCard(record(id))));
  runtime.callAgent = async () => view('z');
  assert.equal((await readPanelCard(record('z'))).state, 'nsh');
});
