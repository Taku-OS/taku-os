// The system turns light or dark while something is typed, picked or open in My projects: all of it stays,
// and what is drawn afterwards is what the same page draws when it is opened in that appearance.
import test from 'node:test';
import assert from 'node:assert/strict';
import React, {act, createElement} from 'react';
import {installHeadlessDocument} from '../testing/headlessDocument.mjs';
import {replaceModules} from '../testing/replaceModules.mjs';

const document = installHeadlessDocument();
const session = {id: 's1', provider: 'codex', title: 'Fix the preview', project: 'payments-api', cwd: '/work/payments-api', status: 'needs_you',
  attentionKind: 'question', updatedAt: '2026-11-30T09:42:00Z'};
const answers = {
  '/api/sessions': {computer: {computerId: 'mbp', name: 'MacBook Pro'}, sessions: [session]},
  '/api/sessions/s1': {session, messages: [{id: 'm1', role: 'assistant', text: 'Done, see `App.tsx`.'}],
    pendingQuestion: {id: 'q1', text: 'Which branch?', options: [{id: 'main', label: 'main'}, {id: 'next', label: 'next'}]}},
  '/api/projects': {projects: [{id: 'p1', name: 'payments-api', path: '/work/payments-api', provider: 'codex', shared: true}]},
  '/api/info': {computerId: 'mbp', proof: 'paired-proof'},
};
/** `drawn` holds the latest props of every native view that is mounted. */
const runtime = {React, scheme: 'light', listeners: new Set(), drawn: new Map(), native: {
  addListener: () => ({remove() {}}),
  pairedComputers: async () => JSON.stringify({result: [{computerId: 'mbp', name: 'MacBook Pro', version: 'v1'}]}),
  bridgeRequest: async (_id, _version, _method, path) => JSON.stringify({result: answers[path.split('?')[0]] ?? {}}),
  openBridgeStream: () => true, closeBridgeStream() {}, syncIsland() {}, notificationsAllowed: () => false, pendingRelayPair: () => null,
  pickImage: async () => JSON.stringify({mime: 'image/jpeg', data: 'cGhvdG8=', width: 4, height: 3}),
}};
globalThis[Symbol.for('taku.steward.appearance-test')] = runtime;
const mock = source => `data:text/javascript,${encodeURIComponent(`const runtime = globalThis[Symbol.for('taku.steward.appearance-test')], {React} = runtime;
const none = () => null, subscription = () => ({remove() {}});
const view = name => function NativeView(props) {
  const id = React.useId();
  React.useLayoutEffect(() => { runtime.drawn.set(id, {name, ...props}); });
  React.useLayoutEffect(() => () => { runtime.drawn.delete(id); }, [id]);
  return React.createElement('div', null, typeof props.children === 'function' ? props.children({pressed: false}) : props.children);
};
${source}`)}`;
await replaceModules(import.meta.url, [
  ['react-native', mock(`
    export const View = view('View'), Text = view('Text'), ScrollView = view('ScrollView'), Pressable = view('Pressable'), TextInput = view('TextInput');
    export const Image = view('Image'), ActivityIndicator = view('ActivityIndicator');
    export const Modal = ({visible = true, children}) => visible ? children : null;
    class Value { setValue() {} stopAnimation() {} interpolate({outputRange}) { return outputRange; } }
    const animation = () => ({start(done) { done?.({finished: true}); }, stop() {}});
    export const Animated = {View, Text, ScrollView, Value, event: none, timing: animation, spring: animation, delay: animation, sequence: animation, parallel: animation, loop: animation};
    export const Easing = new Proxy({}, {get: () => () => none});
    export const StyleSheet = {create: styles => styles, absoluteFill: {}, hairlineWidth: 1};
    export const Platform = {OS: 'android', select: choices => choices.android ?? choices.default};
    export const AppState = {currentState: 'active', addEventListener: subscription}, BackHandler = {addEventListener: subscription};
    export const Keyboard = {addListener: subscription, dismiss() {}, isVisible: () => false};
    export const AccessibilityInfo = {addEventListener: subscription, isReduceMotionEnabled: async () => true};
    export const PanResponder = {create: () => ({panHandlers: {}})}, Linking = {};
    export const useWindowDimensions = () => ({width: 412, height: 915});
    export const Appearance = {getColorScheme: () => runtime.scheme};
    const subscribe = listener => { runtime.listeners.add(listener); return () => runtime.listeners.delete(listener); };
    export const useColorScheme = () => React.useSyncExternalStore(subscribe, Appearance.getColorScheme);
  `)],
  ['react-native-svg', mock(`
    export const Circle = view('Circle'), Path = view('Path'), Rect = view('Rect'), Defs = view('Defs'), LinearGradient = view('LinearGradient'), Stop = view('Stop');
    export default view('Svg');
  `)],
  ['react-native-safe-area-context', mock(`export const SafeAreaProvider = ({children}) => children, SafeAreaView = view('SafeAreaView');
    export const useSafeAreaInsets = () => ({top: 24, bottom: 24, left: 0, right: 0});`)],
  ['react-native-enriched-markdown', mock("export const EnrichedMarkdownText = view('Markdown');")],
  ['expo', mock("export const requireOptionalNativeModule = name => name === 'TakuSteward' ? runtime.native : null, requireNativeView = () => none;")],
  ['expo-camera', mock('export const CameraView = none, useCameraPermissions = () => [null, none];')],
  ['expo-clipboard', mock('export const setStringAsync = async () => {};')],
  ['expo-haptics', mock('export const impactAsync = async () => {}, selectionAsync = async () => {}, ImpactFeedbackStyle = {};')],
  ['../theme/useTakuFonts', mock('export const useTakuFonts = () => [true, null];')],
  ['@react-native-async-storage/async-storage', mock('export default {getItem: async () => null, setItem: async () => {}, removeItem: async () => {}};')],
]);
const {createRoot} = await import('react-dom/client');
const {default: MyProjectsPanel} = await import('./MyProjectsPanel.tsx');
const {default: SessionRoot} = await import('./SessionRoot.tsx');
const {steward} = await import('./store.ts');
test.after(() => steward.stop());

const views = () => [...runtime.drawn.values()];
const labelled = label => views().find(view => view.accessibilityLabel === label);
const press = label => act(async () => { await labelled(label).onPress(); });
const type = (label, text) => act(async () => { labelled(label).onChangeText(text); });
const turn = scheme => act(async () => { runtime.scheme = scheme; for (const listener of runtime.listeners) listener(); });
/** Everything drawn, without what differs from one mount to the next. */
const picture = () => views().map(({children, style, ...props}) => JSON.stringify({...props, style: typeof style === 'function' ? style({pressed: false}) : style,
  text: typeof children === 'string' ? children : undefined})).sort();

/** Opens [Root] in [scheme] and leaves in it what [fill] does. */
async function open(Root, props, scheme, fill) {
  runtime.scheme = scheme;
  const root = createRoot(document.createElement('div'));
  await act(async () => { root.render(createElement(Root, props)); });
  await act(async () => { await steward.refresh('mbp'); });
  await fill();
  return () => act(async () => root.unmount());
}

const surfaces = [
  ['a new session keeps its first message', MyProjectsPanel, {}, async () => {
    await press('New session');
    await type('First message', 'Add idempotency keys');
  }, () => assert.equal(labelled('First message').value, 'Add idempotency keys')],
  ['a session keeps its draft, its photo and the answer being written', SessionRoot, {computerId: 'mbp', sessionId: 's1'}, async () => {
    await type('Message', 'And the tests');
    await press('Add a photo');
    await act(async () => { views().filter(view => view.accessibilityRole === 'radio')[1].onPress(); });
    await type('Answer note', 'Only this once');
  }, () => {
    assert.equal(labelled('Message').value, 'And the tests');
    assert.equal(views().filter(view => view.name === 'Image').length, 1);
    assert.deepEqual(views().filter(view => view.accessibilityRole === 'radio').map(view => view.accessibilityState.checked), [false, true]);
    assert.equal(labelled('Answer note').value, 'Only this once');
  }],
];
for (const [name, Root, props, fill, kept] of surfaces) {
  test(`${name} when the system turns dark and light again, in the colors of each`, async t => {
    t.mock.timers.enable({apis: ['Date'], now: Date.UTC(2026, 10, 30, 9, 42)});
    const pictures = {};
    for (const scheme of ['light', 'dark']) {
      const close = await open(Root, props, scheme, fill);
      pictures[scheme] = picture();
      await close();
    }
    assert.notDeepEqual(pictures.light, pictures.dark);

    const close = await open(Root, props, 'light', fill);
    const mounted = [...runtime.drawn.keys()];
    for (const scheme of ['dark', 'light']) {
      await turn(scheme);
      kept();
      assert.deepEqual(picture(), pictures[scheme]);
      assert.deepEqual([...runtime.drawn.keys()], mounted, 'nothing on screen is built anew');
    }
    await close();
  });
}
