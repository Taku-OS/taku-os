import test from 'node:test';
import assert from 'node:assert/strict';
import React, {act, createElement} from 'react';
import {installHeadlessDocument} from '../testing/headlessDocument.mjs';
import {replaceModules} from '../testing/replaceModules.mjs';

const document = installHeadlessDocument();
/** The latest props of each pressable, by test ID. */
const runtime = {React, pressables: new Map()};
globalThis[Symbol.for('taku.task-card.test')] = runtime;
const mock = source => `data:text/javascript,${encodeURIComponent(`const runtime = globalThis[Symbol.for('taku.task-card.test')], {React} = runtime;
const box = ({children, ref}) => React.createElement('div', {ref}, children);
${source}`)}`;
await replaceModules(import.meta.url, [
  ['react-native', mock(`
    export const View = box, Text = box, ScrollView = box;
    export const Pressable = props => { runtime.pressables.set(props.testID, props); return box(props); };
    class Value { setValue() {} }
    export const Animated = {View: box, Value, timing: () => ({start() {}})};
    export const StyleSheet = {create: styles => styles, absoluteFill: {}, hairlineWidth: 1};
    export const Platform = {OS: 'android', select: choices => choices.android ?? choices.default};
    export const useWindowDimensions = () => ({width: 390, height: 844, scale: 3, fontScale: 1}), useColorScheme = () => 'dark';
  `)],
  ['react-native-svg', mock(`
    const none = () => null;
    export const Svg = none, Defs = none, LinearGradient = none, Rect = none, Stop = none, Path = none, Line = none, G = none, Circle = none, SvgXml = none;
    export default none;
  `)],
  ['expo', mock('export const requireOptionalNativeModule = () => null, requireNativeView = () => () => null;')],
  ['expo-haptics', mock('export const performAndroidHapticsAsync = async () => {}, AndroidHaptics = {};')],
]);
const {createRoot} = await import('react-dom/client');
const {TaskCard, TaskDoneCard} = await import('./TaskCard.tsx');

const cards = {
  done: {component: TaskDoneCard, testID: 'task-done-trip', props: {summary: 'Booked'}},
  waiting: {component: TaskCard, testID: 'task-card-trip', props: {status: 'needsYou', askedKey: 'k', prompt: 'Which day?', options: [], answer: '', onChoose: async () => true}},
};

/** Mounts a card and returns what it did ('view' or 'menu') for each touch. */
async function mount(t, {component, testID, props}) {
  const root = createRoot(document.createElement('div')), did = [];
  await act(async () => root.render(createElement(component, {language: 'en', threadId: 'trip', title: 'Plan the trip', ...props,
    onView: () => did.push('view'), onLongPress: card => { assert.ok(card); did.push('menu'); }})));
  t.after(() => act(async () => root.unmount()));
  /**
   * A touch as React Native's Pressability reports it. The finger is down from `down` to `up`; JavaScript hears of
   * the touch `late` ms after it began and of its end at once, and its long press timer runs in between.
   * `moves` are the finger's positions relative to where it went down. Straying more than 10 pt stops the timer, and
   * so does going `outside` the card, which also presses out; coming back presses in again with that same move event.
   * A release outside is no press.
   */
  const touch = ({down, up, late = 0, moves = []}) => {
    did.length = 0;
    const card = runtime.pressables.get(testID);
    const event = (timestamp, {x = 0, y = 0} = {}) => {
      const finger = {timestamp, pageX: 100 + x, pageY: 300 + y};
      return {nativeEvent: {...finger, touches: [finger]}};
    };
    const began = event(down), ended = event(up, moves.at(-1));
    let inside = true, timing = true;
    card.onPressIn?.(began);
    for (const {at, x = 0, y = 0, outside = false} of moves) {
      const moved = event(at, {x, y});
      card.onPressMove?.(moved);
      if (outside || Math.hypot(x, y) > 10) timing = false;
      if (inside && outside) card.onPressOut?.(moved);
      if (!inside && !outside) card.onPressIn?.(moved);
      inside = !outside;
    }
    if (inside) {
      if (timing && up - (down + late) >= (card.delayLongPress ?? 500)) card.onLongPress(began);
      else card.onPress?.(ended);
      card.onPressOut?.(ended);
    }
    return [...did];
  };
  const click = () => {
    did.length = 0;
    runtime.pressables.get(testID).onPress({nativeEvent: {}});
    return [...did];
  };
  return Object.assign(touch, {click});
}

test('a finished Task opens on a tap and its menu on a long press, however late JavaScript hears of the touch', async t => {
  const touch = await mount(t, cards.done);
  assert.deepEqual(touch({down: 1000, up: 1100}), ['view']);
  assert.deepEqual(touch({down: 2000, up: 2499}), ['view']);
  assert.deepEqual(touch({down: 3000, up: 3700}), ['menu']);
  // JavaScript was stalled: the long press timer never fired, and React Native reports the release as a tap.
  assert.deepEqual(touch({down: 4000, up: 4500, late: 500}), ['menu']);
  assert.deepEqual(touch({down: 5000, up: 5700, late: 650}), ['menu']);
  assert.deepEqual(touch({down: 6000, up: 6100, late: 100}), ['view']);
});

test('a finger that leaves a finished Task does nothing, and the next tap is measured on its own', async t => {
  const touch = await mount(t, cards.done);
  assert.deepEqual(touch({down: 1000, up: 1900, moves: [{at: 1100, y: 200, outside: true}]}), []);
  assert.deepEqual(touch({down: 2000, up: 2100}), ['view']);
});

test("TalkBack's click, which has no touch and no timestamp, opens a finished Task", async t => {
  const touch = await mount(t, cards.done);
  touch({down: 1000, up: 1700});
  assert.deepEqual(touch.click(), ['view']);
});

test("a waiting Task's card opens its menu on a late long press too, and does nothing on a tap", async t => {
  const touch = await mount(t, cards.waiting);
  assert.deepEqual(touch({down: 1000, up: 1100}), []);
  assert.deepEqual(touch({down: 2000, up: 2700}), ['menu']);
  assert.deepEqual(touch({down: 3000, up: 3700, late: 650}), ['menu']);
  assert.deepEqual(touch({down: 4000, up: 4900, moves: [{at: 4100, y: 200, outside: true}]}), []);
});

for (const [name, card, tap] of [['a finished Task', cards.done, ['view']], ["a waiting Task's card", cards.waiting, []]]) {
  test(`a finger that strays on ${name} and comes back gives up the long press and stays a tap`, async t => {
    const touch = await mount(t, card);
    assert.deepEqual(touch({down: 1000, up: 1650, moves: [{at: 1100, x: 20}, {at: 1200}]}), tap);
    assert.deepEqual(touch({down: 2000, up: 2650, moves: [{at: 2100, x: 8, y: 8}, {at: 2200}]}), tap);
    // Off the card and back on it is still the same touch.
    assert.deepEqual(touch({down: 3000, up: 3900, moves: [{at: 3100, y: 200, outside: true}, {at: 3200}]}), tap);
    // The next touch is judged on its own, also after one that ended off the card.
    assert.deepEqual(touch({down: 4000, up: 4700, late: 650}), ['menu']);
    assert.deepEqual(touch({down: 5000, up: 5900, moves: [{at: 5100, y: 200, outside: true}]}), []);
    assert.deepEqual(touch({down: 6000, up: 6700, late: 650}), ['menu']);
  });

  test(`a finger that trembles within 10 pt on ${name} still holds it`, async t => {
    const touch = await mount(t, card);
    assert.deepEqual(touch({down: 1000, up: 1700, moves: [{at: 1100, x: 6, y: 8}]}), ['menu']);
    assert.deepEqual(touch({down: 2000, up: 2700, late: 650, moves: [{at: 2100, x: 6, y: 8}, {at: 2200, x: -10}]}), ['menu']);
  });
}
