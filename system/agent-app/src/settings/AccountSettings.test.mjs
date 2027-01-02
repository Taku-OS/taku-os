import test from 'node:test';
import assert from 'node:assert/strict';
import {accountTextFor} from '../i18n/accounts.ts';
import {settingsTextFor} from '../i18n/settings.ts';
import {replaceModules} from '../testing/replaceModules.mjs';

// ChatGptAccount runs with hooks kept by call order and plain elements for everything it renders.
const runtime = {hooks: [], index: 0, effects: [], dirty: false, call: null, t: null, settingsText: key => key, opened: async () => {}};
globalThis[Symbol.for('taku.settings.account-test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.settings.account-test')];";
const moduleUrl = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
const names = list => list.map(name => `export const ${name} = '${name}';`).join('\n');
const jsxRuntime = moduleUrl(`
  export const Fragment = 'Fragment';
  export const jsx = (type, props) => ({type, props});
  export const jsxs = jsx, jsxDEV = jsx;
`);
await replaceModules(import.meta.url, [
  ['react', moduleUrl(`
    const hook = create => runtime.hooks[runtime.index++] ??= create();
    const changed = (last, deps) => !last || !deps || deps.some((value, index) => !Object.is(value, last[index]));
    export const useState = initial => {
      const state = hook(() => ({value: initial}));
      state.set ??= next => { if (!Object.is(next, state.value)) Object.assign(state, {value: next}), runtime.dirty = true; };
      return [state.value, state.set];
    };
    export const useRef = current => hook(() => ({current}));
    export const useCallback = (callback, deps) => {
      const memo = hook(() => ({}));
      if (changed(memo.deps, deps)) Object.assign(memo, {callback, deps});
      return memo.callback;
    };
    export const useEffect = (run, deps) => {
      const effect = hook(() => ({}));
      if (changed(effect.deps, deps)) runtime.effects.push(() => { effect.cleanup?.(); effect.cleanup = run(); });
      effect.deps = deps;
    };
    export default {};
  `)],
  ['react/jsx-runtime', jsxRuntime], ['react/jsx-dev-runtime', jsxRuntime],
  ['react-native', moduleUrl(`
    export const View = 'View';
    export const AppState = {currentState: 'active', addEventListener: () => ({remove: () => {}})};
    export const Linking = {openURL: url => runtime.opened(url)};
  `)],
  ['../design-system', moduleUrl(`${names(['Button', 'ListGroup', 'ListRow', 'SkeletonRow', 'TextField'])} export const space = {};`)],
  ['../native/agent', moduleUrl('export const holdSecureScreen = () => () => {};')],
  ['./SignInMarks', moduleUrl(names(['GoogleMark']))],
  ['./signIn', moduleUrl(`${names(['CodeTile', 'ErrorLine', 'SignInStep', 'StepButton', 'StepLink', 'StepLinks'])} export const useCopy = () => () => {};`)],
  ['./kit', moduleUrl(`
    ${names(['DialogField', 'HIDDEN_KEY', 'InlineDialog', 'Note', 'SavedKeyDialog', 'SecretDialog'])}
    export const confirm = (_overlay, _t, options) => { runtime.dialog = {type: 'confirm', props: options}; };
    export const failureText = () => 'updateFailed';
    const settings = {accountText: (...words) => runtime.t(...words), t: (...words) => runtime.settingsText(...words), call: (...request) => runtime.call(...request),
      toast: () => {}, device: {audio: request => runtime.audio(request), audioKey: (...request) => runtime.audioKey(...request)}};
    const overlay = {present: dialog => { runtime.dialog = dialog; }, dismiss: () => { runtime.dialog = null; }};
    export const useSettings = () => settings, useOverlay = () => overlay;
  `)],
]);
const {AudioKeys, ChatGptAccount} = await import('./AccountSettings.tsx');

const account = (phase, failure = '', more = {}) => ({connected: false, phase, kind: '', plan: '', failure, code: '', url: '', ...more});
const nodes = node => Array.isArray(node) ? node.flatMap(nodes)
  : node && typeof node === 'object' ? [node, ...nodes(node.props.children)] : [];

/** The account page over a gateway whose `accounts/read` answers [phone.status]; actions run [phone.act]. */
async function open(language, status) {
  const phone = {status, act: null, tree: null};
  Object.assign(runtime, {hooks: [], dirty: false, opened: async () => {}, t: accountTextFor(language),
    call: async (action, params) => action === 'accounts/read' ? phone.status : phone.act(action, params)});
  phone.settle = async () => {
    do {
      Object.assign(runtime, {dirty: false, index: 0, effects: []});
      phone.tree = ChatGptAccount({});
      for (const effect of runtime.effects) effect();
      await new Promise(resolve => setImmediate(resolve));
    } while (runtime.dirty);
  };
  phone.press = async key => {
    nodes(phone.tree).find(node => node.type === 'StepButton' && node.props.label === runtime.t(key)).props.onPress();
    await phone.settle();
  };
  /** Every reason on screen: the step's line, and any error line that has text. */
  phone.lines = () => nodes(phone.tree).flatMap(node => node.type === 'SignInStep' ? [node.props.line]
    : node.type === 'ErrorLine' && node.props.text ? [node.props.text] : []);
  phone.close = () => { for (const hook of runtime.hooks) hook.cleanup?.(); };
  await phone.settle();
  return phone;
}

/** Signing in is refused with [code] and leaves the account as [after]. */
const refusing = (phone, code, after = phone.status) => {
  phone.act = async () => { phone.status = after; throw new Error(code); };
};

for (const language of ['en', 'zh']) {
  test(`a refused sign-in shows its own reason, once, at once (${language})`, async t => {
    const phone = await open(language, account('disconnected'));
    t.after(phone.close);
    assert.deepEqual(phone.lines(), [runtime.t('signInPrompt')]);
    for (const [code, after, reason] of [
      ['LOGIN_UNREACHABLE', account('failed', 'network'), 'phaseUnreachable'],
      ['LOGIN_UNAVAILABLE', account('failed', 'unavailable'), 'phaseUnavailable'],
      ['TASK_RUNNING', account('failed', 'unavailable'), 'errorLoginTaskRunning'],
      ['TASK_RUNNING', account('disconnected'), 'errorLoginTaskRunning'],
      ['RUNTIME_UNAVAILABLE', account('failed', 'network'), 'phaseUnreachable'],
      ['RUNTIME_UNAVAILABLE', account('disconnected'), 'errorGeneric'],
    ]) {
      refusing(phone, code, after);
      await phone.press('otherDevice');
      assert.deepEqual(phone.lines(), [runtime.t(reason)], `${code} with ${after.phase}/${after.failure}`);
    }
  });
}

test('each way a started sign-in ends has its own words', async t => {
  const words = new Set();
  for (const failure of ['network', 'expired', 'unavailable', '']) {
    const phone = await open('en', account('failed', failure));
    t.after(phone.close);
    assert.equal(phone.lines().length, 1);
    words.add(phone.lines()[0]);
  }
  assert.equal(words.size, 4);
});

test('a problem met in one state is not kept beside the next one', async t => {
  const phone = await open('en', account('disconnected'));
  t.after(phone.close);
  runtime.opened = async () => { throw new Error('no browser'); };
  const pending = account('pending', '', {url: 'https://auth.openai.com/oauth/authorize'});
  phone.act = async () => phone.status = pending;
  await phone.press('chatGptContinue');
  assert.deepEqual(phone.lines(), [runtime.t('phasePending'), runtime.t('browserRequired')]);
  // The sign-in then runs out; the next poll reads it.
  phone.status = account('failed', 'expired');
  await new Promise(resolve => setTimeout(resolve, 1100));
  await phone.settle();
  assert.deepEqual(phone.lines(), [runtime.t('phaseExpired')]);
});

/** Account › Voice over Taku Audio's settings, which answer every request with [live] merged over a phone without keys. */
async function openKeys(t, preferred, {fal, ...live} = {}) {
  const none = {configured: false, masked: null, error: null};
  const phone = {requests: [], refusal: null, live: {gemini: none, moss: none, qwen: {...none, workspace: null},
    local: {configured: false, endpoint: null, model: null, key: none}, ...live}};
  const answer = async request => {
    phone.requests.push(request);
    const code = typeof phone.refusal === 'function' ? phone.refusal(request) : phone.refusal;
    if (code) throw Object.assign(new Error('refused'), {code});
    return {fal: fal ?? none, live: phone.live};
  };
  Object.assign(runtime, {hooks: [], dirty: false, dialog: null, audio: answer,
    audioKey: (fieldId, action, fields) => answer({fieldId, action, ...fields})});
  /** Renders [component] with its own hooks, as far as it settles. */
  const mount = (component, props) => {
    const view = {hooks: [], tree: null};
    view.settle = async () => {
      do {
        Object.assign(runtime, {hooks: view.hooks, dirty: false, index: 0, effects: []});
        view.tree = component(props);
        for (const effect of runtime.effects) effect();
        await new Promise(resolve => setImmediate(resolve));
      } while (runtime.dirty);
      return view;
    };
    view.find = label => nodes(view.tree).find(node => node.props.label === label);
    return view.settle();
  };
  const page = await mount(AudioKeys, {preferred});
  phone.requests.length = 0;
  phone.rows = () => nodes(page.tree).filter(node => node.type === 'ListRow').map(node => node.props.label);
  phone.row = label => page.find(label).props;
  phone.settle = page.settle;
  phone.dialog = label => { page.find(label).props.onPress(); return mount(runtime.dialog.type, runtime.dialog.props); };
  t.after(() => { for (const hook of page.hooks) hook.cleanup?.(); });
  return phone;
}

test('the Qwen key goes with its workspace, and only when one was typed', async t => {
  const phone = await openKeys(t, 'qwen');
  assert.equal(phone.rows()[0], 'qwenKey');
  const dialog = await phone.dialog('qwenKey');
  await dialog.tree.props.onSubmit(null, 'field-1');
  nodes(dialog.tree.props.footer).find(node => node.type === 'TextField').props.onChangeText(' ws-1 ');
  await dialog.settle();
  await dialog.tree.props.onSubmit(null, 'field-1');
  assert.deepEqual(phone.requests, [{fieldId: 'field-1', action: 'saveQwenKey'}, {fieldId: 'field-1', action: 'saveQwenKey', workspace: 'ws-1'}]);
  assert.equal(dialog.tree.props.errorText(Object.assign(new Error(), {code: 'INVALID_ARGUMENT'})), 'qwenKeyInvalid');
  const other = await phone.dialog('mossKey');
  assert.equal(other.tree.props.footer, null);
});

test('a model server is saved, shown and deleted, and only a saved one takes a key', async t => {
  const phone = await openKeys(t, 'local');
  assert.equal(phone.rows()[0], 'localServer');
  assert.equal(phone.rows().includes('localServerKey'), false);
  const dialog = await phone.dialog('localServer');
  assert.equal(dialog.find('deleteKey'), undefined);
  dialog.find('localServerAddress').props.onChangeText(' https://studio.lan/v1 ');
  dialog.find('localServerModel').props.onChangeText('m');
  await dialog.settle();
  phone.refusal = 'INVALID_ARGUMENT';
  dialog.tree.props.onConfirm();
  await dialog.settle(); await dialog.settle();
  assert.equal(dialog.find('localServerModel').props.error, 'localServerInvalid');
  phone.refusal = null;
  phone.live = {...phone.live, local: {configured: true, endpoint: 'https://studio.lan/v1', model: 'm', key: {configured: true, masked: '•••• 1234', error: null}}};
  dialog.tree.props.onConfirm();
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(phone.requests.at(-1), {action: 'saveLocalEndpoint', endpoint: 'https://studio.lan/v1', model: 'm'});
  assert.equal(runtime.dialog, null);
  await phone.settle();
  assert.deepEqual(phone.rows().slice(0, 2), ['localServer', 'localServerKey']);
  assert.equal(phone.row('localServer').note, 'https://studio.lan/v1');
  phone.row('localServerKey').onPress();
  assert.deepEqual(runtime.dialog.props.source, {provider: 'local', masked: '•••• 1234'});
  runtime.dialog.props.onDelete();
  assert.deepEqual(phone.requests.at(-1), {action: 'removeLocalKey'});
  const edit = await phone.dialog('localServer');
  edit.find('deleteKey').props.onPress();
  runtime.dialog.props.onConfirm();
  assert.deepEqual(phone.requests.at(-1), {action: 'removeLocalEndpoint'});
});

test('a model server key is saved for the address the user saw', async t => {
  const none = {configured: false, masked: null, error: null};
  const server = endpoint => ({configured: true, endpoint, model: 'm', key: none});
  const phone = await openKeys(t, 'local', {local: server('https://studio.lan/v1')});
  const dialog = await phone.dialog('localServerKey');
  // The address changes elsewhere while the key is being typed.
  phone.live = {...phone.live, local: server('https://studio.lan/v2')};
  phone.refusal = request => request.action === 'saveLocalKey' ? 'SERVER_CHANGED' : null;
  await assert.rejects(dialog.tree.props.onSubmit(null, 'field-1'), {code: 'SERVER_CHANGED'});
  assert.deepEqual(phone.requests, [{fieldId: 'field-1', action: 'saveLocalKey', expectedEndpoint: 'https://studio.lan/v1'}, {action: 'read'}]);
  assert.equal(dialog.tree.props.errorText(Object.assign(new Error(), {code: 'SERVER_CHANGED'})), 'localServerChanged');
  await phone.settle();
  assert.equal(phone.row('localServer').note, 'https://studio.lan/v2');
  phone.refusal = null;
  const again = await phone.dialog('localServerKey');
  await again.tree.props.onSubmit(null, 'field-2');
  assert.deepEqual(phone.requests.at(-1), {fieldId: 'field-2', action: 'saveLocalKey', expectedEndpoint: 'https://studio.lan/v2'});
});

for (const [language, titles] of [
  ['en', [['fal', 'fal key', 'Delete fal key?'], ['Gemini API', 'Gemini API key', 'Delete Gemini API key?'], ['MOSS', 'MOSS key', 'Delete MOSS key?'],
    ['Qwen', 'Qwen key', 'Delete Qwen key?'], ['Model server key', 'Model server key', 'Delete model server key?']]],
  ['zh', [['fal', 'fal 密钥', '删除 fal 密钥？'], ['Gemini API', 'Gemini API 密钥', '删除 Gemini API 密钥？'], ['MOSS', 'MOSS 密钥', '删除 MOSS 密钥？'],
    ['Qwen', 'Qwen 密钥', '删除 Qwen 密钥？'], ['模型服务器密钥', '模型服务器密钥', '删除模型服务器密钥？']]],
]) {
  test(`the dialogs of a voice key say "key" once (${language})`, async t => {
    const plain = runtime.settingsText;
    runtime.settingsText = settingsTextFor(language);
    t.after(() => { runtime.settingsText = plain; });
    const local = {configured: true, endpoint: 'https://studio.lan/v1', model: 'm'};
    const none = {configured: false, masked: null, error: null}, saved = {configured: true, masked: '•••• 1234', error: null};
    const empty = await openKeys(t, undefined, {local: {...local, key: none}});
    for (const [row, add] of titles) assert.equal((await empty.dialog(row)).tree.props.title, add);
    const full = await openKeys(t, undefined, {fal: saved, gemini: saved, moss: saved, qwen: {...saved, workspace: null}, local: {...local, key: saved}});
    for (const [row, , remove] of titles) {
      full.row(row).onPress();
      assert.equal(runtime.dialog.props.title, remove);
    }
  });
}
