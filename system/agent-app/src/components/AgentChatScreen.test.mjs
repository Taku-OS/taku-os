import test from 'node:test';
import assert from 'node:assert/strict';
import React, {act, createElement} from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {installHeadlessDocument} from '../testing/headlessDocument.mjs';
import {replaceModules} from '../testing/replaceModules.mjs';

const document = installHeadlessDocument();
/**
 * What the screen drew: how often each pressable rendered and its latest props, by test ID or else the first part of
 * its label; every state Taku Bot was drawn in; the latest style of each animated view with a test ID. Animations end
 * at once, unless [held] collects their ends. [back] has the listeners for the system's Back, the latest last.
 */
const runtime = {React, renders: new Map(), pressables: new Map(), bot: [], animated: new Map(), held: null, back: [], routes: [], native: null};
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
      if (name === 'sidebar-main') runtime.bot.push(props.accessibilityLabel.split(', ')[1] ?? '');
      return box(props);
    };
    export const FlatList = ({data, renderItem, keyExtractor, ListHeaderComponent, ListEmptyComponent, ListFooterComponent}) => React.createElement('div', null,
      ListHeaderComponent, data.length ? data.map((item, index) => React.createElement(React.Fragment, {key: keyExtractor(item)}, renderItem({item, index}))) : ListEmptyComponent,
      ListFooterComponent);
    class Value { setValue() {} interpolate() { return this; } getTranslateTransform() { return []; } stopAnimation() {} }
    const animation = (value, config) => ({stop() {}, start(done) {
      if (value instanceof Value) value.target = config.toValue;
      const end = () => done?.({finished: true});
      if (runtime.held) runtime.held.push(end); else end();
    }});
    const AnimatedView = props => { if (props.testID) runtime.animated.set(props.testID, StyleSheet.flatten(props.style)); return box(props); };
    export const Animated = {View: AnimatedView, Text: box, Value, ValueXY: Value, timing: animation, spring: animation, delay: animation,
      sequence: animation, parallel: animation, loop: animation};
    export const Easing = new Proxy({}, {get: () => () => none});
    export const StyleSheet = {create: styles => styles, flatten: style => Object.assign({}, ...[style].flat(Infinity)), absoluteFill: {}, hairlineWidth: 1};
    export const Platform = {OS: 'ios', Version: '26', select: choices => choices.ios ?? choices.default};
    export const AppState = {currentState: 'active', addEventListener: subscription};
    export const BackHandler = {addEventListener: (_, run) => { runtime.back.push(run); return {remove: () => { runtime.back.splice(runtime.back.indexOf(run), 1); }}; }};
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
  // Each test chooses what the gateway answers (`runtime.native`); without one every call fails.
  ['expo', mock(`
    const call = async (action, params) => { if (!runtime.native) throw new Error('offline'); return JSON.stringify({ok: true, result: await runtime.native(action, JSON.parse(params))}); };
    const native = new Proxy({call, addListener: subscription}, {get: (module, name) => module[name] ?? none});
    export const requireNativeView = () => none, requireOptionalNativeModule = name => name === 'TakuAgent' ? native : null;
  `)],
  // As Expo Router: the imperative router keeps its identity while the screen is mounted.
  ['expo-router', mock("const router = {push: route => { runtime.routes.push(route); }}; export const useRouter = () => router, useFocusEffect = none;")],
  ['expo-localization', mock("export const useLocales = () => [{languageTag: 'en-US'}];")],
  ['expo-status-bar', mock('export const StatusBar = none;')],
  ['expo-haptics', mock('export const impactAsync = async () => {}, selectionAsync = async () => {}, performAndroidHapticsAsync = async () => {}, ImpactFeedbackStyle = {}, AndroidHaptics = {};')],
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
const controller = {session: emptyMain, threads: [main, trip, taxes], archivedThreads: [], workspaces: [], loading: false, busy: false, draft: '', draftSessionId: 'main', draftRevision: 'r1',
  attachments: [], recovery: [], plugins: [], optimisticSubmissions: [], primaryThreadId: 'main', isMainChat: true,
  ...Object.fromEntries(['onRestoreSavedDraft', 'onPickAttachment', 'onRemoveAttachment', 'onAddPlugin', 'onRemovePlugin', 'onRetrySubmission',
    'onContinueWithoutResending', 'onRestoreFailedTask', 'onDraftChange', 'onDictationDraftChange', 'onSend', 'onStop', 'onSelectThread', 'onNewTask',
    'onArchiveTask', 'onUndoArchive', 'onSettleArchive', 'onRestoreTask', 'onDeleteTask', 'onPinTaskToTop', 'onLiveThread', 'onBeforeTaskCall', 'onRefresh', 'onAnswer', 'onOpenWorkspace', 'onClose'].map(name => [name, nothing]))};

async function mount(t, props) {
  runtime.renders.clear(); runtime.pressables.clear(); runtime.animated.clear(); runtime.routes.length = 0; runtime.bot.length = 0;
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
  for (const update of unrelated) {
    const [drawn] = rendersOf(['sidebar-settings']);
    await render({initialSidebar: true, ...update});
    // The sidebar itself did render again: its Settings button is not memoized.
    assert.ok(rendersOf(['sidebar-settings'])[0] > drawn);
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

/** Long presses the Task [title] and returns what its menu offers: each item's key and whether it can be chosen. */
async function lift(title) {
  for (const name of [...runtime.pressables.keys()]) if (name?.startsWith('menu-')) runtime.pressables.delete(name);
  await act(async () => runtime.pressables.get(title).onLongPress());
  return [...runtime.pressables].filter(([name]) => name?.startsWith('menu-')).map(([name, props]) => [name.slice(5), !props.disabled]);
}

/** The gateway answers what each Task is doing with [read], and nothing else. */
function tasksRead(t, read) {
  runtime.native = async (action, {threadId}) => {
    if (action !== 'readSession') throw new Error('unused');
    return read(threadId);
  };
  t.after(() => { runtime.native = null; });
}
const doing = (native = {}, task = {}) => ({native: {ready: true, requests: [], activeTurnId: '', ...native}, task});

test('a long press on a Task offers Pin, Archive and Delete; one at work cannot be archived, and Taku Bot has no menu', async t => {
  tasksRead(t, id => doing({activeTurnId: id === 'taxes' ? 'turn-1' : ''}));
  await mount(t, {initialSidebar: true, threads: [main, trip, {...taxes, working: true}]});
  assert.deepEqual(await lift('Plan the trip'), [['pin', true], ['archive', true], ['delete', true]]);
  assert.deepEqual(await lift('File the taxes'), [['pin', true], ['archive', false], ['delete', true]]);
  // It has a long press nonetheless: without one, React Native takes the release for a tap.
  assert.deepEqual(await lift('sidebar-main'), []);
  // TalkBack opens the same menu from the row's long-press action.
  const row = runtime.pressables.get('Plan the trip');
  assert.deepEqual(row.accessibilityActions.map(action => action.name), ['longpress']);
  assert.equal(row.onAccessibilityAction, row.onLongPress);
});

test('a release opens the Task after a short touch, and its menu after a long one JavaScript heard of too late', async t => {
  const opened = [];
  await mount(t, {initialSidebar: true, onSelectThread: id => { opened.push(id); }});
  // React Native calls no onLongPress when the touch and its release reach JavaScript together.
  const touch = (from, to) => act(async () => {
    const row = runtime.pressables.get('Plan the trip');
    row.onPressIn({nativeEvent: {timestamp: from}});
    row.onPress({nativeEvent: {timestamp: to}});
  });
  await touch(1000, 1700);
  assert.deepEqual([opened, runtime.pressables.has('menu-pin')], [[], true]);
  await mount(t, {initialSidebar: true, onSelectThread: id => { opened.push(id); }});
  await touch(1000, 1499);
  assert.deepEqual([opened, runtime.pressables.has('menu-pin')], [['trip'], false]);
  // Moving beyond Pressability's long-press tolerance cancels the hold even after returning.
  await mount(t, {initialSidebar: true, onSelectThread: id => { opened.push(id); }});
  await act(async () => {
    const row = runtime.pressables.get('Plan the trip');
    const event = (timestamp, pageX) => ({nativeEvent: {timestamp, pageX, pageY: 25}});
    row.onPressIn(event(2000, 100));
    row.onPressMove?.(event(2100, 120));
    row.onPressMove?.(event(2200, 100));
    row.onPress(event(2650, 100));
  });
  assert.deepEqual([opened, runtime.pressables.has('menu-pin')], [['trip', 'trip'], false]);
});

test('whether a Task can be archived is asked of the Task as its menu opens, not taken from the list', async t => {
  const asked = [];
  let turn = '';
  tasksRead(t, id => { asked.push(id); return doing({activeTurnId: turn}); });
  // `loading` keeps the status board from following either Task: only the list's old word is known.
  const old = {initialSidebar: true, loading: true, threads: [main, trip, {...taxes, working: true}]};
  await mount(t, old);
  assert.deepEqual(await lift('File the taxes'), [['pin', true], ['archive', true], ['delete', true]], 'it has finished since the list was read');
  turn = 'turn-1';
  assert.deepEqual(await lift('Plan the trip'), [['pin', true], ['archive', false], ['delete', true]], 'and this one has started');
  assert.deepEqual(asked, ['taxes', 'trip']);
});

test('Archive stays off until the Task is confirmed to be idle, a request it waits on with its turn included', async t => {
  let answer;
  tasksRead(t, () => answer());
  await mount(t, {initialSidebar: true, loading: true});
  const offered = async () => (await lift('Plan the trip')).find(([key]) => key === 'archive')[1];
  answer = () => doing();
  assert.equal(await offered(), true);
  for (const [name, read] of [
    ['no answer yet', () => new Promise(() => {})],
    ['unreadable', () => { throw new Error('offline'); }],
    ['not ready', () => doing({ready: false})],
    ['no status', () => ({})],
    ['asks with its turn open', () => doing({activeTurnId: 'turn-1', requests: [{key: 'q-1', method: 'phone/askUser', params: {threadId: 'trip'}}]})],
    ['queued', () => doing({}, {id: '7', state: 'queued', published: true})],
    ['running', () => doing({}, {id: '7', state: 'running', published: true})],
  ]) {
    answer = read;
    assert.equal(await offered(), false, name);
  }
});

test('what was known of a Task before does not overrule what its open menu has learned', async t => {
  let answer = () => doing();
  tasksRead(t, id => id === 'trip' ? answer() : doing());
  await mount(t, {initialSidebar: true});
  const offered = () => !runtime.pressables.get('menu-archive').disabled;
  await lift('Plan the trip');
  assert.equal(offered(), true, 'followed, and idle');
  answer = () => { throw new Error('offline'); };
  await lift('Plan the trip');
  assert.equal(offered(), false, 'the board still says idle, but nobody could confirm it');
  // Two long presses, answered in the other order.
  const answers = [];
  answer = () => new Promise(resolve => answers.push(resolve));
  await lift('Plan the trip');
  await lift('Plan the trip');
  await act(async () => answers[1](doing({activeTurnId: 'turn-1'})));
  await act(async () => answers[0](doing()));
  assert.equal(offered(), false, 'the later question counts');
});

test('pinned Tasks come first, the latest active on top, and their menu unpins', async t => {
  const pins = [], older = {...taxes, activityAt: 1, pinnedToTop: true}, newer = {...task('visa', 'Renew the visa'), activityAt: 5, pinnedToTop: true};
  await mount(t, {initialSidebar: true, threads: [main, trip, older, newer], onPinTaskToTop: async (id, pinned) => { pins.push([id, pinned]); }});
  assert.deepEqual([...runtime.pressables.keys()].filter(name => ['Plan the trip', 'File the taxes', 'Renew the visa'].includes(name)),
    ['Renew the visa', 'File the taxes', 'Plan the trip']);
  assert.match(runtime.pressables.get('Renew the visa').accessibilityLabel, /Pinned/);
  assert.doesNotMatch(runtime.pressables.get('Plan the trip').accessibilityLabel, /Pinned/);
  await lift('Renew the visa');
  await act(async () => runtime.pressables.get('menu-pin').onPress());
  await lift('Plan the trip');
  await act(async () => runtime.pressables.get('menu-pin').onPress());
  assert.deepEqual(pins, [['visa', false], ['trip', true]]);
});

test('Delete goes out only once confirmed, and a refused one keeps its dialog', async t => {
  const deleted = [];
  let refuse = true;
  const props = {initialSidebar: true, onDeleteTask: async id => {
    deleted.push(id);
    if (refuse) throw new Error('offline');
  }};
  const {render, press} = await mount(t, props);
  /** Whether the dialog is up: another render of the screen draws its button again. */
  const asking = async () => {
    const drawn = runtime.renders.get('delete-confirm');
    await render({...props, historyError: `${drawn}`});
    return runtime.renders.get('delete-confirm') !== drawn;
  };
  await lift('Plan the trip');
  await press('menu-delete');
  assert.deepEqual(deleted, []);
  await press('delete-confirm');
  assert.deepEqual(deleted.splice(0), ['trip']);
  assert.equal(await asking(), true);
  refuse = false;
  await press('delete-confirm');
  assert.deepEqual(deleted.splice(0), ['trip']);
  assert.equal(await asking(), false);
});

test('while the broker has not answered, the delete dialog neither closes nor asks again', async t => {
  const deleted = [];
  let answer;
  const {press} = await mount(t, {initialSidebar: true, onDeleteTask: id => { deleted.push(id); return new Promise(resolve => { answer = resolve; }); }});
  await lift('Plan the trip');
  await press('menu-delete');
  const dim = () => runtime.animated.get('sidebar-dim').opacity.target, dark = dim();
  assert.ok(dark > 0);
  await press('delete-confirm');
  await press('delete-confirm');
  assert.deepEqual(deleted, ['trip']);
  await press('Cancel');
  await press('Delete task?');
  await act(async () => runtime.back.at(-1)());
  assert.equal(dim(), dark, 'the dialog is still up');
  await act(async () => answer());
  assert.equal(dim(), 0);
});

test('the dark behind the delete dialog goes with the dialog, not after it', async t => {
  t.after(() => { runtime.held = null; });
  const {press} = await mount(t, {initialSidebar: true});
  await lift('Plan the trip');
  await press('menu-delete');
  const dim = () => runtime.animated.get('sidebar-dim').opacity.target;
  assert.ok(dim() > 0);
  runtime.held = [];
  await press('Cancel');
  assert.equal(dim(), 0, 'on its way while the card still fades');
  await act(async () => { for (const end of runtime.held.splice(0)) end(); });
  assert.equal(dim(), 0);
});

test('Taku Bot keeps its working badge while the open conversation changes to TAKU and away from it', async t => {
  runtime.native = async (action, {threadId}) => {
    if (action !== 'readSession') throw new Error('unused');
    return {native: {ready: true, requests: [], activeTurnId: threadId === 'main' ? 'turn-1' : ''}, task: {}};
  };
  t.after(() => { runtime.native = null; });
  const taku = {session: {...emptyMain, running: true}}, onTrip = {isMainChat: false, draftSessionId: 'trip'};
  // The list was read before TAKU's turn began.
  const {render} = await mount(t, {initialSidebar: true, ...onTrip, session: {...emptyMain, id: 'trip'}});
  assert.equal(runtime.bot.at(-1), 'working', 'followed from the Task');
  runtime.bot.length = 0;
  await render({initialSidebar: true, session: null, loading: true, threads: [main, taxes]});
  await render({initialSidebar: true, session: {...emptyMain, ready: false, nativePending: true}, threads: [main, taxes]});
  await render({initialSidebar: true, ...taku, threads: [main, taxes]});
  await render({initialSidebar: true, ...taku, ...onTrip, session: null, loading: true});
  await render({initialSidebar: true, ...onTrip, session: {...emptyMain, id: 'trip'}});
  assert.deepEqual([...new Set(runtime.bot)], ['working']);
});

test('an archived Task can be undone from the bar while it waits; leaving the sidebar ends the wait', async t => {
  const calls = [];
  const props = {initialSidebar: true, onArchiveTask: ({id}) => calls.push(['archive', id]), onUndoArchive: () => calls.push(['undo']), onSettleArchive: () => calls.push(['settle'])};
  const {render, press} = await mount(t, props);
  await lift('File the taxes');
  await press('menu-archive');
  assert.deepEqual(calls.splice(0), [['archive', 'taxes']]);
  assert.equal(runtime.pressables.has('Undo'), false, 'nothing to undo before the Task is out of the list');
  await render({...props, threads: [main, trip], archivedThreads: [taxes], undoableArchive: 'taxes'});
  await press('Undo');
  assert.deepEqual(calls.splice(0), [['undo']]);
  await press('sidebar-close');
  assert.deepEqual(calls, [['settle']]);
});

test('the archived Tasks open under their entry, and their menu restores or deletes one', async t => {
  const restored = [];
  const props = {initialSidebar: true, onRestoreTask: async ({id}) => { restored.push(id); }};
  const {render, press} = await mount(t, props);
  assert.equal(runtime.pressables.has('sidebar-archived'), false, 'no entry while nothing is archived');
  const visa = task('visa', 'Renew the visa');
  await render({...props, threads: [main, trip], archivedThreads: [main, visa, taxes]});
  const entry = () => { const {accessibilityLabel, accessibilityState} = runtime.pressables.get('sidebar-archived'); return [accessibilityLabel, accessibilityState.expanded]; };
  assert.deepEqual(entry(), ['Archived, 2', false], 'an archived main conversation is no Task');
  assert.equal(runtime.pressables.has('Renew the visa'), false);
  await press('sidebar-archived');
  assert.deepEqual([entry(), runtime.pressables.has('Renew the visa')], [['Archived, 2', true], true]);
  assert.deepEqual(await lift('Renew the visa'), [['unarchive', true], ['delete', true]]);
  await press('menu-unarchive');
  assert.deepEqual(restored, ['visa']);
  await render({...props, threads: [main, trip, visa, taxes], archivedThreads: []});
  await render({...props, threads: [main, trip, visa], archivedThreads: [taxes]});
  assert.deepEqual(entry(), ['Archived, 1', false], 'an emptied list starts closed again');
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
