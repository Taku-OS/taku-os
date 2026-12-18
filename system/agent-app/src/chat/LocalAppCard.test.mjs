import test from 'node:test';
import assert from 'node:assert/strict';
import {setImmediate as nextTurn} from 'node:timers/promises';
import {replaceModules} from '../testing/replaceModules.mjs';

const runtime = {host: null, read: null, open: null, calls: [], appState: new Set()};
globalThis[Symbol.for('taku.local-app-card-test')] = runtime;
const mockModule = source => `data:text/javascript,${encodeURIComponent(`const runtime = globalThis[Symbol.for('taku.local-app-card-test')];\n${source}`)}`;
await replaceModules(import.meta.url, [
  ['react', mockModule(`
    export const useState = initial => runtime.host.state(initial);
    export const useRef = initial => runtime.host.ref(initial);
    export const useCallback = (callback, dependencies) => runtime.host.callback(callback, dependencies);
    export const useEffect = (effect, dependencies) => runtime.host.effect(effect, dependencies);
  `), {overlay: true}],
  ['react-native', mockModule(`
    export const View = 'View', Image = 'Image';
    export const AppState = {addEventListener(event, listener) {
      if (event !== 'change') throw new Error(event);
      runtime.appState.add(listener);
      return {remove: () => runtime.appState.delete(listener)};
    }};
    export const StyleSheet = {create: styles => styles, hairlineWidth: 1};
  `)],
  ['../design-system', mockModule(`
    export const Button = 'Button', TakuText = 'TakuText';
    export const space = {compact: 6, small: 8, regular: 12}, radius = {mediumElements: 12, compactCards: 16};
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
    callback(callback, dependencies) {
      const at = index++, previous = slots[at];
      if (previous && dependencies.every((value, i) => Object.is(value, previous.dependencies[i]))) return previous.callback;
      slots[at] = {dependencies, callback};
      return callback;
    },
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
  const unmount = () => { for (const slot of slots) slot?.cleanup?.(); };
  return {render, settle, unmount};
}
/** The chat app moving between background and foreground. */
const appStateChange = state => { for (const listener of [...runtime.appState]) listener(state); };

function find(node, testID) {
  if (!node || typeof node !== 'object') return null;
  if (Array.isArray(node)) return node.map(child => find(child, testID)).find(Boolean) ?? null;
  if (node.props?.testID === testID) return node;
  return find(node.props?.children, testID);
}
/** The card's design-system button. */
function button(node) {
  if (!node || typeof node !== 'object') return null;
  if (Array.isArray(node)) return node.map(button).find(Boolean) ?? null;
  if (node.type === 'Button') return node;
  return button(node.props?.children);
}
/** What the card reads out, in order: its text and its button's label. */
function text(node) {
  if (node === null || node === undefined || typeof node === 'boolean') return [];
  if (typeof node === 'string' || typeof node === 'number') return [String(node)];
  if (Array.isArray(node)) return node.flatMap(text);
  if (node.type === 'Button') return [node.props.label];
  return text(node.props?.children);
}
function images(node) {
  if (!node || typeof node !== 'object') return [];
  if (Array.isArray(node)) return node.flatMap(images);
  return [...(node.type === 'Image' ? [node.props.source.uri] : []), ...images(node.props?.children)];
}

test.beforeEach(() => { runtime.calls = []; runtime.appState.clear(); });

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
  button(tree).props.onPress();
  button(tree).props.onPress();
  tree = card.render();
  assert.equal(button(tree).props.disabled, true);
  finish(true);
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, false);
  assert.deepEqual(text(tree), ['3D Figurine', 'Nailong', 'View']);
  assert.deepEqual(runtime.calls, [['read', figurine], ['open', figurine], ['read', figurine]],
    'one open for a double tap, then the card reads where the View left the app');
});

test('the card stays busy while the View is in progress, wherever it was started', async () => {
  const realSetTimeout = globalThis.setTimeout, realClearTimeout = globalThis.clearTimeout;
  const polls = [];
  globalThis.setTimeout = run => polls.push(run);
  globalThis.clearTimeout = () => {};
  try {
    let opening = true;
    runtime.read = async () => ({title: 'Nailong', opening});
    const card = mount({app: figurine, language: 'en'});
    let tree = await card.settle();
    assert.equal(button(tree).props.disabled, true, 'busy on a View the island started');
    assert.equal(polls.length, 1, 'and asks again later');
    polls.shift()();
    tree = await card.settle();
    assert.equal(button(tree).props.disabled, true);
    assert.equal(polls.length, 1, 'until the View is over');
    opening = false;
    polls.shift()();
    tree = await card.settle();
    assert.equal(button(tree).props.disabled, false);
    assert.equal(polls.length, 0, 'then it stops asking');
    assert.deepEqual(runtime.calls, [['read', figurine], ['read', figurine], ['read', figurine]]);

    runtime.calls = [];
    opening = true;
    runtime.open = async () => true;
    button(tree).props.onPress();
    tree = await card.settle();
    assert.equal(button(tree).props.disabled, true, 'a View that waits for approval keeps the card busy');
    assert.deepEqual(runtime.calls, [['open', figurine], ['read', figurine]]);
  } finally {
    globalThis.setTimeout = realSetTimeout;
    globalThis.clearTimeout = realClearTimeout;
  }
});

test('coming back to the chat reads the app again, so a View the island started there keeps it busy', async () => {
  const realSetTimeout = globalThis.setTimeout, realClearTimeout = globalThis.clearTimeout;
  const polls = [];
  globalThis.setTimeout = run => polls.push(run);
  globalThis.clearTimeout = () => {};
  try {
    let opening = false;
    runtime.read = async () => ({title: 'Nailong', opening});
    const card = mount({app: figurine, language: 'en'});
    let tree = await card.settle();
    assert.equal(button(tree).props.disabled, false);
    assert.equal(polls.length, 0, 'nothing to wait for yet');

    appStateChange('background');
    opening = true;
    tree = await card.settle();
    assert.deepEqual(runtime.calls, [['read', figurine]], 'leaving the chat reads nothing');
    assert.equal(button(tree).props.disabled, false);

    appStateChange('active');
    tree = await card.settle();
    assert.equal(button(tree).props.disabled, true, 'busy on the View the island started meanwhile');
    assert.equal(polls.length, 1, 'and asks again later');

    opening = false;
    polls.shift()();
    tree = await card.settle();
    assert.equal(button(tree).props.disabled, false, 'free again once the View is over');
    assert.equal(polls.length, 0);
    assert.deepEqual(runtime.calls, [['read', figurine], ['read', figurine], ['read', figurine]]);
  } finally {
    globalThis.setTimeout = realSetTimeout;
    globalThis.clearTimeout = realClearTimeout;
  }
});

test('a read that answers late never replaces a newer one, and an unmounted card stops listening', async () => {
  const answers = [];
  runtime.read = () => new Promise(resolve => answers.push(resolve));
  const card = mount({app: figurine, language: 'en'});
  card.render();
  appStateChange('active');
  answers[1]({title: 'Nailong'});
  await card.settle();
  answers[0]({title: 'Nailong', opening: true});
  const tree = await card.settle();
  assert.equal(button(tree).props.disabled, false, 'the first read, sent earlier, answers too late to count');

  card.unmount();
  assert.equal(runtime.appState.size, 0);
  appStateChange('active');
  assert.equal(answers.length, 2, 'no read after unmount');
});

test('a failed View says so while the app is still there', async () => {
  runtime.read = async () => ({title: 'Nailong'});
  runtime.open = async () => { throw new Error('BUSY'); };
  const card = mount({app: figurine, language: 'en'});
  button(await card.settle()).props.onPress();
  const tree = await card.settle();
  assert.deepEqual(text(tree), ['3D Figurine', 'Nailong', 'View', 'Could not open the figurine. Try again.']);
});

test('a read that fails for now keeps the card and its button, and View reads again', async () => {
  for (const [receipt, label, open, failed] of [
    [figurine, '3D Figurine', 'View', 'Could not open the figurine. Try again.'],
    [menu, 'Menu App', 'Open menu app', 'Could not open the menu app. Try again.'],
  ]) {
    runtime.calls = [];
    let reachable = false;
    runtime.read = async () => { if (!reachable) throw new Error('BUSY'); return {title: 'Nailong'}; };
    runtime.open = async () => { throw new Error('GATEWAY_UNAVAILABLE'); };
    const card = mount({app: receipt, language: 'en'});
    let tree = await card.settle();
    assert.equal(find(tree, 'local-app-unavailable'), null, `${receipt.kind}: never unavailable for a failed read`);
    assert.ok(find(tree, `${receipt.kind}-app-card`));
    assert.equal(text(tree)[0], label);
    assert.equal(button(tree).props.label, open);
    reachable = true;
    button(tree).props.onPress();
    tree = await card.settle();
    assert.ok(text(tree).includes('Nailong'), `${receipt.kind}: the retry reads the app again`);
    assert.equal(text(tree).at(-1), failed);
    assert.deepEqual(runtime.calls, [['read', receipt], ['open', receipt], ['read', receipt]]);
  }
});

test('an app that is gone shows the card as unavailable', async () => {
  runtime.read = async () => null;
  let tree = await mount({app: figurine, language: 'zh'}).settle();
  assert.ok(find(tree, 'local-app-unavailable'));
  assert.deepEqual(text(tree), ['3D 手办', '不可用']);

  let present = true;
  runtime.read = async () => present ? {title: 'Noodle Bar'} : null;
  runtime.open = async () => false;
  const card = mount({app: menu, language: 'en'});
  tree = await card.settle();
  present = false;
  button(tree).props.onPress();
  tree = await card.settle();
  assert.ok(find(tree, 'local-app-unavailable'));
  assert.deepEqual(text(tree), ['Menu App', 'Unavailable'], 'an Open that finds the app gone turns the card unavailable');
});
