import test from 'node:test';
import assert from 'node:assert/strict';
import {createElement} from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {settingsTextFor} from '../i18n/settings.ts';
import {replaceModules} from '../testing/replaceModules.mjs';

// The page renders with real React; the design system records the props of every row instead of drawing it.
const drawn = {rows: [], reads: {}, failures: {}, reread: []};
globalThis[Symbol.for('taku.settings.developer-test')] = drawn;
const access = "const drawn = globalThis[Symbol.for('taku.settings.developer-test')];";
const moduleUrl = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
await replaceModules(import.meta.url, [
  ['react-native', moduleUrl(`
    const box = ({children}) => children ?? null;
    export const View = box, ScrollView = box, Pressable = box, KeyboardAvoidingView = box;
    export const BackHandler = {}, Platform = {OS: 'android'}, StyleSheet = {absoluteFill: {}};
    export const useWindowDimensions = () => ({width: 411, height: 914});
  `)],
  ['react-native-safe-area-context', moduleUrl('export const useSafeAreaInsets = () => ({top: 24, bottom: 24});')],
  ['../design-system', moduleUrl(`
    const box = ({children}) => children ?? null, nothing = () => null;
    export const ListGroup = box, SmoothSurface = box, TakuText = box;
    export const BottomSheet = ({visible, children}) => visible ? children : null;
    export const ListRow = props => { drawn.rows.push(props); return null; };
    export const Button = nothing, Header = nothing, Scrim = nothing, SkeletonRow = nothing, TakuIcon = nothing, TextField = nothing, Toast = nothing;
    export const blur = {}, radius = {}, overColor = () => '';
    export const size = {dialog: {}, field: {}, header: {height: 56}}, space = {};
    export const useTakuTheme = () => ({colors: {overlays: {}, fills: {}, labels: {}, backgrounds: {}}});
  `)],
  ['../chat/useImeBottom', moduleUrl('export const useKeyboardTop = () => null;')],
  ['../native/EdgeBlur', moduleUrl('export const EdgeBlur = ({children}) => children;')],
  ['../native/agent', moduleUrl('export const holdSecureScreen = () => () => {};')],
  ['../native/SecretField', moduleUrl("export const SavedKeyView = () => null, SecretField = () => null, newSecretFieldId = () => 'field';")],
  ['./hooks', moduleUrl(`export const useGatewayRead = (action, params) => {
    const name = params?.operation ?? action, error = drawn.failures[name];
    return {value: drawn.reads[name] ?? null, failed: !!error, error, read: async () => { drawn.reread.push(name); }};
  };`)],
]);
const {SettingsContext, failureText} = await import('./kit.tsx');
const {DeveloperPage} = await import('./pages/DeveloperPage.tsx');

const zh = settingsTextFor('zh');
const credits = {id: 'taku-credits/jev-latest', name: 'jev-latest', kind: 'decision', textInput: true};
const chosen = {bindings: {jev: 'group/route-jev'}, groups: [{id: 'route-jev', name: 'Jev route', members: [credits.id]}]};

/** Opens Developer with Jev as `readJev` reports it; `row` finds a row by its label. */
function open({jev, jevError, system = {}, call = async () => ({})}) {
  const toasts = [];
  Object.assign(drawn, {rows: [], reads: {readJev: jev}, failures: {readJev: jevError}, reread: []});
  renderToStaticMarkup(createElement(SettingsContext.Provider, {value: {
    t: zh, call, toast: (...toast) => toasts.push(toast), refreshSystem: () => {}, push: () => {}, route: () => {}, back: () => {},
    depth: 0, scrollMemory: new Map(), system: {bindings: {}, groups: [], models: [credits], ...system},
  }}, createElement(DeveloperPage)));
  return {toasts, row: key => drawn.rows.find(row => row.label === zh(key))};
}

test('the Jev model can be chosen while Jev is off; the test waits for a model and the switch', () => {
  const off = open({jev: {enabled: false, selected: '', models: [credits]}});
  assert.equal(off.row('enableJev').disabled, false);
  assert.equal(off.row('jevModel').disabled, false);
  assert.equal(off.row('jevModel').value, '未选择');
  assert.equal(off.row('testJev').disabled, true);

  assert.equal(open({jev: {enabled: true, selected: '', models: [credits]}}).row('testJev').disabled, true);
  assert.equal(open({jev: {enabled: false, selected: 'group/route-jev', models: []}, system: chosen}).row('testJev').disabled, true);
  const on = open({jev: {enabled: true, selected: 'group/route-jev', models: []}, system: chosen});
  assert.equal(on.row('testJev').disabled, false);
  assert.equal(on.row('jevModel').value, 'Jev 模型');
});

test('the Jev model stays closed until the configuration is read', () => {
  assert.equal(open({jev: null}).row('jevModel').disabled, true);
});

test('a configuration that cannot be read says why and can be read again', async () => {
  const jevError = Object.assign(new Error('MAGPIE_UNAVAILABLE'), {code: 'MAGPIE_UNAVAILABLE'});
  const page = open({jev: null, jevError});
  const retry = page.row('retry');
  assert.deepEqual([retry.note, retry.noteTone, retry.disabled], ['模型网关不可用，请稍后重试。', 'destructive', false]);
  assert.equal(page.row('enableJev'), undefined);
  retry.onPress();
  await new Promise(setImmediate);
  assert.deepEqual(drawn.reread, ['readJev']);

  // A later read that fails keeps the switch; a good one shows no retry.
  const jev = {enabled: true, selected: 'group/route-jev', models: []};
  const later = open({jev, jevError, system: chosen});
  assert.ok(later.row('enableJev') && later.row('retry'));
  assert.equal(open({jev, system: chosen}).row('retry'), undefined);
});

test('switching Jev on takes away the Undo of an earlier model choice', async () => {
  const page = open({jev: {enabled: false, selected: 'group/route-jev', models: []}, system: chosen});
  page.row('enableJev').onValueChange(true);
  await new Promise(setImmediate);
  // Settings shows one toast at a time, so this one, without an action, replaces the choice's.
  assert.deepEqual(page.toasts, [['已更新']]);
});

test('switching Jev on without a usable model says to choose one', async () => {
  const page = open({jev: {enabled: false, selected: '', models: []}, call: async (action, params) => {
    assert.deepEqual([action, params], ['manageSystemAi', {operation: 'setJev', enabled: true}]);
    throw Object.assign(new Error('JEV_MODEL_REQUIRED'), {code: 'JEV_MODEL_REQUIRED'});
  }});
  page.row('enableJev').onValueChange(true);
  await new Promise(setImmediate);
  assert.deepEqual(page.toasts, [['尚未选择可用的 Jev 决策模型，请打开“决策模型组”选择。', 'error']]);
});

test('every code the Jev rows can receive has its own message', () => {
  const said = code => failureText(Object.assign(new Error(code), {code}), zh);
  assert.equal(said('JEV_MODEL_UNAVAILABLE'), '所选的 Jev 决策模型已不可用，请打开“决策模型组”重新选择。');
  assert.equal(said('JEV_TEST_FAILED'), 'Jev 没有响应');
  assert.equal(said('JEV_DISABLED'), 'Jev 已关闭，请开启后重试。');
  assert.equal(said('MAGPIE_UNAVAILABLE'), '模型网关不可用，请稍后重试。');
  assert.equal(said('MODEL_UNAVAILABLE'), '此模型不可用或不支持该功能，请选择其他模型。');
  assert.equal(said('MODEL_NOT_FOUND'), said('MODEL_UNAVAILABLE'));
  assert.equal(said('KEY_NOT_SAVED'), '密钥未能保存，请重试。');
  assert.equal(said('SETTINGS_WRITE_FAILED'), '设置未能保存，请重试。');
  assert.equal(said('SETTINGS_CHANGED'), '设置已发生变化，请查看后重试。');
  for (const code of ['KEY_NOT_SAVED', 'SETTINGS_WRITE_FAILED', 'SETTINGS_CHANGED'])
    assert.notEqual(failureText(new Error(code), settingsTextFor('en')), settingsTextFor('en')('updateFailed'));
  assert.equal(said('RUNTIME_UNAVAILABLE'), '运行时不可用，请重试或选择其他运行时。');
});
