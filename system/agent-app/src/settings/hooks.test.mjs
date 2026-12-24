import test from 'node:test';
import assert from 'node:assert/strict';
import {replaceModules} from '../testing/replaceModules.mjs';

// The hook runs with React's state and effects kept in one list; the read queue is the real one.
const host = {slots: [], index: 0, effects: [], call: null};
globalThis[Symbol.for('taku.settings.hooks-test')] = host;
const access = "const host = globalThis[Symbol.for('taku.settings.hooks-test')];";
const moduleUrl = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
await replaceModules(import.meta.url, [
  ['react', moduleUrl(`
    const slot = create => host.slots[host.index++] ??= create();
    const changed = (last, deps) => !last || deps.some((value, index) => !Object.is(value, last[index]));
    export const useState = value => { const state = slot(() => ({value})); return [state.value, next => { state.value = next; }]; };
    export const useRef = current => slot(() => ({current}));
    export const useMemo = (create, deps) => {
      const memo = slot(() => ({}));
      if (changed(memo.deps, deps)) Object.assign(memo, {value: create(), deps});
      return memo.value;
    };
    export const useCallback = (callback, deps) => useMemo(() => callback, deps);
    export const useEffect = (run, deps) => {
      const effect = slot(() => ({}));
      if (changed(effect.deps, deps)) host.effects.push(() => { effect.cleanup?.(); effect.cleanup = run(); });
      effect.deps = deps;
    };
  `), {overlay: true}],
  ['react-native', moduleUrl("export const AppState = {currentState: 'active', addEventListener: () => ({remove() {}})};")],
  ['./kit', moduleUrl('export const useSettings = () => ({call: host.call});')],
]);
const {useGatewayRead} = await import('./hooks.ts');

function useJevRead() {
  host.index = 0;
  const read = useGatewayRead('manageSystemAi', {operation: 'readJev'});
  for (const run of host.effects.splice(0)) run();
  return read;
}

test('a failed read keeps its error until an answer comes', async context => {
  const problem = Object.assign(new Error('KEY_NOT_SAVED'), {code: 'KEY_NOT_SAVED'});
  let answer = async () => { throw problem; };
  host.call = () => answer();
  context.after(() => { for (const slot of host.slots) slot.cleanup?.(); });

  assert.deepEqual([useJevRead().failed, useJevRead().error], [false, undefined]);
  await new Promise(setImmediate);
  const failed = useJevRead();
  assert.deepEqual([failed.value, failed.failed], [null, true]);
  assert.equal(failed.error, problem);

  answer = async () => ({enabled: true});
  await failed.read();
  const read = useJevRead();
  assert.deepEqual([read.value, read.failed, read.error], [{enabled: true}, false, undefined]);

  answer = async () => { throw problem; };
  await read.read();
  assert.deepEqual([useJevRead().value, useJevRead().error], [{enabled: true}, problem]);
  read.show({enabled: false});
  assert.deepEqual([useJevRead().value, useJevRead().failed], [{enabled: false}, false]);
});
