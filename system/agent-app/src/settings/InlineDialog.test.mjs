import test from 'node:test';
import assert from 'node:assert/strict';
import {replaceModules} from '../testing/replaceModules.mjs';

// The dialog renders to a plain tree of native elements: components keep their hooks by their place in
// the tree, and effects run after the tree is complete and only when their dependencies change.
const runtime = {hooks: null, index: 0, effects: [], dirty: false, keyboardTop: null, held: 0};
globalThis[Symbol.for('taku.settings.dialog-test')] = runtime;
globalThis.requestAnimationFrame = callback => { callback(); return 0; };
const access = "const runtime = globalThis[Symbol.for('taku.settings.dialog-test')];";
const moduleUrl = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
const jsxRuntime = moduleUrl(`
  export const Fragment = 'Fragment';
  export const jsx = (type, props, key) => ({type, key, props});
  export const jsxs = jsx, jsxDEV = jsx;
`);
await replaceModules(import.meta.url, [
  ['react', moduleUrl(`
    const hook = create => runtime.hooks[runtime.index++] ??= create();
    const changed = (last, deps) => !last || !deps || deps.some((value, index) => !Object.is(value, last[index]));
    export const useState = initial => {
      const state = hook(() => ({value: typeof initial === 'function' ? initial() : initial}));
      state.set ??= next => {
        const value = typeof next === 'function' ? next(state.value) : next;
        if (!Object.is(value, state.value)) Object.assign(state, {value}), runtime.dirty = true;
      };
      return [state.value, state.set];
    };
    export const useRef = current => hook(() => ({current}));
    export const useMemo = (create, deps) => {
      const memo = hook(() => ({}));
      if (changed(memo.deps, deps)) Object.assign(memo, {value: create(), deps});
      return memo.value;
    };
    export const useCallback = (callback, deps) => useMemo(() => callback, deps);
    export const useEffect = (run, deps) => {
      const effect = hook(() => ({}));
      if (changed(effect.deps, deps)) runtime.effects.push(run);
      effect.deps = deps;
    };
    export const createContext = value => { const context = {value}; context.Provider = {context}; return context; };
    export const useContext = context => context.value;
    export default {useState, createContext, useContext, useMemo, useCallback, useRef, useEffect};
  `)],
  ['react/jsx-runtime', jsxRuntime], ['react/jsx-dev-runtime', jsxRuntime],
  ['react-native', moduleUrl(`
    export const View = 'View', ScrollView = 'ScrollView', Pressable = 'Pressable', KeyboardAvoidingView = 'KeyboardAvoidingView';
    export const BackHandler = {addEventListener: () => ({remove: () => {}})}, Platform = {OS: 'android'}, StyleSheet = {absoluteFill: {}};
    export const useWindowDimensions = () => ({width: 411, height: 914});
  `)],
  ['react-native-safe-area-context', moduleUrl('export const useSafeAreaInsets = () => ({top: 24, bottom: 24});')],
  ['../design-system', moduleUrl(`
    export const BottomSheet = 'BottomSheet', Button = 'Button', Header = 'Header', ListGroup = 'ListGroup', ListRow = 'ListRow',
      Scrim = 'Scrim', SmoothSurface = 'SmoothSurface', TakuIcon = 'TakuIcon', TakuText = 'TakuText', TextField = 'TextField', Toast = 'Toast';
    export const blur = {}, radius = {}, overColor = () => '';
    export const size = {dialog: {width: 332}, field: {height: 48}, header: {height: 56}}, space = {tight: 4, small: 8, regular: 12, standard: 16};
    export const useTakuTheme = () => ({colors: {overlays: {}, fills: {}, labels: {}, backgrounds: {}}});
  `)],
  ['../chat/useImeBottom', moduleUrl('export const useKeyboardTop = () => runtime.keyboardTop;')],
  ['../native/EdgeBlur', moduleUrl("export const EdgeBlur = 'EdgeBlur';")],
  ['../native/agent', moduleUrl('export const holdSecureScreen = () => {runtime.held++; return () => {};};')],
  ['../native/SecretField', moduleUrl(`
    export const SavedKeyView = 'SavedKeyView', SecretField = 'SecretField', newSecretFieldId = () => 'field';
  `)],
]);
const {DialogField, InlineDialog, OverlayHost, SecretDialog, SettingsContext} = await import('./kit.tsx');
const {RoutingPage} = await import('./pages/RoutingPage.tsx');

/** The rendered [element]: `tree` is its native elements, `act` runs an interaction and renders what it changed. */
function mount(element) {
  const components = new Map(), views = new Map();
  // Where the native layout put the dialog's field in the scrolled content, and every offset scrolled to.
  const screen = {tree: null, field: {top: 0, height: 72}, scrolls: []};
  const nativeView = type => type === 'ScrollView'
    ? {getInnerViewRef: () => ({}), scrollTo: ({y}) => screen.scrolls.push(y)}
    : {measureLayout: (_content, done) => done(0, screen.field.top, 300, screen.field.height)};
  const expand = (node, path) => {
    if (Array.isArray(node)) return node.map((child, slot) => expand(child, `${path}/${child?.key ?? slot}`));
    if (!node || typeof node !== 'object') return node;
    const {type, props} = node;
    if (typeof type === 'function') {
      const place = `${path}/${type.name}`;
      if (!components.has(place)) components.set(place, []);
      Object.assign(runtime, {hooks: components.get(place), index: 0});
      return expand(type(props), place);
    }
    if (type.context) {
      const outer = type.context.value;
      type.context.value = props.value;
      const children = expand(props.children, `${path}/Provider`);
      type.context.value = outer;
      return children;
    }
    const place = `${path}/${type}`;
    if (props.ref) {
      if (!views.has(place)) views.set(place, nativeView(type));
      props.ref.current = views.get(place);
    }
    return {type, place, props: {...props, children: expand(props.children, place)}};
  };
  const render = () => {
    do {
      Object.assign(runtime, {dirty: false, effects: []});
      screen.tree = expand(element, '');
      for (const effect of runtime.effects) effect();
    } while (runtime.dirty);
  };
  screen.act = interaction => { interaction(); render(); };
  screen.find = (type, match = () => true) => find(screen.tree, node => node?.type === type && match(node.props))?.node;
  render();
  return screen;
}

/** The first node that matches, with its ancestors, outermost first. */
function find(node, match, path = []) {
  if (match(node)) return {node, path};
  const children = Array.isArray(node) ? node : node && typeof node === 'object' ? [node.props.children] : [];
  for (const child of children) {
    const found = find(child, match, Array.isArray(node) ? path : [...path, node]);
    if (found) return found;
  }
  return null;
}

const dialogHost = screen => screen.find('View', props => props.accessibilityViewIsModal);
const dialogScroller = screen => find(dialogHost(screen), node => node?.type === 'ScrollView').node;
const layout = height => ({nativeEvent: {layout: {height}}});

/** What Android reports after laying the dialog out in [hostHeight], with the keyboard from [keyboardTop]. */
function layOut(screen, {hostHeight, keyboardTop, viewport}) {
  screen.act(() => { runtime.keyboardTop = keyboardTop; });
  screen.act(() => dialogHost(screen).props.onLayout(layout(hostHeight)));
  if (viewport !== undefined) screen.act(() => dialogScroller(screen).props.onLayout(layout(viewport)));
}
/** A tap on the first [type] that matches: like a native touch, it reaches the element and everything around it. */
function tap(screen, type, match = () => true) {
  const {node, path} = find(screen.tree, found => found?.type === type && match(found.props));
  for (const element of [node, ...path.toReversed()]) if (element.props.onTouchEnd) screen.act(element.props.onTouchEnd);
}
const scrollTo = (screen, y) => dialogScroller(screen).props.onScroll({nativeEvent: {contentOffset: {y}}});
const buttonsScroll = screen => find(screen.tree, node => node?.type === 'Button').path.some(node => node.type === 'ScrollView');

const roomy = {hostHeight: 914, keyboardTop: null}, landscape = {hostHeight: 411, keyboardTop: 411 - 220};
const dialog = children => ({type: InlineDialog, props: {title: 'Title', children, confirmLabel: 'Save', cancelLabel: 'Cancel'}});
const field = props => ({type: DialogField, props: {children: 'content', ...props}});
const settings = element => ({type: SettingsContext.Provider, props: {children: element, value: {
  t: key => key, toast: () => {}, back: () => {}, depth: 0, scrollMemory: new Map(),
  system: {bindings: {}, models: [], groups: Array.from({length: 40}, (_, index) => ({id: `g${index}`, name: `Group ${index}`, members: []}))},
}}});
const secretDialog = props => settings({type: SecretDialog, props: {title: 'Key', placeholder: 'Key', confirmLabel: 'Save', ...props}});

test('the buttons stay below the scrolling content, and scroll with it where there is no room', () => {
  const screen = mount(dialog('content'));
  layOut(screen, {hostHeight: 914, keyboardTop: 914 - 320});
  assert.equal(buttonsScroll(screen), false);
  layOut(screen, landscape);
  assert.equal(buttonsScroll(screen), true);
});

test('a credential field keeps its place in the tree in both layouts, so a typed credential is not unmounted', () => {
  const screen = mount(secretDialog({}));
  layOut(screen, roomy);
  const place = screen.find('SecretField').place;
  assert.ok(place.includes('ScrollView'));
  layOut(screen, landscape);
  assert.equal(buttonsScroll(screen), true);
  assert.equal(screen.find('SecretField').place, place);
});

test('a secret dialog keeps the screenshot protection and stays in the activity window', () => {
  runtime.held = 0;
  const screen = mount(secretDialog({}));
  assert.equal(runtime.held, 1);
  assert.equal(screen.find('Modal'), undefined);
});

test('the host shrinking before the native keyboard geometry catches up does not flatten the dialog', () => {
  const screen = mount(dialog('content'));
  layOut(screen, landscape);
  layOut(screen, {...landscape, hostHeight: 191});
  assert.equal(screen.find('SmoothSurface').props.style[0].maxHeight, 191 - 24 - 2 * 16);
});

test('a field is scrolled into view when it is focused', () => {
  const screen = mount(dialog(field()));
  layOut(screen, {...roomy, viewport: 200});
  screen.field = {top: 300, height: 72};
  screen.scrolls = [];
  screen.act(find(screen.tree, node => node?.props?.onFocus).node.props.onFocus);
  assert.deepEqual(screen.scrolls, [300 + 72 + 8 - 200]);
});

/** Whether the last scroll left [top] to [bottom] of the content inside a [viewport]. */
const shows = (screen, viewport, top, bottom) => screen.scrolls.at(-1) <= top && bottom <= screen.scrolls.at(-1) + viewport;

test('where the key and a long error do not fit together, a rejection shows the error until the key itself is tapped', async () => {
  const screen = mount(secretDialog({onSubmit: async () => { throw new Error('INVALID_CONNECTION'); }}));
  layOut(screen, {...landscape, viewport: 96});
  screen.find('SecretField').props.ref.current = {};
  // The key at 104–152, its error at 160–272.
  screen.field = {top: 104, height: 48 + 8 + 112};
  for (const attempt of [1, 2]) {
    screen.scrolls = [];
    screen.act(screen.find('Button', props => props.label === 'Save').props.onPress);
    await new Promise(setImmediate);
    screen.act(() => {});
    assert.deepEqual(screen.scrolls, [272 - 96], `attempt ${attempt}`);
    screen.act(() => scrollTo(screen, 272 - 96));
    // Only the error is visible. A tap on it does not focus the key, so the error stays, also when the keyboard changes.
    screen.scrolls = [];
    tap(screen, 'TakuText', props => props.children === 'invalidConnection');
    assert.deepEqual(screen.scrolls, [], `attempt ${attempt}`);
    screen.act(() => { runtime.keyboardTop += 10; });
    assert.deepEqual(screen.scrolls, [272 - 96], `attempt ${attempt}`);
    screen.act(() => scrollTo(screen, 100));
    tap(screen, 'SecretField');
    assert.ok(shows(screen, 96, 104, 152), `attempt ${attempt}`);
    // The keyboard that the tap opens keeps the key in view, not the error.
    screen.scrolls = [];
    screen.act(() => { runtime.keyboardTop -= 10; });
    assert.ok(shows(screen, 96, 104, 152), `attempt ${attempt}`);
  }
});

test('where a scene ID and a long error do not fit together, focusing or correcting the ID shows the ID', () => {
  runtime.keyboardTop = null;
  const screen = mount(settings({type: OverlayHost, props: {children: {type: RoutingPage, props: {}}}}));
  screen.act(screen.find('ListRow', props => props.label === 'addScene').props.onPress);
  layOut(screen, {...landscape, viewport: 96});
  const save = () => screen.act(screen.find('Button', props => props.label === 'save').props.onPress);
  const view = () => find(screen.tree, node => node?.props?.onFocus).node;
  // The label at 80–96, the ID at 104–152, its error at 160–272.
  const wrong = {top: 80, height: 16 + 8 + 48 + 8 + 112}, corrected = {top: 80, height: 16 + 8 + 48};
  screen.field = wrong;
  save();
  assert.equal(screen.scrolls.at(-1), 272 - 96);
  // A tap that does not focus the input, such as one on its error, leaves the error in view.
  screen.act(() => scrollTo(screen, 272 - 96));
  screen.scrolls = [];
  tap(screen, 'TextField');
  assert.deepEqual(screen.scrolls, []);
  screen.act(() => scrollTo(screen, 100));
  screen.act(view().props.onFocus);
  assert.ok(shows(screen, 96, 104, 152));

  // Saved again with the input still focused, then corrected without another tap.
  save();
  assert.equal(screen.scrolls.at(-1), 272 - 96);
  screen.act(() => scrollTo(screen, 272 - 96));
  screen.field = corrected;
  screen.scrolls = [];
  screen.act(() => screen.find('TextField').props.onChangeText('scene'));
  assert.equal(screen.find('TextField').props.error, undefined);
  assert.equal(screen.scrolls.length, 1);
  assert.ok(shows(screen, 96, 104, 152));
});

test('where the field and its error fit together, a failure and focusing it both show all of it', () => {
  const screen = mount(dialog(field({failure: {message: 'Wrong'}})));
  screen.field = {top: 300, height: 48 + 8 + 16};
  layOut(screen, {...roomy, viewport: 200});
  assert.ok(shows(screen, 200, 300, 372));
  screen.act(() => scrollTo(screen, 340));
  screen.act(find(screen.tree, node => node?.props?.onFocus).node.props.onFocus);
  assert.ok(shows(screen, 200, 300, 372));
});

test('the focused field stays in view when the whole card starts to scroll in a slightly taller viewport', () => {
  const screen = mount(dialog(field({autoFocus: true})));
  layOut(screen, {...roomy, viewport: 192});
  screen.act(() => screen.find('View', props => props.style?.flexDirection === 'row').props.onLayout(layout(56)));
  assert.equal(buttonsScroll(screen), false);
  // The title joins the scrolled content and pushes the field down.
  screen.field = {top: 160, height: 72};
  screen.scrolls = [];
  layOut(screen, landscape);
  assert.equal(buttonsScroll(screen), true);
  assert.equal(screen.scrolls.at(-1), 160 + 72 + 8 - 192);
  screen.scrolls = [];
  screen.act(() => dialogScroller(screen).props.onLayout(layout(200)));
  assert.deepEqual(screen.scrolls, [160 + 72 + 8 - 200]);
});

test('the focused field stays in view when only the layout changes, in a viewport of the same height', () => {
  const screen = mount(dialog(field({autoFocus: true})));
  layOut(screen, {...roomy, viewport: 200});
  screen.field = {top: 300, height: 72};
  screen.scrolls = [];
  // Larger text: the buttons no longer leave the content enough room.
  screen.act(() => screen.find('View', props => props.style?.flexDirection === 'row').props.onLayout(layout(700)));
  assert.equal(buttonsScroll(screen), true);
  assert.deepEqual(screen.scrolls, [300 + 72 + 8 - 200]);
});

test('the focused field is brought back when the keyboard changes', () => {
  const screen = mount(dialog(field({autoFocus: true})));
  layOut(screen, {...roomy, viewport: 200});
  screen.field = {top: 300, height: 72};
  screen.scrolls = [];
  screen.act(() => { runtime.keyboardTop = 600; });
  assert.deepEqual(screen.scrolls, [300 + 72 + 8 - 200]);
});

test('a dialog that only renders again leaves the scroll position alone', () => {
  const screen = mount(dialog(field({autoFocus: true, failure: {message: 'Wrong'}})));
  layOut(screen, {...roomy, viewport: 200});
  screen.scrolls = [];
  screen.act(() => {});
  assert.deepEqual(screen.scrolls, []);
});

test('saving a scene again with the same mistake scrolls back to the scene ID', () => {
  runtime.keyboardTop = null;
  const screen = mount(settings({type: OverlayHost, props: {children: {type: RoutingPage, props: {}}}}));
  screen.act(screen.find('ListRow', props => props.label === 'addScene').props.onPress);
  layOut(screen, {...roomy, viewport: 400});
  const save = () => screen.act(screen.find('Button', props => props.label === 'save').props.onPress);
  for (const attempt of [1, 2, 3]) {
    screen.act(() => scrollTo(screen, 1900));
    screen.scrolls = [];
    save();
    assert.equal(screen.find('TextField').props.error, 'errorScene');
    assert.deepEqual(screen.scrolls, [0], `attempt ${attempt}`);
  }
});

test('a key rejected twice for the same reason scrolls back to the key', async () => {
  const screen = mount(secretDialog({onSubmit: async () => { throw new Error('INVALID_CONNECTION'); }}));
  layOut(screen, {...roomy, viewport: 200});
  screen.find('SecretField').props.ref.current = {};
  for (const attempt of [1, 2]) {
    screen.act(() => scrollTo(screen, 300));
    screen.scrolls = [];
    screen.act(screen.find('Button', props => props.label === 'Save').props.onPress);
    await new Promise(setImmediate);
    screen.act(() => {});
    assert.ok(screen.find('TakuText', props => props.children === 'invalidConnection'));
    assert.deepEqual(screen.scrolls, [0], `attempt ${attempt}`);
  }
});
