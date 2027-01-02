import test from 'node:test';
import assert from 'node:assert/strict';
import React, {act, createElement} from 'react';
import {installHeadlessDocument} from '../testing/headlessDocument.mjs';
import {replaceModules} from '../testing/replaceModules.mjs';
import {createFixtureEventBus, FIXTURE_MAIN_THREAD, FIXTURE_NOW} from '../model/proactiveEventsFixture.ts';

const document = installHeadlessDocument();
/** What the last render drew: every text with the number of lines it is cut to, and the buttons by label. */
const drawn = {React, texts: new Map(), buttons: new Map()};
globalThis[Symbol.for('taku.proactive-events-screen.test')] = drawn;
const mock = source => `data:text/javascript,${encodeURIComponent(`const drawn = globalThis[Symbol.for('taku.proactive-events-screen.test')], {React} = drawn;
const box = ({children}) => React.createElement('div', null, children), none = () => null;
${source}`)}`;
await replaceModules(import.meta.url, [
  ['react-native', mock(`
    export const View = box, Pressable = none, ActivityIndicator = none, RefreshControl = none, TextInput = none;
    export const AppState = {currentState: 'active', addEventListener: () => ({remove() {}})}, BackHandler = {addEventListener: () => ({remove() {}})};
    export const Platform = {OS: 'android'};
  `)],
  ['expo-localization', mock("export const useLocales = () => [{languageTag: 'en-US'}];")],
  ['expo-router', mock('const router = {}; export const useRouter = () => router;')],
  ['../design-system', mock(`
    export const ListGroup = box, Dialog = none, IconButton = none, ListRow = none, TextField = none;
    export const TakuText = ({children, numberOfLines}) => { drawn.texts.set([children].flat().join(''), numberOfLines); return null; };
    export const Button = props => { drawn.buttons.set(props.label, props); return null; };
    export const radius = {}, size = {button: {}}, space = {};
    export const useTakuTheme = () => ({colors: {labels: {}, fills: {}, actions: {primary: {}}}});
  `)],
  ['../native/agent', mock('export const closeAgent = async () => {};')],
  ['../chat/useChatBackdrop', mock('export const useChatBackdrop = none;')],
  ['../settings/kit', mock('export const NotedGroup = box, Note = box, PageFrame = box;')],
  ['../theme/useTakuFonts', mock('export const useTakuFonts = () => [true, null];')],
]);
const {createRoot} = await import('react-dom/client');
const {ProactiveEventsScreen} = await import('./ProactiveEventsScreen.tsx');

const last = 'Never place an order without asking me.';
const schedule = {threadId: FIXTURE_MAIN_THREAD, cron: {expr: '30 11 * * 1-5', timeZone: 'Asia/Shanghai'}, label: 'Lunch',
  instructions: `${'Open the delivery app, look at the order and note its status. '.repeat(15)}${last}`};
const permission = {code: 'EVENT_NEEDS_PERMISSION', detail: '', message: ''};

for (const [name, seed] of [
  ['a new schedule', bus => bus.schedule(schedule)],
  ['a batch of due times', bus => bus.propose(bus.schedule(schedule), ['evt_gone_1', 'evt_gone_2'])],
  ['a run that lacked permission', bus => bus.block(bus.schedule(schedule), permission)],
]) test(`${name} shows its whole instructions beside the button that allows it`, async t => {
  drawn.texts.clear();
  drawn.buttons.clear();
  const bus = createFixtureEventBus({preset: 'empty'});
  seed(bus);
  const root = createRoot(document.createElement('div')), mainThread = async () => FIXTURE_MAIN_THREAD;
  await act(async () => { root.render(createElement(ProactiveEventsScreen, {repository: bus.repository, mainThread, pollMs: 0, now: () => FIXTURE_NOW})); });
  t.after(() => act(async () => root.unmount()));
  assert.ok(drawn.buttons.has('Allow this schedule'));
  assert.deepEqual([...drawn.texts].filter(([text]) => text.endsWith(last)), [[schedule.instructions, undefined]]);
});
