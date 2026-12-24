import test from 'node:test';
import assert from 'node:assert/strict';
import {flattenGlass, nextCaretState, sameFrame, samePoint, sameSize, sameThreads, sameWorkspaces} from './renderStability.ts';

test('geometry comparators preserve references on unchanged layout metrics', () => {
  assert.equal(samePoint(null, null), true);
  assert.equal(samePoint({x: 16, y: 720}, {x: 16, y: 720}), true);
  assert.equal(samePoint({x: 16, y: 720}, {x: 16, y: 721}), false);
  assert.equal(sameFrame({x: 0, y: 0, width: 380, height: 64}, {x: 0, y: 0, width: 380, height: 64}), true);
  assert.equal(sameFrame({x: 0, y: 0, width: 380, height: 64}, {x: 0, y: 0, width: 380, height: 88}), false);
  assert.equal(sameSize({width: 380, height: 64}, {width: 380, height: 64}), true);
  assert.equal(sameSize({width: 380, height: 64}, {width: 380, height: 65}), false);
});

test('workspace and thread comparators bail out on identical polls and detect field changes', () => {
  const ws = [{
    threadId: 't1', screenKey: 's1', generation: 'g1', packageName: 'pkg',
    title: 'App', status: 'active', controlOwner: 'agent', previewUri: 'content://p/1', displayId: 2,
  }];
  assert.equal(sameWorkspaces([], []), true);
  assert.equal(sameWorkspaces(ws, [{...ws[0]}]), true);
  assert.equal(sameWorkspaces(ws, [{...ws[0], generation: 'g2'}]), false);

  const threads = [{
    id: 't1', title: 'Chat', preview: 'hi', updatedAt: 10, lastUserText: 'hi',
    lastReplyText: 'hello', activityAt: 20, unread: false, working: false,
  }];
  assert.equal(sameThreads(threads, [{...threads[0]}]), true);
  assert.equal(sameThreads(threads, [{...threads[0], unread: true}]), false);
  assert.equal(sameThreads(null, threads), false);
});

test('caret state skips updates when draft has no @ mention and tracks exact caret once @ appears', () => {
  assert.equal(nextCaretState(null, 't1', 5, 'hello world'), null);
  const tracked = nextCaretState(null, 't1', 7, 'hello @ world');
  assert.deepEqual(tracked, {threadId: 't1', caret: 7});
  // Identical caret keeps the same object identity.
  assert.equal(nextCaretState(tracked, 't1', 7, 'hello @ world'), tracked);
  // Deleting @ resets back to null.
  assert.equal(nextCaretState(tracked, 't1', 6, 'hello  world'), null);
});

test('flattenGlass packs glass cards in the 6-float order expected by EdgeBlurView', () => {
  assert.equal(flattenGlass(null), null);
  assert.equal(flattenGlass([]), null);
  assert.deepEqual(
    flattenGlass([{x: 16, y: 700, width: 380, height: 64, radius: 32, sigma: 12}]),
    [16, 700, 380, 64, 32, 12],
  );
});
