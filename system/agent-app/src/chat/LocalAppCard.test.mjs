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
    export const useReducer = (reducer, initial) => runtime.host.reducer(reducer, initial);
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
    reducer(reducer, initial) {
      const slot = slots[index++] ??= [initial, event => { slot[0] = reducer(slot[0], event); }];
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

/** The card's poll timers: nothing runs until a test fires it, and none outlives its test. */
const timers = {
  pending: new Map(), next: 0,
  /** The delays of the timers still scheduled. */
  get delays() { return [...this.pending.values()].map(({ms}) => ms); },
  /** Runs the one scheduled poll, which must be due after [ms]. */
  fire(ms) {
    assert.deepEqual(this.delays, [ms], `one poll due after ${ms} ms`);
    const [[id, {run}]] = this.pending;
    this.pending.delete(id);
    run();
  },
};
const realSetTimeout = globalThis.setTimeout, realClearTimeout = globalThis.clearTimeout;
test.beforeEach(() => {
  runtime.calls = [];
  runtime.appState.clear();
  timers.pending.clear();
  globalThis.setTimeout = (run, ms) => { const id = ++timers.next; timers.pending.set(id, {run, ms}); return id; };
  globalThis.clearTimeout = id => { timers.pending.delete(id); };
});
test.afterEach(() => {
  globalThis.setTimeout = realSetTimeout;
  globalThis.clearTimeout = realClearTimeout;
});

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
  let opening = true;
  runtime.read = async () => ({title: 'Nailong', opening});
  const card = mount({app: figurine, language: 'en'});
  let tree = await card.settle();
  assert.equal(button(tree).props.disabled, true, 'busy on a View the island started');
  timers.fire(1500);
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, true, 'and asks again later');
  opening = false;
  timers.fire(1500);
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, false);
  assert.deepEqual(timers.delays, [], 'then it stops asking');
  assert.deepEqual(runtime.calls, [['read', figurine], ['read', figurine], ['read', figurine]]);

  runtime.calls = [];
  opening = true;
  runtime.open = async () => true;
  button(tree).props.onPress();
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, true, 'a View that waits for approval keeps the card busy');
  assert.deepEqual(runtime.calls, [['open', figurine], ['read', figurine]]);
  assert.deepEqual(timers.delays, [1500]);
});

test('coming back to the chat reads the app again, so a View the island started there keeps it busy', async () => {
  let opening = false;
  runtime.read = async () => ({title: 'Nailong', opening});
  const card = mount({app: figurine, language: 'en'});
  let tree = await card.settle();
  assert.equal(button(tree).props.disabled, false);
  assert.deepEqual(timers.delays, [], 'nothing to wait for yet');

  appStateChange('background');
  opening = true;
  tree = await card.settle();
  assert.deepEqual(runtime.calls, [['read', figurine]], 'leaving the chat reads nothing');
  assert.equal(button(tree).props.disabled, false);

  appStateChange('active');
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, true, 'busy on the View the island started meanwhile');

  opening = false;
  timers.fire(1500);
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, false, 'free again once the View is over');
  assert.deepEqual(timers.delays, []);
  assert.deepEqual(runtime.calls, [['read', figurine], ['read', figurine], ['read', figurine]]);
});

test('a read that fails during a View keeps the card and its wait, and asks again 3 s later', async () => {
  const answers = [{title: 'Nailong', opening: true}, new Error('BUSY'), {title: 'Nailong', opening: false}];
  runtime.read = async () => { const answer = answers.shift(); if (answer instanceof Error) throw answer; return answer; };
  const card = mount({app: figurine, language: 'en'});
  let tree = await card.settle();
  timers.fire(1500);
  tree = await card.settle();
  assert.deepEqual(text(tree), ['3D Figurine', 'Nailong', 'View'], 'the card keeps the app it read last');
  assert.equal(button(tree).props.disabled, true, 'and the View it was waiting for');
  timers.fire(3000);
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, false, 'the next read finds the View over');
  assert.deepEqual(timers.delays, []);
});

test('a View whose first read fails still waits for its result', async () => {
  const answers = [{title: 'Nailong'}, new Error('BUSY'), {title: 'Nailong', opening: true}, {title: 'Nailong'}];
  runtime.read = async () => { const answer = answers.shift(); if (answer instanceof Error) throw answer; return answer; };
  runtime.open = async () => true;
  const card = mount({app: figurine, language: 'en'});
  let tree = await card.settle();
  button(tree).props.onPress();
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, true, 'the accepted View counts although no read has shown it yet');
  assert.ok(text(tree).includes('Nailong'));
  timers.fire(3000);
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, true);
  timers.fire(1500);
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, false);
  assert.deepEqual(timers.delays, []);
});

test('reads that keep failing back off and stop after five, and the card is free to View again', async () => {
  let failing = false;
  runtime.read = async () => { if (failing) throw new Error('GATEWAY_UNAVAILABLE'); return {title: 'Nailong', opening: true}; };
  runtime.open = async () => true;
  const card = mount({app: figurine, language: 'en'});
  let tree = await card.settle();
  failing = true;
  for (const ms of [1500, 3000, 6000, 12_000]) {
    timers.fire(ms);
    tree = await card.settle();
    assert.equal(button(tree).props.disabled, true, `still waiting after the read due at ${ms} ms`);
  }
  // A new View while the 12 s wait runs replaces it: the View's own wait starts over.
  button(tree).props.onPress();
  tree = await card.settle();
  assert.deepEqual(timers.delays, [3000], 'only the new View\'s wait, after its own first failed read');
  for (const ms of [3000, 6000, 12_000, 12_000]) {
    timers.fire(ms);
    tree = await card.settle();
  }
  assert.deepEqual(timers.delays, [], 'five failed reads in a row end the wait');
  assert.equal(button(tree).props.disabled, false, 'View can be tried again');
  assert.deepEqual(text(tree), ['3D Figurine', 'Nailong', 'View']);

  failing = false;
  button(tree).props.onPress();
  tree = await card.settle();
  assert.deepEqual(timers.delays, [1500], 'another View waits again');
});

// Retest of Astra R1 #2: failures from before the chat left do not count against the read on return.
test('coming back to the chat after four failed reads starts their count over', async () => {
  let failing = false;
  runtime.read = async () => { if (failing) throw new Error('BUSY'); return {title: 'Nailong', opening: true}; };
  const card = mount({app: figurine, language: 'en'});
  let tree = await card.settle();
  failing = true;
  for (const ms of [1500, 3000, 6000, 12_000]) {
    timers.fire(ms);
    tree = await card.settle();
  }
  assert.deepEqual(timers.delays, [12_000], 'four failed reads in a row, the fifth due');
  appStateChange('active');
  assert.deepEqual(timers.delays, [], 'the return cancels the poll still due, at once');
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, true, 'a failed read on return is the first of five, not the fifth');
  assert.deepEqual(timers.delays, [3000]);
  failing = false;
  timers.fire(3000);
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, true, 'the View is still in progress');
  assert.deepEqual(timers.delays, [1500]);
});

// Retest of Astra R1 #2: a poll due when the chat comes back must not replace the read the return starts.
test('no poll runs while the read on return is on its way, so its answer is the one that counts', async () => {
  const reads = [];
  runtime.read = () => new Promise((resolve, reject) => reads.push({resolve, reject}));
  const card = mount({app: figurine, language: 'en'});
  card.render();
  reads[0].resolve({title: 'Nailong'});
  let tree = await card.settle();
  assert.equal(button(tree).props.disabled, false);
  runtime.open = async () => true;
  button(tree).props.onPress();
  tree = await card.settle();
  reads[1].reject(new Error('BUSY'));
  tree = await card.settle();
  assert.deepEqual(timers.delays, [3000], 'the View waits for its result');

  appStateChange('active');
  assert.deepEqual(timers.delays, [], 'the poll that was due is gone');
  tree = await card.settle();
  assert.deepEqual(timers.delays, [], 'and none starts while the read on return is unanswered');
  assert.equal(button(tree).props.disabled, true);
  reads[2].resolve({title: 'Nailong', opening: true});
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, true, 'the read on return shows the View still in progress');
  assert.deepEqual(timers.delays, [1500], 'and polls again from its answer');
  assert.equal(reads.length, 3, 'no other read was sent');
});

// Retest of Astra R2: a read on return that fails before the card renders again leaves the same
// failures and app as before it started; the card must still schedule the retry.
test('a read on return that fails at once still schedules the retry', async () => {
  const answers = [{title: 'Nailong', opening: true}, new Error('BUSY'), new Error('GATEWAY_UNAVAILABLE'), {title: 'Nailong', opening: false}];
  runtime.read = async () => { const answer = answers.shift(); if (answer instanceof Error) throw answer; return answer; };
  const card = mount({app: figurine, language: 'en'});
  let tree = await card.settle();
  timers.fire(1500);
  tree = await card.settle();
  assert.deepEqual(timers.delays, [3000], 'one failed read, the retry due');

  appStateChange('active');
  assert.deepEqual(timers.delays, [], 'the return cancels the retry');
  for (let i = 0; i < 4; i++) await nextTurn();
  tree = card.render();
  assert.deepEqual(timers.delays, [3000], 'the failed read on return schedules the retry again');
  assert.equal(button(tree).props.disabled, true);

  timers.fire(3000);
  tree = await card.settle();
  assert.equal(button(tree).props.disabled, false, 'the retry finds the View over');
  assert.deepEqual(timers.delays, []);
});

test('an app found gone ends the wait, whatever the card read before', async () => {
  let present = true;
  runtime.read = async () => present ? {title: 'Nailong', opening: true} : null;
  const card = mount({app: figurine, language: 'en'});
  await card.settle();
  present = false;
  timers.fire(1500);
  let tree = await card.settle();
  assert.ok(find(tree, 'local-app-unavailable'));
  assert.deepEqual(timers.delays, []);
  assert.equal(runtime.appState.size, 0, 'and it never reads again');
  present = true;
  appStateChange('active');
  tree = await card.settle();
  assert.ok(find(tree, 'local-app-unavailable'));
  assert.deepEqual(runtime.calls, [['read', figurine], ['read', figurine]]);
});

test('a card that leaves the chat keeps no timer and starts no read from a View still on its way', async () => {
  runtime.read = async () => ({title: 'Nailong', opening: true});
  let finish;
  runtime.open = () => new Promise(resolve => { finish = resolve; });
  const card = mount({app: figurine, language: 'en'});
  const tree = await card.settle();
  assert.deepEqual(timers.delays, [1500]);
  button(tree).props.onPress();
  card.unmount();
  assert.deepEqual(timers.delays, []);
  finish(true);
  for (let i = 0; i < 4; i++) await nextTurn();
  assert.deepEqual(runtime.calls, [['read', figurine], ['open', figurine]]);
  assert.deepEqual(timers.delays, []);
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

test('an app no read has found yet offers another read instead of its open button', async () => {
  for (const [receipt, language, unreadable, found] of [
    [figurine, 'en', ['3D Figurine', 'Could not load', 'Try again'], ['3D Figurine', 'Nailong', 'View']],
    [figurine, 'zh', ['3D 手办', '暂时无法加载', '重试'], ['3D 手办', 'Nailong', '查看']],
    [menu, 'en', ['Menu App', 'Could not load', 'Try again'], ['Menu App', 'Nailong', 'Menu and ordering', 'Open menu app']],
    [menu, 'zh', ['菜单 App', '暂时无法加载', '重试'], ['菜单 App', 'Nailong', '浏览菜单和点单', '打开菜单 App']],
  ]) {
    runtime.calls = [];
    const reads = [];
    runtime.read = () => new Promise((resolve, reject) => reads.push({resolve, reject}));
    const card = mount({app: receipt, language});
    card.render();
    reads[0].reject(new Error('GATEWAY_UNAVAILABLE'));
    let tree = await card.settle();
    assert.ok(find(tree, 'local-app-unreadable'));
    assert.equal(find(tree, 'local-app-unavailable'), null, 'a failed read never says the app is gone');
    assert.deepEqual(text(tree), unreadable);
    assert.deepEqual(timers.delays, [], 'nothing polls: the next read is the user\'s or the return to the chat');

    button(tree).props.onPress();
    tree = card.render();
    assert.deepEqual(text(tree), unreadable, 'the card stays while it reads again');
    assert.equal(button(tree).props.disabled, true);
    reads[1].reject(new Error('BUSY'));
    tree = await card.settle();
    assert.deepEqual(text(tree), unreadable);
    assert.equal(button(tree).props.disabled, false, 'and can be asked again after another failure');

    button(tree).props.onPress();
    reads[2].resolve({title: 'Nailong'});
    tree = await card.settle();
    assert.ok(find(tree, `${receipt.kind}-app-card`));
    assert.deepEqual(text(tree), found, 'a read that finds the app brings its open button');
    assert.deepEqual(runtime.calls, [['read', receipt], ['read', receipt], ['read', receipt]], 'and nothing was opened');
    card.unmount();
  }
});

test('an unconfirmed app is read again when the chat comes back, and keeps its card meanwhile', async () => {
  const reads = [];
  runtime.read = () => new Promise((resolve, reject) => reads.push({resolve, reject}));
  const card = mount({app: figurine, language: 'en'});
  card.render();
  reads[0].reject(new Error('GATEWAY_UNAVAILABLE'));
  await card.settle();
  appStateChange('active');
  let tree = card.render();
  assert.ok(find(tree, 'local-app-unreadable'), 'the card does not vanish while the read is on its way');
  reads[1].resolve({title: 'Nailong', opening: true});
  tree = await card.settle();
  assert.deepEqual(text(tree), ['3D Figurine', 'Nailong', 'View']);
  assert.equal(button(tree).props.disabled, true, 'an install waiting for approval keeps the found app busy');
  assert.deepEqual(timers.delays, [1500]);
});

test('an unconfirmed app that turns out gone becomes unavailable', async () => {
  let reachable = false;
  runtime.read = async () => { if (!reachable) throw new Error('BUSY'); return null; };
  const card = mount({app: figurine, language: 'en'});
  let tree = await card.settle();
  reachable = true;
  button(tree).props.onPress();
  tree = await card.settle();
  assert.ok(find(tree, 'local-app-unavailable'));
  assert.equal(button(tree), null);
});

test('an app read once keeps its open button through a later failed read', async () => {
  for (const receipt of [figurine, menu]) {
    let reachable = true;
    runtime.read = async () => { if (!reachable) throw new Error('BUSY'); return {title: 'Nailong'}; };
    const card = mount({app: receipt, language: 'en'});
    const confirmed = text(await card.settle());
    reachable = false;
    appStateChange('active');
    const tree = await card.settle();
    assert.ok(find(tree, `${receipt.kind}-app-card`));
    assert.deepEqual(text(tree), confirmed);
    assert.equal(button(tree).props.disabled, false);
    card.unmount();
  }
});

test('an app that is gone shows the card as unavailable', async () => {
  runtime.read = async () => null;
  let tree = await mount({app: figurine, language: 'zh'}).settle();
  assert.ok(find(tree, 'local-app-unavailable'));
  assert.deepEqual(text(tree), ['3D 手办', '不可用']);
  assert.equal(button(tree), null, 'and offers nothing to open');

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
