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

const catalog = {models: [credits]};
const unreachable = Object.assign(new Error('MAGPIE_UNAVAILABLE'), {code: 'MAGPIE_UNAVAILABLE'});
const settled = () => new Promise(setImmediate);

/**
 * Opens Developer with Jev's catalog as `readJev` answers or fails, and everything else as `readSystemAi` does.
 * `row` finds a row by its label; what the page shows of a write's reply is drawn again, as Settings does.
 */
function open({jev = null, jevError, system: read = {}, call = async (action, {enabled}) => ({enabled})}) {
  const toasts = [];
  let system = {jevEnabled: false, bindings: {}, groups: [], models: [credits], ...read};
  const draw = () => {
    drawn.rows = [];
    renderToStaticMarkup(createElement(SettingsContext.Provider, {value: {
      t: zh, call, toast: (...toast) => toasts.push(toast), refreshSystem: () => {}, push: () => {}, route: () => {}, back: () => {},
      showSystem: written => { system = {...system, ...written}; draw(); }, depth: 0, scrollMemory: new Map(), system,
    }}, createElement(DeveloperPage)));
  };
  Object.assign(drawn, {reads: {readJev: jev}, failures: {readJev: jevError}, reread: []});
  draw();
  return {toasts, draw, row: key => drawn.rows.find(row => row.label === zh(key))};
}

test('the Jev model can be chosen while Jev is off; the test waits for a model and the switch', () => {
  const off = open({jev: catalog});
  assert.equal(off.row('enableJev').disabled, false);
  assert.equal(off.row('jevModel').disabled, false);
  assert.equal(off.row('jevModel').value, '未选择');
  assert.equal(off.row('testJev').disabled, true);

  assert.equal(open({jev: catalog, system: {jevEnabled: true}}).row('testJev').disabled, true);
  assert.equal(open({jev: catalog, system: chosen}).row('testJev').disabled, true);
  const on = open({jev: catalog, system: {...chosen, jevEnabled: true}});
  assert.equal(on.row('testJev').disabled, false);
  assert.equal(on.row('jevModel').value, 'Jev 模型');
});

test('the Jev model stays closed until the configuration is read', () => {
  assert.equal(open({}).row('jevModel').disabled, true);
});

test('a configuration that cannot be read says why and can be read again', async () => {
  const page = open({jevError: unreachable});
  const retry = page.row('retry');
  assert.deepEqual([retry.note, retry.noteTone, retry.disabled], ['模型网关不可用，请稍后重试。', 'destructive', false]);
  retry.onPress();
  await settled();
  assert.deepEqual(drawn.reread, ['readJev']);
  assert.equal(open({jev: catalog, system: chosen}).row('retry'), undefined);
});

test('a Jev that is on shows as on and can be switched off when its catalog was never read', async () => {
  const calls = [];
  const page = open({jevError: unreachable, system: {...chosen, jevEnabled: true},
    call: async (action, params) => { calls.push([action, params]); return {enabled: params.enabled}; }});
  assert.deepEqual([page.row('enableJev').selected, page.row('enableJev').disabled], [true, false]);
  assert.ok(page.row('retry'));
  page.row('enableJev').onValueChange(false);
  await settled();
  assert.deepEqual(calls, [['manageSystemAi', {operation: 'setJev', enabled: false}]]);
  assert.equal(page.row('enableJev').selected, false);
  assert.deepEqual(page.toasts, [['已更新']]);
  // The same before the first read has ended.
  assert.deepEqual([open({system: {jevEnabled: true}}).row('enableJev').selected, open({system: {jevEnabled: true}}).row('enableJev').disabled], [true, false]);
});

test('Jev stays on, and can be switched off, when the catalog fails after switching it on', async () => {
  // The catalog's last good answer is from before, when Jev was off.
  const page = open({jev: {...catalog, enabled: false}, system: chosen});
  drawn.failures.readJev = unreachable;
  page.row('enableJev').onValueChange(true);
  await settled();
  assert.deepEqual(drawn.reread, ['readJev']);
  page.draw();
  assert.deepEqual([page.row('enableJev').selected, page.row('enableJev').disabled], [true, false]);
  assert.equal(page.row('testJev').disabled, false);
  assert.ok(page.row('retry'));
  page.row('enableJev').onValueChange(false);
  await settled();
  assert.equal(page.row('enableJev').selected, false);
});

test('switching Jev on takes away the Undo of an earlier model choice', async () => {
  const page = open({jev: catalog, system: chosen});
  page.row('enableJev').onValueChange(true);
  await settled();
  // Settings shows one toast at a time, so this one, without an action, replaces the choice's.
  assert.deepEqual(page.toasts, [['已更新']]);
});

test('switching Jev on without a usable model says to choose one', async () => {
  const page = open({jev: {models: []}, call: async (action, params) => {
    assert.deepEqual([action, params], ['manageSystemAi', {operation: 'setJev', enabled: true}]);
    throw Object.assign(new Error('JEV_MODEL_REQUIRED'), {code: 'JEV_MODEL_REQUIRED'});
  }});
  page.row('enableJev').onValueChange(true);
  await settled();
  assert.equal(page.row('enableJev').selected, false);
  assert.deepEqual(page.toasts, [['尚未选择可用的 Jev 决策模型，请打开“决策模型组”选择。', 'error']]);
});

test('every code the Jev rows can receive has its own message', () => {
  const said = code => failureText(Object.assign(new Error(code), {code}), zh);
  assert.equal(said('JEV_MODEL_UNAVAILABLE'), '所选的 Jev 决策模型已不可用，请打开“决策模型组”重新选择。');
  assert.equal(said('JEV_IMAGE_MODEL_REQUIRED'), '可用的 Jev 决策模型都不支持图片，请在 Magpie 中添加支持图片的模型后重试。');
  assert.equal(said('JEV_TEST_FAILED'), 'Jev 没有响应');
  assert.equal(said('JEV_DISABLED'), 'Jev 已关闭，请开启后重试。');
  assert.equal(said('MAGPIE_UNAVAILABLE'), '模型网关不可用，请稍后重试。');
  assert.equal(said('MODEL_UNAVAILABLE'), '此模型不可用或不支持该功能，请选择其他模型。');
  assert.equal(said('MODEL_NOT_FOUND'), said('MODEL_UNAVAILABLE'));
  assert.equal(said('KEY_NOT_SAVED'), '密钥未能保存，请重试。');
  assert.equal(said('SETTINGS_WRITE_FAILED'), '设置未能保存，请重试。');
  assert.equal(said('SETTINGS_CHANGED'), '设置已发生变化，请查看后重试。');
  for (const code of ['JEV_IMAGE_MODEL_REQUIRED', 'KEY_NOT_SAVED', 'SETTINGS_WRITE_FAILED', 'SETTINGS_CHANGED'])
    assert.notEqual(failureText(new Error(code), settingsTextFor('en')), settingsTextFor('en')('updateFailed'));
  assert.equal(said('RUNTIME_UNAVAILABLE'), '运行时不可用，请重试或选择其他运行时。');
});
