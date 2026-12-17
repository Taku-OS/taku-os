import test from 'node:test';
import assert from 'node:assert/strict';
import {setImmediate as nextTurn} from 'node:timers/promises';
import {replaceModules} from '../testing/replaceModules.mjs';

const runtime = {host: null, read: null, open: null, calls: []};
globalThis[Symbol.for('taku.local-app-card-test')] = runtime;
const mockModule = source => `data:text/javascript,${encodeURIComponent(`const runtime = globalThis[Symbol.for('taku.local-app-card-test')];\n${source}`)}`;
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
    export const readLocalApp = receipt => { runtime.calls.push(['read', receipt]); return runtime.read(receipt); };
    export const openLocalApp = receipt => { runtime.calls.push(['open', receipt]); return runtime.open(receipt); };
  `)],
]);
const {LocalAppCard} = await import('./LocalAppCard.tsx');

const id = '0123456789abcdef'.repeat(2);
const figurine = {kind: 'figurine', packageName: `org.agentos.localapp.figurine.f${id}`};
const menu = {kind: 'menu', packageName: `org.agentos.localapp.menu.m${id}`};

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
    const tree = LocalAppCard(props);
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
function images(node) {
  if (!node || typeof node !== 'object') return [];
  if (Array.isArray(node)) return node.flatMap(images);
  return [...(node.type === 'Image' ? [node.props.source.uri] : []), ...images(node.props?.children)];
}

test.beforeEach(() => { runtime.calls = []; });

test('a figurine receipt shows the character, its picture and View', async () => {
  runtime.read = async () => ({title: '奶龙', coverUri: 'data:image/png;base64,AA'});
  const card = mount({app: figurine, language: 'zh'});
  assert.equal(card.render(), null, 'nothing until the app is read');
  const tree = await card.settle();
  assert.ok(find(tree, 'figurine-app-card'));
  assert.deepEqual(text(tree), ['3D 手办', '奶龙', '查看']);
  assert.deepEqual(images(tree), ['data:image/png;base64,AA']);
  assert.deepEqual(runtime.calls, [['read', figurine]]);
});

test('a menu receipt keeps its own copy in the same card', async () => {
  runtime.read = async () => ({title: 'Noodle Bar'});
  const tree = await mount({app: menu, language: 'en'}).settle();
  assert.ok(find(tree, 'menu-app-card'));
  assert.deepEqual(text(tree), ['Menu App', 'Noodle Bar', 'Menu and ordering', 'Open menu app']);
  assert.deepEqual(images(tree), []);
});

test('View opens the app the receipt names and is busy until the open returns', async () => {
  runtime.read = async () => ({title: 'Nailong'});
  let finish;
  runtime.open = () => new Promise(resolve => { finish = resolve; });
  const card = mount({app: figurine, language: 'en'});
  let tree = await card.settle();
  find(tree, 'open-figurine-app').props.onPress();
  find(tree, 'open-figurine-app').props.onPress();
  tree = card.render();
  assert.equal(find(tree, 'open-figurine-app').props.disabled, true);
  finish(true);
  tree = await card.settle();
  assert.equal(find(tree, 'open-figurine-app').props.disabled, false);
  assert.deepEqual(text(tree), ['3D Figurine', 'Nailong', 'View']);
  assert.deepEqual(runtime.calls, [['read', figurine], ['open', figurine]], 'one open for a double tap');
});

test('a failed View says so while the app is still there', async () => {
  runtime.read = async () => ({title: 'Nailong'});
  runtime.open = async () => { throw new Error('BUSY'); };
  const card = mount({app: figurine, language: 'en'});
  find(await card.settle(), 'open-figurine-app').props.onPress();
  const tree = await card.settle();
  assert.deepEqual(text(tree), ['3D Figurine', 'Nailong', 'View', 'Could not open the figurine. Try again.']);
});

test('an app that is gone shows the card as unavailable', async () => {
  runtime.read = async () => { throw new Error('FIGURINE_APP_MISSING'); };
  let tree = await mount({app: figurine, language: 'zh'}).settle();
  assert.ok(find(tree, 'local-app-unavailable'));
  assert.deepEqual(text(tree), ['3D 手办', '不可用']);

  let present = true;
  runtime.read = async () => present ? {title: 'Nailong'} : null;
  runtime.open = async () => false;
  const card = mount({app: figurine, language: 'en'});
  tree = await card.settle();
  present = false;
  find(tree, 'open-figurine-app').props.onPress();
  tree = await card.settle();
  assert.deepEqual(text(tree), ['3D Figurine', 'Unavailable'], 'a View that finds the app swept turns the card unavailable');
});
