import test from 'node:test';
import assert from 'node:assert/strict';
import React, {act, createElement} from 'react';
import {installHeadlessDocument} from '../testing/headlessDocument.mjs';
import {replaceModules} from '../testing/replaceModules.mjs';

const document = installHeadlessDocument();
/** The directory's panels for the turn on screen, what the card asked the Assistant to open, and what it drew. */
const runtime = {React, panels: [], opened: [], open: async () => {}, pressables: new Map(), previews: []};
globalThis[Symbol.for('taku.panel-link-card.test')] = runtime;
const mock = source => `data:text/javascript,${encodeURIComponent(`const runtime = globalThis[Symbol.for('taku.panel-link-card.test')], {React} = runtime;
const box = ({children, testID}) => React.createElement('div', {'data-testid': testID}, typeof children === 'function' ? children({pressed: false}) : children);
const none = () => null;
${source}`)}`;
await replaceModules(import.meta.url, [
  ['react-native', mock(`export const View = box, Text = box, ActivityIndicator = none;
    export const Pressable = props => { runtime.pressables.set(props.testID, props); return box(props); };
    export const StyleSheet = {create: styles => styles, absoluteFill: {}};`)],
  ['react-native-svg', mock('export const Defs = none, LinearGradient = none, Rect = none, Stop = none; export default none;')],
  ['./ChromeIcon', mock('export const ChromeIcon = none;')],
  ['../panels/PanelPreview', mock('export const PanelPreview = props => { runtime.previews.push(props); return null; };')],
  ['../panels/threadPanels', mock('export const useTurnPanels = (threadId, turnId) => runtime.panels.filter(entry => entry.threadId === threadId && entry.turnId === turnId);')],
  ['../panels/client', mock('export const openPanel = panelId => { runtime.opened.push(panelId); return runtime.open(panelId); };')],
]);
const {createRoot} = await import('react-dom/client');
const {TurnPanelLinks} = await import('./PanelLinkCard.tsx');

const panel = (panelId, title) => ({panelId, originThreadId: 'thread', matterId: `nsh:${panelId}`, sourceVersion: 1, metadataRevision: 0, title, position: 0, createdAt: 1, updatedAt: 1});
const textOf = node => node.nodeValue ?? node.childNodes.map(textOf).join('|');

async function mount(t, props) {
  runtime.opened = []; runtime.previews = []; runtime.pressables.clear();
  const container = document.createElement('div'), root = createRoot(container);
  await act(async () => { root.render(createElement(TurnPanelLinks, {threadId: 'thread', language: 'en', ...props})); });
  t.after(() => act(async () => root.unmount()));
  return {text: () => textOf(container), press: name => act(async () => runtime.pressables.get(name).onPress())};
}

test('a reply leads to the panel its turn made: the directory\'s title, Home\'s picture of it and the way there', async t => {
  runtime.panels = [{threadId: 'thread', turnId: 'turn-1', panel: panel('a', 'Reading list'), made: true}];
  runtime.open = async () => {};
  assert.equal((await mount(t, {turnId: 'turn-2'})).text(), '', 'a reply that made no panel has no card');

  const card = await mount(t, {turnId: 'turn-1'});
  assert.equal(card.text(), 'Panel|Reading list|A panel created for you|View panel');
  assert.equal(runtime.previews.at(-1).panel.panelId, 'a');
  assert.equal(runtime.previews.at(-1).part, 'card', 'the card alone: its title is in the caption already');
  await card.press('panel-link-open-a');
  assert.deepEqual(runtime.opened, ['a']);
  assert.equal(card.text(), 'Panel|Reading list|A panel created for you|View panel');
});

test('a panel the turn changed says so, and one Home cannot open says that', async t => {
  runtime.panels = [{threadId: 'thread', turnId: 'turn-3', panel: panel('b', ''), made: false}];
  runtime.open = async () => { throw Object.assign(new Error('gone'), {code: 'PANEL_NOT_FOUND'}); };
  const card = await mount(t, {turnId: 'turn-3', language: 'zh'});
  assert.equal(card.text(), '面板|面板|已在这次回复中更新|查看面板', 'a panel without a title is named as the list names it');
  await card.press('panel-link-open-b');
  assert.deepEqual(runtime.opened, ['b']);
  assert.match(card.text(), /该面板已不存在。$/);
});
