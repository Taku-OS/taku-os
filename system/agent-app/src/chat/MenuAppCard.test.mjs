import test from 'node:test';
import assert from 'node:assert/strict';
import {setImmediate as nextTurn} from 'node:timers/promises';
import {replaceModules} from '../testing/replaceModules.mjs';

const runtime = {host: null, read: null, open: null, calls: []};
globalThis[Symbol.for('taku.menu-app-card-test')] = runtime;
const mockModule = source => `data:text/javascript,${encodeURIComponent(`const runtime = globalThis[Symbol.for('taku.menu-app-card-test')];\n${source}`)}`;
await replaceModules(import.meta.url, [
  ['react', mockModule(`
    export const useState = initial => runtime.host.state(initial);
    export const useRef = initial => runtime.host.ref(initial);
    export const useEffect = (effect, dependencies) => runtime.host.effect(effect, dependencies);
  `), {overlay: true}],
  ['react-native', mockModule(`
    export const View = 'View', Text = 'Text', Image = 'Image', Pressable = 'Pressable';
    export const StyleSheet = {create: styles => styles, hairlineWidth: 1};
  `)],
  ['../native/agent', mockModule(`
    export const readMenuApp = packageName => { runtime.calls.push(['read', packageName]); return runtime.read(packageName); };
    export const openMenuApp = packageName => { runtime.calls.push(['open', packageName]); return runtime.open(packageName); };
  `)],
]);
const {MenuAppCard} = await import('./MenuAppCard.tsx');

const packageName = `org.agentos.localapp.menu.m${'0123456789abcdef'.repeat(2)}`;

/** One mounted card: hooks keep their slots across renders and effects run after each render. */
function mount(props) {
  const slots = [];
  let index = 0, pending = [];
  const host = {
    state(initial) {
      const slot = slots[index++] ??= [initial, value => { slot[0] = value; }];
      return slot;
    },
    ref(initial) { return slots[index++] ??= {current: initial}; },
    effect(effect, dependencies) {
      const at = index++, previous = slots[at];
      if (previous && dependencies.every((value, i) => Object.is(value, previous.dependencies[i]))) return;
      previous?.cleanup?.();
      slots[at] = {dependencies, cleanup: null};
      pending.push(() => { slots[at].cleanup = effect() ?? null; });
    },
  };
  const render = () => {
    runtime.host = host;
    index = 0;
    pending = [];
    const tree = MenuAppCard(props);
    for (const run of pending) run();
    return tree;
  };
  // Renders, lets the reads and opens it started finish, and renders what they changed.
  const settle = async () => {
    render();
    for (let i = 0; i < 4; i++) await nextTurn();
    return render();
  };
  return {render, settle};
}

function find(node, testID) {
  if (!node || typeof node !== 'object') return null;
  if (Array.isArray(node)) return node.map(child => find(child, testID)).find(Boolean) ?? null;
  if (node.props?.testID === testID) return node;
  return find(node.props?.children, testID);
}
function text(node) {
  if (node === null || node === undefined || typeof node === 'boolean') return [];
  if (typeof node === 'string' || typeof node === 'number') return [String(node)];
  if (Array.isArray(node)) return node.flatMap(text);
  return text(node.props?.children);
}

test.beforeEach(() => { runtime.calls = []; });

test('a menu app shows its title and opens once for a double tap, then reads again', async () => {
  runtime.read = async () => ({title: 'Noodle Bar'});
  let finish;
  runtime.open = () => new Promise(resolve => { finish = resolve; });
  const card = mount({packageName, language: 'en'});
  assert.equal(card.render(), null, 'nothing until the app is read');
  let tree = await card.settle();
  assert.deepEqual(text(tree), ['Menu App', 'Noodle Bar', 'Menu and ordering', 'Open menu app']);
  find(tree, 'open-menu-app').props.onPress();
  find(tree, 'open-menu-app').props.onPress();
  tree = card.render();
  assert.equal(find(tree, 'open-menu-app').props.disabled, true);
  finish(true);
  tree = await card.settle();
  assert.equal(find(tree, 'open-menu-app').props.disabled, false);
  assert.deepEqual(runtime.calls, [['read', packageName], ['open', packageName], ['read', packageName]]);
});

test('a read that fails for now keeps the card and its button, and Open reads again', async () => {
  let reachable = false;
  runtime.read = async () => { if (!reachable) throw new Error('Installer restarting'); return {title: 'Noodle Bar'}; };
  runtime.open = async () => { throw new Error('Installer restarting'); };
  const card = mount({packageName, language: 'en'});
  let tree = await card.settle();
  assert.equal(find(tree, 'menu-app-unavailable'), null, 'never unavailable for a failed read');
  assert.deepEqual(text(tree), ['Menu App', 'Menu and ordering', 'Open menu app']);
  reachable = true;
  find(tree, 'open-menu-app').props.onPress();
  tree = await card.settle();
  assert.deepEqual(text(tree), ['Menu App', 'Noodle Bar', 'Menu and ordering', 'Open menu app', 'Could not open the menu app. Try again.']);
  assert.deepEqual(runtime.calls, [['read', packageName], ['open', packageName], ['read', packageName]]);
});

test('a menu app that is gone shows the card as unavailable', async () => {
  runtime.read = async () => null;
  let tree = await mount({packageName, language: 'zh'}).settle();
  assert.ok(find(tree, 'menu-app-unavailable'));
  assert.deepEqual(text(tree), ['菜单 App', '不可用']);

  let present = true;
  runtime.read = async () => present ? {title: 'Noodle Bar'} : null;
  runtime.open = async () => false;
  const card = mount({packageName, language: 'en'});
  tree = await card.settle();
  present = false;
  find(tree, 'open-menu-app').props.onPress();
  tree = await card.settle();
  assert.deepEqual(text(tree), ['Menu App', 'Unavailable'], 'an Open that finds the app gone turns the card unavailable');
});
