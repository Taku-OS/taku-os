import test from 'node:test';
import assert from 'node:assert/strict';
import {act, createElement} from 'react';
import {installHeadlessDocument} from '../testing/headlessDocument.mjs';
import {replaceModules} from '../testing/replaceModules.mjs';
import {settingsTextFor} from '../i18n/settings.ts';

// Real React effects, gateway queue, switch row and native text props. No phone or network.
const document = installHeadlessDocument();
const host = {createElement, rows: new Map(), text: new Map(), listeners: new Set()};
globalThis[Symbol.for('taku.settings.agent-test')] = host;
const moduleUrl = source => 'data:text/javascript,' + encodeURIComponent(
  "const host = globalThis[Symbol.for('taku.settings.agent-test')], box = ({children}) => children, none = () => null;\n" + source);
await replaceModules(import.meta.url, [
  ['react-native', moduleUrl(`
    export const View = box, Pressable = box, ScrollView = box, KeyboardAvoidingView = box;
    export const Text = props => {host.text.set(props.children, props); return null;};
    export const AppState = {currentState: 'active', addEventListener: (_, f) => {
      host.listeners.add(f); return {remove: () => host.listeners.delete(f)};
    }};
    export const BackHandler = {}, Platform = {OS: 'android'}, StyleSheet = {absoluteFill: {}};
    export const useColorScheme = () => 'light', useWindowDimensions = () => ({width: 320, height: 640, fontScale: 2});
  `)],
  ['react-native-safe-area-context', moduleUrl('export const useSafeAreaInsets = () => ({top: 24, bottom: 24});')],
  ['../design-system', moduleUrl(`
    export const ListRow = props => { host.rows.set(props.label, props); return host.createElement(host.ListRow, props); };
    export const ListGroup = box, SmoothSurface = box, TakuText = box;
    export const BottomSheet = none, Button = none, Header = none, Scrim = none, SkeletonRow = none, TakuIcon = none, Toast = none;
    export const blur = {}, radius = {}, overColor = () => '', size = {header: {height: 56}}, space = {};
    export const useTakuTheme = () => ({colors: {backgrounds: {}}});
  `)],
  ['../design-system/Glass', moduleUrl('export const SmoothSurface = box;')],
  ['../design-system/Icon', moduleUrl('export const TakuIcon = none;')],
  ['../design-system/Toggle', moduleUrl('export const Toggle = none;')],
  ['../chat/useImeBottom', moduleUrl('export const useKeyboardTop = () => null;')],
  ['../native/EdgeBlur', moduleUrl('export const EdgeBlur = box;')],
  ['../native/agent', moduleUrl('export const holdSecureScreen = () => none;')],
  ['../native/SecretField', moduleUrl("export const SavedKeyView = none, SecretField = none, newSecretFieldId = () => 'field';")],
  ['../native/cardImageFetch', moduleUrl('export const readCardImageFetch = () => true, saveCardImageFetch = none;')],
  ['./pages/ModelPage', moduleUrl('export const useAssistantModel = () => ({});')],
]);
host.ListRow = (await import('../design-system/List.tsx')).ListRow;
const {createRoot} = await import('react-dom/client');
const {SettingsContext} = await import('./kit.tsx');
const {AgentPage} = await import('./pages/AgentPage.tsx');
const en = settingsTextFor('en'), zh = settingsTextFor('zh');

async function mount(context) {
  context.mock.timers.enable({apis: ['setInterval']});
  host.rows.clear();
  host.text.clear();
  const root = createRoot(document.createElement('div'));
  context.after(() => act(async () => root.unmount()));
  const state = {reads: 0, autoUpdate: false, update: {state: 'idle'}, toasts: []};
  const call = async (action, params) => {
    if (action === 'runtime/update/auto') {
      if (state.rejected) throw Object.assign(new Error('refused'), {code: 'RUNTIME_UPDATE_UNAVAILABLE'});
      state.autoUpdate = params.enabled;
      return;
    }
    assert.equal(action, 'runtime/list');
    state.reads++;
    return state.pending ?? {active: 'codex', autoUpdate: state.autoUpdate,
      runtimes: [{id: 'codex', version: '0.161.0', installed: true, update: state.update}]};
  };
  const value = {call, t: en, focused: true, depth: 0, scrollMemory: new Map(), toast: text => state.toasts.push(text),
    system: {apps: [], bindings: {}, groups: [], models: []}};
  const render = changes => act(async () => {
    root.render(createElement(SettingsContext.Provider, {value: {...Object.assign(value, changes)}}, createElement(AgentPage)));
  });
  await render({});
  return {state, render, toggle: () => host.rows.get(value.t('rtUpdateAuto')),
    tick: ms => act(async () => context.mock.timers.tick(ms)),
    appState: next => act(async () => { for (const listener of host.listeners) listener(next); })};
}

test('idle Agent discovers an external check within four seconds and pauses when hidden', async context => {
  const {state, render, tick, appState} = await mount(context);
  assert.equal(host.rows.get('Codex').note, '0.161.0');
  state.update = {state: 'failed', error: 'RUNTIME_UPDATE_UNAVAILABLE'};
  await tick(3000);
  assert.equal(host.rows.get('Codex').note, '0.161.0 · ' + en('rtUpdateUnavailable'));
  assert.equal(state.reads, 2);
  await appState('background');
  await tick(9000);
  assert.equal(state.reads, 2);
  state.update = {state: 'checking'};
  await appState('active');
  assert.equal(state.reads, 3);
  state.update = {state: 'current'};
  await tick(1500);
  assert.equal(host.rows.get('Codex').note, '0.161.0 · ' + en('rtUpdateCurrent'));
  await render({focused: false});
  await tick(9000);
  assert.equal(state.reads, 4);
  await render({focused: true});
  assert.equal(state.reads, 5);
});

test('a delayed poll from the previous visit cannot overwrite a new read', async context => {
  const {state, render, tick} = await mount(context);
  const old = Promise.withResolvers();
  state.pending = old.promise;
  await tick(3000);
  await tick(3000);
  assert.equal(state.reads, 2, 'polling never overlaps an in-flight read');
  await render({focused: false});
  state.pending = null;
  state.update = {state: 'updated'};
  await render({focused: true});
  await act(async () => old.reject(new Error('stale')));
  assert.equal(host.rows.get('Codex').note, '0.161.0 · ' + en('updated'));
  assert.equal(host.rows.get(en('rtUpdateAuto')).disabled, false);
});

test('a rejected switch keeps the full recovery note through polls and language changes until success', async context => {
  const {state, render, tick, toggle} = await mount(context);
  state.rejected = true;
  await act(async () => toggle().onValueChange(true));
  for (const t of [en, zh]) {
    await render({t});
    await tick(3000);
    const message = t('rtUpdateUnavailable');
    assert.deepEqual([toggle().selected, toggle().noteTone, toggle().note], [false, 'destructive', message]);
    const text = host.text.get(message);
    assert.ok(text);
    assert.equal(text.numberOfLines, undefined, 'no truncation on narrow screens');
    assert.notEqual(text.allowFontScaling, false);
  }
  assert.deepEqual(state.toasts, []);
  state.autoUpdate = true;
  await tick(3000);
  assert.equal(toggle().note, zh('rtUpdateAutoNote'));
  state.autoUpdate = false;
  await tick(3000);
  assert.equal(toggle().note, zh('rtUpdateAutoNote'));
  await act(async () => toggle().onValueChange(true));
  assert.equal(toggle().note, zh('rtUpdateUnavailable'));
  state.rejected = false;
  await act(async () => toggle().onValueChange(true));
  assert.deepEqual([toggle().selected, toggle().note], [true, zh('rtUpdateAutoNote')]);
});
