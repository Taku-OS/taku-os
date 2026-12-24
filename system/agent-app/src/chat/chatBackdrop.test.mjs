import test from 'node:test';
import assert from 'node:assert/strict';
import {applyChatAppearance} from './chatTheme.ts';
import {holdChatBackdrop} from './chatBackdrop.ts';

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
