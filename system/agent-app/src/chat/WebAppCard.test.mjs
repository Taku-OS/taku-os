import test from 'node:test';
import assert from 'node:assert/strict';
import {setImmediate as nextTurn} from 'node:timers/promises';
import {replaceModules} from '../testing/replaceModules.mjs';

const runtime = {native: {}, opening: {current: false}};
globalThis[Symbol.for('taku.web-app-card.test')] = runtime;
const mock = source => `data:text/javascript,${encodeURIComponent(`const host = globalThis[Symbol.for('taku.web-app-card.test')];\n${source}`)}`;
await replaceModules(import.meta.url, [
  ['react', mock(`
    export const useRef = () => host.opening;
    export const useState = initial => [host.state ?? initial, next => { host.state = next; }];
    export const useEffect = callback => { host.cleanup ??= callback(); };
  `), {overlay: true}],
  ['react-native', mock("export const View = 'View', Pressable = 'Pressable', Text = 'Text', StyleSheet = {create: styles => styles, hairlineWidth: 1};")],
  ['expo', mock('export const requireOptionalNativeModule = () => host.native;')],
]);
const {WebAppCard} = await import('./WebAppCard.tsx');
const app = {project: 'notes-1', revision: 'a'.repeat(64)};
const render = () => WebAppCard({app, language: 'zh'});
function button(node) {
  if (!node?.props) return;
  if (node.props.testID === 'open-web-app') return node.props;
  return [node.props.children].flat().map(button).find(Boolean);
}

test('a web app button requires a verified revision, passes the version on every tap and prevents double launches', async () => {
  const calls = [];
  runtime.native.checkWebApp = async (...args) => { calls.push(['check', ...args]); return true; };
  runtime.native.openWebApp = async (...args) => { calls.push(['open', ...args]); return false; };
  assert.equal(render(), null);
  await nextTurn();
  const action = button(render());
  assert.equal(action.disabled, false);
  const first = action.onPress();
  assert.equal(button(render()).disabled, true);
  await action.onPress();
  await first;
  assert.deepEqual(calls, [['check', app.project, app.revision], ['open', app.project, app.revision]]);
  assert.equal(runtime.state, 'failed');
  assert.equal(button(render()).disabled, false);
  runtime.cleanup();
  runtime.cleanup = runtime.state = undefined;
  runtime.native.checkWebApp = async () => false;
  assert.equal(render(), null);
  await nextTurn();
  assert.equal(button(render()), undefined);
  assert.equal(runtime.state, 'unavailable');
});
