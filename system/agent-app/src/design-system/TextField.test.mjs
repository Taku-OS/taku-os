import test from 'node:test';
import assert from 'node:assert/strict';
import {replaceModules} from '../testing/replaceModules.mjs';

// The fields render as plain element trees: hooks keep their state in `runtime.slots` between renders.
const runtime = {slots: [], index: 0};
globalThis[Symbol.for('taku.design-system.field-test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.design-system.field-test')];";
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
      if (!(index in runtime.slots)) runtime.slots[index] = initial;
      return [runtime.slots[index], next => {runtime.slots[index] = next;}];
    };
    export const createContext = value => ({value});
    export const useContext = context => context.value;
    export const useMemo = fn => fn();
    export default {useState, createContext, useContext, useMemo};
  `)],
  ['react/jsx-runtime', jsxRuntime], ['react/jsx-dev-runtime', jsxRuntime],
  ['react-native', moduleUrl(`
    export const View = 'View', TextInput = 'TextInput', Pressable = 'Pressable', Text = 'Text';
    export const useColorScheme = () => 'light';
    export const Platform = {OS: 'android'};
  `)],
  ['./Glass', moduleUrl("export const GlassSurface = 'GlassSurface';")],
  ['./Icon', moduleUrl("export const TakuIcon = 'TakuIcon';")],
  ['./Text', moduleUrl("export const TakuText = 'TakuText';")],
]);
const {TextField, SearchField} = await import('./TextField.tsx');

function render(Component, props) {
  runtime.index = 0;
  return Component(props);
}

function find(node, type) {
  if (!node || typeof node !== 'object') return null;
  if (Array.isArray(node)) {
    for (const child of node) {
      const found = find(child, type);
      if (found) return found;
    }
    return null;
  }
  if (node.type === type) return node;
  return find(node.props?.children, type);
}

// React Native's Pressable ignores presses while disabled.
function press(button) {
  if (!button.props.disabled) button.props.onPress();
}

test('a disabled search field keeps its query: the clear button is disabled with it', () => {
  runtime.slots = [];
  let query = 'weather';
  const props = disabled => ({value: query, disabled, onClear: () => {query = '';}});
  const clear = find(render(SearchField, props(true)), 'Pressable');
  assert.equal(clear.props.disabled, true);
  assert.deepEqual(clear.props.accessibilityState, {disabled: true});
  press(clear);
  assert.equal(query, 'weather');
  const enabled = find(render(SearchField, props(false)), 'Pressable');
  assert.equal(enabled.props.disabled, false);
  assert.deepEqual(enabled.props.accessibilityState, {disabled: false});
  press(enabled);
  assert.equal(query, '');
});

test('a disabled secure field stays masked: the reveal button is disabled with it', () => {
  runtime.slots = [];
  const masked = tree => find(tree, 'TextInput').props.secureTextEntry;
  let tree = render(TextField, {value: 'hunter2', secure: true, disabled: true});
  const eye = find(tree, 'Pressable');
  assert.equal(eye.props.disabled, true);
  assert.deepEqual(eye.props.accessibilityState, {disabled: true});
  press(eye);
  tree = render(TextField, {value: 'hunter2', secure: true, disabled: true});
  assert.equal(masked(tree), true);
  tree = render(TextField, {value: 'hunter2', secure: true, disabled: false});
  assert.equal(find(tree, 'Pressable').props.disabled, false);
  press(find(tree, 'Pressable'));
  tree = render(TextField, {value: 'hunter2', secure: true, disabled: false});
  assert.equal(masked(tree), false);
  assert.equal(find(tree, 'Pressable').props.accessibilityLabel, 'Hide password');
});
