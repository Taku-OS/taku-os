import test from 'node:test';
import assert from 'node:assert/strict';
import React, {act, createElement} from 'react';
import {settingsTextFor} from '../i18n/settings.ts';
import {installHeadlessDocument} from '../testing/headlessDocument.mjs';
import {replaceModules} from '../testing/replaceModules.mjs';

// Settings runs with real React, navigation and Voice pages; each design-system component leaves its props on its node.
const document = installHeadlessDocument();
globalThis[Symbol.for('taku.settings.voice-test')] = {React};
const mock = source => `data:text/javascript,${encodeURIComponent(`const {React} = globalThis[Symbol.for('taku.settings.voice-test')];
const box = ({children}) => React.createElement('div', null, children), nothing = () => null;
const shown = kind => props => React.createElement('div', {ref: node => { if (node) node.shown = {kind, props}; }}, props.children);
${source}`)}`;
const otherPages = {
  HomePage: ['HomePage'], AccountPage: ['AccountPage'], RuntimePage: ['RuntimePage'], GeminiPage: ['GeminiPage'], AgentPage: ['AgentPage'],
  ModelPage: ['ModelPage'], UsagePage: ['UsagePage'], CallsPage: ['CallsPage'], DeveloperPage: ['DeveloperPage'], RoutingPage: ['RoutingPage'],
  GroupPage: ['GroupPage'], BridgePage: ['BridgePage'], KeyboardPage: ['KeyboardPage'], AppAccessPages: ['AppAccessPage', 'AppDetailPage'],
  WorkspacesPages: ['WorkspacePage', 'WorkspacesPage'],
};
await replaceModules(import.meta.url, [
  ['react-native', mock(`
    export const View = box, ScrollView = box, Pressable = box, KeyboardAvoidingView = box, ActivityIndicator = nothing;
    const subscribe = () => ({remove() {}});
    export const AppState = {currentState: 'active', addEventListener: subscribe}, BackHandler = {addEventListener: subscribe};
    export const Platform = {OS: 'android'}, StyleSheet = {absoluteFill: {}};
    export const useWindowDimensions = () => ({width: 411, height: 914});
  `)],
  ['react-native-safe-area-context', mock('export const useSafeAreaInsets = () => ({top: 24, bottom: 24});')],
  ['expo-status-bar', mock('export const StatusBar = nothing;')],
  ['../design-system', mock(`
    export const ListGroup = box, SmoothSurface = box, TakuText = box, TakuThemeProvider = box;
    export const Header = shown('header'), ListRow = shown('row'), SkeletonRow = shown('skeleton'), Toast = shown('toast');
    const Sheet = shown('sheet');
    export const BottomSheet = props => props.visible ? React.createElement(Sheet, props) : null;
    export const Button = nothing, Scrim = nothing, TakuIcon = nothing, TextField = nothing;
    export const blur = {}, radius = {}, overColor = () => '';
    export const size = {dialog: {}, field: {}, header: {height: 56}}, space = {};
    export const useTakuTheme = () => ({scheme: 'dark', colors: {overlays: {}, fills: {}, labels: {}, backgrounds: {}}});
  `)],
  ['../chat/chatTheme', mock("export const useChatAppearance = () => 'dark';")],
  ['../chat/useChatBackdrop', mock('export const useChatBackdrop = () => {};')],
  ['../chat/useImeBottom', mock('export const useKeyboardTop = () => null;')],
  ['../theme/useTakuFonts', mock('export const useTakuFonts = () => [true, null];')],
  ['../native/EdgeBlur', mock('export const EdgeBlur = box;')],
  ['../native/agent', mock('export const holdSecureScreen = () => () => {}; export class AgentGatewayError extends Error { constructor(code, message) { super(message); this.code = code; } }')],
  ['../native/SecretField', mock("export const SavedKeyView = nothing, SecretField = nothing, newSecretFieldId = () => 'field';")],
  ['../model/appPermissionsRepository', mock('export const createNativeAppPermissionsRepository = () => ({});')],
  ...Object.entries(otherPages).map(([file, names]) => [`./pages/${file}`, mock(names.map(name => `export const ${name} = nothing;`).join('\n'))]),
]);
const {createRoot} = await import('react-dom/client');
const {SettingsApp} = await import('./SettingsApp.tsx');
const {createDeviceFixture} = await import('./fixture.ts');
const {settingsStack} = await import('./model.ts');

const zh = settingsTextFor('zh');
const shownIn = node => [...node.shown ? [node.shown] : [], ...node.childNodes.flatMap(shownIn)];

/**
 * Opens Settings at a deep link's section over the catalog's phone: fal and MOSS have keys, Gemini has none, and
 * Live Talk uses fal's Grok. `phone.select` stands in for saving a provider and `phone.read` for reading the settings.
 */
async function open(t, section) {
  const phone = {requests: [], profileId: 'fal-grok', select: async () => {}, read: async () => {}};
  const fixture = createDeviceFixture();
  const device = {...fixture, audio: async request => {
    phone.requests.push(request);
    if (request.action === 'selectLiveProvider') {
      await phone.select();
      phone.profileId = request.profileId;
    } else await phone.read();
    const snapshot = await fixture.audio(request);
    return {...snapshot, live: {...snapshot.live, profileId: phone.profileId}};
  }};
  const container = document.createElement('div');
  const root = createRoot(container);
  t.after(() => act(async () => root.unmount()));
  await act(async () => root.render(createElement(SettingsApp, {language: 'zh', call: async () => ({}), device, initial: settingsStack(section),
    onExit: () => assert.fail('left Settings'), route: () => assert.fail('left Settings')})));
  const all = kind => shownIn(container).filter(item => item.kind === kind).map(item => item.props);
  const row = label => all('row').find(props => props.label === label);
  return {
    phone, all, row, title: () => all('header')[0].title,
    press: label => act(async () => { assert.ok(!row(label).disabled, label); row(label).onPress(); }),
    back: () => act(async () => all('header')[0].leading.onPress()),
    providers: () => all('row').map(({type, label, note, noteTone, selected, disabled}) => ({type, label, note, noteTone, selected, disabled})),
    selected: () => all('row').filter(props => props.selected).map(props => props.label),
  };
}

/** A request the test answers itself. */
function held() {
  const {promise, resolve, reject} = Promise.withResolvers();
  return {wait: () => promise, answer: () => act(async () => resolve()), fail: code => act(async () => reject(Object.assign(new Error(code), {code})))};
}

test('Provider opens its own page with every provider, the one in use and the keys still missing', async t => {
  const settings = await open(t, 'voice');
  assert.equal(settings.row(zh('liveProvider')).value, 'Grok Voice');
  await settings.press(zh('liveProvider'));
  assert.equal(settings.title(), zh('liveProvider'));
  assert.equal(settings.all('header')[0].leading.accessibilityLabel, zh('back'));
  assert.deepEqual(settings.all('sheet'), []);
  const option = {type: 'select', noteTone: 'secondary', selected: false, disabled: false};
  assert.deepEqual(settings.providers(), [
    {...option, label: zh('live.skydive'), note: zh('liveSignInMissing')},
    {...option, label: zh('live.qwen-omni'), note: zh('live.qwen-omni.note')},
    {...option, label: 'MOSS-Live', note: zh('live.moss-live.note')},
    {...option, label: 'Gemini Live', note: zh('liveKeyMissing')},
    {...option, label: 'Grok Voice', note: zh('live.fal-grok.note'), selected: true},
    {...option, label: zh('live.local'), note: zh('live.local.note')},
  ]);
  // The one in use is not saved again.
  await settings.press('Grok Voice');
  assert.deepEqual(settings.phone.requests.filter(request => request.action !== 'read'), []);
});

test('a provider is chosen on its page, which stays open, and Voice shows it on return', async t => {
  const settings = await open(t, 'voice');
  await settings.press(zh('liveProvider'));
  const save = held();
  settings.phone.select = save.wait;
  await settings.press('Gemini Live');
  assert.deepEqual(settings.phone.requests.at(-1), {action: 'selectLiveProvider', profileId: 'gemini-live'});
  assert.ok(settings.providers().every(row => row.disabled));
  await save.answer();
  assert.equal(settings.title(), zh('liveProvider'));
  assert.deepEqual(settings.selected(), ['Gemini Live']);
  assert.deepEqual([settings.row('Gemini Live').note, settings.row('Gemini Live').noteTone], [zh('liveKeyMissing'), 'destructive']);

  await settings.back();
  assert.equal(settings.title(), zh('voice'));
  const {value, note, noteTone} = settings.row(zh('liveProvider'));
  assert.deepEqual([value, note, noteTone], ['Gemini Live', zh('liveKeyMissing'), 'destructive']);

  await settings.press(zh('liveProvider'));
  await settings.press('MOSS-Live');
  await settings.back();
  assert.deepEqual([settings.row(zh('liveProvider')).value, settings.row(zh('liveProvider')).note], ['MOSS-Live', zh('liveProviderNote')]);
});

test('a provider changed elsewhere shows on its open page, and the earlier one can be chosen again', async t => {
  t.mock.timers.enable({apis: ['setInterval']});
  const settings = await open(t, 'voice');
  await settings.press(zh('liveProvider'));
  assert.deepEqual(settings.selected(), ['Grok Voice']);
  settings.phone.profileId = 'moss-live';
  await act(async () => t.mock.timers.tick(3000));
  assert.deepEqual(settings.selected(), ['MOSS-Live']);

  settings.phone.profileId = 'gemini-live';
  await act(async () => t.mock.timers.tick(3000));
  assert.deepEqual(settings.selected(), ['Gemini Live']);
  const {note, noteTone} = settings.row('Gemini Live');
  assert.deepEqual([note, noteTone], [zh('liveKeyMissing'), 'destructive']);

  await settings.press('Grok Voice');
  assert.deepEqual(settings.phone.requests.filter(request => request.action !== 'read'), [{action: 'selectLiveProvider', profileId: 'fal-grok'}]);
  assert.deepEqual([settings.phone.profileId, settings.selected()], ['fal-grok', ['Grok Voice']]);
});

test('Back before a choice is saved never shows the previous provider', async t => {
  const settings = await open(t, 'voice');
  await settings.press(zh('liveProvider'));
  const save = held();
  settings.phone.select = save.wait;
  await settings.press('MOSS-Live');
  await settings.back();
  assert.equal(settings.title(), zh('voice'));
  assert.equal(settings.row(zh('liveProvider')), undefined);
  await save.answer();
  assert.equal(settings.row(zh('liveProvider')).value, 'MOSS-Live');
});

test('a choice that fails says so and keeps the provider in use, also after Back', async t => {
  const settings = await open(t, 'voice');
  await settings.press(zh('liveProvider'));
  settings.phone.select = async () => { throw Object.assign(new Error('SETTINGS_NOT_SAVED'), {code: 'SETTINGS_NOT_SAVED'}); };
  await settings.press('MOSS-Live');
  const toast = settings.all('toast')[0];
  assert.deepEqual([toast.tone, toast.message], ['error', zh('updateFailed')]);
  assert.deepEqual(settings.selected(), ['Grok Voice']);
  assert.ok(settings.providers().every(row => !row.disabled));

  const save = held();
  settings.phone.select = save.wait;
  await settings.press('MOSS-Live');
  await settings.back();
  await save.fail('SETTINGS_NOT_SAVED');
  assert.equal(settings.row(zh('liveProvider')).value, 'Grok Voice');
});

test('the page shows placeholders until the settings are read, and says when they cannot be', async t => {
  const settings = await open(t, 'voice');
  const read = held();
  settings.phone.read = read.wait;
  await settings.press(zh('liveProvider'));
  assert.deepEqual([settings.title(), settings.all('skeleton').length, settings.providers().length], [zh('liveProvider'), 3, 0]);
  await read.fail('CONFIG_UNAVAILABLE');
  assert.deepEqual([settings.all('skeleton').length, settings.all('row').map(row => row.label)], [0, [zh('featureUnavailable')]]);
});

test('a link to the provider opens its page over Voice', async t => {
  const settings = await open(t, 'live-provider');
  assert.equal(settings.title(), zh('liveProvider'));
  await settings.back();
  assert.equal(settings.title(), zh('voice'));
  assert.deepEqual(settings.all('sheet'), []);
});
