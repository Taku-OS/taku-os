import test from 'node:test';
import assert from 'node:assert/strict';
import {accountTextFor} from '../i18n/accounts.ts';
import {replaceModules} from '../testing/replaceModules.mjs';

// ChatGptAccount runs with hooks kept by call order and plain elements for everything it renders.
const runtime = {hooks: [], index: 0, effects: [], dirty: false, call: null, t: null, opened: async () => {}};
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
  ['../design-system', moduleUrl(`${names(['ListGroup', 'ListRow', 'SkeletonRow', 'TextField'])} export const space = {};`)],
  ['../native/agent', moduleUrl('export const holdSecureScreen = () => () => {};')],
  ['./SignInMarks', moduleUrl(names(['GoogleMark']))],
  ['./signIn', moduleUrl(`${names(['CodeTile', 'ErrorLine', 'SignInStep', 'StepButton', 'StepLink', 'StepLinks'])} export const useCopy = () => () => {};`)],
  ['./kit', moduleUrl(`
    ${names(['DialogField', 'HIDDEN_KEY', 'InlineDialog', 'Note', 'SavedKeyDialog', 'SecretDialog'])}
    const settings = {accountText: (...words) => runtime.t(...words), t: key => key, call: (...request) => runtime.call(...request)};
    export const useSettings = () => settings, useOverlay = () => ({});
  `)],
]);
const {ChatGptAccount} = await import('./AccountSettings.tsx');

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
      ['LOGIN_BLOCKED', account('failed', 'blocked'), 'phaseBlocked'],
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
  for (const failure of ['network', 'blocked', 'expired', 'unavailable', '']) {
    const phone = await open('en', account('failed', failure));
    t.after(phone.close);
    assert.equal(phone.lines().length, 1);
    words.add(phone.lines()[0]);
  }
  assert.equal(words.size, 5);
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
