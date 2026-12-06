import test from 'node:test';
import assert from 'node:assert/strict';
import {SseParser, receiveSse} from './sse.ts';

test('frames events across arbitrary chunk boundaries', () => {
  const parser = new SseParser();
  const stream = 'event: session_updated\ndata: {"sessionId":"s1"}\n\n: keep-alive\n\nevent: notification_trigger\nid: 7\ndata: {"a":\ndata: 1}\n\n';
  const out = [];
  for (const char of stream) out.push(...parser.push(char));
  assert.deepEqual(out, [
    {event: 'session_updated', data: '{"sessionId":"s1"}', id: ''},
    {event: 'notification_trigger', data: '{"a":\n1}', id: '7'},
  ]);
});

test('accepts CRLF and CR line endings, and unnamed messages', () => {
  const parser = new SseParser();
  assert.deepEqual(parser.push('data: one\r'), []);
  assert.deepEqual(parser.push('\n\r\ndata:two\r\r'), [{event: 'message', data: 'one', id: ''}]);
  // A trailing CR may be half of a CRLF; the next byte settles it.
  assert.deepEqual(parser.push('data: three\n\n'), [{event: 'message', data: 'two', id: ''}, {event: 'message', data: 'three', id: ''}]);
});

test('an event field without data dispatches nothing and does not leak into the next event', () => {
  const parser = new SseParser();
  assert.deepEqual(parser.push('event: ping\n\ndata: x\n\n'), [{event: 'message', data: 'x', id: ''}]);
});

test('a resumed native stream keeps the last completed cursor across heartbeat and partial data', () => {
  const activity = [], messages = [];
  const push = receiveSse({onActivity: id => activity.push(id), onMessage: message => messages.push(message)}, '7');
  push(': heartbeat\n\nid: 8\ndata: pending');
  push('\n\nid: 9\n\n');
  assert.deepEqual(activity, ['7', '9']);
  assert.deepEqual(messages, [{event: 'message', data: 'pending', id: '8'}]);
});
