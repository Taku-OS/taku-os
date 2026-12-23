import test from 'node:test';
import assert from 'node:assert/strict';
import {replaceModules} from '../testing/replaceModules.mjs';

// The dialog renders as a plain element tree: state lives in `runtime.slots`, effects run at once.
const runtime = {slots: [], index: 0, keyboard: 0, held: 0};
globalThis[Symbol.for('taku.settings.dialog-test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.settings.dialog-test')];";
const moduleUrl = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
const jsxRuntime = moduleUrl(`
  export const Fragment = 'Fragment';
  export const jsx = (type, props, key) => ({type, props: key === undefined ? {...props} : {...props, key}});
  export const jsxs = jsx, jsxDEV = jsx;
`);
await replaceModules(import.meta.url, [
  ['react', moduleUrl(`
    export const useState = initial => {
      const index = runtime.index++;
      if (!(index in runtime.slots)) runtime.slots[index] = typeof initial === 'function' ? initial() : initial;
      return [runtime.slots[index], next => {runtime.slots[index] = next;}];
    };
    export const createContext = value => ({value, Provider: 'Provider'});
    export const useContext = context => context.value ?? {t: key => key};
    export const useMemo = fn => fn(), useCallback = fn => fn, useRef = current => ({current}), useEffect = fn => {fn();};
    export default {useState, createContext, useContext, useMemo, useCallback, useRef, useEffect};
  `)],
  ['react/jsx-runtime', jsxRuntime], ['react/jsx-dev-runtime', jsxRuntime],
  ['react-native', moduleUrl(`
    export const View = 'View', ScrollView = 'ScrollView', Pressable = 'Pressable', KeyboardAvoidingView = 'KeyboardAvoidingView';
    export const BackHandler = {}, Platform = {OS: 'android'}, StyleSheet = {absoluteFill: {}};
    export const useWindowDimensions = () => ({width: 411, height: 914});
  `)],
  ['react-native-safe-area-context', moduleUrl('export const useSafeAreaInsets = () => ({top: 24, bottom: 24});')],
  ['../design-system', moduleUrl(`
    export const BottomSheet = 'BottomSheet', Button = 'Button', Header = 'Header', ListGroup = 'ListGroup', ListRow = 'ListRow',
      Scrim = 'Scrim', SmoothSurface = 'SmoothSurface', TakuIcon = 'TakuIcon', TakuText = 'TakuText', Toast = 'Toast';
    export const blur = {}, radius = {}, overColor = () => '';
    export const size = {dialog: {width: 332}, field: {height: 48}}, space = {tight: 4, small: 8, regular: 12, standard: 16};
    export const useTakuTheme = () => ({colors: {overlays: {}, fills: {}}});
  `)],
  ['../chat/useImeBottom', moduleUrl('export const useImeBottom = () => runtime.keyboard;')],
  ['../native/EdgeBlur', moduleUrl("export const EdgeBlur = 'EdgeBlur';")],
  ['../native/agent', moduleUrl('export const holdSecureScreen = () => {runtime.held++; return () => {};};')],
  ['../native/SecretField', moduleUrl(`
    export const SavedKeyView = 'SavedKeyView', SecretField = 'SecretField', newSecretFieldId = () => 'field';
  `)],
]);
const {InlineDialog, SecretDialog} = await import('./kit.tsx');

/** [hostHeight, titleHeight, actionsHeight], as the dialog measures them. */
function render(hostHeight, keyboard) {
  Object.assign(runtime, {slots: [hostHeight, 24, 56], index: 0, keyboard});
  return InlineDialog({title: 'Title', children: 'content', confirmLabel: 'Save', cancelLabel: 'Cancel'});
}

/** Where [match] is in the tree, as React identifies it: the type and slot of every ancestor. */
function pathTo(node, match, path = []) {
  if (match(node)) return path;
  if (Array.isArray(node)) {
    for (const [slot, child] of node.entries()) {
      const found = pathTo(child, match, [...path, slot]);
      if (found) return found;
    }
    return null;
  }
  return node && typeof node === 'object' ? pathTo(node.props.children, match, [...path, node.type]) : null;
}
const isButton = node => node?.type === 'Button';
const isContent = node => node === 'content';

test('the buttons stay below the scrolling content, and scroll with it where there is no room', () => {
  assert.equal(pathTo(render(914, 320), isButton).includes('ScrollView'), false);
  assert.equal(pathTo(render(411, 220), isButton).includes('ScrollView'), true);
});

test('the content keeps its place in the tree in both layouts, so a typed credential is not unmounted', () => {
  const roomy = pathTo(render(914, 0), isContent);
  assert.ok(roomy.includes('ScrollView'));
  assert.deepEqual(pathTo(render(411, 220), isContent), roomy);
});

test('a secret dialog keeps the screenshot protection and stays in the activity window', () => {
  Object.assign(runtime, {slots: [], index: 0, held: 0});
  const dialog = SecretDialog({title: 'Key', placeholder: 'Key', confirmLabel: 'Save', onSubmit: async () => {}});
  assert.equal(runtime.held, 1);
  assert.equal(dialog.type, InlineDialog);
  assert.equal(pathTo(render(914, 0), node => node?.type === 'Modal'), null);
});
