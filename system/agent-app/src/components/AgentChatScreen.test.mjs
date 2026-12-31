import test from 'node:test';
import assert from 'node:assert/strict';
import React, {act, createElement} from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {installHeadlessDocument} from '../testing/headlessDocument.mjs';
import {replaceModules} from '../testing/replaceModules.mjs';

const document = installHeadlessDocument();
/** What the screen drew: how often each pressable rendered and its latest props, by test ID or else the first part of its label. */
const runtime = {React, renders: new Map(), pressables: new Map(), routes: []};
globalThis[Symbol.for('taku.agent-chat-screen.test')] = runtime;
const mock = source => `data:text/javascript,${encodeURIComponent(`const runtime = globalThis[Symbol.for('taku.agent-chat-screen.test')], {React} = runtime;
const box = ({children, testID}) => React.createElement('div', {'data-testid': testID}, typeof children === 'function' ? children({pressed: false}) : children);
const none = () => null, subscription = () => ({remove() {}});
${source}`)}`;
await replaceModules(import.meta.url, [
  ['react-native', mock(`
    export const View = box, Text = box, ScrollView = box, KeyboardAvoidingView = box, Modal = box;
    export const Image = none, ActivityIndicator = none;
    export const TextInput = ({testID, editable}) => React.createElement('textarea', {'data-testid': testID, readOnly: editable === false});
    export const Pressable = props => {
      const name = props.testID ?? props.accessibilityLabel?.split(', ')[0];
      runtime.renders.set(name, (runtime.renders.get(name) ?? 0) + 1);
      runtime.pressables.set(name, props);
      return box(props);
    };
    export const FlatList = ({data, renderItem, keyExtractor, ListHeaderComponent, ListEmptyComponent, ListFooterComponent}) => React.createElement('div', null,
      ListHeaderComponent, data.length ? data.map((item, index) => React.createElement(React.Fragment, {key: keyExtractor(item)}, renderItem({item, index}))) : ListEmptyComponent,
      ListFooterComponent);
    class Value { setValue() {} interpolate() { return this; } getTranslateTransform() { return []; } stopAnimation() {} }
    const animation = () => ({start(done) { done?.({finished: true}); }, stop() {}});
    export const Animated = {View: box, Text: box, Value, ValueXY: Value, timing: animation, spring: animation, delay: animation,
      sequence: animation, parallel: animation, loop: animation};
    export const Easing = new Proxy({}, {get: () => () => none});
    export const StyleSheet = {create: styles => styles, flatten: style => Object.assign({}, ...[style].flat(Infinity)), absoluteFill: {}, hairlineWidth: 1};
    export const Platform = {OS: 'ios', Version: '26', select: choices => choices.ios ?? choices.default};
    export const AppState = {currentState: 'active', addEventListener: subscription}, BackHandler = {addEventListener: subscription};
    export const Keyboard = {addListener: subscription, dismiss() {}, isVisible: () => false};
    export const AccessibilityInfo = {addEventListener: subscription, isReduceMotionEnabled: async () => true};
    export const PanResponder = {create: () => ({panHandlers: {}})}, Alert = {alert() {}};
    export const ToastAndroid = {SHORT: 0, show() {}}, Linking = {openURL: async () => {}};
    export const useWindowDimensions = () => ({width: 412, height: 915, scale: 1, fontScale: 1}), useColorScheme = () => 'dark';
  `)],
  ['react-native-svg', mock(`
    export const Svg = none, Defs = none, LinearGradient = none, Rect = none, Stop = none, Path = none, Line = none, G = none, Circle = none, SvgXml = none;
    export default none;
  `)],
  ['react-native-safe-area-context', mock('export const useSafeAreaInsets = () => ({top: 24, bottom: 24, left: 0, right: 0});')],
  ['expo', mock('export const requireOptionalNativeModule = none, requireNativeView = () => none;')],
  // As Expo Router: the imperative router keeps its identity while the screen is mounted.
  ['expo-router', mock("const router = {push: route => { runtime.routes.push(route); }}; export const useRouter = () => router, useFocusEffect = none;")],
  ['expo-localization', mock("export const useLocales = () => [{languageTag: 'en-US'}];")],
  ['expo-status-bar', mock('export const StatusBar = none;')],
  ['expo-haptics', mock('export const impactAsync = async () => {}, selectionAsync = async () => {}, ImpactFeedbackStyle = {};')],
  ['expo-clipboard', mock('export const setStringAsync = async () => {};')],
  ['@react-native-async-storage/async-storage', mock('export default {getItem: async () => null, setItem: async () => {}, removeItem: async () => {}};')],
]);
const {createRoot} = await import('react-dom/client');
const {AgentChatScreen} = await import('./AgentChatScreen.tsx');

const nothing = () => {};
const task = (id, title) => ({id, title, preview: '', updatedAt: 1, lastUserText: '', lastReplyText: '', activityAt: 1, unread: false, working: false});
const main = task('main', 'TAKU'), trip = task('trip', 'Plan the trip'), taxes = task('taxes', 'File the taxes');
const emptyMain = {id: 'main', title: '', blocks: [], turnIds: [], questions: [], taskFailure: null, running: false, activeTurnId: '', ready: true,
  nativePending: false, error: '', historyComplete: true, knownEmpty: true, historyStatus: 'complete', totalTurns: 0, nativeOnlyRequests: 0,
  queued: false, taskId: '', taskState: '', taskPrompt: '', taskTurnId: ''};
/** The controller's props: its callbacks keep their identity across renders (useAgentController.test.mjs). */
const controller = {session: emptyMain, threads: [main, trip, taxes], workspaces: [], loading: false, busy: false, draft: '', draftSessionId: 'main', draftRevision: 'r1',
  attachments: [], recovery: [], plugins: [], optimisticSubmissions: [], primaryThreadId: 'main', isMainChat: true,
  ...Object.fromEntries(['onRestoreSavedDraft', 'onPickAttachment', 'onRemoveAttachment', 'onAddPlugin', 'onRemovePlugin', 'onRetrySubmission',
    'onContinueWithoutResending', 'onRestoreFailedTask', 'onDraftChange', 'onDictationDraftChange', 'onSend', 'onStop', 'onSelectThread', 'onNewTask',
    'onLiveThread', 'onBeforeTaskCall', 'onRefresh', 'onAnswer', 'onOpenWorkspace', 'onClose'].map(name => [name, nothing]))};

async function mount(t, props) {
  runtime.renders.clear(); runtime.pressables.clear(); runtime.routes.length = 0;
  const root = createRoot(document.createElement('div'));
  const render = next => act(async () => { root.render(createElement(AgentChatScreen, {...controller, ...next})); });
  await render(props);
  t.after(() => act(async () => root.unmount()));
  return {render, press: name => act(async () => runtime.pressables.get(name).onPress())};
}
const rendersOf = names => names.map(name => runtime.renders.get(name));
const navRows = ['sidebar-panels', 'sidebar-plugins', 'sidebar-connectors'];
const taskRows = ['Plan the trip', 'File the taxes'];
const quickStarts = ['quick-start-quickTicket', 'quick-start-quickWeek', 'quick-start-quickMessage', 'quick-start-quickResearch'];
/** Updates that change the screen but none of its sidebar rows or quick starts. */
const unrelated = [{workspaceError: 'offline'}, {busy: true}, {session: {...emptyMain, title: 'Renamed'}}, {historyError: 'stale'}, {}];

test('updates of the chat behind the open sidebar skip its entry rows, its Task rows and the quick starts', async t => {
  const {render} = await mount(t, {initialSidebar: true});
  const rows = [...navRows, ...taskRows, ...quickStarts], once = rows.map(() => 1);
  assert.deepEqual(rendersOf(rows), once);
  for (const [index, update] of unrelated.entries()) {
    await render({initialSidebar: true, ...update});
    // The sidebar itself did render again: its Settings button is not memoized.
    assert.deepEqual(rendersOf(['sidebar-settings']), [index + 2]);
    assert.deepEqual(rendersOf(rows), once, `after ${Object.keys(update)}`);
  }
  // A Task's own news renders that row alone.
  await render({initialSidebar: true, threads: [main, {...trip, title: 'Plan the long trip'}, taxes]});
  assert.deepEqual(rendersOf(['Plan the long trip', 'File the taxes', ...navRows]), [1, 1, 1, 1, 1]);
});

test('the kept entry rows open their pages and close the sidebar', async t => {
  for (const [row, route] of [['sidebar-panels', '/panels'], ['sidebar-plugins', '/plugin-market'], ['sidebar-connectors', '/connectors']]) {
    const {render, press} = await mount(t, {initialSidebar: true});
    await render({initialSidebar: true, busy: true});
    await press(row);
    assert.deepEqual(runtime.routes, [route]);
    const drawn = rendersOf(['sidebar-settings']);
    await render({initialSidebar: true, busy: false});
    assert.deepEqual(rendersOf(['sidebar-settings']), drawn, 'the sidebar is gone');
  }
});

test('a quick start fills the draft through the callback of the conversation now open', async t => {
  const drafts = [];
  const {render, press} = await mount(t, {onDraftChange: text => drafts.push(['main', text])});
  await render({draftSessionId: 'next', onDraftChange: text => drafts.push(['next', text])});
  assert.deepEqual(rendersOf(quickStarts), quickStarts.map(() => 2));
  await press('quick-start-quickWeek');
  assert.equal(drafts.length, 1);
  assert.equal(drafts[0][0], 'next');
  assert.ok(drafts[0][1]);
});

const idle = {session: null, threads: [], workspaces: [], loading: false, busy: false, draft: '', draftSessionId: 'thread-a', draftRevision: 'draft-1',
  attachments: [], recovery: [], plugins: []};
const composerActions = props => ['live-talk-start', 'send-message', 'message-input'].filter(id =>
  renderToStaticMarkup(createElement(AgentChatScreen, {...idle, ...props})).includes(`data-testid="${id}"`));

test('Live Talk leaves the composer while a message is being sent and returns once it ended', () => {
  assert.deepEqual(composerActions({}), ['live-talk-start', 'message-input']);
  assert.deepEqual(composerActions({busy: true, sending: true, acceptsNext: true}), ['message-input']);
  assert.deepEqual(composerActions({busy: true, sending: true, acceptsNext: true, draft: 'Next'}), ['send-message', 'message-input']);
  assert.deepEqual(composerActions({draft: 'Next'}), ['send-message', 'message-input']);
  assert.deepEqual(composerActions({}), ['live-talk-start', 'message-input']);
});

test('a page left during its first send shows no Live Talk and takes no text', () => {
  const inputOf = props => /<(?:input|textarea)[^>]*data-testid="message-input"[^>]*>/.exec(renderToStaticMarkup(createElement(AgentChatScreen, {...idle, ...props})))[0];
  assert.deepEqual(composerActions({busy: true, sending: true, acceptsNext: false}), ['message-input']);
  assert.match(inputOf({busy: true, sending: true, acceptsNext: false}), /readonly/i);
  assert.doesNotMatch(inputOf({busy: true, sending: true, acceptsNext: true}), /readonly/i);
});
