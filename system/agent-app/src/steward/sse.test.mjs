import test from 'node:test';
import assert from 'node:assert/strict';
import {SseParser, openSse} from './sse.ts';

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

test('rotation resumes from the last completed frame and explicit close is silent', t => {
  const sockets = [];
  class Xhr {
    headers = {};
    status = 200;
    readyState = 3;
    constructor() { sockets.push(this); }
    open() {}
    send() {}
    setRequestHeader(name, value) { this.headers[name] = value; }
    abort() { this.aborted = true; this.onerror(); }
  }
  const previous = globalThis.XMLHttpRequest;
  globalThis.XMLHttpRequest = Xhr;
  t.after(() => { if (previous) globalThis.XMLHttpRequest = previous; else delete globalThis.XMLHttpRequest; });
  let cursor = '';
  const closes = [];
  const handlers = {onOpen() {}, onMessage() {}, onActivity(id) { cursor = id; },
    onClose(status, rotated) { closes.push([status, rotated]); }};
  const first = openSse('http://environment.local/api/events', {}, handlers);
  sockets[0].responseText = 'id: 7\ndata: complete\n\n:' + 'x'.repeat(512 * 1024) + '\n\nid: 8\ndata: partial';
  sockets[0].onprogress();
  assert.deepEqual(closes, [[200, true]]);
  assert.ok(sockets[0].aborted);
  first.close();
  const second = openSse('http://environment.local/api/events', {}, handlers, cursor);
  assert.equal(sockets[1].headers['Last-Event-ID'], '7');
  second.close();
  assert.ok(sockets[1].aborted);
  assert.equal(closes.length, 1);
});
