import test from 'node:test';
import assert from 'node:assert/strict';
import {projectSession} from './session.ts';
import {retainSessionBlocks} from './sessionStream.ts';
import {mainReply, replyItems} from './mainReplyFixtures.mjs';
import {hasResponse} from './optimisticChat.ts';

const project = 'notes-1', revision = 'a3'.repeat(32);
const marker = `taku-web-app:${project}@${revision}`;
const body = 'Ready to use.';
const plain = (text, status = 'completed', extra = {}) => projectSession({thread: {id: 'thread', turns: [
  {id: 'turn', status, items: [{id: 'answer', type: 'agentMessage', phase: 'final_answer', text, ...extra}]},
]}});
const rich = (reply, status = 'completed') => projectSession({thread: {id: 'thread', turns: [
  {id: 'turn', status, mainReplies: {[reply.id]: reply}, items: replyItems(reply)},
]}}).blocks[0];

test('web app delivery waits for the terminal turn, including item-complete and all streaming prefixes', () => {
  for (let n = 1; n <= marker.length; n++) {
    const [block] = plain(`${body}\n\n${marker.slice(0, n)}`, 'inProgress').blocks;
    assert.equal(block.text, body + '\n\n');
    assert.equal(block.parts[0].webApp, undefined);
  }
  for (const status of ['inProgress', 'failed', 'cancelled', 'interrupted', 'queued', 'unknown']) {
    const text = `${body}\n${marker}`;
    const [block] = plain(text, status, {_streamCompleted: true}).blocks;
    assert.equal(block.text, body);
    assert.equal(block.parts[0].webApp, undefined);
    assert.equal(plain(text, 'completed', {status}).blocks[0].parts[0].webApp, undefined);
  }
  const [block] = plain(`${body}\r\n\r\n${marker}\n`).blocks;
  assert.equal(block.text, body);
  assert.deepEqual(block.parts[0].webApp, {project, revision});
  const [onlyCard] = plain(marker).blocks;
  assert.equal(onlyCard.text, '');
  assert.ok(hasResponse(onlyCard));
});

test('the native single-newline separator after a list still leaves a standalone receipt', () => {
  for (const detail of ['- Tap to edit', '1. Tap to edit', '> Tap to edit']) {
    const readableText = `${body}\n${detail}\n${marker}`;
    const reply = mainReply('thread', 'notes', 1, 'completed', {readableText});
    for (const block of [rich(reply), plain(readableText).blocks[0]]) {
      assert.deepEqual(block.parts[0].webApp, {project, revision});
      assert.equal(block.text, `${body}\n${detail}`);
    }
  }
});

test('a completed main reply promotes a single exact version and hides the protocol from card content', () => {
  for (const phase of ['streaming', 'sealed', 'completed', 'failed', 'interrupted']) {
    const reply = mainReply('thread', 'notes', 1, phase, {readableText: `${body}\n\n${marker}`});
    const block = rich(reply);
    assert.equal(block.parts.length, 1);
    assert.equal(block.text.trimEnd(), body);
    assert.equal(block.parts[0].card, undefined);
    if (phase === 'completed') {
      assert.deepEqual(block.parts[0].webApp, {project, revision});
      assert.equal(block.parts[0].replyState, undefined);
    } else assert.equal(block.parts[0].webApp, undefined);
    for (const status of ['failed', 'interrupted', 'inProgress']) assert.equal(rich(reply, status).parts[0].webApp, undefined);
    reply.provenance.threadId = 'elsewhere';
    assert.equal(rich(reply).parts[0].webApp, undefined);
  }
});

test('invalid targets, Markdown examples, user messages and plans never become launch actions', () => {
  for (const raw of [`~~~sh\n${marker}`, `\x60\x60\x60sh\n${marker}`, `[app](${marker})`, `> ${marker}`, `    ${marker}`, `Example: ${marker}`, `${marker}\nMore`,
    marker.toUpperCase(), marker.slice(0, -1), marker + 'a', marker + '/x', 'taku-web-app:javascript:alert(1)',
    ...['', 'a/b', '09', 'Name', 'a'.repeat(49), 'foo_bar', 'a:b'].map(name => marker.replace(project, name))]) {
    const [block] = plain(raw).blocks;
    assert.equal(block.text, raw);
    assert.equal(block.parts[0].webApp, undefined);
  }
  const view = projectSession({thread: {id: 't', turns: [{id: 'turn', status: 'completed', items: [
    {id: 'u', type: 'userMessage', content: [{type: 'text', text: marker}]},
    {id: 'p', type: 'plan', text: marker}, {id: 'c', type: 'agentMessage', phase: 'commentary', text: marker},
  ]}]}});
  assert.equal(view.blocks[0].text, marker);
  assert.equal(view.blocks.flatMap(block => block.parts).some(part => part.webApp), false);
});

test('a replay keeps an unchanged version, swaps a corrected one, and removes an interrupted result', () => {
  const first = plain(`${body}\n${marker}`);
  const again = retainSessionBlocks(plain(`${body}\n${marker}`), first);
  assert.equal(first.blocks[0], again.blocks[0]);
  const replacement = 'b'.repeat(64);
  const next = retainSessionBlocks(plain(`${body}\n${marker.replace(revision, replacement)}`), first);
  assert.equal(next.blocks[0].parts[0].webApp.revision, replacement);
  const stopped = retainSessionBlocks(plain(`${body}\n${marker}`, 'interrupted'), next);
  assert.equal(stopped.blocks[0].parts[0].webApp, undefined);
});

test('a failed rich view preserves an installed menu receipt but never promotes a web revision', () => {
  const packageName = 'org.agentos.localapp.menu.m' + 'a'.repeat(32);
  for (const tail of [marker, 'taku-menu-app:' + packageName]) {
    const reply = mainReply('thread', 'notes', 1, 'failed', {readableText: body + '\n' + tail});
    for (const status of ['completed', 'failed', 'interrupted']) {
      const part = rich(reply, status).parts[0];
      assert.equal(part.text, body);
      assert.equal(part.card, undefined);
      assert.equal(part.webApp, undefined);
      assert.deepEqual(part.localApp, status === 'completed' && tail !== marker ? {kind: 'menu', packageName} : undefined);
    }
  }
});
