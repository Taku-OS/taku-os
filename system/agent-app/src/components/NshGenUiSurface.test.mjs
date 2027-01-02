import test from 'node:test';
import assert from 'node:assert/strict';
import React, {act, createElement} from 'react';
import {installHeadlessDocument} from '../testing/headlessDocument.mjs';
import {replaceModules} from '../testing/replaceModules.mjs';

const document = installHeadlessDocument();
/** The latest props of the native view, and whether it is drawn. */
const runtime = {React, native: null, natives: 0};
globalThis[Symbol.for('taku.nsh-genui-surface.test')] = runtime;
const mock = source => `data:text/javascript,${encodeURIComponent(`const runtime = globalThis[Symbol.for('taku.nsh-genui-surface.test')], {React} = runtime;
const box = ({children, testID, ref}) => React.createElement('div', {'data-testid': testID, ref}, children);
${source}`)}`;
await replaceModules(import.meta.url, [
  ['react-native', mock(`export const View = box, Text = box;
    export const StyleSheet = {create: styles => styles, absoluteFill: {}};`)],
  ['expo', mock(`export const requireNativeView = () => props => {
    runtime.native = props;
    React.useEffect(() => { runtime.natives += 1; return () => { runtime.natives -= 1; }; }, []);
    return null;
  };`)],
]);
const {createRoot} = await import('react-dom/client');
const {NshGenUiSurface, ChatCardLongPress, ChatCardsConcealed} = await import('./NshGenUiSurface.tsx');
const {applyChatAppearance} = await import('../chat/chatTheme.ts');

const card = {schema: 'taku.nsh-genui/1', presentationRef: 'chat:t:1', projectId: 'plan', projectRevision: 1, artifactKey: 'art-1', fallbackText: 'Three days in Kyoto'};

const textOf = node => node.nodeValue ?? node.childNodes.map(textOf).join('');

async function mount(t, props) {
  const container = document.createElement('div'), root = createRoot(container);
  const render = (next, around = element => element) => act(async () => { root.render(around(createElement(NshGenUiSurface, {project: card, surface: 'chat', ...next}))); });
  await render(props);
  t.after(() => act(async () => root.unmount()));
  return {render, text: () => textOf(container), status: (status, code) => act(async () => runtime.native.onMountStatus({nativeEvent: {status, code}}))};
}

test('a card that is being compiled again shows its summary until it is there', async t => {
  const view = await mount(t);
  assert.equal(view.text(), '', 'nothing flashes over a card that mounts at once');
  await view.status('waiting');
  assert.match(view.text(), /Three days in Kyoto/);
  assert.equal(runtime.natives, 1, 'the native view goes on and mounts it again');
  await view.status('mounted');
  assert.equal(view.text(), '');
  // The render host is updated while the card is on screen.
  await view.status('waiting');
  assert.match(view.text(), /Three days in Kyoto/);
});

test('a card that cannot be compiled leaves its summary, and its next revision is tried', async t => {
  const view = await mount(t);
  await view.status('waiting');
  await view.status('failed', 'ARTIFACT_NOT_FOUND');
  assert.equal(view.text(), 'Three days in Kyoto');
  assert.equal(runtime.natives, 0);
  await view.render({project: {...card, projectRevision: 2, artifactKey: 'art-2'}});
  assert.equal(runtime.natives, 1);
  assert.equal(view.text(), '');
});

test('a card in Chat is as high as its content, and the Feed and Panels keep their limits', async t => {
  const view = await mount(t);
  const drawn = async height => {
    await act(async () => runtime.native.onContentSize({nativeEvent: {height}}));
    return runtime.native.style.at(-1).height;
  };
  assert.equal(runtime.native.style.at(-1).height, 360, 'until it is measured');
  for (const height of [300, 800, 1200]) assert.equal(await drawn(height), height);
  assert.equal(await drawn(9000), 2000, 'a project that never stops growing stays one texture');
  for (const [surface, limit] of [['feed', 640], ['panels', 840]]) {
    await view.render({surface});
    assert.equal(await drawn(1200), limit);
  }
});

test('Chat frames its own cards in the color of a reply, and only those', async t => {
  const view = await mount(t);
  assert.equal(runtime.native.frameColor >>> 0, 0x0FFFFFFF, 'Surface/100, which the card stands on in its own layer');
  await act(async () => applyChatAppearance('light'));
  t.after(() => applyChatAppearance('dark'));
  assert.equal(runtime.native.frameColor >>> 0, 0x7AFFFFFF, 'Surface/600');
  for (const surface of ['feed', 'panels']) {
    await view.render({surface});
    assert.equal(runtime.native.frameColor, 0, `${surface} is a preview of Home`);
    assert.equal(runtime.native.reportsLongPress, false);
  }
});

test('a long press on a card is the conversation’s, and a card under a menu is blurred with it', async t => {
  const view = await mount(t);
  assert.equal(runtime.native.reportsLongPress, false, 'nobody takes it: the card keeps its own');
  assert.equal(runtime.native.concealed, false);
  const pressed = [];
  const inChat = concealed => function wrap(element) {
    return createElement(ChatCardsConcealed.Provider, {value: concealed},
      createElement(ChatCardLongPress.Provider, {value: (frame, text) => pressed.push([!!frame, text])}, element));
  };
  await view.render({}, inChat(false));
  assert.equal(runtime.native.reportsLongPress, true);
  await act(async () => runtime.native.onCardLongPress({nativeEvent: {presentationRef: card.presentationRef}}));
  assert.deepEqual(pressed, [[true, 'Three days in Kyoto']], 'with the frame the menu opens at and what the card says');
  await view.render({}, inChat(true));
  assert.equal(runtime.native.concealed, true);
  await view.render({surface: 'panels'}, inChat(true));
  assert.equal(runtime.native.concealed, false, 'the conversation hides its own cards only');
});
