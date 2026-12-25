import test from 'node:test';
import assert from 'node:assert/strict';
import {applyChatAppearance} from './chatTheme.ts';
import {BACKDROP_RETRY_DELAYS_MS, holdChatBackdrop} from './chatBackdrop.ts';

/** Records what the native window call would receive. */
function windowCalls() {
  const calls = [];
  return {calls, set: async backdrop => { calls.push(backdrop); }};
}

const flushMicrotasks = () => new Promise(resolve => queueMicrotask(resolve));

test('switching the appearance re-tints the backdrop of the screen on show, at once', async () => {
  applyChatAppearance('dark');
  const window = windowCalls();
  const release = holdChatBackdrop(window.set);
  const dark = window.calls.at(-1);
  assert.equal(dark.tint, '#E0000000');
  applyChatAppearance('light');
  // The page on screen gets the light frost without being left and reopened.
  assert.equal(window.calls.at(-1).tint, '#3DFFFFFF');
  assert.ok(window.calls.at(-1).sigmaDp > dark.sigmaDp);
  applyChatAppearance('dark');
  assert.equal(window.calls.at(-1).tint, '#E0000000');
  release();
  await flushMicrotasks();
  assert.equal(window.calls.at(-1), null);
});

test('two screens share one backdrop without duplicate native applies; only the last release removes it', async () => {
  applyChatAppearance('dark');
  const window = windowCalls();
  const first = holdChatBackdrop(window.set);
  assert.equal(window.calls.length, 1);
  const second = holdChatBackdrop(window.set);
  // Second screen mounting with the same appearance does not re-apply the window backdrop.
  assert.equal(window.calls.length, 1);
  first();
  first();
  await flushMicrotasks();
  assert.equal(window.calls.length, 1);
  assert.notEqual(window.calls.at(-1), null);
  second();
  await flushMicrotasks();
  assert.equal(window.calls.at(-1), null);
  const count = window.calls.length;
  applyChatAppearance('light');
  assert.equal(window.calls.length, count);
  applyChatAppearance('dark');
});

test('route transition unmount-then-mount in the same commit keeps the backdrop alive without teardown or re-apply', async () => {
  applyChatAppearance('dark');
  const window = windowCalls();
  const chatRelease = holdChatBackdrop(window.set);
  assert.equal(window.calls.length, 1);

  // Expo Router <Slot/> unmounts outgoing screen then mounts incoming screen in the same React commit.
  chatRelease();
  const settingsRelease = holdChatBackdrop(window.set);
  await flushMicrotasks();

  // Zero teardown (null) and zero redundant setWindowBackdrop(true) calls across the transition.
  assert.equal(window.calls.length, 1);
  assert.equal(window.calls[0].tint, '#E0000000');

  // Navigating to an opaque screen with no useChatBackdrop releases cleanly once the commit settles.
  settingsRelease();
  await flushMicrotasks();
  assert.equal(window.calls.length, 2);
  assert.equal(window.calls[1], null);
});

test('appearance switch followed by keyed screen remount performs one retint and zero teardown', async () => {
  applyChatAppearance('dark');
  const window = windowCalls();
  const oldChat = holdChatBackdrop(window.set);
  assert.equal(window.calls.length, 1);

  applyChatAppearance('light');
  assert.equal(window.calls.length, 2);
  assert.equal(window.calls[1].tint, '#3DFFFFFF');

  // <AgentChatScreen key={appearance}/> unmounts old instance and mounts new one in the same commit.
  oldChat();
  const newChat = holdChatBackdrop(window.set);
  await flushMicrotasks();

  assert.equal(window.calls.length, 2);
  assert.equal(window.calls[1].tint, '#3DFFFFFF');

  newChat();
  await flushMicrotasks();
  assert.equal(window.calls.length, 3);
  assert.equal(window.calls[2], null);
  applyChatAppearance('dark');
});

/** A window whose calls stay unanswered until the test settles them, and whose retries wait to be run. */
function answeredWindow() {
  const calls = [], retries = [];
  const settle = () => new Promise(resolve => setImmediate(resolve));
  return {calls, retries, tints: () => calls.map(call => call.backdrop?.tint ?? null),
    set: backdrop => new Promise((resolve, reject) => { calls.push({backdrop, resolve, reject}); }),
    hold() { return holdChatBackdrop(this.set, queueMicrotask, (run, delayMs) => { retries.push({run, delayMs}); }); },
    async accept(index) { calls[index].resolve(); await settle(); },
    async reject(index) { calls[index].reject(new Error('window unavailable')); await settle(); }, settle};
}
const DARK = '#E0000000', LIGHT = '#3DFFFFFF';

test('a rejected apply is not taken as applied: the same-spec screen that takes over applies it again', async () => {
  applyChatAppearance('dark');
  const window = answeredWindow();
  const chat = window.hold();
  await window.reject(0);
  chat();
  const settings = window.hold();
  assert.deepEqual(window.tints(), [DARK, DARK]);
  await window.accept(1);
  // The retry planned before the handoff is void, and the confirmed backdrop is not sent again.
  window.retries.forEach(retry => retry.run());
  const second = window.hold();
  assert.deepEqual(window.tints(), [DARK, DARK]);
  second();
  settings();
  await window.settle();
  assert.deepEqual(window.tints(), [DARK, DARK, null]);
});

test('a call rejected after a same-commit handoff is retried for the screen that now holds it', async () => {
  applyChatAppearance('dark');
  const window = answeredWindow();
  const chat = window.hold();
  chat();
  const settings = window.hold();
  assert.deepEqual(window.tints(), [DARK]);
  await window.reject(0);
  assert.equal(window.retries.length, 1);
  window.retries[0].run();
  assert.deepEqual(window.tints(), [DARK, DARK]);
  await window.accept(1);
  settings();
  await window.settle();
});

test('a late failure of the old tint leaves the newer retint alone, before and after it is confirmed', async () => {
  for (const confirmedFirst of [false, true]) {
    applyChatAppearance('dark');
    const window = answeredWindow();
    const release = window.hold();
    applyChatAppearance('light');
    if (confirmedFirst) await window.accept(1);
    await window.reject(0);
    if (!confirmedFirst) await window.accept(1);
    const second = window.hold();
    assert.deepEqual(window.tints(), [DARK, LIGHT]);
    assert.equal(window.retries.length, 0);
    second();
    release();
    await window.settle();
  }
  applyChatAppearance('dark');
});

test('a rejected retint goes back to the earlier tint when the appearance does', async () => {
  applyChatAppearance('dark');
  const window = answeredWindow();
  const release = window.hold();
  await window.accept(0);
  applyChatAppearance('light');
  await window.reject(1);
  applyChatAppearance('dark');
  // The failed retint may have reached the window in part, so dark is sent again; the light retry is void.
  window.retries[0].run();
  assert.deepEqual(window.tints(), [DARK, LIGHT, DARK]);
  await window.accept(2);
  release();
  await window.settle();
});

test('retries are bounded, stop with the last release, and start over for the next screen', async () => {
  applyChatAppearance('dark');
  const window = answeredWindow();
  const chat = window.hold();
  await window.reject(0);
  for (let retry = 0; retry < BACKDROP_RETRY_DELAYS_MS.length; retry++) {
    window.retries[retry].run();
    await window.reject(retry + 1);
  }
  assert.deepEqual(window.retries.map(retry => retry.delayMs), BACKDROP_RETRY_DELAYS_MS);
  assert.equal(window.calls.length, 1 + BACKDROP_RETRY_DELAYS_MS.length);

  const settings = window.hold();
  chat();
  assert.equal(window.calls.length, 2 + BACKDROP_RETRY_DELAYS_MS.length);
  await window.reject(window.calls.length - 1);
  assert.equal(window.retries.length, 1 + BACKDROP_RETRY_DELAYS_MS.length);
  settings();
  await window.settle();
  assert.equal(window.tints().at(-1), null);
  const sent = window.calls.length;
  window.retries.at(-1).run();
  assert.equal(window.calls.length, sent);
});

test('a screen that takes over during the last retry gets its own retries when that call fails', async () => {
  applyChatAppearance('dark');
  const window = answeredWindow();
  const chat = window.hold();
  await window.reject(0);
  for (let retry = 0; retry < BACKDROP_RETRY_DELAYS_MS.length - 1; retry++) {
    window.retries[retry].run();
    await window.reject(retry + 1);
  }
  window.retries.at(-1).run();
  const lastRetry = window.calls.length - 1;
  assert.equal(lastRetry, BACKDROP_RETRY_DELAYS_MS.length);

  chat();
  const settings = window.hold();
  // The call under way already carries this spec, so the takeover sends nothing itself.
  assert.equal(window.calls.length, lastRetry + 1);
  await window.reject(lastRetry);
  for (let retry = 0; retry < BACKDROP_RETRY_DELAYS_MS.length; retry++) {
    window.retries.at(-1).run();
    await window.reject(window.calls.length - 1);
  }
  assert.deepEqual(window.retries.map(retry => retry.delayMs), [...BACKDROP_RETRY_DELAYS_MS, ...BACKDROP_RETRY_DELAYS_MS]);
  settings();
  await window.settle();
});
