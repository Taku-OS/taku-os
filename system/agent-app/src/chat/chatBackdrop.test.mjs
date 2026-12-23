import test from 'node:test';
import assert from 'node:assert/strict';
import {applyChatAppearance} from './chatTheme.ts';
import {holdChatBackdrop} from './chatBackdrop.ts';

/** Records what the native window call would receive. */
function windowCalls() {
  const calls = [];
  return {calls, set: async backdrop => { calls.push(backdrop); }};
}

test('switching the appearance re-tints the backdrop of the screen on show, at once', () => {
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
  assert.equal(window.calls.at(-1), null);
});

test('two screens share one backdrop; only the last release removes it, and nothing follows the theme afterwards', () => {
  applyChatAppearance('dark');
  const window = windowCalls();
  const first = holdChatBackdrop(window.set);
  const second = holdChatBackdrop(window.set);
  first();
  first();
  assert.notEqual(window.calls.at(-1), null);
  second();
  assert.equal(window.calls.at(-1), null);
  const count = window.calls.length;
  applyChatAppearance('light');
  assert.equal(window.calls.length, count);
  applyChatAppearance('dark');
});
