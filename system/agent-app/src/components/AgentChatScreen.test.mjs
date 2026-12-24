import test from 'node:test';
import assert from 'node:assert/strict';
import {createElement} from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {replaceModules} from '../testing/replaceModules.mjs';

const mock = source => `data:text/javascript,${encodeURIComponent(source)}`;
await replaceModules(import.meta.url, [
  // react-native-web has no ToastAndroid, and the screen's named import of it must still link.
  ['react-native', mock(`export * from ${JSON.stringify(import.meta.resolve('react-native-web'))};
    export const ToastAndroid = {SHORT: 0, show() {}};`)],
  ['react-native-svg', mock(`const none = () => null; export default none;
    export {none as Circle, none as Defs, none as G, none as Line, none as LinearGradient, none as Path, none as Rect, none as Stop, none as SvgXml};`)],
  ['react-native-safe-area-context', mock(`export const useSafeAreaInsets = () => ({top: 0, bottom: 0, left: 0, right: 0});`)],
  ['expo', mock(`export const requireOptionalNativeModule = () => null, requireNativeView = () => () => null;`)],
  ['expo-clipboard', mock(`export const setStringAsync = async () => true;`)],
  ['expo-haptics', mock(`export const selectionAsync = async () => {};`)],
  ['expo-localization', mock(`export const useLocales = () => [{languageCode: 'en'}];`)],
  ['expo-router', mock(`export const useRouter = () => ({push() {}}), useFocusEffect = () => {};`)],
  ['expo-status-bar', mock(`export const StatusBar = () => null;`)],
  ['@react-native-async-storage/async-storage', mock(`export default {getItem: async () => null, setItem: async () => {}, removeItem: async () => {}};`)],
]);
const {AgentChatScreen} = await import('./AgentChatScreen.tsx');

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
