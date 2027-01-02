import test from 'node:test';
import assert from 'node:assert/strict';
import {act, createElement} from 'react';
import {installHeadlessDocument} from '../testing/headlessDocument.mjs';
import {replaceModules} from '../testing/replaceModules.mjs';
import {settingsTextFor} from '../i18n/settings.ts';
import {accountTextFor} from '../i18n/accounts.ts';
import {acceptsRuntimeQuote, agyRuntimeView, runtimeDownload, runtimeEntry} from './model.ts';
import {runtimeErrorKeys, runtimeUpdateView} from './runtimeUpdates.ts';

// Run the actual pages and gateway read queues. Only the UI primitives and device are doubles.
const document = installHeadlessDocument();
const host = {createElement};
globalThis[Symbol.for('taku.settings.agy-test')] = host;
const moduleUrl = source => 'data:text/javascript,' + encodeURIComponent(`
  const host = globalThis[Symbol.for('taku.settings.agy-test')], box = ({children}) => children, none = () => null;
  const row = props => {host.rows.set(props.label, props); return null;};
  ${source}
`);
await replaceModules(import.meta.url, [
  ['react-native', moduleUrl(`
    export const Linking = {openURL: async url => host.opened.push(url)};
    export const AppState = {currentState:'active', addEventListener: () => ({remove: none})};
  `)],
  ['expo-clipboard', moduleUrl('export const setStringAsync = () => {throw new Error("unexpected clipboard write");};')],
  ['../native/agent', moduleUrl('export const holdSecureScreen = () => {host.secure = true; return () => {host.secure = false;};};')],
  ['../native/cardImageFetch', moduleUrl('export const readCardImageFetch = () => false, saveCardImageFetch = none;')],
  ['../design-system', moduleUrl('export const ListRow = row, ListGroup = box, SkeletonRow = none, TextField = none;')],
  ['./AccountSettings', moduleUrl('export const ChatGptAccount = none, AudioKeys = none, OpenRouterKeys = none, ProfileName = none;')],
  ['./TakuCreditsAccount', moduleUrl('export const TakuCreditsAccount = none;')],
  ['./SignInMarks', moduleUrl('export const GoogleMark = none;')],
  ['./signIn', moduleUrl(`
    export const StepButton = row, StepLink = row, CodeTile = none, useCopy = none;
    export const SignInStep = ({line, children, refresh}) => {host.line = line; if(refresh) row(refresh); return children;};
    export const StepLinks = ({left, right}) => host.createElement('div', null, left, right);
  `)],
  ['./kit', moduleUrl(`
    export const Page = box, Note = box, NotedGroup = box, SelectSheet = ({visible, options}) => {if (visible) host.options = options; return null;}, DialogField = none, SecretDialog = none, HIDDEN_KEY = '';
    export const useSettings = () => host.context, useOverlay = () => ({present: node => {host.dialog = node.props;}});
    export const failureText = (code, t) => t(host.errors[code] ?? 'updateFailed');
    export const confirm = (overlay,t,props) => {host.dialog = props;};
    export const useOperation = () => ({mounted:{current:true}, run: async action => {
      try {await action();} catch(error) {host.failure = error.message;}
    }});
  `)],
]);
const {createRoot} = await import('react-dom/client');
const {AccountPage} = await import('./pages/AccountPage.tsx');
const {AgentPage} = await import('./pages/AgentPage.tsx');
const {RuntimePage} = await import('./pages/RuntimePage.tsx');
const {ModelPage} = await import('./pages/ModelPage.tsx');
const t = settingsTextFor('en'), a = accountTextFor('en');
const account = {configured: true, directModel: 'second', models: ['first','second'], subscription: {phase: 'connected', connected: true}};
const runtime = {id: 'agy', builtIn: true, installed: true, version: '1.2.3', account};
const idle = {subscription: {phase: 'idle', connected: false}};

async function mount(context, page, initial = runtime) {
  const root = createRoot(document.createElement('div'));
  context.after(() => act(async () => root.unmount()));
  const state = {runtime: initial, active: page === ModelPage || page === AccountPage ? 'agy' : 'codex', calls: [], back: 0};
  const call = async (method, params) => {
    state.calls.push([method, params]);
    if (method === 'runtime/list') return {active: state.active, runtimes: [state.runtime]};
    if (method === 'runtime/read') return state.runtime;
    if (method === 'runtime/select') {state.active = params.id; return;}
    return state.request(method, params);
  };
  Object.assign(host, {opened: [], dialog: null, options: null, line: null, rows: new Map(), errors: runtimeErrorKeys, failure: null, secure: false,
    context: {t, accountText: a, call, system: {apps: [], bindings: {}, groups: [], models: []}, focused: true, refreshSystem() {}, back: () => state.back++, push: value => {state.page = value;},
      toast: message => {state.toast = message;}}});
  await act(async () => root.render(createElement(page, {params:{id:'agy'}})));
  return state;
}
const press = label => act(async () => host.rows.get(label).onPress());

test('Account keeps the standalone host and Gemini in Codex separate without polling the legacy provider', async context => {
  const state = await mount(context, AccountPage);
  assert.equal(host.rows.get('agy').note, '1.2.3');
  assert.equal(host.rows.get('agy').status.label, t('runtimeSignedIn'));
  await press('agy');
  assert.deepEqual(state.page, {name:'runtime', params:{id:'agy'}});
  await press(t('rtAgyLegacy'));
  assert.deepEqual(state.page, {name:'gemini'});
  assert.deepEqual(state.calls.map(([action]) => action), ['runtime/list']);
});

for (const initial of [{...runtime,account:idle}, {...runtime,installed:false,download:{state:'available',
  remainingBytes:250, totalBytes:500, downloadedBytes:250, costConfirmed:true}}]) {
  test(`the picker opens setup for ${initial.installed ? 'disconnected' : 'missing'} agy without switching`, async context => {
    const state = await mount(context, AgentPage, initial);
    await press(t('agentRuntime'));
    await act(async () => host.options.find(row => row.key === 'agy').onSelect());
    assert.deepEqual(state.page, {name:'runtime', params:{id:'agy',from:'agent'}});
    assert.equal(state.active, 'codex');
    assert.equal(host.dialog, null);
  });
}

test('standalone agy handles a Google challenge in a native field and waits for explicit selection', async context => {
  const state = await mount(context, RuntimePage, {...runtime, account: idle});
  const url = 'https://accounts.google.com/';
  let started = false;
  state.request = method => {
    assert.equal(method, 'runtime/account/login');
    const waiting = {subscription: {phase: 'pending'}};
    state.runtime = {...runtime, account: waiting};
    if (!started) {
      started = true;
      return {subscription: {phase: 'starting'}};
    }
    return {subscription: {...waiting.subscription, url}};
  };
  assert.equal(host.rows.has(t('apiKey')), false);
  assert.equal(host.rows.get(t('rtVersion')).value, runtime.version);
  await press(a('agySignIn'));
  assert.deepEqual(host.opened, [url]);
  assert.equal(host.secure, true);
  await press(a('agyEnterCode'));
  await act(async () => host.dialog.onSubmit({submit: (method, params) => {
    assert.equal(method, 'runtime/account/auth');
    assert.deepEqual(params, {id: 'agy'});
    state.runtime = runtime;
    return account;
  }}));
  assert.equal(host.secure, false);
  assert.equal(state.active, 'codex');
  await press(t('rtUse', {name:'agy'}));
  assert.equal(state.active, 'codex');
  await act(async () => host.dialog.onConfirm());
  assert.equal(state.active, 'agy');
  assert.equal(state.back, 1);
  assert.equal(host.failure, null);
});

const quota = plans => ({...runtime, account:{subscription:{phase:'plan_required', operation:'login', plans}}});

test('only existing quota option numbers are offered, and the user explicitly chooses one', async context => {
  const offered = quota([1, 1, 99, -1, 0, 1.5, 100, null, '2', {id:3}, '4:purchase']);
  const state = await mount(context, RuntimePage, offered);
  assert.equal(host.secure, true);
  assert.equal(host.line, t('rtAgyPlanPrompt'));
  assert.equal(runtimeEntry(offered, false, t).poll, true);
  assert.deepEqual([...host.rows.keys()], [t('rtVersion'), 'Use Antigravity quota (option 1)',
    'Use Antigravity quota (option 99)', t('cancel')]);
  assert.deepEqual(state.calls.map(([method]) => method), ['runtime/list']);
  state.request = (method, params) => {
    assert.equal(method, 'runtime/account/login');
    assert.deepEqual(params, {id:'agy', methodId:'plan:99'});
    const verifying = {subscription:{phase:'verifying', operation:'login'}};
    state.runtime = {...runtime,account:verifying};
    return verifying;
  };
  await press(t('rtAgyPlanOption', {n:99}));
  assert.equal(host.line, a('agyVerifying'));
  assert.equal(host.secure, true);
  assert.equal(state.active, 'codex');
  assert.deepEqual(host.opened, []);
  assert.equal(host.failure, null);
});

for (const plans of [[1], [], ['1', 0, -1, 100], undefined]) {
  test(`quota choices ${JSON.stringify(plans)} never pick a plan on their own and allow cancellation`, async context => {
    const state = await mount(context, RuntimePage, quota(plans));
    const single = plans?.length === 1;
    assert.equal(host.line, t(single ? 'rtAgyPlanPrompt' : 'rtAgyPlanUnsupported'));
    assert.equal(host.secure, true);
    assert.equal(host.rows.size, single ? 3 : 2);
    assert.deepEqual(state.calls.map(([method]) => method), ['runtime/list']);
    state.request = (method, params) => {
      assert.equal(method, 'runtime/account/cancel');
      assert.deepEqual(params, {id:'agy'});
      state.runtime = {...runtime,account:idle};
      return idle;
    };
    await press(t('cancel'));
    assert.equal(host.secure, false);
    assert.equal(state.active, 'codex');
    assert.deepEqual(host.opened, []);
    assert.equal(host.failure, null);
  });
}

test('an unsupported quota never shows the raw prompt and lets the user retry', async context => {
  const account = {subscription:{phase:'failed', error:'AGY_PLAN_UNSUPPORTED'}};
  await mount(context, RuntimePage, {...runtime,account});
  assert.equal(host.line, t('rtAgyPlanUnsupported'));
  assert.equal(host.rows.has(a('agySignIn')), true);
  assert.equal(host.secure, false);
});

test('agy refuses untrusted login URLs, allows cancellation and never switches during setup', async context => {
  const state = await mount(context, RuntimePage, {...runtime, account: idle});
  state.request = method => {
    const pending = {subscription: {phase:'pending', url:'https://accounts.google.com@invalid.test/'}};
    const reply = method === 'runtime/account/login' ? pending : idle;
    state.runtime = {...runtime, account: reply};
    return reply;
  };
  await press(a('agySignIn'));
  assert.equal(state.toast, a('pageUnavailable'));
  assert.deepEqual(host.opened, []);
  await press(t('cancel'));
  assert.ok(state.calls.some(([action]) => action === 'runtime/account/cancel'));
  assert.equal(state.active, 'codex');
});

test('a changed account or model invalidates the pending switch confirmation', async context => {
  const state = await mount(context, RuntimePage);
  await press(t('rtUse', {name:'agy'}));
  state.runtime = {...runtime, account: {...account, directModel: 'first'}};
  await act(async () => host.dialog.onConfirm());
  assert.equal(host.failure, 'AGY_MODEL_UNAVAILABLE');
  assert.equal(state.active, 'codex');
});

test('Model shows the active agy catalog and does not consult the legacy Gemini, Codex or Magpie paths', async context => {
  const state = await mount(context, ModelPage);
  assert.deepEqual([...host.rows.keys()], account.models);
  assert.equal(host.rows.get('second').selected, true);
  state.request = (action, params) => {
    assert.equal(action, 'runtime/account/save');
    assert.deepEqual(params, {id:'agy', connectionMode:'direct', authKind:'subscription', directModel:'first'});
    state.runtime = {...runtime,account:{...account, directModel:'first'}};
  };
  await press('first');
  assert.equal(host.rows.get('first').selected, true);
  assert.equal(host.rows.get('second').selected, false);
  assert.deepEqual(state.calls.map(([action]) => action), ['runtime/list','runtime/account/save','runtime/list']);
});

test('Pause preserves the download, Resume rechecks the quote, Cancel explicitly discards it', async context => {
  const download = {state:'downloading', totalBytes:500, downloadedBytes:250, remainingBytes:250, costConfirmed:true, busy:true};
  const state = await mount(context, RuntimePage, {...runtime, installed:false, download});
  const actions = [];
  state.request = (method, params) => {
    assert.deepEqual(params, {id:'agy'});
    actions.push(method);
    const pause = method === 'runtime/install/cancel';
    state.runtime = {...state.runtime, download: pause ? {...download, state:'paused', busy:false} : download};
  };
  await press(t('rtPause'));
  await press(t('rtResume'));
  assert.equal(host.dialog.message, t('rtCost', {size:'250 bytes'}));
  assert.deepEqual(actions, ['runtime/install/cancel']);
  await act(async () => host.dialog.onConfirm());
  assert.ok(state.calls.some(([method]) => method === 'runtime/read'));
  await press(t('rtCancelDownload'));
  assert.deepEqual(actions, ['runtime/install/cancel', 'runtime/install']);
  await act(async () => host.dialog.onConfirm());
  assert.deepEqual(actions, ['runtime/install/cancel', 'runtime/install', 'runtime/cancelDownload']);
  assert.equal(state.active, 'codex');
  assert.equal(host.failure, null);
});

test('expired login supports a refresh without opening a challenge and sign out waits for the host', async context => {
  const failed = {subscription: {phase:'failed', error:'AGY_LOGIN_TIMEOUT'}};
  const state = await mount(context, RuntimePage, {...runtime,account:failed});
  assert.equal(host.line, t('rtAgyTimeout'));
  state.request = (method, params) => {
    if (method === 'runtime/account/login') {
      assert.deepEqual(params, {id:'agy', methodId:'refresh'});
      state.runtime = runtime;
      return account;
    }
    assert.equal(method, 'runtime/account/clear');
    const logout = {subscription: {phase:'verifying', operation:'logout'}};
    state.runtime = {...runtime,account:logout};
    return logout;
  };
  await press(t('refreshStatus'));
  assert.deepEqual(host.opened, []);
  await press(t('signOut'));
  await act(async () => host.dialog.onConfirm());
  assert.equal(host.line, t('rtAgySigningOut'));
  assert.equal(state.toast, undefined);
  assert.equal(host.failure, null);
});

test('selecting an installed agy in Agent still confirms the model before switching', async context => {
  const state = await mount(context, AgentPage);
  await press(t('agentRuntime'));
  await act(async () => host.options.find(row => row.key === 'agy').onSelect());
  assert.equal(state.active, 'codex');
  assert.equal(host.dialog.message, t('rtAgyChange', {model:'second'}));
  await act(async () => host.dialog.onConfirm());
  assert.equal(state.active, 'agy');
  assert.equal(host.failure, null);
});

test('the update quote is distinct from transferred bytes and reused installation files', () => {
  const offer = {...runtime, update:{state:'available',version:'2.0',quote:'a'.repeat(64),totalBytes:2_100_005},
    download:{state:'installed',transferredBytes:8_000,updateTransferredBytes:700,downloadedBytes:9_000}};
  const view = runtimeUpdateView(offer, t);
  assert.match(view.confirmation, /2,100,005 bytes/);
  assert.match(view.confirmation, /Wi-Fi/);
  assert.match(view.note, /Update transferred 700 bytes/);
  assert.doesNotMatch(view.note, /8,000|9,000/);
});

test('agy offers only an authenticated available model and never falls back to Codex', () => {
  const stale = {...runtime,account:{...account,models:['first']}};
  assert.equal(agyRuntimeView(stale).selected, undefined);
  const failed = {...runtime,account:{...account,subscription:{phase:'failed',connected:true,error:'AGY_MODEL_FORBIDDEN'}}};
  assert.equal(agyRuntimeView(failed).connected, true);
  assert.equal(agyRuntimeView(failed).ready, false);
  assert.equal(runtimeEntry(failed, false, t).target, 'runtime');
  assert.equal(runtimeEntry(stale, false, t).target, 'runtime');
  assert.equal(runtimeEntry(runtime, false, t).target, 'select');
  assert.deepEqual(agyRuntimeView({...runtime,account:{...account, ...idle}}).models, []);
  const transfer = {...runtime, installed:false, download:{state:'paused', totalBytes:500, downloadedBytes:250, remainingBytes:250, costConfirmed:true}};
  assert.equal(runtimeDownload(transfer, true, t).fallback, false);
  assert.equal(runtimeDownload(transfer, false, t).cancel, true);
  assert.equal(acceptsRuntimeQuote(transfer, {...transfer, version:'2.0'}, t), false);
  for (const key of Object.keys(runtimeErrorKeys).filter(key => key.startsWith('AGY_'))) {
    const text = runtimeErrorKeys[key];
    assert.notEqual(t(text), settingsTextFor('zh')(text));
  }
});
