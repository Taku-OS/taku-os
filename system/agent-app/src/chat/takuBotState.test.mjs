import test from 'node:test';
import assert from 'node:assert/strict';
import {takuBotState} from './takuBotState.ts';

test('on TAKU its own running turn is working; a read reply shows no badge', () => {
  assert.equal(takuBotState({isMainChat: true, running: true, listed: {working: false}}), 'working');
  assert.equal(takuBotState({isMainChat: true, running: false, listed: {working: false, unread: true}}), 'idle');
});

test('on a Task page the listed state is used until TAKU is followed', () => {
  assert.equal(takuBotState({isMainChat: false, listed: {working: true}}), 'working');
  assert.equal(takuBotState({isMainChat: false, listed: {working: false, unread: true}}), 'message');
  assert.equal(takuBotState({isMainChat: false, listed: null}), 'idle');
});

test('what TAKU is followed to be doing stands until its own session says it', () => {
  const listed = {working: false};
  assert.equal(takuBotState({isMainChat: true, listed, live: 'inProgress'}), 'working');
  assert.equal(takuBotState({isMainChat: true, running: true, listed, live: 'done'}), 'working');
  assert.equal(takuBotState({isMainChat: true, running: false, listed, live: 'inProgress'}), 'idle');
});

test('R02: a TAKU turn that ends under the open sidebar leaves "working" at once', () => {
  const listed = {working: true, unread: false};
  assert.equal(takuBotState({isMainChat: false, listed, live: 'inProgress'}), 'working');
  assert.equal(takuBotState({isMainChat: false, listed, live: 'needsYou'}), 'working');
  assert.equal(takuBotState({isMainChat: false, listed, live: 'done'}), 'idle');
  // The list read that the ending triggers brings the unread reply.
  assert.equal(takuBotState({isMainChat: false, listed: {working: false, unread: true}, live: 'done'}), 'message');
  // A turn started after the list was read shows as working too.
  assert.equal(takuBotState({isMainChat: false, listed: {working: false}, live: 'inProgress'}), 'working');
});
